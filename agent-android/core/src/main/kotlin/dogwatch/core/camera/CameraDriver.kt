package dogwatch.core.camera

/** One encoded frame. [timestamp] is set by [CameraHub] when the frame arrives (epoch millis). */
class JpegFrame(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val timestamp: Long = 0,
) {
    fun withTimestamp(ts: Long) = JpegFrame(bytes, width, height, ts)
}

/** Stream quality presets. `low` is the default: about 2 Mbps of MJPEG, fine over mobile data. */
enum class CameraProfile(val id: String, val width: Int, val height: Int, val fps: Int, val jpegQuality: Int) {
    LOW("low", 640, 480, 8, 60),
    HD("hd", 1280, 720, 12, 70);

    companion object {
        fun byId(id: String): CameraProfile? = entries.firstOrNull { it.id == id }
    }
}

/** What the driver should capture. [rotation] is extra clockwise rotation on top of the sensor's own. */
data class CameraConfig(
    val lens: String,
    val profile: CameraProfile,
    val torch: Boolean,
    val rotation: Int,
)

data class CameraCapabilities(
    /** Available lenses, preferred first: `back`, `front`. */
    val lenses: List<String>,
    /** Lenses with a torch (flash unit). */
    val torchLenses: Set<String>,
)

/**
 * Platform camera access: Camera2 on Android, a generated test pattern in the dev server and tests.
 * Calls come from [CameraHub] only, one at a time; callbacks may arrive on any thread.
 */
interface CameraDriver {
    /** Why the camera can't be used right now (`no-permission`, `no-camera`), or null if it can. */
    fun unavailableReason(): String?

    fun capabilities(): CameraCapabilities

    /** Opens the camera and starts delivering frames to [listener] until [stop]. */
    fun start(config: CameraConfig, listener: Listener)

    /** Closes the camera. Frames or errors arriving after this are ignored by the hub. */
    fun stop()

    interface Listener {
        fun onFrame(frame: JpegFrame)

        /** The camera failed or was taken away. The driver is considered stopped. */
        fun onError(reason: String)
    }
}
