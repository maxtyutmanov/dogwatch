package dogwatch.agent

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Asks the Tailscale app to bring its VPN up, using the automation entry points it exports for
 * other apps (Tasker etc.): the `IPNReceiver` broadcast receiver and the no-UI `AutomationActivity`.
 * Works only while Tailscale is signed in and already has VPN permission; it can't fix a logged-out
 * or expired device.
 */
object TailscaleControl {
    private const val PACKAGE = "com.tailscale.ipn"
    private const val ACTION_CONNECT = "com.tailscale.ipn.CONNECT_VPN"
    private const val TAG = "TailscaleControl"

    fun connect(context: Context) {
        try {
            context.sendBroadcast(
                Intent(ACTION_CONNECT)
                    .setClassName(PACKAGE, "$PACKAGE.IPNReceiver")
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
            )
        } catch (e: Exception) {
            Log.w(TAG, "connect broadcast failed", e)
        }
        // Tailscale notes that starting its activity wakes a stopped app more reliably than the
        // broadcast. Android may silently refuse activity starts from the background; that's fine.
        try {
            context.startActivity(
                Intent(ACTION_CONNECT)
                    .setClassName(PACKAGE, "$PACKAGE.AutomationActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
        } catch (e: Exception) {
            Log.i(TAG, "AutomationActivity not started: ${e.javaClass.simpleName}")
        }
    }
}
