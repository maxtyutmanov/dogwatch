package dogwatch.core

import dogwatch.core.model.AgentStart
import dogwatch.core.model.StartLog
import dogwatch.core.storage.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals

class StartLogTest {
    @Test
    fun keepsNewestFirstAndSurvivesRestart() {
        val store = InMemoryKeyValueStore()
        val log = StartLog(store, keep = 3)
        (1..5L).forEach { log.record(AgentStart(it, "boot")) }
        assertEquals(listOf(5L, 4L, 3L), StartLog(store).all().map { it.at })
    }

    @Test
    fun corruptDataIsIgnored() {
        val store = InMemoryKeyValueStore().apply { put("agent.starts", "{not json") }
        assertEquals(emptyList(), StartLog(store).all())
    }
}
