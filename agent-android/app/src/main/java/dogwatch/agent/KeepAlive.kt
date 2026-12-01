package dogwatch.agent

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.ApplicationExitInfo
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dogwatch.core.model.CrashInfo
import dogwatch.core.model.ProcessExit
import dogwatch.core.server.DogwatchJson

/**
 * Brings the agent back if Android or the phone maker's battery manager stopped it: a repeating
 * alarm every 15 minutes starts [AgentService] if it isn't running. Alarms outlive the app's process
 * (but not a force stop). Starting a foreground service from the background is allowed because the
 * app is exempt from battery optimisation (setup checklist).
 */
object KeepAlive {
    private const val INTERVAL_MS = 15 * 60_000L

    fun schedule(context: Context) {
        val pi = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, KeepAliveReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            context.service<AlarmManager>().setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                INTERVAL_MS,
                pi,
            )
        } catch (e: Exception) {
            Log.w("KeepAlive", "can't schedule", e)
        }
    }
}

class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = safely("KeepAlive", "keepalive check") {
        if (context.graph.serviceStartedAt == 0L) {
            Log.w("KeepAlive", "agent not running; starting it")
            AgentService.start(context, "keepalive")
        }
    }
}

/** Why earlier runs of the app ended, from Android's own records (Android 11+). */
object ProcessHistory {
    fun exits(context: Context, max: Int = 10): List<ProcessExit> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            context.service<ActivityManager>()
                .getHistoricalProcessExitReasons(context.packageName, 0, max)
                .map { ProcessExit(it.timestamp, reasonId(it.reason), label(it.reason), it.description) }
        } catch (e: Exception) {
            Log.w("ProcessHistory", "can't read exit reasons", e)
            emptyList()
        }
    }

    private fun reasonId(r: Int) = when (r) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit-self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash-native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init-failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission-change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive-resources"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user-requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user-stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency-died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package-state-change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package-updated"
        else -> "unknown-$r"
    }

    private fun label(r: Int) = when (r) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Killed by Android: low memory"
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "Crashed"
        ApplicationExitInfo.REASON_ANR -> "Stopped responding"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Killed by Android: too much battery/CPU use"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "Stopped by the user or the system (force stop / cleared from recents)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "Stopped by the user"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "Restarted because a permission changed"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "App updated or changed"
        ApplicationExitInfo.REASON_SIGNALED -> "Killed (signal), often the phone maker's battery manager"
        ApplicationExitInfo.REASON_OTHER -> "Killed by the system (other), often the phone maker's battery manager"
        ApplicationExitInfo.REASON_EXIT_SELF -> "Exited"
        else -> "Ended (reason $r)"
    }
}

/** Records the last uncaught exception before the app dies, so the Status page can show it. */
object CrashRecorder {
    private const val PREFS = "crash"
    private const val KEY = "last"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val where = e.stackTrace.firstOrNull { it.className.startsWith("dogwatch") } ?: e.stackTrace.firstOrNull()
                val message = "${e.javaClass.simpleName}: ${e.message.orEmpty().take(300)}" + (where?.let { " at $it" } ?: "") +
                    " (thread ${thread.name})"
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY, DogwatchJson.encodeToString(CrashInfo.serializer(), CrashInfo(System.currentTimeMillis(), message)))
                    .commit()
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, e)
        }
    }

    fun last(context: Context): CrashInfo? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?.let { runCatching { DogwatchJson.decodeFromString(CrashInfo.serializer(), it) }.getOrNull() }
}
