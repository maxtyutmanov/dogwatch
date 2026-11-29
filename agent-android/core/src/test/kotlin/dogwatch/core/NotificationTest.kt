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
import dogwatch.core.notifications.AppSummary
import dogwatch.core.notifications.CapturedNotification
import dogwatch.core.notifications.InMemoryNotificationStore
import dogwatch.core.notifications.NotificationMessage
import dogwatch.core.notifications.NotificationPage
import dogwatch.core.notifications.NotificationService
import dogwatch.core.server.AgentContext
import dogwatch.core.server.DogwatchJson
import dogwatch.core.server.SESSION_COOKIE
import dogwatch.core.server.dogwatchModule
import dogwatch.core.sms.Keyset
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun cap(
    key: String = "k1",
    pkg: String = "com.chat",
    title: String? = "Alice",
    text: String? = "hi",
    bigText: String? = null,
    messages: List<NotificationMessage> = emptyList(),
    at: Long = 1_000,
    ongoing: Boolean = false,
    fgs: Boolean = false,
    summary: Boolean = false,
) = CapturedNotification(key, pkg, pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }, title, text, bigText, null, messages, null, at, ongoing, fgs, summary)

class NotificationServiceTest {
    private var now = 10_000L
    private val store = InMemoryNotificationStore()
    private val bus = EventBus()
    private val service = NotificationService(store, bus, ownPackage = "me.dogwatch", clock = { now })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = CopyOnWriteArrayList<Event>()

    init {
        scope.launch { bus.events.collect { events += it } }
        Thread.sleep(50) // let the collector subscribe
    }

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun all() = service.list(100, null, null).notifications

    @Test
    fun filtersNoiseAndExplainsWhy() {
        service.onPosted(cap(pkg = "me.dogwatch"))
        service.onPosted(cap(key = "media", ongoing = true))
        service.onPosted(cap(key = "fgs", fgs = true, ongoing = true))
        service.onPosted(cap(key = "sum", summary = true))
        assertTrue(all().isEmpty())
        service.onPosted(cap())
        assertEquals(1, all().size)

        val d = service.diagnostics()
        assertEquals(
            listOf(
                "recorded",
                "ignored: group summary (its items are recorded)",
                "ignored: app's running-in-background notice",
                "ignored: ongoing (media, navigation, progress…)",
                "ignored: Dogwatch's own",
            ),
            d.recent.map { it.outcome },
        )
        assertEquals(now, d.lastEventAt)
        service.onPosted(cap())
        assertEquals("unchanged update", service.diagnostics().recent.first().outcome)
    }

    @Test
    fun notificationsWithoutTextAreStillRecorded() {
        // An app drawing its own layout: no title/text, but a ticker.
        service.onPosted(cap(key = "bank", pkg = "com.bank", title = null, text = null).copy(tickerText = "Purchase 500 ₽"))
        // No text at all: still recorded, so it's visible that the app posted something.
        service.onPosted(cap(key = "blank", pkg = "com.blank", title = " ", text = null))
        val rows = all().associateBy { it.key }
        assertEquals("Purchase 500 ₽", rows["bank"]!!.text)
        assertTrue(rows.containsKey("blank"))
        assertEquals(
            listOf("recorded (no readable text)", "recorded"),
            service.diagnostics().recent.map { it.outcome },
        )
    }

    @Test
    fun diagnosticsReportListenerState() {
        service.accessGranted = { false }
        assertEquals(false, service.diagnostics().accessGranted)
        assertEquals(false, service.diagnostics().listenerConnected)
        service.onReconnectAttempt()
        service.onReconnectAttempt()
        assertEquals(2, service.diagnostics().reconnectAttempts)
        service.listenerConnected = true
        assertEquals(true, service.diagnostics().listenerConnected)
        assertEquals(now, service.diagnostics().lastConnectedAt)
        assertEquals(0, service.diagnostics().reconnectAttempts, "reset once connected")
        now += 5
        service.listenerConnected = false
        assertEquals(now, service.diagnostics().lastDisconnectedAt)
        service.listenerConnected = true
        repeat(25) { service.onPosted(cap(key = "k$it", text = "t$it")) }
        assertEquals(20, service.diagnostics().recent.size, "keeps the last 20")
    }

    @Test
    fun identicalRepostIsIgnoredChangedTextIsNewRow() {
        service.onPosted(cap(text = "Your order is packed", at = 1_000))
        service.onPosted(cap(text = "Your order is packed", at = 2_000))
        assertEquals(1, all().size)

        service.onPosted(cap(text = "Your order has shipped", at = 3_000))
        val rows = all()
        assertEquals(listOf("Your order has shipped", "Your order is packed"), rows.map { it.text })
        assertNull(rows[0].removedAt)
        assertEquals(3_000, rows[1].removedAt, "the previous version counts as replaced")
    }

    @Test
    fun chatRepostsKeepOnlyNewMessages() {
        val m1 = NotificationMessage("Alice", "Are you home?", 100)
        val m2 = NotificationMessage("Alice", "The dog is barking", 200)
        val m3 = NotificationMessage("Bob", "I'll check", 300)
        service.onPosted(cap(text = "Are you home?", messages = listOf(m1), at = 100))
        service.onPosted(cap(text = "The dog is barking", messages = listOf(m1, m2), at = 200))
        service.onPosted(cap(text = "2 new messages", messages = listOf(m1, m2), at = 250)) // nothing new
        service.onPosted(cap(text = "I'll check", messages = listOf(m2, m1, m3), at = 300))
        val rows = all().reversed()
        assertEquals(listOf(listOf(m1), listOf(m2), listOf(m3)), rows.map { it.messages })
    }

