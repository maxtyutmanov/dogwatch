package dogwatch.core.sms

import dogwatch.core.events.EventBus
import dogwatch.core.server.DogwatchJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Thrown when SMS can't be read; [reason] is reported to the viewer. */
class SmsUnavailableException(val reason: String) : Exception(reason)

/**
 * Read-only SMS access for the API (DESIGN.md §5.2).
 *
 * Conversations are built by grouping messages by thread id in code (the provider's own
 * conversations URI differs between phone makers) and cached until the SMS store changes.
 * [onStoreChanged] is called by the platform's change observer; it reads the new rows and
 * publishes `sms.received` / `sms.sent` events, then a general `sms.changed`.
 */
class SmsService(
    private val source: SmsSource,
    private val contacts: ContactNames,
    private val bus: EventBus?,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 300,
) {
    private val mutex = Mutex()
    private var threadsCache: List<SmsThread>? = null
    /** Highest message id already announced; -1 until the baseline is read. */
    private var lastSeenId = -1L
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var loop: Job? = null

    /** Starts processing change notifications. Call once. */
    fun start() {
        loop = scope.launch {
            // If this fails (e.g. the SMS provider hiccups), the first change notification retries it.
            runCatching { withContext(Dispatchers.IO) { mutex.withLock { establishBaseline() } } }
            while (true) {
                changes.receive()
                // A single SMS often triggers several notifications: absorb the ones that arrive
                // during the debounce window so they're handled in one pass.
                delay(debounceMs)
                changes.tryReceive()
                runCatching { processChanges() }
            }
        }
    }

    fun stop() {
        loop?.cancel()
    }

    /** Called by the platform observer whenever the SMS store changes. Cheap; never blocks. */
    fun onStoreChanged() {
        changes.trySend(Unit)
    }

    fun unavailableReason(): String? = source.unavailableReason()

    suspend fun threads(limit: Int, before: Keyset?): SmsThreadPage = withContext(Dispatchers.IO) {
        checkAvailable()
        val all = mutex.withLock { threadsLocked() }
        val page = all.asSequence()
            .filter { before == null || before.isAfter(it.lastDate, it.id) }
            .take(limit + 1)
            .toList()
        val items = page.take(limit)
        SmsThreadPage(items, if (page.size > limit) items.last().let { Keyset(it.lastDate, it.id).encode() } else null)
    }

    suspend fun messages(threadId: Long, limit: Int, before: Keyset?): SmsMessagePage = withContext(Dispatchers.IO) {
        checkAvailable()
        val rows = source.messages(threadId, before, limit + 1)
        val items = rows.take(limit)
        val thread = mutex.withLock { threadsLocked() }.firstOrNull { it.id == threadId }
        SmsMessagePage(
            thread = thread,
            messages = items,
            next = if (rows.size > limit) items.last().let { Keyset(it.date, it.id).encode() } else null,
        )
    }

    private fun checkAvailable() {
        source.unavailableReason()?.let { throw SmsUnavailableException(it) }
    }

    private fun establishBaseline() {
        if (lastSeenId < 0 && source.unavailableReason() == null) lastSeenId = source.maxId()
    }

    private suspend fun processChanges() = withContext(Dispatchers.IO) {
        val announcements = mutex.withLock {
            threadsCache = null
            if (source.unavailableReason() != null) return@withLock emptyList()
            if (lastSeenId < 0) {
                // Permission was just granted: don't replay the whole history as "new".
                establishBaseline()
                return@withLock emptyList()
            }
            val fresh = source.messagesAfter(lastSeenId, MAX_ANNOUNCE)
            fresh.maxOfOrNull { it.id }?.let { lastSeenId = maxOf(lastSeenId, it) }
            if (fresh.isEmpty()) return@withLock emptyList()
            val threads = threadsLocked().associateBy { it.id }
            fresh.map { SmsEvent(it, threads[it.threadId]) }
        }
        bus?.let { b ->
            announcements.forEach { e ->
                b.publish(
                    if (e.message.type == "inbox") "sms.received" else "sms.sent",
                    DogwatchJson.encodeToJsonElement(SmsEvent.serializer(), e),
                )
            }
            // Read-state changes, deletions, outbox → sent: viewers re-fetch what they show.
            b.publish("sms.changed", JsonObject(emptyMap()))
        }
    }

    private fun threadsLocked(): List<SmsThread> =
        threadsCache ?: aggregate().also { threadsCache = it }

    private fun aggregate(): List<SmsThread> {
        val threads = buildThreads(source::forEachMessage)
        // Contact lookups are cached by the platform implementation.
        return threads.map { t ->
            if (t.address.contains(',')) t else t.copy(name = contacts.lookup(t.address))
        }
    }

    companion object {
        private const val MAX_ANNOUNCE = 200
        private const val SNIPPET_LENGTH = 160

        /** Groups messages (visited newest first) into conversations, newest conversation first. */
        fun buildThreads(forEach: ((SmsMessage) -> Unit) -> Unit): List<SmsThread> {
            class Acc(val latest: SmsMessage) {
                val addresses = LinkedHashSet<String>()
                var unread = 0
                var count = 0
            }
            val byThread = LinkedHashMap<Long, Acc>()
            forEach { m ->
                val acc = byThread.getOrPut(m.threadId) { Acc(m) }
                acc.count++
                if (m.type == "inbox" && !m.read) acc.unread++
                if (m.address.isNotBlank() && acc.addresses.size < 4) acc.addresses += m.address
            }
            return byThread.map { (id, acc) ->
                SmsThread(
                    id = id,
                    address = acc.addresses.take(3).joinToString(", "),
                    snippet = acc.latest.body.replace(Regex("\\s+"), " ").trim().take(SNIPPET_LENGTH),
                    lastDate = acc.latest.date,
                    lastType = acc.latest.type,
                    unread = acc.unread,
                    count = acc.count,
                )
            }.sortedWith(compareByDescending<SmsThread> { it.lastDate }.thenByDescending { it.id })
        }
    }
}

/** In-memory [SmsSource] for the dev server and tests. */
class InMemorySmsSource(initial: List<SmsMessage> = emptyList()) : SmsSource {
    private val messages = initial.toMutableList()
    @Volatile var reason: String? = null

    @Synchronized
    fun add(message: SmsMessage) {
        messages += message
    }

    @Synchronized
    fun update(id: Long, transform: (SmsMessage) -> SmsMessage) {
        val i = messages.indexOfFirst { it.id == id }
        if (i >= 0) messages[i] = transform(messages[i])
    }

    override fun unavailableReason() = reason

    override fun forEachMessage(block: (SmsMessage) -> Unit) = sorted().forEach(block)

    override fun messages(threadId: Long, before: Keyset?, limit: Int) =
        sorted().filter { it.threadId == threadId && (before == null || before.isAfter(it.date, it.id)) }.take(limit)

    @Synchronized
    override fun messagesAfter(id: Long, limit: Int) = messages.filter { it.id > id }.sortedBy { it.id }.take(limit)

    @Synchronized
    override fun maxId() = messages.maxOfOrNull { it.id } ?: 0

    @Synchronized
    private fun sorted() = messages.sortedWith(compareByDescending<SmsMessage> { it.date }.thenByDescending { it.id })
}
