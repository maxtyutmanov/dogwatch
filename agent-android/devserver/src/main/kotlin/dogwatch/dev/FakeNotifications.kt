package dogwatch.dev

import dogwatch.core.notifications.CapturedNotification
import dogwatch.core.notifications.NotificationMessage
import dogwatch.core.notifications.NotificationService
import dogwatch.core.server.AppIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/** Sample notifications and app icons for the dev server. */
object FakeNotifications {
    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN

    private val apps = mapOf(
        "org.example.chat" to ("Chatty" to Color(0x2E, 0x9E, 0x5B)),
        "org.example.mail" to ("Mailbox" to Color(0xC6, 0x3B, 0x2F)),
        "org.example.calendar" to ("Calendar" to Color(0x3B, 0x6E, 0xC6)),
        "org.example.delivery" to ("ParcelGo" to Color(0xD9, 0x8A, 0x1C)),
    )

    private fun n(
        key: String, pkg: String, title: String?, text: String?, at: Long,
        bigText: String? = null, messages: List<NotificationMessage> = emptyList(), category: String? = null,
    ) = CapturedNotification(key, pkg, apps[pkg]!!.first, title, text, bigText, null, messages, category, at, false, false, false)

    fun seed(service: NotificationService, now: Long = System.currentTimeMillis()) {
        service.onPosted(n("cal1", "org.example.calendar", "Vet appointment", "Tomorrow 10:00 – 10:30 · Paws Clinic", now - 20 * HOUR, category = "event"))
        service.onPosted(n("del1", "org.example.delivery", "Your parcel is on its way", "Dog food (12 kg) · arriving today 10:00–14:00", now - 6 * HOUR))
        service.onRemoved("del1", now - 5 * HOUR)
        service.onPosted(
            n(
                "mail1", "org.example.mail", "Sam Walker", "Invoice for November walks",
                now - 2 * HOUR,
                bigText = "Invoice for November walks\nHi! Attached is the invoice for 18 walks in November. Rex was a very good boy. Thanks, Sam",
            ),
        )
        val m1 = NotificationMessage("Mom", "Did you feed the dog?", now - 50 * MIN)
        val m2 = NotificationMessage("Mom", "Send me a photo of him 🐶", now - 49 * MIN)
        service.onPosted(n("chat1", "org.example.chat", "Mom", "Did you feed the dog?", now - 50 * MIN, messages = listOf(m1), category = "msg"))
        service.onPosted(n("chat1", "org.example.chat", "Mom", "2 new messages", now - 49 * MIN, messages = listOf(m1, m2), category = "msg"))
    }

    fun simulate(scope: CoroutineScope, service: NotificationService, everyMs: Long) {
        scope.launch {
            val texts = listOf("Is Rex okay?", "Call me when you can", "😂😂", "Dinner on Sunday?")
            val history = mutableListOf<NotificationMessage>()
            var i = 0
            while (true) {
                delay(everyMs)
                val now = System.currentTimeMillis()
                history += NotificationMessage("Mom", texts[i++ % texts.size], now)
                while (history.size > 5) history.removeAt(0)
                service.onPosted(n("chat1", "org.example.chat", "Mom", history.last().text, now, messages = history.toList(), category = "msg"))
            }
        }
    }

    /** Letter-in-a-circle icons in each fake app's colour. */
    val icons = object : AppIcons {
        private val cache = ConcurrentHashMap<String, ByteArray>()
        override fun png(pkg: String): ByteArray? {
            val (name, color) = apps[pkg] ?: return null
            return cache.getOrPut(pkg) {
                val img = BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB)
                val g = img.createGraphics()
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g.color = color
                g.fillOval(0, 0, 96, 96)
                g.color = Color.WHITE
                g.font = Font(Font.SANS_SERIF, Font.BOLD, 52)
                val fm = g.fontMetrics
                val letter = name.take(1)
                g.drawString(letter, (96 - fm.stringWidth(letter)) / 2, (96 - fm.height) / 2 + fm.ascent)
                g.dispose()
                ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
            }
        }
    }
}
