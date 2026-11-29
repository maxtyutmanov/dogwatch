package dogwatch.core.notifications

import dogwatch.core.events.EventBus
import dogwatch.core.server.DogwatchJson
import dogwatch.core.sms.Keyset

/**
 * Turns the stream of notifications the phone shows into a readable history (DESIGN.md §5.3).
 *
 * - Drops noise: our own notifications, ongoing / foreground-service ones (media players, navigation,
 *   downloads), group summaries (their children are recorded) and empty ones.
 * - Apps re-post the same key on every update. An identical re-post changes nothing; changed text
 *   becomes a new row (and the previous one counts as replaced).
 * - Chat apps re-post *all* recent messages each time; only messages newer than those already
 *   recorded for that key are kept, so each chat message appears once in the feed.
 *
 * Publishes `notification.posted` (the stored row) and `notification.removed` events.
 * Calls are expected from one platform thread; reads may come from any thread.
 */
class NotificationService(
    private val store: NotificationStore,
    private val bus: EventBus?,
    private val ownPackage: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retentionMs: Long = 30L * 24 * 3600 * 1000,
    private val maxRows: Int = 20_000,
) {
    private var lastPruneAt = 0L

    /** Whether the platform currently lets us read notifications (e.g. Android's Notification access). */
    @Volatile var accessGranted: () -> Boolean = { true }

    /** Set by the platform listener when Android binds / unbinds it. */
    @Volatile var listenerConnected = false
        set(value) {
            field = value
            if (value) {
                lastConnectedAt = clock()
                reconnectAttempts = 0
            } else {
                lastDisconnectedAt = clock()
            }
        }

    @Volatile var lastConnectedAt: Long? = null
        private set
    @Volatile private var lastDisconnectedAt: Long? = null

    /** Reconnect attempts since the listener was last connected (reset on connect). */
    @Volatile var reconnectAttempts = 0
        private set

    fun onReconnectAttempt() {
        reconnectAttempts++
    }

    private val recent = ArrayDeque<SeenNotification>()
    @Volatile private var lastEventAt: Long? = null

    fun diagnostics() = synchronized(recent) {
        NotificationDiagnostics(
            accessGranted = accessGranted(),
            listenerConnected = listenerConnected,
            lastEventAt = lastEventAt,
            recent = recent.toList(),
            lastConnectedAt = lastConnectedAt,
            lastDisconnectedAt = lastDisconnectedAt,
            reconnectAttempts = reconnectAttempts,
        )
    }

    private fun seen(c: CapturedNotification, outcome: String) {
        lastEventAt = clock()
        synchronized(recent) {
            recent.addFirst(SeenNotification(c.pkg, c.app, c.postedAt, outcome))
            while (recent.size > 20) recent.removeLast()
        }
    }

    @Synchronized
    fun onPosted(c: CapturedNotification) {
        val skip = when {
            c.pkg == ownPackage -> "ignored: Dogwatch's own"
            c.foregroundService -> "ignored: app's running-in-background notice"
            c.ongoing -> "ignored: ongoing (media, navigation, progress…)"
            c.groupSummary -> "ignored: group summary (its items are recorded)"
            else -> null
        }
        if (skip != null) return seen(c, skip)
        val ticker = c.tickerText?.trim()?.ifEmpty { null }
        val noText = listOf(c.title, c.text, c.bigText).all { it.isNullOrBlank() } && c.messages.isEmpty()
        // Apps that draw their own layout may set no title/text: fall back to the ticker text,
        // and record it anyway, so it's at least visible that the app posted something.
        val n = if (noText) c.copy(text = ticker) else c
        recordPosted(n, if (noText && ticker == null) "recorded (no readable text)" else "recorded")
    }

    private fun recordPosted(c: CapturedNotification, recordedOutcome: String) {

        val prev = store.latestForKey(c.key)
        val newMessages = if (c.messages.isEmpty()) emptyList() else {
            val seenUpTo = prev?.messages?.maxOfOrNull { it.time } ?: Long.MIN_VALUE
            c.messages.filter { it.time > seenUpTo }.sortedBy { it.time }
        }

        val unchanged = prev != null && if (c.messages.isNotEmpty()) newMessages.isEmpty() else sameContent(prev, c)
        if (unchanged) {
            if (prev!!.removedAt != null && c.messages.isEmpty()) {
                // Shown again with the same content: it's back on the phone's screen.
                val revived = prev.copy(removedAt = null)
                store.update(revived)
                publishPosted(revived)
                seen(c, "shown again")
            } else {
                seen(c, "unchanged update")
            }
            return
        }

        if (prev != null && prev.removedAt == null) store.markRemoved(c.key, c.postedAt)
        val row = store.insert(
            AppNotification(
                id = 0,
                key = c.key,
                pkg = c.pkg,
                app = c.app,
                title = c.title?.trim()?.ifEmpty { null },
                text = c.text?.trim()?.ifEmpty { null },
                bigText = c.bigText?.trim()?.takeIf { it.isNotEmpty() && it != c.text?.trim() },
                subText = c.subText?.trim()?.ifEmpty { null },
                messages = newMessages,
                category = c.category,
                postedAt = c.postedAt,
            ),
        )
        publishPosted(row)
        seen(c, recordedOutcome)
        pruneIfDue()
    }

    @Synchronized
    fun onRemoved(key: String, at: Long = clock()) {
        if (store.markRemoved(key, at) > 0) publishRemoved(key, at)
    }

    /**
     * Called when the listener (re)connects with what's on screen now. Anything we still think is
     * shown but isn't was dismissed while we weren't listening.
     */
    @Synchronized
    fun syncActive(active: List<CapturedNotification>) {
        val now = clock()
        val activeKeys = active.map { it.key }.toSet()
        (store.openKeys() - activeKeys).forEach { onRemoved(it, now) }
        active.sortedBy { it.postedAt }.forEach { onPosted(it) }
    }

    fun list(limit: Int, before: Keyset?, pkg: String?): NotificationPage {
        val rows = store.list(limit + 1, before, pkg)
        val items = rows.take(limit)
        return NotificationPage(items, if (rows.size > limit) items.last().let { Keyset(it.postedAt, it.id).encode() } else null)
    }

    fun apps(): List<AppSummary> = store.apps()

    private fun sameContent(a: AppNotification, c: CapturedNotification) =
        a.title == c.title?.trim()?.ifEmpty { null } &&
            a.text == c.text?.trim()?.ifEmpty { null } &&
            (a.bigText ?: a.text) == (c.bigText?.trim()?.ifEmpty { null } ?: c.text?.trim()?.ifEmpty { null }) &&
            a.subText == c.subText?.trim()?.ifEmpty { null }

    private fun pruneIfDue() {
        val now = clock()
        if (now - lastPruneAt < 3_600_000) return
        lastPruneAt = now
        store.prune(now - retentionMs, maxRows)
    }

    private fun publishPosted(n: AppNotification) {
        bus?.publish("notification.posted", DogwatchJson.encodeToJsonElement(AppNotification.serializer(), n))
    }

    private fun publishRemoved(key: String, at: Long) {
        bus?.publish("notification.removed", DogwatchJson.encodeToJsonElement(NotificationRemoved.serializer(), NotificationRemoved(key, at)))
    }
}

