package dogwatch.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts the agent after a reboot or an app update. Both broadcasts are allowed to start a
 * foreground service from the background.
 *
 * Note: BOOT_COMPLETED is only delivered after the phone is unlocked for the first time
 * (DESIGN.md §8), so a phone with a screen lock needs one unlock after each reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = safely("BootReceiver", "onReceive") {
        val from = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> "boot"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "update"
            else -> return@safely
        }
        Log.i("BootReceiver", "Starting agent ($from)")
        AgentService.start(context, from)
    }
}
