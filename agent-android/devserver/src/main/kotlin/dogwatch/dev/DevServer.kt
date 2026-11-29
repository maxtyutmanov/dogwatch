package dogwatch.dev

import dogwatch.core.auth.InMemorySecretStore
import dogwatch.core.auth.PairingManager
import dogwatch.core.model.AgentHistory
import dogwatch.core.model.AgentStart
import dogwatch.core.model.BatteryStatus
import dogwatch.core.model.ProcessExit
import dogwatch.core.model.CameraProbeResult
import dogwatch.core.model.DeviceInfo
import dogwatch.core.model.DeviceStatus
import dogwatch.core.model.NetworkStatus
import dogwatch.core.server.AgentContext
import dogwatch.core.server.AgentServer
import dogwatch.core.server.StatusProvider
import dogwatch.core.server.WebAssets
import dogwatch.core.camera.CameraHub
import dogwatch.core.events.EventBus
import dogwatch.core.net.TailnetOutage
import dogwatch.core.notifications.InMemoryNotificationStore
import dogwatch.core.notifications.NotificationService
import dogwatch.core.sms.SmsService
import dogwatch.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import java.io.File

/**
 * Runs the agent server on a laptop with fake device data, for working on the web UI:
 *
 *     (cd web && npm run build) && (cd agent-android && ./gradlew :devserver:run)
 *
 * Then open the printed pairing URL. Env: DOGWATCH_WEB_DIR (default ../web/dist), DOGWATCH_PORT (8080),
 * DOGWATCH_TOKEN (fixed pairing token, handy for `npm run dev`).
 */
fun main() {
    val webDir = File(System.getenv("DOGWATCH_WEB_DIR") ?: "../web/dist").canonicalFile
    val port = System.getenv("DOGWATCH_PORT")?.toIntOrNull() ?: AgentServer.DEFAULT_PORT
    val store = InMemorySecretStore()
    System.getenv("DOGWATCH_TOKEN")?.let { store.put("pairing_token", it) }
    val pairing = PairingManager(store)
    val started = System.currentTimeMillis()

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bus = EventBus()
    val camera = CameraHub(TestPatternCamera(), InMemoryKeyValueStore(), scope, bus, temperatureC = { 31.0 })
    val (smsSource, smsIds) = FakeSms.source()
    val sms = SmsService(smsSource, FakeSms.names, bus, scope).also { it.start() }
    FakeSms.simulateIncoming(scope, smsSource, smsIds, sms, everyMs = System.getenv("DOGWATCH_FAKE_SMS_MS")?.toLongOrNull() ?: 45_000)
    val notifications = NotificationService(InMemoryNotificationStore(), bus, ownPackage = "dogwatch")
    notifications.listenerConnected = true
    FakeNotifications.seed(notifications)
    FakeNotifications.simulate(scope, notifications, everyMs = System.getenv("DOGWATCH_FAKE_NOTIF_MS")?.toLongOrNull() ?: 60_000)
    val ctx = AgentContext(
        pairing = pairing,
        status = FakeStatus(started, camera, notifications),
        web = DirectoryWebAssets(webDir),
        version = "dev",
        bus = bus,
        allowLan = { true },
        camera = camera,
        sms = sms,
        notifications = notifications,
        appIcons = FakeNotifications.icons,
    )
    ctx.startStatusTicker(scope, periodMs = 5_000)
    AgentServer(ctx, port).start()

    println("Dogwatch dev server on http://localhost:$port (web UI from $webDir)")
    println("Pair: http://localhost:$port/#pair=${pairing.pairingToken()}")
    Thread.currentThread().join()
}

class DirectoryWebAssets(private val root: File) : WebAssets {
    override fun read(path: String): ByteArray? {
        val f = File(root, path).canonicalFile
        if (!f.path.startsWith(root.path) || !f.isFile) return null
        return f.readBytes()
    }
}

private class FakeStatus(private val started: Long, private val camera: CameraHub, private val notifications: NotificationService) : StatusProvider {
    override suspend fun current(): DeviceStatus {
        val now = System.currentTimeMillis()
        val t = (now / 1000) % 60
        return DeviceStatus(
            device = DeviceInfo("Google", "Pixel 4a (fake)", "13", 33),
            battery = BatteryStatus(level = 80, charging = true, tempC = 30.0 + t / 10.0),
            network = NetworkStatus(wifiConnected = true, wifiRssi = -50 - t.toInt() % 10, tailnetAddress = "100.101.102.103", tailscaleInstalled = true,
                tailnetOutages = listOf(
                    TailnetOutage(start = now - 3 * 3_600_000, end = now - 3 * 3_600_000 + 7 * 60_000, reconnectAttempts = 2),
                    TailnetOutage(start = now - 30 * 3_600_000, end = now - 30 * 3_600_000 + 90_000),
                ),
            ),
            storageFreeMb = 12_345,
            deviceUptimeSec = 86_400 + (now - started) / 1000,
            agentUptimeSec = (now - started) / 1000,
            permissions = linkedMapOf(
                "camera" to true,
                "microphone" to true,
                "sms" to true,
                "contacts" to true,
                "notificationAccess" to true,
                "postNotifications" to true,
                "batteryUnrestricted" to true,
                "hibernationExempt" to false,
            ),
            notificationCapture = notifications.diagnostics(),
            agentHistory = AgentHistory(
                starts = listOf(AgentStart(started, "keepalive"), AgentStart(started - 26 * 3_600_000L, "boot")),
                exits = listOf(ProcessExit(started - 5 * 60_000L, "other", "Killed by the system (other), often the phone maker's battery manager")),
            ),
            camera = camera.currentStatus().copy(
                lastOpenProbe = CameraProbeResult(at = started, startedFrom = "boot", result = "opened"),
            ),
            warnings = listOf("Turn off \"Pause app activity if unused\" so Android doesn't revoke permissions."),
            agentVersion = "dev",
        )
    }
}