/** In-memory [NotificationStore] for the dev server and tests. */
class InMemoryNotificationStore : NotificationStore {
    private val rows = mutableListOf<AppNotification>()
    private var nextId = 1L

    @Synchronized
    override fun insert(n: AppNotification): AppNotification = n.copy(id = nextId++).also { rows += it }

    @Synchronized
    override fun update(n: AppNotification) {
        val i = rows.indexOfFirst { it.id == n.id }
        if (i >= 0) rows[i] = n
    }

    @Synchronized
    override fun latestForKey(key: String) = rows.filter { it.key == key }.maxByOrNull { it.id }

    @Synchronized
    override fun markRemoved(key: String, at: Long): Int {
        var n = 0
        rows.replaceAll { if (it.key == key && it.removedAt == null) { n++; it.copy(removedAt = at) } else it }
        return n
    }

    @Synchronized
    override fun openKeys() = rows.filter { it.removedAt == null }.map { it.key }.toSet()

    @Synchronized
    override fun list(limit: Int, before: Keyset?, pkg: String?) =
        rows.asSequence()
            .filter { (pkg == null || it.pkg == pkg) && (before == null || before.isAfter(it.postedAt, it.id)) }
            .sortedWith(compareByDescending<AppNotification> { it.postedAt }.thenByDescending { it.id })
            .take(limit)
            .toList()

    @Synchronized
    override fun apps() = rows.groupBy { it.pkg }.map { (pkg, list) ->
        val latest = list.maxBy { it.postedAt }
        AppSummary(pkg, latest.app, list.size, latest.postedAt)
    }.sortedByDescending { it.lastPostedAt }

    @Synchronized
    override fun prune(olderThan: Long, maxRows: Int) {
        rows.removeAll { it.postedAt < olderThan }
        if (rows.size > maxRows) {
            val keep = rows.sortedByDescending { it.postedAt }.take(maxRows).toSet()
            rows.retainAll(keep)
        }
    }
}
