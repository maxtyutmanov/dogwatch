package dogwatch.core

import dogwatch.core.auth.InMemorySecretStore
import dogwatch.core.auth.PairingManager
import dogwatch.core.camera.CameraHub
import dogwatch.core.model.BatteryStatus
import dogwatch.core.model.CameraStatus
import dogwatch.core.model.DeviceInfo
import dogwatch.core.model.DeviceStatus
import dogwatch.core.model.NetworkStatus
import dogwatch.core.server.AgentContext
import dogwatch.core.server.DogwatchJson
import dogwatch.core.server.MJPEG_BOUNDARY
import dogwatch.core.server.SESSION_COOKIE
import dogwatch.core.server.dogwatchModule
import dogwatch.core.storage.InMemoryKeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CameraRoutesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val driver = FakeCameraDriver()
    private val hub = CameraHub(driver, InMemoryKeyValueStore(), scope, idleCloseMs = 200)
    private val pairing = PairingManager(InMemorySecretStore())
    private val ctx = AgentContext(
        pairing = pairing,
        status = {
            DeviceStatus(
                DeviceInfo("A", "B", "13", 33), BatteryStatus(1, true, null), NetworkStatus(true, null, null, false),
                0, 0, 0, emptyMap(), hub.currentStatus(), agentVersion = "t",
            )
        },
        web = { null },
        version = "t",
        camera = hub,
    )

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun app(block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        application { dogwatchModule(ctx) }
        val (secret, _) = pairing.createSession("test", "127.0.0.1")
        val client = createClient {
            defaultRequest {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Cookie, "$SESSION_COOKIE=$secret")
            }
        }
        block(client)
    }

    @Test
    fun cameraEndpointsRequireSession() = testApplication {
        application { dogwatchModule(ctx) }
        val c = createClient { defaultRequest { header(HttpHeaders.Host, "localhost") } }
        assertEquals(HttpStatusCode.Unauthorized, c.get("/api/camera/mjpeg").status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/api/camera/snapshot.jpg").status)
    }

    @Test
    fun statusAndSettings() = app { client ->
        val status = DogwatchJson.decodeFromString(CameraStatus.serializer(), client.get("/api/camera").bodyAsText())
        assertEquals("off", status.state)
        assertEquals(listOf("back", "front"), status.lenses)
        assertTrue(status.torchAvailable)

        val changed = client.post("/api/camera/settings") {
            contentType(ContentType.Application.Json)
            setBody("""{"profile":"hd","rotation":270}""")
        }
        assertEquals(HttpStatusCode.OK, changed.status)
        val s = DogwatchJson.decodeFromString(CameraStatus.serializer(), changed.bodyAsText())
        assertEquals("hd", s.profile)
        assertEquals(270, s.rotation)

        val bad = client.post("/api/camera/settings") {
            contentType(ContentType.Application.Json)
            setBody("""{"rotation":45}""")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertTrue(bad.bodyAsText().contains("bad_rotation"))
    }

    @Test
    fun snapshotReturnsJpeg() = app { client ->
        val res = client.get("/api/camera/snapshot.jpg")
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals(ContentType.Image.JPEG, res.contentType())
        assertEquals("no-store", res.headers[HttpHeaders.CacheControl])
        assertEquals(0xFF.toByte(), res.bodyAsBytes()[0])
    }

    @Test
    fun unavailableCameraIs503() = app { client ->
        driver.reason = "no-permission"
        val snap = client.get("/api/camera/snapshot.jpg")
        assertEquals(HttpStatusCode.ServiceUnavailable, snap.status)
        assertTrue(snap.bodyAsText().contains("no-permission"))
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/camera/mjpeg").status)
    }

    @Test
    fun mjpegStreamsMultipartFrames() = app { client ->
        client.prepareGet("/api/camera/mjpeg").execute { res ->
            assertEquals(HttpStatusCode.OK, res.status)
            assertEquals("multipart/x-mixed-replace; boundary=$MJPEG_BOUNDARY", res.headers[HttpHeaders.ContentType])
            val channel = res.bodyAsChannel()
            val buf = ByteArray(4096)
            val text = StringBuilder()
            while (Regex("--$MJPEG_BOUNDARY").findAll(text).count() < 3) {
                val n = channel.readAvailable(buf)
                if (n < 0) break
                text.append(String(buf, 0, n, Charsets.ISO_8859_1))
            }
            assertTrue(text.startsWith("--$MJPEG_BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: 4\r\n\r\nÿØ"), text.take(80).toString())
            eventually { hub.status.value.viewers == 1 }
        }
        // Closing the response ends the stream and returns the lease.
        eventually { hub.status.value.viewers == 0 }
        eventually { driver.stops == 1 }
    }
}
