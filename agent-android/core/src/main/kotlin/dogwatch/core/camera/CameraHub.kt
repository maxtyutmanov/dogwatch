package dogwatch.core.camera

import dogwatch.core.events.EventBus
import dogwatch.core.model.CameraStatus
import dogwatch.core.server.DogwatchJson
import dogwatch.core.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** Thrown when a frame can't be produced; [reason] is reported to the viewer. */
class CameraUnavailableException(val reason: String) : Exception(reason)

/** Partial update for `POST /api/camera/settings`. Null fields are left unchanged. */
@Serializable
data class CameraSettingsPatch(
    val lens: String? = null,
    val profile: String? = null,
    val torch: Boolean? = null,
    /** Clockwise rotation for the selected lens: 0, 90, 180 or 270. */
    val rotation: Int? = null,
)

/**
 * The single owner of the camera (DESIGN.md §5.1). Viewers take a lease while they need frames;
 * the camera opens with the first lease and closes [idleCloseMs] after the last one is returned.
 *
 * Also: retries after driver errors, keeps settings (lens, quality, torch, per-lens rotation) across
 * restarts, and protects the phone from overheating — at [throttleAtC] it drops to the `low`
 * profile, at [stopAtC] it stops the camera.
 */
class CameraHub(
    private val driver: CameraDriver,
    private val store: KeyValueStore,
    private val scope: CoroutineScope,
    private val bus: EventBus? = null,
    private val temperatureC: suspend () -> Double? = { null },
    private val idleCloseMs: Long = 10_000,
    private val retryBaseMs: Long = 2_000,
    private val thermalCheckMs: Long = 15_000,
    private val throttleAtC: Double = 42.0,
    private val stopAtC: Double = 45.0,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val _frames = MutableSharedFlow<JpegFrame>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Latest frame first (replay 1), then each new one. Empty while the camera is closed. */
    val frames: SharedFlow<JpegFrame> = _frames.asSharedFlow()

    private val _status = MutableStateFlow(CameraStatus(state = "off"))
    val status: StateFlow<CameraStatus> = _status.asStateFlow()

    // All mutable state below is guarded by [mutex].
    private var streams = 0
    private var others = 0
    private var running = false
    private var gotFrame = false
    private var error: String? = null
    private var failures = 0
    private var generation = 0
    private var activeProfile: CameraProfile? = null
    private var closeJob: Job? = null
    private var retryJob: Job? = null
    private var thermalJob: Job? = null

    private var lens = store.get(KEY_LENS) ?: "back"
    private var profile = CameraProfile.byId(store.get(KEY_PROFILE) ?: "") ?: CameraProfile.LOW
    private var torch = false // Not persisted: a forgotten torch shouldn't come back on by itself.
    private val rotations = mutableMapOf(
        "back" to (store.get("$KEY_ROTATION.back")?.toIntOrNull() ?: 0),
        "front" to (store.get("$KEY_ROTATION.front")?.toIntOrNull() ?: 0),
    )

    init {
        _status.value = computeStatus()
    }

    /** Current status, re-evaluated (permission may have been granted since the last change). */
    fun currentStatus(): CameraStatus = computeStatus().also { _status.value = it }

    /**
     * Runs [block] while holding a lease on the camera. [stream] leases count as viewers.
     * Throws [CameraUnavailableException] if the camera can't be used at all.
     */
    suspend fun <T> withLease(stream: Boolean, block: suspend () -> T): T {
        acquire(stream)
        try {
            return block()
        } finally {
            withContext(NonCancellable) { release(stream) }
        }
    }

    /** A recent frame, opening the camera briefly if needed. */
    suspend fun snapshot(timeoutMs: Long = 8_000): JpegFrame {
        _frames.replayCache.firstOrNull()?.let { if (clock() - it.timestamp < 1_500) return it }
        val requestedAt = clock()
        return withLease(stream = false) {
            withTimeoutOrNull(timeoutMs) { _frames.first { it.timestamp >= requestedAt } }
                ?: throw CameraUnavailableException(mutex.withLock { error } ?: "timeout")
        }
    }

    /**
     * Waits for a frame newer than [after], up to [timeoutMs]. Returns null on timeout, which callers
     * treat as the end of the stream (camera failed, overheated, ...).
     */
    suspend fun nextFrame(after: Long, timeoutMs: Long): JpegFrame? =
        withTimeoutOrNull(timeoutMs) { _frames.first { it.timestamp > after } }

    suspend fun updateSettings(patch: CameraSettingsPatch): CameraStatus = mutex.withLock {
        val caps = driver.capabilities()
        patch.lens?.let { require(it in caps.lenses) { "unknown_lens" } }
        patch.profile?.let { require(CameraProfile.byId(it) != null) { "unknown_profile" } }
        patch.rotation?.let { require(it in setOf(0, 90, 180, 270)) { "bad_rotation" } }
        val newLens = patch.lens ?: lens
        if (patch.torch == true) require(newLens in caps.torchLenses) { "no_torch" }

        val changed = (patch.lens != null && patch.lens != lens) ||
            (patch.profile != null && patch.profile != profile.id) ||
            (patch.torch != null && patch.torch != torch) ||
            (patch.rotation != null && patch.rotation != rotations[newLens])

        if (patch.lens != null && patch.lens != lens) {
            lens = patch.lens
            torch = false
            store.put(KEY_LENS, lens)
        }
        patch.profile?.let { profile = CameraProfile.byId(it)!!; store.put(KEY_PROFILE, it) }
        patch.torch?.let { torch = it && lens in caps.torchLenses }
        patch.rotation?.let { rotations[lens] = it; store.put("$KEY_ROTATION.$lens", it.toString()) }

        if (changed && running) {
            stopDriverLocked()
            startLocked()
        }
        publishLocked()
        _status.value
    }

    // ---- Lease bookkeeping ----------------------------------------------------------------------

    private suspend fun acquire(stream: Boolean) = mutex.withLock {
        if (stream) streams++ else others++
        closeJob?.cancel()
        closeJob = null
        if (!running && retryJob?.isActive != true) {
            failures = 0
            startLocked()
        }
        publishLocked()
        if (!running && retryJob?.isActive != true) {
            // Couldn't start (no permission, too hot, ...). Give the lease back before throwing.
            // (While a retry is pending the lease is kept: the viewer just waits for frames.)
            val reason = error ?: "unavailable"
            if (stream) streams-- else others--
            if (streams + others == 0) scheduleCloseLocked()
            publishLocked()
            throw CameraUnavailableException(reason)
        }
    }

    private suspend fun release(stream: Boolean) = mutex.withLock {
        if (stream) streams-- else others--
        if (streams + others == 0) scheduleCloseLocked()
        publishLocked()
    }

    private fun scheduleCloseLocked() {
        closeJob?.cancel()
        closeJob = scope.launch {
            delay(idleCloseMs)
            mutex.withLock {
                if (streams + others == 0) {
                    retryJob?.cancel()
                    stopDriverLocked()
                    error = null
                    publishLocked()
                }
            }
        }
    }

    // ---- Driver lifecycle (call with mutex held) -------------------------------------------------

    private suspend fun startLocked() {
        driver.unavailableReason()?.let { error = it; return }
        val caps = driver.capabilities()
        if (caps.lenses.isEmpty()) { error = "no-camera"; return }
        if (lens !in caps.lenses) lens = caps.lenses.first()

        val temp = temperatureC()
        if (temp != null && temp >= stopAtC) { error = "too_hot"; return }
        val effective = if (temp != null && temp >= throttleAtC) CameraProfile.LOW else profile

        val gen = ++generation
        running = true
        gotFrame = false
        error = null
        activeProfile = effective
        driver.start(
            CameraConfig(lens, effective, torch && lens in caps.torchLenses, rotations[lens] ?: 0),
            listener(gen),
        )
        startThermalWatchLocked()
    }

    private fun stopDriverLocked() {
        if (running) driver.stop()
        running = false
        gotFrame = false
        activeProfile = null
        generation++
        thermalJob?.cancel()
        thermalJob = null
        _frames.resetReplayCache()
    }

    private fun listener(gen: Int) = object : CameraDriver.Listener {
        override fun onFrame(frame: JpegFrame) {
            if (gen != generation) return
            _frames.tryEmit(frame.withTimestamp(clock()))
            if (!gotFrame) scope.launch {
                mutex.withLock {
                    if (gen == generation && !gotFrame) {
                        gotFrame = true
                        failures = 0
                        publishLocked()
                    }
                }
            }
        }

        override fun onError(reason: String) {
            scope.launch {
                mutex.withLock {
                    if (gen != generation) return@withLock
                    stopDriverLocked()
                    error = reason
                    failures++
                    if (streams + others > 0 && failures <= MAX_RETRIES) {
                        retryJob = scope.launch {
                            delay(retryBaseMs * failures)
                            mutex.withLock {
                                if (!running && streams + others > 0) startLocked()
                                publishLocked()
                            }
                        }
                    }
                    publishLocked()
                }
            }
        }
    }

    private fun startThermalWatchLocked() {
        thermalJob?.cancel()
        thermalJob = scope.launch {
            while (isActive) {
                delay(thermalCheckMs)
                val temp = temperatureC() ?: continue
                // Act from a separate coroutine: stopping the driver cancels this watch job.
                when {
                    temp >= stopAtC -> scope.launch {
                        mutex.withLock {
                            if (running) {
                                stopDriverLocked()
                                error = "too_hot"
                                publishLocked()
                            }
                        }
                    }
                    temp >= throttleAtC -> scope.launch {
                        mutex.withLock {
                            if (running && activeProfile != CameraProfile.LOW) {
                                stopDriverLocked()
                                startLocked()
                                publishLocked()
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- Status ---------------------------------------------------------------------------------

    private fun publishLocked() {
        val s = computeStatus()
        if (s != _status.value) {
            _status.value = s
            bus?.publish("camera.state", DogwatchJson.encodeToJsonElement(CameraStatus.serializer(), s))
        }
    }

    private fun computeStatus(): CameraStatus {
        val unavailable = if (running) null else driver.unavailableReason()
        val caps = if (unavailable == "no-permission") CameraCapabilities(emptyList(), emptySet()) else driver.capabilities()
        val state = when {
            unavailable != null -> "unavailable"
            running && gotFrame -> "on"
            running -> "starting"
            error != null -> "error"
            else -> "off"
        }
        return CameraStatus(
            state = state,
            viewers = streams,
            lens = lens,
            profile = profile.id,
            throttled = activeProfile != null && activeProfile != profile,
            torch = torch,
            rotation = rotations[lens] ?: 0,
            lenses = caps.lenses,
            torchAvailable = lens in caps.torchLenses,
            error = unavailable ?: error,
        )
    }

    private companion object {
        const val KEY_LENS = "camera.lens"
        const val KEY_PROFILE = "camera.profile"
        const val KEY_ROTATION = "camera.rotation"
        const val MAX_RETRIES = 5
    }
}
