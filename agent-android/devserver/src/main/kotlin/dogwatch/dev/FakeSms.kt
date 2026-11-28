package dogwatch.dev

import dogwatch.core.sms.ContactNames
import dogwatch.core.sms.InMemorySmsSource
import dogwatch.core.sms.SmsMessage
import dogwatch.core.sms.SmsService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/** Sample conversations for the dev server, plus a new incoming message every [everyMs]. */
object FakeSms {
    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    private const val DAY = 24 * HOUR

    val names = ContactNames { mapOf("+15551230001" to "Mom", "+15551230002" to "Sam (dog walker)")[it] }

    fun source(now: Long = System.currentTimeMillis()): Pair<InMemorySmsSource, AtomicLong> {
        val id = AtomicLong(0)
        fun m(thread: Long, address: String, ago: Long, type: String, body: String, read: Boolean = true) =
            SmsMessage(id.incrementAndGet(), thread, address, body, now - ago, type, read)
        val mom = "+15551230001"
        val sam = "+15551230002"
        val list = listOf(
            m(1, mom, 3 * DAY, "inbox", "Are you coming on Sunday?"),
            m(1, mom, 3 * DAY - 20 * MIN, "sent", "Yes! Around 2pm"),
            m(1, mom, 2 * DAY, "inbox", "Great. Bring the dog, your dad misses him 🐶"),
            m(2, sam, 26 * HOUR, "inbox", "Picked up Rex, heading to the park"),
            m(2, sam, 25 * HOUR, "inbox", "All done. He found every puddle on the way, sorry about the paws 😅"),
            m(2, sam, 25 * HOUR - 5 * MIN, "sent", "Haha no worries, thanks Sam!"),
            m(2, sam, 3 * HOUR, "inbox", "Running 10 min late today", read = false),
            m(3, "BANK", 50 * MIN, "inbox", "Your verification code is 482913. Don't share it with anyone.", read = false),
            m(4, "+15559870000", 5 * DAY, "inbox", "Your parcel is out for delivery and will arrive between 10:00 and 14:00. Track it on the courier's website."),
        )
        return InMemorySmsSource(list) to id
    }

    private val incoming = listOf(
        "Rex is napping in the sun ☀️",
        "On my way to pick him up",
        "Back home, water bowl refilled",
        "Can I give him a treat?",
    )

    fun simulateIncoming(scope: CoroutineScope, source: InMemorySmsSource, ids: AtomicLong, service: SmsService, everyMs: Long = 45_000) {
        scope.launch {
            var n = 0
            while (true) {
                delay(everyMs)
                source.add(SmsMessage(ids.incrementAndGet(), 2, "+15551230002", incoming[n++ % incoming.size], System.currentTimeMillis(), "inbox", false))
                service.onStoreChanged()
            }
        }
    }
}
