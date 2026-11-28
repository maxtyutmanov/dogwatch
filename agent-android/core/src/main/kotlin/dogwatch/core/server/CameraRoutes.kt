package dogwatch.core.server

import dogwatch.core.camera.CameraHub
import dogwatch.core.camera.CameraSettingsPatch
import dogwatch.core.camera.CameraUnavailableException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.writeFully

const val MJPEG_BOUNDARY = "dogwatchframe"

/** A stream ends if no frame arrives for this long (camera failed, phone too hot, ...). */
private const val STREAM_STALL_MS = 15_000L

/**
 * `GET  /api/camera`              status, settings and capabilities
 * `POST /api/camera/settings`     change lens / profile / torch / rotation
 * `GET  /api/camera/snapshot.jpg` one frame
 * `GET  /api/camera/mjpeg`        live MJPEG stream (multipart/x-mixed-replace), plays in an `<img>`
 */
fun Route.cameraRoutes(hub: CameraHub?) {
    get("/camera") {
        if (hub == null) return@get noCamera()
        call.respond(hub.currentStatus())
    }

    post("/camera/settings") {
        if (hub == null) return@post noCamera()
        val patch = call.receive<CameraSettingsPatch>()
        try {
            call.respond(hub.updateSettings(patch))
        } catch (e: IllegalArgumentException) {
            call.respond(HttpStatusCode.BadRequest, ApiError(e.message ?: "bad_request"))
        }
    }

    get("/camera/snapshot.jpg") {
        if (hub == null) return@get noCamera()
        val frame = try {
            hub.snapshot()
        } catch (e: CameraUnavailableException) {
            return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError(e.reason))
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondBytes(frame.bytes, ContentType.Image.JPEG)
    }

    get("/camera/mjpeg") {
        if (hub == null) return@get noCamera()
        // Refuse up front (with a JSON reason) if the camera can't be used at all.
        hub.currentStatus().takeIf { it.state == "unavailable" }?.let {
            return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError(it.error ?: "unavailable"))
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("X-Accel-Buffering", "no")
        call.respondBytesWriter(ContentType.parse("multipart/x-mixed-replace; boundary=$MJPEG_BOUNDARY")) {
            try {
                hub.withLease(stream = true) {
                    var last = 0L
                    while (true) {
                        // Waits for a frame newer than the last one sent: slow viewers skip frames
                        // instead of falling behind.
                        val frame = hub.nextFrame(after = last, timeoutMs = STREAM_STALL_MS) ?: break
                        last = frame.timestamp
                        writeFully(
                            ("--$MJPEG_BOUNDARY\r\nContent-Type: image/jpeg\r\n" +
                                "Content-Length: ${frame.bytes.size}\r\n\r\n").toByteArray(),
                        )
                        writeFully(frame.bytes)
                        writeFully("\r\n".toByteArray())
                        flush()
                    }
                }
            } catch (_: CameraUnavailableException) {
                // Became unavailable between the check and the lease: just end the stream.
            }
        }
    }
}

private suspend fun RoutingContext.noCamera() =
    call.respond(HttpStatusCode.NotFound, ApiError("no_camera"))
