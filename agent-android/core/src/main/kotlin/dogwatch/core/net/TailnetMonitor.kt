package dogwatch.core.net

import dogwatch.core.server.DogwatchJson
import dogwatch.core.storage.KeyValueStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** A period when the phone had no Tailscale address. */
@Serializable
data class TailnetOutage(
    /** Epoch millis. */
    val start: Long,
    /** Epoch millis, or null while still down. */
    val end: Long? = null,
    /** How many times Dogwatch asked Tailscale to reconnect during this outage. */
    val reconnectAttempts: Int = 0,
)

/**
 * Watches Tailscale connectivity (fed by a periodic check) and decides when to ask Tailscale to
 * reconnect: after [graceMs] of being down, then with increasing gaps ([backoffMs]). Keeps the
 * last [keep] outages, persisted, so they can be inspected once the phone is reachable again.
 * Outages shorter than [minRecordMs] (e.g. Tailscale starting after a reboot) aren't recorded.
 */
class TailnetMonitor(
    private val store: KeyValueStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val graceMs: Long = 60_000,
    private val backoffMs: List<Long> = listOf(60_000, 120_000, 300_000, 600_000),
    private val minRecordMs: Long = 30_000,
    private val keep: Int = 10,
) {
    private val serializer = ListSerializer(TailnetOutage.serializer())
    private var outages: MutableList<TailnetOutage> = load()
    private var nextAttemptAt: Long? = null

    /** Records the current state. Returns true when a reconnect attempt should be made now. */
    @Synchronized
    fun observe(up: Boolean): Boolean {
        val now = clock()
        val open = outages.firstOrNull()?.takeIf { it.end == null }
        if (up) {
            if (open != null) {
                if (now - open.start < minRecordMs) outages.removeAt(0) else outages[0] = open.copy(end = now)
                save()
            }
            nextAttemptAt = null
            return false
        }
        if (open == null) {
            outages.add(0, TailnetOutage(start = now))
            while (outages.size > keep) outages.removeAt(outages.lastIndex)
            nextAttemptAt = now + graceMs
            save()
            return false
        }
        // Down and already recorded (possibly from before an agent restart).
        val due = nextAttemptAt ?: (now + graceMs).also { nextAttemptAt = it }
        if (now < due) return false
        val attempts = open.reconnectAttempts + 1
        outages[0] = open.copy(reconnectAttempts = attempts)
        nextAttemptAt = now + backoffMs[minOf(attempts - 1, backoffMs.lastIndex)]
        save()
        return true
    }

    /** When the current outage started, or null if Tailscale is up. */
    @Synchronized
    fun downSince(): Long? = outages.firstOrNull()?.takeIf { it.end == null }?.start

    /** Recent outages, newest first. */
    @Synchronized
    fun outages(): List<TailnetOutage> = outages.toList()

    private fun load(): MutableList<TailnetOutage> =
        store.get(KEY)?.let { runCatching { DogwatchJson.decodeFromString(serializer, it) }.getOrNull() }
            ?.toMutableList() ?: mutableListOf()

    private fun save() = store.put(KEY, DogwatchJson.encodeToString(serializer, outages))

    private companion object {
        const val KEY = "tailnet.outages"
    }
}
