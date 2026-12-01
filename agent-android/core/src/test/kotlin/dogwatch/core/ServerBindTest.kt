package dogwatch.core

import dogwatch.core.auth.InMemorySecretStore
import dogwatch.core.auth.PairingManager
import dogwatch.core.model.BatteryStatus
import dogwatch.core.model.CameraStatus
import dogwatch.core.model.DeviceInfo
import dogwatch.core.model.DeviceStatus
import dogwatch.core.model.NetworkStatus
import dogwatch.core.server.AgentContext
import dogwatch.core.server.AgentServer
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * The Android service retries starting the server when the port is still held by a previous
 * instance. That only works if a failed bind surfaces as an exception from start().
 */
class ServerBindTest {
    private val ctx = AgentContext(
        pairing = PairingManager(InMemorySecretStore()),
        status = {
            DeviceStatus(
                DeviceInfo("A", "B", "13", 33), BatteryStatus(1, true, null), NetworkStatus(true, null, null, false),
                0, 0, 0, emptyMap(), CameraStatus("off"), agentVersion = "t",
            )
        },
        web = { null },
        version = "t",
    )

    @Test
    fun startThrowsWhenPortIsTakenWithoutCrashingAndWorksOnceFree() {
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            val blocker = ServerSocket(0)
            val port = blocker.localPort
            val server = AgentServer(ctx, port)
            assertFails { server.start() }
            Thread.sleep(500)
            // On Android an uncaught exception kills the app: nothing may reach the global handler.
            assertTrue(uncaught.isEmpty(), "leaked: $uncaught")
            blocker.close()
            server.start() // the retry succeeds once the port is free
            val res = java.net.URL("http://127.0.0.1:$port/api/status").openConnection() as java.net.HttpURLConnection
            res.setRequestProperty("Host", "localhost")
            assertEquals(401, res.responseCode, "server answers after the retry")
            server.stop()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
