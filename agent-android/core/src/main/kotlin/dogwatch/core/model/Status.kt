package dogwatch.core.model

import dogwatch.core.net.TailnetOutage
import dogwatch.core.notifications.NotificationDiagnostics
import kotlinx.serialization.Serializable

/** Snapshot of the home phone's health, returned by `GET /api/status` and pushed over `/api/events`. */
@Serializable
data class DeviceStatus(
    val device: DeviceInfo,
    val battery: BatteryStatus,
    val network: NetworkStatus,
    val storageFreeMb: Long,
    val deviceUptimeSec: Long,
    val agentUptimeSec: Long,
    val permissions: Map<String, Boolean>,
    val camera: CameraStatus,
    /** Notification capture health (null where there's no notification support). */
    val notificationCapture: NotificationDiagnostics? = null,
    /** Agent starts and why earlier runs ended (null where not tracked). */
    val agentHistory: AgentHistory? = null,
    val warnings: List<String> = emptyList(),
    val agentVersion: String,
)

@Serializable
data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
)

@Serializable
data class BatteryStatus(
    val level: Int,
    val charging: Boolean,
    val tempC: Double?,
)

@Serializable
data class NetworkStatus(
    val wifiConnected: Boolean,
    /** Wi-Fi signal in dBm, if known. */
    val wifiRssi: Int?,
    /** The phone's Tailscale (100.x.y.z) address, if the tailnet interface is up. */
    val tailnetAddress: String?,
    val tailscaleInstalled: Boolean,
    /** Recent periods without Tailscale, newest first (an open one has no `end`). */
    val tailnetOutages: List<TailnetOutage> = emptyList(),
)

@Serializable
data class CameraStatus(
    /**
     * `off` (closed, nobody watching), `starting`, `on` (frames flowing), `error` (see [error]),
     * `unavailable` (no permission / no camera; see [error]).
     */
    val state: String,
    /** Number of open live streams. */
    val viewers: Int = 0,
    /** Selected lens: `back` or `front`. */
    val lens: String = "back",
    /** `low` or `hd`. */
    val profile: String = "low",
    /** True when the camera actually runs at a lower profile than selected because the phone is hot. */
    val throttled: Boolean = false,
    val torch: Boolean = false,
    /** Extra clockwise rotation (0/90/180/270) applied for the selected lens. */
    val rotation: Int = 0,
    /** Lenses this phone has. */
    val lenses: List<String> = emptyList(),
    /** Whether the selected lens has a torch. */
    val torchAvailable: Boolean = false,
    val error: String? = null,
    /** Result of the M0 spike: can the camera be opened after the agent was started in the background? */
    val lastOpenProbe: CameraProbeResult? = null,
)

@Serializable
data class CameraProbeResult(
    /** Epoch millis. */
    val at: Long,
    /** How the agent service was started: `activity`, `boot`, `system-restart`, `unknown`. */
    val startedFrom: String,
    /** `opened`, `no-permission`, `error:<code>`, `disconnected`, `timeout`, `exception:<message>`. */
    val result: String,
)
