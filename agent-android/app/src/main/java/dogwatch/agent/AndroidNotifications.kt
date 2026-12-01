package dogwatch.agent

import android.app.Notification
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.LruCache
import dogwatch.core.notifications.AppNotification
import dogwatch.core.notifications.AppSummary
import dogwatch.core.notifications.CapturedNotification
import dogwatch.core.notifications.NotificationMessage
import dogwatch.core.notifications.NotificationStore
import dogwatch.core.server.AppIcons
import dogwatch.core.server.DogwatchJson
import dogwatch.core.sms.Keyset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import java.io.ByteArrayOutputStream

/**
 * Receives every notification the phone shows (once the user grants *Notification access*) and hands
 * it to [dogwatch.core.notifications.NotificationService]. Work runs on one background thread, in order.
 */
class NotificationCaptureService : NotificationListenerService() {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.IO.limitedParallelism(1)

    override fun onListenerConnected() = safely(TAG, "onListenerConnected") { connected() }

    private fun connected() {
        Log.i(TAG, "listener connected")
        graph.notifications.listenerConnected = true
        // Android rebinds the listener even after the app's process was killed, which restarts the
        // process: use that to bring the agent back too.
        if (graph.serviceStartedAt == 0L) AgentService.start(this, "listener")
        val active = try {
            activeNotifications?.mapNotNull { capture(it) }.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "can't read active notifications", e)
            emptyList()
        }
        run("sync") { graph.notifications.syncActive(active) }
    }

    override fun onListenerDisconnected() = safely(TAG, "onListenerDisconnected") {
        Log.w(TAG, "listener disconnected; asking Android to rebind")
        graph.notifications.listenerConnected = false
        requestRebindSafely(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = safely(TAG, "onNotificationPosted") {
        val captured = capture(sbn) ?: return@safely
        run("posted") { graph.notifications.onPosted(captured) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = safely(TAG, "onNotificationRemoved") {
        val key = sbn.key
        val at = System.currentTimeMillis()
        run("removed") { graph.notifications.onRemoved(key, at) }
    }

    /** Runs [block] on the serial background thread; a failure is logged, never lost or fatal. */
    private fun run(what: String, block: () -> Unit) {
        graph.scope.launch(serial) { safely(TAG, "handling $what") { block() } }
    }

    /** True if other, non-summary notifications of the same group are currently shown. */
    private fun hasVisibleChildren(sbn: StatusBarNotification): Boolean = try {
        activeNotifications.orEmpty().any {
            it.key != sbn.key && it.packageName == sbn.packageName && it.groupKey == sbn.groupKey &&
                it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
        }
    } catch (e: Exception) {
        false
    }

    private fun capture(sbn: StatusBarNotification): CapturedNotification? = try {
        val n = sbn.notification
        val extras = n.extras ?: Bundle.EMPTY
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
        CapturedNotification(
            key = sbn.key,
            pkg = sbn.packageName,
            app = appLabel(this, sbn.packageName, extras),
            title = (extras.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: lines,
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            messages = messages(extras),
            category = n.category,
            postedAt = sbn.postTime,
            ongoing = sbn.isOngoing,
            foregroundService = n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0 && hasVisibleChildren(sbn),
            tickerText = n.tickerText?.toString(),
        )
    } catch (e: Throwable) {
        if (e is VirtualMachineError) throw e
        Log.w(TAG, "can't read notification from ${sbn.packageName}", e)
        null
    }

    /**
     * Chat messages from a MessagingStyle notification. Each entry of EXTRA_MESSAGES is a Bundle
     * with "text", "time" and "sender" / "sender_person" — the format Android has written since
     * 7.0. (The framework's own parser, Message.getMessagesFromBundleArray, isn't available on
     * every Android version: calling it crashed the app on the user's phone.)
     */
    private fun messages(extras: Bundle): List<NotificationMessage> {
        // The deprecated untyped getters work on every version; the typed ones are buggy on 13.
        @Suppress("DEPRECATION")
        val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
        return raw.mapNotNull { item ->
            val b = item as? Bundle ?: return@mapNotNull null
            val text = b.getCharSequence("text")?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            NotificationMessage(senderOf(b), text, b.getLong("time"))
        }
    }

    private fun senderOf(b: Bundle): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            (b.getParcelable<android.os.Parcelable>("sender_person") as? android.app.Person)?.name?.toString()?.let { return it }
        }
        return b.getCharSequence("sender")?.toString()
    }

    companion object {
        private const val TAG = "NotificationCapture"

        /** Asks Android to (re)bind the listener; used when access is granted but it isn't connected. */
        fun requestRebindSafely(context: Context) {
            try {
                requestRebind(ComponentName(context, NotificationCaptureService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "requestRebind failed", e)
            }
        }

        /**
         * The stronger fix when [requestRebind] isn't enough (typical after a phone maker's battery
         * manager killed the app): briefly disabling and re-enabling our listener component makes
         * Android drop and re-create its binding.
         */
        fun forceReconnect(context: Context) {
            val pm = context.packageManager
            val me = ComponentName(context, NotificationCaptureService::class.java)
            try {
                pm.setComponentEnabledSetting(me, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                pm.setComponentEnabledSetting(me, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            } catch (e: Exception) {
                Log.w(TAG, "component toggle failed", e)
            }
            requestRebindSafely(context)
        }

        /** Whether the user has granted this app *Notification access*. */
        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, NotificationCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                return context.service<android.app.NotificationManager>().isNotificationListenerAccessGranted(me)
            }
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            return flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}

/** App name for a package: from the package manager, else the app info the notification carries. */
fun appLabel(context: Context, pkg: String, extras: Bundle? = null): String {
    val pm = context.packageManager
    return try {
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        @Suppress("DEPRECATION")
        (extras?.get("android.appInfo") as? ApplicationInfo)?.let { pm.getApplicationLabel(it).toString() } ?: pkg
    }
}

/** App icons rendered to 96×96 PNG, cached. */
class AndroidAppIcons(private val context: Context) : AppIcons {
    private val cache = LruCache<String, ByteArray>(150)

    override fun png(pkg: String): ByteArray? {
        cache.get(pkg)?.let { return it }
        val drawable = try {
            context.packageManager.getApplicationIcon(pkg)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        val png = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        bitmap.recycle()
        cache.put(pkg, png)
        return png
    }
}

/** Notification history in an app-private SQLite database. */
class SqliteNotificationStore(context: Context) :
    SQLiteOpenHelper(context, "notifications.db", null, 1),
    NotificationStore {

    private val messagesSerializer = ListSerializer(NotificationMessage.serializer())

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE notification (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                nkey TEXT NOT NULL, pkg TEXT NOT NULL, app TEXT NOT NULL,
                title TEXT, text TEXT, big_text TEXT, sub_text TEXT, messages TEXT,
                category TEXT, posted_at INTEGER NOT NULL, removed_at INTEGER)""",
        )
        db.execSQL("CREATE INDEX idx_posted ON notification(posted_at DESC, id DESC)")
        db.execSQL("CREATE INDEX idx_key ON notification(nkey, id)")
        db.execSQL("CREATE INDEX idx_pkg ON notification(pkg, posted_at DESC)")
        db.execSQL("CREATE INDEX idx_open ON notification(removed_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun insert(n: AppNotification): AppNotification {
        val id = writableDatabase.insertOrThrow("notification", null, values(n))
        return n.copy(id = id)
    }

    override fun update(n: AppNotification) {
        writableDatabase.update("notification", values(n), "id = ?", arrayOf(n.id.toString()))
    }

    override fun latestForKey(key: String): AppNotification? =
        query("SELECT * FROM notification WHERE nkey = ? ORDER BY id DESC LIMIT 1", arrayOf(key)).firstOrNull()

    override fun markRemoved(key: String, at: Long): Int =
        writableDatabase.update(
            "notification",
            ContentValues().apply { put("removed_at", at) },
            "nkey = ? AND removed_at IS NULL",
            arrayOf(key),
        )

    override fun openKeys(): Set<String> =
        readableDatabase.rawQuery("SELECT DISTINCT nkey FROM notification WHERE removed_at IS NULL", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

    override fun list(limit: Int, before: Keyset?, pkg: String?): List<AppNotification> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (pkg != null) { where += "pkg = ?"; args += pkg }
        if (before != null) {
            where += "(posted_at < ? OR (posted_at = ? AND id < ?))"
            args += listOf(before.date.toString(), before.date.toString(), before.id.toString())
        }
        val sql = "SELECT * FROM notification" +
            (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) +
            " ORDER BY posted_at DESC, id DESC LIMIT $limit"
        return query(sql, args.toTypedArray())
    }

    override fun apps(): List<AppSummary> =
        readableDatabase.rawQuery(
            """SELECT pkg, (SELECT app FROM notification n2 WHERE n2.pkg = n.pkg ORDER BY posted_at DESC LIMIT 1),
                      COUNT(*), MAX(posted_at)
               FROM notification n GROUP BY pkg ORDER BY MAX(posted_at) DESC""",
            null,
        ).use { c ->
            buildList { while (c.moveToNext()) add(AppSummary(c.getString(0), c.getString(1), c.getInt(2), c.getLong(3))) }
        }

    override fun prune(olderThan: Long, maxRows: Int) {
        val db = writableDatabase
        db.delete("notification", "posted_at < ?", arrayOf(olderThan.toString()))
        db.execSQL(
            "DELETE FROM notification WHERE id NOT IN (SELECT id FROM notification ORDER BY posted_at DESC, id DESC LIMIT $maxRows)",
        )
    }

    private fun values(n: AppNotification) = ContentValues().apply {
        put("nkey", n.key)
        put("pkg", n.pkg)
        put("app", n.app)
        put("title", n.title)
        put("text", n.text)
        put("big_text", n.bigText)
        put("sub_text", n.subText)
        put("messages", if (n.messages.isEmpty()) null else DogwatchJson.encodeToString(messagesSerializer, n.messages))
        put("category", n.category)
        put("posted_at", n.postedAt)
        if (n.removedAt == null) putNull("removed_at") else put("removed_at", n.removedAt)
    }

    private fun query(sql: String, args: Array<String>): List<AppNotification> =
        readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private fun read(c: Cursor): AppNotification {
        fun str(col: String) = c.getColumnIndexOrThrow(col).let { if (c.isNull(it)) null else c.getString(it) }
        fun long(col: String) = c.getColumnIndexOrThrow(col).let { if (c.isNull(it)) null else c.getLong(it) }
        return AppNotification(
            id = long("id")!!,
            key = str("nkey")!!,
            pkg = str("pkg")!!,
            app = str("app")!!,
            title = str("title"),
            text = str("text"),
            bigText = str("big_text"),
            subText = str("sub_text"),
            messages = str("messages")?.let { runCatching { DogwatchJson.decodeFromString(messagesSerializer, it) }.getOrNull() }.orEmpty(),
            category = str("category"),
            postedAt = long("posted_at")!!,
            removedAt = long("removed_at"),
        )
    }
}
