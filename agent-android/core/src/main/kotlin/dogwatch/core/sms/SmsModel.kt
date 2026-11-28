package dogwatch.core.sms

import kotlinx.serialization.Serializable

@Serializable
data class SmsMessage(
    val id: Long,
    val threadId: Long,
    /** The other party's number (sender for `inbox`, recipient otherwise). May be empty for drafts. */
    val address: String,
    val body: String,
    /** Epoch millis. */
    val date: Long,
    /** `inbox`, `sent`, `outbox`, `queued`, `failed`, `draft`. */
    val type: String,
    /** Read state as set by the phone's SMS app (Dogwatch never changes it). */
    val read: Boolean,
    /** Subscription (SIM) id on dual-SIM phones, if known. */
    val subId: Int? = null,
)

@Serializable
data class SmsThread(
    val id: Long,
    /** Address(es) in the conversation, latest first, comma-separated for group threads. */
    val address: String,
    /** Contact name, when the contacts permission is granted and the number is known. */
    val name: String? = null,
    /** Start of the latest message. */
    val snippet: String,
    val lastDate: Long,
    val lastType: String,
    val unread: Int,
    val count: Int,
)

@Serializable
data class SmsThreadPage(val threads: List<SmsThread>, val next: String?)

@Serializable
data class SmsMessagePage(val thread: SmsThread?, val messages: List<SmsMessage>, val next: String?)

/** Payload of `sms.received` / `sms.sent` events. */
@Serializable
data class SmsEvent(val message: SmsMessage, val thread: SmsThread?)

/** Keyset position for "newest first" paging: everything strictly older than ([date], [id]). */
data class Keyset(val date: Long, val id: Long) {
    fun encode() = "${date}_$id"

    /** True if a row at ([d], [i]) comes after this position in newest-first order. */
    fun isAfter(d: Long, i: Long) = d < date || (d == date && i < id)

    companion object {
        /** Parses a cursor from [encode]; throws [IllegalArgumentException] if malformed. */
        fun decode(s: String): Keyset {
            val parts = s.split('_')
            require(parts.size == 2) { "bad_cursor" }
            return Keyset(
                parts[0].toLongOrNull() ?: throw IllegalArgumentException("bad_cursor"),
                parts[1].toLongOrNull() ?: throw IllegalArgumentException("bad_cursor"),
            )
        }
    }
}

/**
 * Read access to the phone's SMS store (Android's Telephony provider; an in-memory list in the dev
 * server and tests). Implementations may block; [SmsService] calls them off the main thread.
 */
interface SmsSource {
    /** Why SMS can't be read (`no-permission`), or null if it can. */
    fun unavailableReason(): String?

    /** Visits every message, newest first. */
    fun forEachMessage(block: (SmsMessage) -> Unit)

    /** Messages in a thread, newest first, strictly older than [before] if given. */
    fun messages(threadId: Long, before: Keyset?, limit: Int): List<SmsMessage>

    /** Messages with id greater than [id], oldest first. */
    fun messagesAfter(id: Long, limit: Int): List<SmsMessage>

    /** Highest message id, or 0 if there are none. */
    fun maxId(): Long
}

/** Phone number → contact name. Returns null when unknown or not permitted. */
fun interface ContactNames {
    fun lookup(address: String): String?
}