    @Test
    fun removalAndResync() {
        service.onPosted(cap(key = "a", at = 1))
        service.onPosted(cap(key = "b", at = 2))
        service.onRemoved("a", at = 5)
        service.onRemoved("a", at = 6) // already removed: no event
        assertEquals(5, all().first { it.key == "a" }.removedAt)

        // Listener reconnects: only "c" is on screen now; "b" was dismissed meanwhile.
        now = 20
        service.syncActive(listOf(cap(key = "c", text = "new", at = 15)))
        val byKey = all().associateBy { it.key }
        assertEquals(20, byKey["b"]!!.removedAt)
        assertNull(byKey["c"]!!.removedAt)

        runBlocking { eventually { events.count { it.type == "notification.removed" } == 2 } }
        assertEquals(3, events.count { it.type == "notification.posted" })
    }

    @Test
    fun sameContentShownAgainAfterDismissalIsRevived() {
        service.onPosted(cap(at = 1))
        service.onRemoved("k1", at = 2)
        service.onPosted(cap(at = 3))
        val row = all().single()
        assertNull(row.removedAt)
    }

    @Test
    fun bigTextEqualToTextIsNotDuplicated() {
        service.onPosted(cap(text = "same", bigText = "same"))
        assertNull(all().single().bigText)
        service.onPosted(cap(key = "k2", text = "short", bigText = "short\nand longer"))
        assertEquals("short\nand longer", all().first { it.key == "k2" }.bigText)
    }

    @Test
    fun pagingFilteringAndApps() {
        (1..5).forEach { service.onPosted(cap(key = "c$it", pkg = "com.chat", text = "c$it", at = it * 10L)) }
        (1..2).forEach { service.onPosted(cap(key = "m$it", pkg = "com.mail", text = "m$it", at = it * 10L + 5)) }
        val p1 = service.list(3, null, null)
        // Posted at: c1..c5 = 10..50, m1 = 15, m2 = 25.
        assertEquals(listOf("c5", "c4", "c3"), p1.notifications.map { it.text })
        val p2 = service.list(3, Keyset.decode(p1.next!!), null)
        assertEquals(listOf("m2", "c2", "m1"), p2.notifications.map { it.text })
        assertEquals(listOf("m2", "m1"), service.list(10, null, "com.mail").notifications.map { it.text })
        assertEquals(listOf("com.chat" to 5, "com.mail" to 2), service.apps().map { it.pkg to it.count })
    }

    @Test
    fun prunesOldRows() {
        val small = NotificationService(store, null, "me", clock = { now }, retentionMs = 1_000, maxRows = 2)
        now = 5_000
        (1..4).forEach { small.onPosted(cap(key = "k$it", text = "t$it", at = 4_000L + it)) }
        // Pruning runs at most once an hour.
        now = 5_000 + 3_600_001
        small.onPosted(cap(key = "k9", text = "late", at = now))
        assertEquals(listOf("late"), small.list(10, null, null).notifications.map { it.text }, "older than retention")
    }
}

class NotificationRoutesTest {
    private val pairing = PairingManager(InMemorySecretStore())
    private val service = NotificationService(InMemoryNotificationStore(), null, "me", clock = { 100 }).apply {
        onPosted(cap(key = "a", pkg = "com.chat", text = "one", at = 1))
        onPosted(cap(key = "b", pkg = "com.mail", text = "two", at = 2))
    }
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
        notifications = service,
        appIcons = { pkg -> if (pkg == "com.chat") byteArrayOf(0x89.toByte(), 'P'.code.toByte()) else null },
    )

    private fun app(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application { dogwatchModule(ctx) }
        val (secret, _) = pairing.createSession("t", "127.0.0.1")
        block(createClient { defaultRequest { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Cookie, "$SESSION_COOKIE=$secret") } })
    }

    @Test
    fun listsAndFilters() = app { client ->
        val page = DogwatchJson.decodeFromString(NotificationPage.serializer(), client.get("/api/notifications").bodyAsText())
        assertEquals(listOf("two", "one"), page.notifications.map { it.text })
        val filtered = DogwatchJson.decodeFromString(NotificationPage.serializer(), client.get("/api/notifications?pkg=com.chat").bodyAsText())
        assertEquals(listOf("one"), filtered.notifications.map { it.text })
        val apps = DogwatchJson.decodeFromString(ListSerializer(AppSummary.serializer()), client.get("/api/notifications/apps").bodyAsText())
        assertEquals(setOf("com.chat", "com.mail"), apps.map { it.pkg }.toSet())
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/notifications?before=x").status)
    }

    @Test
    fun icons() = app { client ->
        val ok = client.get("/api/apps/com.chat/icon.png")
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals(ContentType.Image.PNG, ok.contentType())
        assertEquals(2, ok.bodyAsBytes().size)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/apps/com.mail/icon.png").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/apps/..%2Fetc/icon.png").status)
    }

    @Test
    fun requiresSession() = testApplication {
        application { dogwatchModule(ctx) }
        val c = createClient { defaultRequest { header(HttpHeaders.Host, "localhost") } }
        assertEquals(HttpStatusCode.Unauthorized, c.get("/api/notifications").status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/api/apps/com.chat/icon.png").status)
    }
}
