package dogwatch.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import dogwatch.core.camera.CameraCapabilities
import dogwatch.core.camera.CameraConfig
import dogwatch.core.camera.CameraDriver
import dogwatch.core.camera.CameraMath
import dogwatch.core.camera.JpegFrame
import dogwatch.core.camera.Yuv
import java.io.ByteArrayOutputStream

/**
 * Camera2 → YUV frames → rotated → JPEG. All camera work happens on one background thread;
 * [generation] makes callbacks from a previous open harmless after [stop] or a restart.
 */
class Camera2Driver(private val context: Context) : CameraDriver {
    private val manager = context.service<CameraManager>()
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    // Only touched on [thread].
    private var generation = 0
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var nv21: ByteArray? = null

    override fun unavailableReason(): String? {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return "no-permission"
        if (lensIds().isEmpty()) return "no-camera"
        return null
    }

    override fun capabilities(): CameraCapabilities {
        val ids = lensIds()
        val torch = ids.filterValues { id ->
            runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }.getOrDefault(false)
        }.keys
        return CameraCapabilities(ids.keys.toList(), torch)
    }

    override fun start(config: CameraConfig, listener: CameraDriver.Listener) {
        handler.post {
            val gen = ++generation
            closeCamera()
            try {
                open(config, listener, gen)
            } catch (e: Exception) {
                Log.e(TAG, "open failed", e)
                closeCamera()
                listener.onError(reasonFor(e))
            }
        }
    }

    override fun stop() {
        handler.post {
            generation++
            closeCamera()
        }
    }

    /** First back and first front camera ids, back first. */
    private fun lensIds(): Map<String, String> = try {
        val result = linkedMapOf<String, String>()
        val facing = manager.cameraIdList.associateWith {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)
        }
        facing.entries.firstOrNull { it.value == CameraCharacteristics.LENS_FACING_BACK }?.let { result["back"] = it.key }
        facing.entries.firstOrNull { it.value == CameraCharacteristics.LENS_FACING_FRONT }?.let { result["front"] = it.key }
        result
    } catch (e: Exception) {
        Log.w(TAG, "can't list cameras", e)
        emptyMap()
    }

    @SuppressLint("MissingPermission") // unavailableReason() is checked by the hub first; SecurityException handled.
    private fun open(config: CameraConfig, listener: CameraDriver.Listener, gen: Int) {
        val id = lensIds()[config.lens] ?: return listener.onError("no-camera")
        val chars = manager.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return listener.onError("no-stream-config")
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).map { CameraMath.Size(it.width, it.height) }
        if (sizes.isEmpty()) return listener.onError("no-yuv-output")
        val size = CameraMath.chooseSize(sizes, config.profile.width, config.profile.height)

        // Upright for a phone standing in portrait; the viewer's rotation setting adds to that.
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val rotation = (sensorOrientation + config.rotation) % 360
        val fpsRange = CameraMath.chooseFpsRange(
            chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.map { it.lower..it.upper }.orEmpty(),
            config.profile.fps,
        )
        val hasTorch = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val continuousAf = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true

        Log.i(TAG, "open ${config.lens}/$id ${size.width}x${size.height} rot=$rotation fps=$fpsRange torch=${config.torch}")

        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        reader = r
        val minIntervalMs = 1000L / config.profile.fps
        var lastFrameAt = 0L
        r.setOnImageAvailableListener({ rd ->
            val image = try {
                rd.acquireLatestImage()
            } catch (_: IllegalStateException) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                if (gen == generation && now - lastFrameAt >= minIntervalMs) {
                    lastFrameAt = now
                    listener.onFrame(encode(image, rotation, config.profile.jpegQuality))
                }
            } catch (e: Exception) {
                Log.w(TAG, "frame encode failed", e)
            } finally {
                image.close()
            }
        }, handler)

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (gen != generation) return camera.close()
                device = camera
                try {
                    startSession(camera, r, gen, listener) {
                        addTarget(r.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.last)) }
                        if (continuousAf) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        // Torch needs plain AE_MODE_ON (not an auto-flash mode).
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(
                            CaptureRequest.FLASH_MODE,
                            if (config.torch && hasTorch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                        )
                    }
                } catch (e: Exception) {
                    fail(gen, listener, reasonFor(e))
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                // Typically another app took the camera.
                fail(gen, listener, "disconnected")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                fail(gen, listener, "error:${errorName(error)}")
            }
        }, handler)
    }

    @Suppress("DEPRECATION") // createCaptureSession(List): the SessionConfiguration variant needs API 28.
    private fun startSession(
        camera: CameraDevice,
        r: ImageReader,
        gen: Int,
        listener: CameraDriver.Listener,
        request: CaptureRequest.Builder.() -> Unit,
    ) {
        camera.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != generation) return s.close()
                session = s
                try {
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply(request).build()
                    s.setRepeatingRequest(req, null, handler)
                } catch (e: Exception) {
                    fail(gen, listener, reasonFor(e))
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                fail(gen, listener, "session-failed")
            }
        }, handler)
    }

    private fun fail(gen: Int, listener: CameraDriver.Listener, reason: String) {
        if (gen != generation) return
        Log.w(TAG, "camera failed: $reason")
        generation++
        closeCamera()
        listener.onError(reason)
    }

    private fun closeCamera() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null
        device = null
        reader = null
    }

    private fun encode(image: Image, rotation: Int, quality: Int): JpegFrame {
        val w = image.width
        val h = image.height
        val (y, u, v) = image.planes
        val data = Yuv.toNv21(
            w, h,
            y.buffer, y.rowStride, y.pixelStride,
            u.buffer, u.rowStride, u.pixelStride,
            v.buffer, v.rowStride, v.pixelStride,
            reuse = nv21,
        ).also { nv21 = it }
        val rotated = Yuv.rotateNv21(data, w, h, rotation)
        val out = ByteArrayOutputStream(64 * 1024)
        YuvImage(rotated.data, ImageFormat.NV21, rotated.width, rotated.height, null)
            .compressToJpeg(Rect(0, 0, rotated.width, rotated.height), quality, out)
        return JpegFrame(out.toByteArray(), rotated.width, rotated.height)
    }

    private fun reasonFor(e: Exception) = when (e) {
        is SecurityException -> "no-permission"
        is CameraAccessException -> "access:${accessReason(e.reason)}"
        else -> "exception:${e.javaClass.simpleName}"
    }

    private fun accessReason(code: Int) = when (code) {
        CameraAccessException.CAMERA_DISABLED -> "disabled"
        CameraAccessException.CAMERA_DISCONNECTED -> "disconnected"
        CameraAccessException.CAMERA_ERROR -> "error"
        CameraAccessException.CAMERA_IN_USE -> "in-use"
        CameraAccessException.MAX_CAMERAS_IN_USE -> "max-in-use"
        else -> code.toString()
    }

    private fun errorName(code: Int) = when (code) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "in-use"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "max-in-use"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "disabled"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "device"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "service"
        else -> code.toString()
    }

    private companion object {
        const val TAG = "Camera2Driver"
    }
}
