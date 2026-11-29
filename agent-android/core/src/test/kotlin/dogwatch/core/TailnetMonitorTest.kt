package dogwatch.core

import dogwatch.core.net.TailnetMonitor
import dogwatch.core.net.TailnetOutage
import dogwatch.core.storage.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TailnetMonitorTest {
    private var now = 1_000_000L
    private val store = InMemoryKeyValueStore()
    private fun monitor() = TailnetMonitor(store, { now }, graceMs = 60_000, backoffMs = listOf(60_000, 120_000), minRecordMs = 30_000, keep = 3)

    /** Simulates the 30-second check loop for [ms], returning when reconnects were requested. */
    private fun TailnetMonitor.run(ms: Long, up: Boolean): List<Long> {
        val attempts = mutableListOf<Long>()
        val end = now + ms
        while (now < end) {
            if (observe(up)) attempts += now
            now += 30_000
        }
        return attempts
    }

    @Test
    fun reconnectsAfterGraceThenBacksOff() {
        val m = monitor()
        assertFalse(m.observe(true))
        val start = now
        val attempts = m.run(8 * 60_000, up = false)
        // Grace 60 s, then gaps of 60 s, 120 s, 120 s, ...
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 360_000L), attempts.map { it - start })
        assertEquals(start, m.downSince())
        assertEquals(4, m.outages().single().reconnectAttempts)

        assertFalse(m.observe(true))
        assertNull(m.downSince())
        val o = m.outages().single()
        assertEquals(now, o.end)
    }

    @Test
    fun shortBlipsAreNotRecorded() {
        val m = monitor()
        m.observe(false)
        now += 20_000
        m.observe(true)
        assertTrue(m.outages().isEmpty())
    }

    @Test
    fun keepsLastOutagesAndSurvivesRestart() {
        val m = monitor()
        repeat(5) { i ->
            m.run(60_000, up = false)
            now += 1_000L * i
            m.observe(true)
            now += 60_000
        }
        assertEquals(3, m.outages().size)
        assertTrue(m.outages().zipWithNext().all { (a, b) -> a.start > b.start }, "newest first")

        // Goes down, the agent restarts, and the outage continues in the new instance.
        m.observe(false)
        val start = now
        now += 45_000
        val restarted = monitor()
        assertEquals(start, restarted.downSince())
        assertFalse(restarted.observe(false), "a fresh grace period after restart")
        now += 60_000
        assertTrue(restarted.observe(false))
        assertEquals(TailnetOutage(start, null, 1), restarted.outages().first())
    }
}
