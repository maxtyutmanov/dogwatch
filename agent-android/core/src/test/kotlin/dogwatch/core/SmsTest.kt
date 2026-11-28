package dogwatch.core

import dogwatch.core.auth.InMemorySecretStore
import dogwatch.core.auth.PairingManager
import dogwatch.core.events.Event
import dogwatch.core.events.EventBus
import dogwatch.core.model.BatteryStatus
import dogwatch.core.model.CameraStatus
import dogwatch.core.model.DeviceInfo
import dogwatch.core.model.DeviceStatus
import dogwatch.core.model.NetworkStatus
import dogwatch.core.server.AgentContext
import dogwatch.core.server.DogwatchJson
import dogwatch.core.server.SESSION_COOKIE
import dogwatch.core.server.dogwatchModule
import dogwatch.core.sms.InMemorySmsSource
import dogwatch.core.sms.Keyset
import dogwatch.core.sms.SmsEvent
import dogwatch.core.sms.SmsMessage
import dogwatch.core.sms.SmsMessagePage
import dogwatch.core.sms.SmsService
import dogwatch.core.sms.SmsThreadPage
import dogwatch.core.sms.SmsUnavailableException
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun msg(id: Long, thread: Long, date: Long, type: String = "inbox", read: Boolean = true, address: String = "+100$thread", body: String = "m$id") =
    SmsMessage(id, thread, address, body, date, type, read)

class SmsServiceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val source = InMemorySmsSource(
        listOf(
            msg(1, 10, 1000, body = "hello\n  there"),
            msg(2, 10, 2000, type = "sent"),
            msg(3, 20, 1500, read = false),
            msg(4, 20, 1600, read = false, body = "latest in 20"),
            msg(5, 30, 900, type = "draft", address = ""),
            msg(6, 40, 3000, address = "+1001", body = "group a"),
            msg(7, 40, 2900, address = "+1002", body = "group b"),
        ),
    )
    private val bus = EventBus()
    private val names = mapOf("+10010" to "Alice")
    private val service = SmsService(source, { names[it] }, bus, scope, debounceMs = 20)

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun buildsConversations() = runBlocking {
        val page = service.threads(10, null)
        assertEquals(listOf(40L, 10L, 20L, 30L), page.threads.map { it.id }, "newest conversation first")
        val t10 = page.threads.first { it.id == 10L }
        assertEquals("Alice", t10.name)
        assertEquals("m2", t10.snippet)
        assertEquals("sent", t10.lastType)
        assertEquals(2, t10.count)
        assertEquals(0, t10.unread)
        val t20 = page.threads.first { it.id == 20L }
        assertEquals(2, t20.unread)
        assertEquals("latest in 20", t20.snippet)
        val group = page.threads.first { it.id == 40L }
        assertEquals("+1001, +1002", group.address)
        assertNull(group.name, "no contact lookup for group threads")
        assertNull(page.next)
    }

    @Test
    fun snippetCollapsesWhitespace() {
        val t = SmsService.buildThreads { f -> f(msg(1, 1, 1, body = "a\n\n  b\tc ")) }
        assertEquals("a b c", t.single().snippet)
    }

    @Test
    fun pagesThreadsAndMessages() = runBlocking {
        val p1 = service.threads(2, null)
        assertEquals(listOf(40L, 10L), p1.threads.map { it.id })
        val p2 = service.threads(2, Keyset.decode(p1.next!!))
        assertEquals(listOf(20L, 30L), p2.threads.map { it.id })
        assertNull(p2.next)

        val m1 = service.messages(10, 1, null)
        assertEquals(listOf(2L), m1.messages.map { it.id })
        assertEquals(10L, m1.thread?.id)
        val m2 = service.messages(10, 1, Keyset.decode(m1.next!!))
        assertEquals(listOf(1L), m2.messages.map { it.id })
        assertNull(m2.next)
    }

    @Test
    fun keysetCursorsAreValidated() {
        assertEquals(Keyset(5, 7), Keyset.decode(Keyset(5, 7).encode()))
        assertFailsWith<IllegalArgumentException> { Keyset.decode("nope") }
        assertFailsWith<IllegalArgumentException> { Keyset.decode("1_x") }
    }

    @Test
    fun unavailableWithoutPermission() = runBlocking {
        source.reason = "no-permission"
        assertEquals("no-permission", assertFailsWith<SmsUnavailableException> { service.threads(10, null) }.reason)
    }

    private fun collectEvents(): CopyOnWriteArrayList<Event> {
        val events = CopyOnWriteArrayList<Event>()
        scope.launch { bus.events.collect { events += it } }
        return events
    }

    @Test
    fun announcesNewMessages() = runBlocking {
        val events = collectEvents()
        service.start()
        delay(100) // baseline
        source.add(msg(8, 20, 4000, read = false, body = "new one"))
        source.add(msg(9, 10, 4100, type = "sent", body = "reply"))
        // Several notifications for one change are coalesced.
        repeat(3) { service.onStoreChanged() }
        eventually { events.any { it.type == "sms.changed" } }
        delay(100)

        assertEquals(listOf("sms.received", "sms.sent", "sms.changed"), events.map { it.type })
        val received = DogwatchJson.decodeFromJsonElement(SmsEvent.serializer(), events[0].data)
        assertEquals(8L, received.message.id)
        assertEquals(3, received.thread?.unread, "thread info is fresh")
        assertEquals("new one", received.thread?.snippet)

        // The cache was invalidated.
        assertEquals(10L, service.threads(1, null).threads.single().id, "thread 10 has the newest message now")
    }

    @Test
    fun readStateChangeOnlySignalsChanged() = runBlocking {
        val events = collectEvents()
        service.start()
        delay(100)
        assertEquals(2, service.threads(10, null).threads.first { it.id == 20L }.unread)
        source.update(3) { it.copy(read = true) }
        service.onStoreChanged()
        eventually { events.isNotEmpty() }
        assertEquals(listOf("sms.changed"), events.map { it.type })
        assertEquals(1, service.threads(10, null).threads.first { it.id == 20L }.unread)
    }

    @Test
    fun grantingPermissionLaterDoesNotReplayHistory() = runBlocking {
        source.reason = "no-permission"
        val events = collectEvents()
        service.start()
        delay(100)
        source.reason = null
        service.onStoreChanged() // first change after the grant establishes the baseline
        eventually { events.any { it.type == "sms.changed" } }
        assertTrue(events.none { it.type == "sms.received" })
        source.add(msg(8, 20, 4000))
        service.onStoreChanged()
        eventually { events.any { it.type == "sms.received" } }
        assertEquals(1, events.count { it.type == "sms.received" })
    }
}

class SmsRoutesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val source = InMemorySmsSource((1L..5L).map { msg(it, it % 2, it * 100) })
    private val pairing = PairingManager(InMemorySecretStore())
    private val ctx = AgentContext(
        pairing = pairing,
        status = {
            DeviceStatus(
                DeviceInfo("A", "B", "13", 33), BatteryStatus(1, true, null), NetworkStatus(true, null, null, false),
                0, 0, 0, emptyMap(), CameraStatus("off"), agentVersion = "t",
            )
        },
        web = { null },
        version = "t",
        sms = SmsService(source, { null }, null, scope),
    )

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun app(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application { dogwatchModule(ctx) }
        val (secret, _) = pairing.createSession("t", "127.0.0.1")
        block(createClient { defaultRequest { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Cookie, "$SESSION_COOKIE=$secret") } })
    }

    @Test
    fun listsThreadsAndMessages() = app { client ->
        val threads = DogwatchJson.decodeFromString(SmsThreadPage.serializer(), client.get("/api/sms/threads").bodyAsText())
        assertEquals(listOf(1L, 0L), threads.threads.map { it.id })

        val r = client.get("/api/sms/threads/1/messages?limit=2")
        val page = DogwatchJson.decodeFromString(SmsMessagePage.serializer(), r.bodyAsText())
        assertEquals(listOf(5L, 3L), page.messages.map { it.id })
        val older = DogwatchJson.decodeFromString(
            SmsMessagePage.serializer(),
            client.get("/api/sms/threads/1/messages?limit=2&before=${page.next}").bodyAsText(),
        )
        assertEquals(listOf(1L), older.messages.map { it.id })
        assertNull(older.next)
    }

    @Test
    fun errors() = app { client ->
        assertEquals(HttpStatusCode.NotFound, client.get("/api/sms/threads/999/messages").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/sms/threads/x/messages").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/sms/threads?before=garbage").status)
        source.reason = "no-permission"
        val r = client.get("/api/sms/threads")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status)
        assertTrue(r.bodyAsText().contains("no-permission"))
    }

    @Test
    fun requiresSession() = testApplication {
        application { dogwatchModule(ctx) }
        val c = createClient { defaultRequest { header(HttpHeaders.Host, "localhost") } }
        assertEquals(HttpStatusCode.Unauthorized, c.get("/api/sms/threads").status)
    }
}
