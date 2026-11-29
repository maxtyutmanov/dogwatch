package dogwatch.core.model

import dogwatch.core.server.DogwatchJson
import dogwatch.core.storage.KeyValueStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** When and how the agent service started. */
@Serializable
data class AgentStart(
    val at: Long,
    /** `activity`, `boot`, `update`, `system-restart`, `keepalive`, `listener`. */
    val from: String,
)

/** Why a previous run of the app ended, as recorded by Android (Android 11+). */
@Serializable
data class ProcessExit(
    val at: Long,
    /** Short machine-friendly reason, e.g. `crash`, `low-memory`, `other`. */
    val reason: String,
    /** Human-readable explanation. */
    val label: String,
    /** Android's own detail text, if any (e.g. "remove task" or the killer's note). */
    val description: String? = null,
)

/** The last uncaught exception, recorded by the app before it crashed. */
@Serializable
data class CrashInfo(val at: Long, val message: String)

@Serializable
data class AgentHistory(
    /** Newest first. */
    val starts: List<AgentStart> = emptyList(),
    /** Newest first; empty before Android 11. */
    val exits: List<ProcessExit> = emptyList(),
    val lastCrash: CrashInfo? = null,
)

/** Persists the last [keep] agent starts, newest first. */
class StartLog(private val store: KeyValueStore, private val keep: Int = 15) {
    private val serializer = ListSerializer(AgentStart.serializer())

    @Synchronized
    fun record(start: AgentStart) {
        store.put(KEY, DogwatchJson.encodeToString(serializer, (listOf(start) + all()).take(keep)))
    }

    @Synchronized
    fun all(): List<AgentStart> =
        store.get(KEY)?.let { runCatching { DogwatchJson.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    private companion object {
        const val KEY = "agent.starts"
    }
}
