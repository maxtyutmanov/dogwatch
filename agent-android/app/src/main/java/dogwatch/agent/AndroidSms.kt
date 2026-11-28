package dogwatch.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import dogwatch.core.sms.ContactNames
import dogwatch.core.sms.Keyset
import dogwatch.core.sms.SmsMessage
import dogwatch.core.sms.SmsSource

/** Reads SMS from Android's Telephony provider (`content://sms`). Read-only. */
class AndroidSmsSource(private val context: Context) : SmsSource {
    private val resolver = context.contentResolver
    private val uri: Uri = Telephony.Sms.CONTENT_URI

    /** Some phone makers' SMS databases lack the SIM column; detected on first query. */
    @Volatile private var withSubId = true

    override fun unavailableReason(): String? =
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) "no-permission" else null

    override fun forEachMessage(block: (SmsMessage) -> Unit) {
        query(null, null, "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC") { c ->
            while (c.moveToNext()) block(read(c))
        }
    }

    override fun messages(threadId: Long, before: Keyset?, limit: Int): List<SmsMessage> {
        val sel = StringBuilder("${Telephony.Sms.THREAD_ID} = ?")
        val args = mutableListOf(threadId.toString())
        if (before != null) {
            sel.append(" AND (${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?))")
            args += listOf(before.date.toString(), before.date.toString(), before.id.toString())
        }
        return collect(sel.toString(), args.toTypedArray(), "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC", limit)
    }

    override fun messagesAfter(id: Long, limit: Int): List<SmsMessage> =
        collect("${Telephony.Sms._ID} > ?", arrayOf(id.toString()), "${Telephony.Sms._ID} ASC", limit)

    override fun maxId(): Long {
        resolver.query(uri, arrayOf(Telephony.Sms._ID), null, null, "${Telephony.Sms._ID} DESC")?.use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return 0
    }

    // LIMIT isn't portable across providers, so stop reading the cursor after [limit] rows instead.
    private fun collect(selection: String?, args: Array<String>?, order: String, limit: Int): List<SmsMessage> {
        val out = ArrayList<SmsMessage>(minOf(limit, 256))
        query(selection, args, order) { c ->
            while (out.size < limit && c.moveToNext()) out += read(c)
        }
        return out
    }

    private fun query(selection: String?, args: Array<String>?, order: String, block: (Cursor) -> Unit) {
        val cursor = try {
            resolver.query(uri, projection(), selection, args, order)
        } catch (e: IllegalArgumentException) {
            if (!withSubId) throw e
            Log.w(TAG, "No sub_id column; retrying without it", e)
            withSubId = false
            resolver.query(uri, projection(), selection, args, order)
        } catch (e: android.database.sqlite.SQLiteException) {
            if (!withSubId) throw e
            withSubId = false
            resolver.query(uri, projection(), selection, args, order)
        }
        cursor?.use(block)
    }

    private fun projection(): Array<String> = buildList {
        add(Telephony.Sms._ID)
        add(Telephony.Sms.THREAD_ID)
        add(Telephony.Sms.ADDRESS)
        add(Telephony.Sms.BODY)
        add(Telephony.Sms.DATE)
        add(Telephony.Sms.TYPE)
        add(Telephony.Sms.READ)
        if (withSubId) add(Telephony.Sms.SUBSCRIPTION_ID)
    }.toTypedArray()

    private fun read(c: Cursor) = SmsMessage(
        id = c.getLong(0),
        threadId = c.getLong(1),
        address = c.getString(2).orEmpty(),
        body = c.getString(3).orEmpty(),
        date = c.getLong(4),
        type = typeName(c.getInt(5)),
        read = c.getInt(6) != 0,
        subId = if (withSubId && c.columnCount > 7 && !c.isNull(7)) c.getInt(7).takeIf { it >= 0 } else null,
    )

    private fun typeName(t: Int) = when (t) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> "inbox"
        Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
        Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
        Telephony.Sms.MESSAGE_TYPE_QUEUED -> "queued"
        Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
        Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
        else -> "other"
    }

    private companion object {
        const val TAG = "AndroidSmsSource"
    }
}

/** Phone number → contact display name via `PhoneLookup`, cached for 10 minutes. Optional permission. */
class AndroidContactNames(private val context: Context) : ContactNames {
    private data class Entry(val name: String?, val at: Long)

    private val cache = object : LinkedHashMap<String, Entry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>) = size > 500
    }

    @Synchronized
    override fun lookup(address: String): String? {
        if (address.isBlank()) return null
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val now = SystemClock.elapsedRealtime()
        cache[address]?.takeIf { now - it.at < TTL_MS }?.let { return it.name }
        val name = try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            Log.w("AndroidContactNames", "lookup failed", e)
            null
        }
        cache[address] = Entry(name, now)
        return name
    }

    private companion object {
        const val TTL_MS = 10 * 60_000L
    }
}

/** Forwards changes in the SMS store to [onChange]. Registered for the life of the process. */
class SmsChangeObserver(private val context: Context, onChange: () -> Unit) {
    private val thread = HandlerThread("sms-observer").apply { start() }
    private val observer = object : ContentObserver(Handler(thread.looper)) {
        override fun onChange(selfChange: Boolean) = onChange()
    }

    fun register() {
        try {
            context.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        } catch (e: SecurityException) {
            Log.w("SmsChangeObserver", "Can't observe SMS", e)
        }
    }
}
