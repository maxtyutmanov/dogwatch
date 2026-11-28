package dogwatch.core

import dogwatch.core.camera.CameraCapabilities
import dogwatch.core.camera.CameraConfig
import dogwatch.core.camera.CameraDriver
import dogwatch.core.camera.CameraHub
import dogwatch.core.camera.CameraProfile
import dogwatch.core.camera.CameraSettingsPatch
import dogwatch.core.camera.CameraUnavailableException
import dogwatch.core.camera.JpegFrame
import dogwatch.core.storage.InMemoryKeyValueStore
import dogwatch.core.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Emits a frame every 10 ms while started. */
class FakeCameraDriver : CameraDriver {
    @Volatile var reason: String? = null
    val starts = CopyOnWriteArrayList<CameraConfig>()
    @Volatile var stops = 0
    @Volatile private var listener: CameraDriver.Listener? = null
    @Volatile private var thread: Thread? = null

    override fun unavailableReason() = reason
    override fun capabilities() = CameraCapabilities(listOf("back", "front"), setOf("back"))

    @Synchronized
    override fun start(config: CameraConfig, listener: CameraDriver.Listener) {
        starts += config
        this.listener = listener
        thread = Thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(10)
                    listener.onFrame(JpegFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2), 4, 3))
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
    }

    @Synchronized
    override fun stop() {
        stops++
        thread?.interrupt()
        thread = null
    }

    /** Simulates the camera failing. */
    fun fail(reason: String) {
        val l = listener
        stop()
        stops-- // a failure isn't a stop requested by the hub
        l?.onError(reason)
    }
}

suspend fun eventually(timeoutMs: Long = 3_000, check: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!check()) {
        if (System.currentTimeMillis() > deadline) throw AssertionError("condition not met within $timeoutMs ms")
        delay(10)
    }
}

class CameraHubTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val driver = FakeCameraDriver()
    private val store = InMemoryKeyValueStore()
    @Volatile private var temp: Double? = 30.0

    private fun hub(s: KeyValueStore = store) = CameraHub(
        driver, s, scope,
        temperatureC = { temp },
        idleCloseMs = 200,
        retryBaseMs = 50,
        thermalCheckMs = 50,
    )

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun opensOnDemandAndClosesAfterIdle() = runBlocking {
        val hub = hub()
        assertEquals("off", hub.currentStatus().state)
        hub.withLease(stream = true) {
            assertNotNull(hub.nextFrame(0, 2_000))
            eventually { hub.status.value.state == "on" }
            assertEquals(1, hub.status.value.viewers)
        }
        assertEquals(0, hub.status.value.viewers)
        assertEquals(0, driver.stops, "stays open briefly in case the viewer comes back")
        eventually { driver.stops == 1 }
        assertEquals("off", hub.status.value.state)
        assertTrue(hub.frames.replayCache.isEmpty(), "no stale frame after close")
    }

    @Test
    fun reusesOpenCameraWithinIdleWindow() = runBlocking {
        val hub = hub()
        hub.withLease(stream = true) { hub.nextFrame(0, 2_000) }
        hub.withLease(stream = true) { hub.nextFrame(0, 2_000) }
        assertEquals(1, driver.starts.size)
    }

    @Test
    fun snapshotOpensBrieflyAndReturnsAFrame() = runBlocking {
        val hub = hub()
        val frame = hub.snapshot()
        assertEquals(0xFF.toByte(), frame.bytes[0])
        assertTrue(frame.timestamp > 0)
        assertEquals(0, hub.status.value.viewers, "snapshots aren't viewers")
        eventually { driver.stops == 1 }
    }

    @Test
    fun unavailableCameraIsReported() = runBlocking {
        driver.reason = "no-permission"
        val hub = hub()
        assertEquals("unavailable", hub.currentStatus().state)
        val e = assertFailsWith<CameraUnavailableException> { hub.withLease(stream = true) {} }
        assertEquals("no-permission", e.reason)
        assertEquals(0, hub.status.value.viewers)
        assertEquals(0, driver.starts.size)
    }

    @Test
    fun settingsRestartCameraAndPersist() = runBlocking {
        val hub = hub()
        hub.withLease(stream = true) {
            hub.nextFrame(0, 2_000)
            val s = hub.updateSettings(CameraSettingsPatch(profile = "hd", rotation = 90))
            assertEquals("hd", s.profile)
            assertEquals(90, s.rotation)
            eventually { driver.starts.size == 2 }
            assertEquals(CameraProfile.HD, driver.starts.last().profile)
            assertEquals(90, driver.starts.last().rotation)
            assertNotNull(hub.nextFrame(0, 2_000), "frames keep flowing after the restart")
        }
        // Rotation is per lens.
        assertEquals(0, hub.updateSettings(CameraSettingsPatch(lens = "front")).rotation)
        // A new hub over the same store remembers everything except the torch.
        val again = hub().currentStatus()
        assertEquals("front", again.lens)
        assertEquals("hd", again.profile)
        assertEquals(90, hub().updateSettings(CameraSettingsPatch(lens = "back")).rotation)
    }

    @Test
    fun invalidSettingsAreRejected() = runBlocking {
        val hub = hub()
        assertEquals("unknown_lens", assertFailsWith<IllegalArgumentException> { hub.updateSettings(CameraSettingsPatch(lens = "side")) }.message)
        assertEquals("unknown_profile", assertFailsWith<IllegalArgumentException> { hub.updateSettings(CameraSettingsPatch(profile = "4k")) }.message)
        assertEquals("bad_rotation", assertFailsWith<IllegalArgumentException> { hub.updateSettings(CameraSettingsPatch(rotation = 45)) }.message)
        assertEquals("no_torch", assertFailsWith<IllegalArgumentException> { hub.updateSettings(CameraSettingsPatch(lens = "front", torch = true)) }.message)
        assertTrue(hub.updateSettings(CameraSettingsPatch(torch = true)).torch)
        assertEquals(false, hub.updateSettings(CameraSettingsPatch(lens = "front")).torch, "switching lens turns the torch off")
    }

    @Test
    fun retriesAfterDriverError() = runBlocking {
        val hub = hub()
        hub.withLease(stream = true) {
            hub.nextFrame(0, 2_000)
            driver.fail("error:device")
            eventually { hub.status.value.state == "error" || driver.starts.size == 2 }
            eventually { driver.starts.size == 2 && hub.status.value.state == "on" }
            assertEquals(null, hub.status.value.error)
        }
    }

    @Test
    fun refusesWhenTooHotAndThrottlesWhenWarm() = runBlocking {
        val hub = hub()
        hub.updateSettings(CameraSettingsPatch(profile = "hd"))

        temp = 50.0
        assertEquals("too_hot", assertFailsWith<CameraUnavailableException> { hub.withLease(stream = true) {} }.reason)

        temp = 43.0
        hub.withLease(stream = true) {
            hub.nextFrame(0, 2_000)
            assertEquals(CameraProfile.LOW, driver.starts.last().profile)
            assertTrue(hub.status.value.throttled)
            assertEquals("hd", hub.status.value.profile, "the user's choice is kept")

            // Heats up while streaming: the camera stops.
            temp = 46.0
            eventually { hub.status.value.state == "error" }
            assertEquals("too_hot", hub.status.value.error)
            assertEquals(null, hub.nextFrame(System.currentTimeMillis(), 300), "no more frames")
        }
    }

    @Test
    fun throttlesWhileStreaming() = runBlocking {
        val hub = hub()
        hub.updateSettings(CameraSettingsPatch(profile = "hd"))
        hub.withLease(stream = true) {
            hub.nextFrame(0, 2_000)
            assertEquals(CameraProfile.HD, driver.starts.last().profile)
            temp = 43.0
            eventually { driver.starts.size == 2 }
            assertEquals(CameraProfile.LOW, driver.starts.last().profile)
            eventually { hub.status.value.state == "on" && hub.status.value.throttled }
        }
    }
}
