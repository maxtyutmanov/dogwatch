package dogwatch.agent

import android.app.Application
import android.content.Context
import android.content.res.AssetManager
import dogwatch.core.auth.PairingManager
import dogwatch.core.camera.CameraHub
import dogwatch.core.events.EventBus
import dogwatch.core.model.StartLog
import dogwatch.core.net.TailnetMonitor
import dogwatch.core.notifications.NotificationService
import dogwatch.core.sms.SmsService
import dogwatch.core.storage.KeyValueStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import dogwatch.core.server.AgentContext
import dogwatch.core.server.WebAssets

class DogwatchApp : Application() {
    val graph: AgentGraph by lazy { AgentGraph(this) }

    override fun onCreate() {
        super.onCreate()
        CrashRecorder.install(this)
        KeepAlive.schedule(this)
    }
}

val Context.graph: AgentGraph get() = (applicationContext as DogwatchApp).graph

/** Process-wide singletons shared by the service (which runs the server) and the setup screen. */
class AgentGraph(app: Context) {
    val settings = AgentSettings(app)
    val pairing = PairingManager(KeystoreSecretStore(app))
    val probes = CameraProbeStore(app)

    /** Set by [AgentService] when the server starts; 0 while it isn't running. */
    @Volatile var serviceStartedAt: Long = 0

    /** Last server start failure (e.g. port in use), shown as a warning. */
    @Volatile var serverError: String? = null

    /** Lives as long as the process. */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> android.util.Log.e("Dogwatch", "background task failed", e) },
    )
    val bus = EventBus()

    /** When the agent service started, and from what (Status page: restart history). */
    val starts = StartLog(PrefsKeyValueStore(app, "agent"))

    /** Tailscale outage history and reconnect decisions; fed by [AgentService]'s watchdog. */
    val tailnet = TailnetMonitor(PrefsKeyValueStore(app, "tailscale"))

    val status = AndroidStatusProvider(app, this)

    val camera = CameraHub(
        driver = Camera2Driver(app),
        store = PrefsKeyValueStore(app, "camera"),
        scope = scope,
        bus = bus,
        temperatureC = { status.batteryTempC() },
    )

    val sms = SmsService(AndroidSmsSource(app), AndroidContactNames(app), bus, scope).also { service ->
        service.start()
        SmsChangeObserver(app) { service.onStoreChanged() }.register()
    }

    val notifications = NotificationService(SqliteNotificationStore(app), bus, ownPackage = app.packageName).apply {
        accessGranted = { NotificationCaptureService.isEnabled(app) }
    }

    val agent = AgentContext(
        pairing = pairing,
        status = status,
        web = AssetWebAssets(app.assets),
        version = BuildConfig.VERSION_NAME,
        bus = bus,
        allowLan = { settings.allowLan },
        camera = camera,
        sms = sms,
        notifications = notifications,
        appIcons = AndroidAppIcons(app),
    )
}

/** [KeyValueStore] over app-private SharedPreferences. */
class PrefsKeyValueStore(context: Context, name: String) : KeyValueStore {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

/** Serves the bundled web UI from `assets/web/`. */
private class AssetWebAssets(private val assets: AssetManager) : WebAssets {
    override fun read(path: String): ByteArray? =
        try {
            assets.open("web/$path").use { it.readBytes() }
        } catch (_: java.io.IOException) {
            null
        }
}

class AgentSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Also serve on the home Wi-Fi's LAN address, not only on the Tailscale address. Off by default. */
    var allowLan: Boolean
        get() = prefs.getBoolean("allow_lan", false)
        set(value) = prefs.edit().putBoolean("allow_lan", value).apply()
}

/** Typed system service lookup; these services always exist on a real phone. */
inline fun <reified T : Any> Context.service(): T =
    getSystemService(T::class.java) ?: error("System service ${T::class.java.simpleName} unavailable")

/**
 * Runs code called by Android (receivers, listener callbacks, service starts) so that nothing can
 * escape and crash the app: everything except out-of-memory-type errors is logged instead.
 */
inline fun safely(tag: String, what: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        if (e is VirtualMachineError) throw e
        android.util.Log.e(tag, "$what failed", e)
    }
}
