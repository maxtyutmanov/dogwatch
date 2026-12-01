package dogwatch.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dogwatch.core.model.AgentStart
import dogwatch.core.model.CameraProbeResult
import dogwatch.core.model.DeviceStatus
import dogwatch.core.server.AgentServer
import dogwatch.core.server.DogwatchJson
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Long-running foreground service that owns the HTTP server. Started by [SetupActivity] (app opened)
 * and [BootReceiver] (phone restarted / app updated); restarted by Android if killed (START_STICKY).
 */
class AgentService : Service() {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "agent task failed", e) },
    )
    private var server: AgentServer? = null
    private var ticker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means Android restarted us after killing the process.
        val startedFrom = intent?.getStringExtra(EXTRA_STARTED_FROM) ?: "system-restart"
        Log.i(TAG, "onStartCommand from=$startedFrom")
        if (!goForeground()) {
            // Android refused to let us run in the foreground (typically a background restart while
            // the app isn't allowed to). Running without it would get us killed anyway, so stop
            // cleanly; the 15-minute check or the notification listener will try again.
            stopSelf()
            return START_NOT_STICKY
        }

        if (server == null) safely(TAG, "agent start") {
            graph.serviceStartedAt = System.currentTimeMillis()
            graph.starts.record(AgentStart(graph.serviceStartedAt, startedFrom))
            acquireLocks()
            startServer()
            ticker = graph.agent.startStatusTicker(scope)
            scope.launch { probeCamera(startedFrom) }
            scope.launch { watchTailscale() }
            scope.launch { watchNotificationListener() }
            // Make it visible on the phone when someone is watching (DESIGN.md §7).
            scope.launch {
                graph.camera.status.map { it.viewers }.distinctUntilChanged().collect { viewers ->
                    service<NotificationManager>().notify(NOTIFICATION_ID, buildNotification(viewers))
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        ticker?.cancel()
        server?.let { s -> Thread { runCatching { s.stop() } }.start() }
        server = null
        graph.serviceStartedAt = 0
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun startServer() {
        val s = AgentServer(graph.agent)
        server = s
        // Binding a socket is network I/O: not allowed on the main thread. If the service was
        // restarted inside the same process, the previous server may still hold the port for a
        // moment, so keep retrying instead of giving up after one failure.
        scope.launch(Dispatchers.IO) {
            var wait = 1_000L
            while (true) {
                try {
                    s.start()
                    graph.serverError = null
                    Log.i(TAG, "Server listening on :${AgentServer.DEFAULT_PORT}")
                    return@launch
                } catch (e: Exception) {
                    graph.serverError = e.message ?: e.javaClass.simpleName
                    Log.e(TAG, "Server failed to start; retrying in ${wait / 1000}s", e)
                    runCatching { s.stop() }
                }
                delay(wait)
                wait = minOf(wait * 2, 30_000)
            }
        }
    }

    private suspend fun probeCamera(startedFrom: String) {
        // Give the system a moment after boot before touching the camera.
        delay(if (startedFrom == "boot") 10_000 else 2_000)
        // Don't fight a viewer for the camera; the stream itself proves it works.
        if (graph.camera.status.value.state in setOf("starting", "on")) return
        val result = CameraProbe.run(this)
        Log.i(TAG, "Camera probe ($startedFrom): $result")
        graph.probes.add(CameraProbeResult(System.currentTimeMillis(), startedFrom, result))
        runCatching { graph.status.current() }.onSuccess {
            graph.agent.bus.publish("status", DogwatchJson.encodeToJsonElement(DeviceStatus.serializer(), it))
        }
    }

    /**
     * Android can leave Notification access granted but the listener unbound — typically after a
     * phone maker's battery manager killed the app, or after an update. Checked every minute: the
     * first attempt is a plain rebind request, later ones force it by toggling the component, with
     * growing gaps (1, 2, 5, 10 min).
     */
    private suspend fun watchNotificationListener() {
        delay(60_000) // give Android time to bind it after start
        var waitUntil = 0L
        while (true) {
            val n = graph.notifications
            val now = System.currentTimeMillis()
            if (NotificationCaptureService.isEnabled(this) && !n.listenerConnected && now >= waitUntil) {
                n.onReconnectAttempt()
                val attempt = n.reconnectAttempts
                Log.w(TAG, "Notification listener not connected; reconnect attempt $attempt")
                if (attempt == 1) NotificationCaptureService.requestRebindSafely(this)
                else NotificationCaptureService.forceReconnect(this)
                waitUntil = now + listOf(1L, 2L, 5L, 10L)[minOf(attempt - 1, 3)] * 60_000
            }
            delay(60_000)
        }
    }

    /**
     * Tailscale sometimes stops on its own (battery management, app updates, network changes).
     * Nobody can reach the phone then, so ask it to reconnect (DESIGN.md §8), and keep a history.
     */
    private suspend fun watchTailscale() {
        while (true) {
            val up = AndroidStatusProvider.tailnetAddress() != null
            if (graph.tailnet.observe(up)) {
                Log.w(TAG, "Tailscale down since ${graph.tailnet.downSince()}; asking it to reconnect")
                TailscaleControl.connect(this)
            }
            delay(30_000)
        }
    }

    /**
     * Declares camera/microphone types only once those permissions are granted (Android 14+ throws
     * otherwise). If Android refuses the camera type (background start), fall back to the minimum.
     */
    /**
     * Returns false if Android refuses to let the service run in the foreground at all. That
     * happens (ForegroundServiceStartNotAllowedException, an IllegalStateException) when Android
     * restarts the service in the background and the app isn't allowed to; uncaught, it crashed
     * the app in a loop ("Dogwatch keeps stopping").
     */
    private fun goForeground(): Boolean {
        val notification = try {
            buildNotification()
        } catch (e: Exception) {
            Log.e(TAG, "can't build notification", e)
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                startForeground(NOTIFICATION_ID, notification)
                true
            } catch (e: Exception) {
                Log.e(TAG, "startForeground refused", e)
                false
            }
        }
        var types = 0
        if (granted(Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (granted(Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        for (attempt in listOf(types or base, base)) {
            try {
                startForeground(NOTIFICATION_ID, notification, attempt)
                return true
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                // SecurityException: camera/mic type not allowed right now (background start on 14+).
                // IllegalStateException: foreground not allowed at all.
                Log.w(TAG, "startForeground(types=$attempt) refused", e)
            }
        }
        return false
    }

    private fun buildNotification(viewers: Int = 0): Notification {
        val nm = service<NotificationManager>()
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.channel_agent), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SetupActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val address = AndroidStatusProvider.tailnetAddress()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(
                when (viewers) {
                    0 -> getString(R.string.notif_running)
                    1 -> "Camera is live · 1 viewer"
                    else -> "Camera is live · $viewers viewers"
                },
            )
            .setContentText(address?.let { "http://$it:${AgentServer.DEFAULT_PORT}" } ?: "Waiting for Tailscale")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: deprecated on 34+, but LOW_LATENCY only works with the screen on.
    private fun acquireLocks() {
        // The phone is meant to be plugged in, so holding these permanently is acceptable.
        wakeLock = service<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dogwatch:agent")
            .apply { setReferenceCounted(false); acquire() }
        wifiLock = getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dogwatch:agent")
            ?.apply { setReferenceCounted(false); acquire() }
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "AgentService"
        private const val CHANNEL_ID = "agent"
        private const val NOTIFICATION_ID = 1
        const val EXTRA_STARTED_FROM = "startedFrom"

        /**
         * Starts (or pokes) the service. Returns false if Android refused, e.g. a background start
         * while the app isn't exempt from battery optimisation.
         */
        fun start(context: Context, startedFrom: String): Boolean = try {
            val intent = Intent(context, AgentService::class.java).putExtra(EXTRA_STARTED_FROM, startedFrom)
            context.startForegroundService(intent)
            true
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            Log.e(TAG, "can't start agent service ($startedFrom)", e)
            false
        }
    }
}
