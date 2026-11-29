package dogwatch.core.notifications

import dogwatch.core.sms.Keyset
import kotlinx.serialization.Serializable

/** One message inside a chat-style (MessagingStyle) notification. */
@Serializable
data class NotificationMessage(
    val sender: String? = null,
    val text: String,
    /** Epoch millis. */
    val time: Long,
)

/** A notification as stored and served (`GET /api/notifications`). */
@Serializable
data class AppNotification(
    val id: Long,
    /** Android's notification key; the same key is re-posted when an app updates a notification. */
    val key: String,
    val pkg: String,
    /** App name as shown on the phone. */
    val app: String,
    val title: String? = null,
    val text: String? = null,
    val bigText: String? = null,
    val subText: String? = null,
    /** For chat notifications: only the messages that were new in this update, oldest first. */
    val messages: List<NotificationMessage> = emptyList(),
    val category: String? = null,
    /** Epoch millis. */
    val postedAt: Long,
    /** When it was dismissed on the phone (or replaced by a newer row), or null if still shown. */
    val removedAt: Long? = null,
)

/** What the platform listener hands over for each posted notification. */
data class CapturedNotification(
    val key: String,
    val pkg: String,
    val app: String,
    val title: String?,
    val text: String?,
    val bigText: String?,
    val subText: String?,
    val messages: List<NotificationMessage>,
    val category: String?,
    val postedAt: Long,
    val ongoing: Boolean,
    val foregroundService: Boolean,
    /**
     * A group summary whose children are also on screen (those are recorded instead). A summary
     * without visible children is passed with this false, since it is the only copy.
     */
    val groupSummary: Boolean,
    /** Accessibility/ticker text, used when an app draws its own layout and sets no title or text. */
    val tickerText: String? = null,
)

@Serializable
data class NotificationPage(val notifications: List<AppNotification>, val next: String?)

@Serializable
data class AppSummary(val pkg: String, val app: String, val count: Int, val lastPostedAt: Long)

/** Payload of `notification.removed`. */
@Serializable
data class NotificationRemoved(val key: String, val at: Long)

/** Persistent notification history (SQLite on Android, in memory for the dev server and tests). */
interface NotificationStore {
    /** Inserts a row (its `id` is ignored) and returns the stored row with its new id. */
    fun insert(n: AppNotification): AppNotification

    /** Replaces the row with the same id. */
    fun update(n: AppNotification)

    /** The most recent row for [key], if any. */
    fun latestForKey(key: String): AppNotification?

    /** Marks the rows for [key] that aren't removed yet as removed at [at]. Returns how many. */
    fun markRemoved(key: String, at: Long): Int

    /** Keys of rows not marked removed. */
    fun openKeys(): Set<String>

    /** Newest first, strictly older than [before], optionally for one app. */
    fun list(limit: Int, before: Keyset?, pkg: String?): List<AppNotification>

    fun apps(): List<AppSummary>

    /** Deletes rows posted before [olderThan] and keeps at most [maxRows] newest. */
    fun prune(olderThan: Long, maxRows: Int)
}

/** What happened to one notification the listener saw (for the Status page's diagnostics). */
@Serializable
data class SeenNotification(val pkg: String, val app: String, val at: Long, val outcome: String)

/** Health of notification capture, shown on the Status page. */
@Serializable
data class NotificationDiagnostics(
    /** The user granted Notification access. */
    val accessGranted: Boolean,
    /** Android has actually bound our listener (it can be granted but not bound). */
    val listenerConnected: Boolean,
    /** When the listener last received anything, epoch millis. */
    val lastEventAt: Long? = null,
    /** The last 20 notifications seen, newest first, and what was done with each. */
    val recent: List<SeenNotification> = emptyList(),
    val lastConnectedAt: Long? = null,
    val lastDisconnectedAt: Long? = null,
    /** Automatic reconnect attempts since the listener was last connected. */
    val reconnectAttempts: Int = 0,
)
