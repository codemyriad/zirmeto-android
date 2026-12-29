package io.codemyriad.zirmeto.processing

import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.models.ParakeetSuggestion
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.engine.job.PrecomputeStopReason
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates recording-time head-start precomputation lifecycle (D-1124 / `contract/HEAD-START-TRANSCRIPTION.md`).
 *
 * Starts at most one background-priority precompute follower when:
 * - recording is [RecordingState.Active] with [CaptureFormat.OPUS] (never API 26-28 AAC) and unpaused,
 * - [TranscriptionMode] evaluates `spawnWorkerDuringRecording == true`,
 * - when [SpeechModel.PARAKEET] is active via the default mode (`fellBackToDefault == true`), the device has at least
 *   [ParakeetSuggestion.MIN_TOTAL_BYTES] (6 GB) total RAM (D-1126 qualification gate; explicit
 *   `transcribeWhileRecording` overrides still run),
 * - the app is visible (per [ForegroundPolicy]),
 * - device thermal status is below `THERMAL_STATUS_SEVERE`,
 * - cached resource pressure is clear and any post-yield cooldown has elapsed,
 * - no foreground saved-audio job or manual preemption is active.
 *
 * Yields immediately on pause, backgrounding, thermal throttling, OOM/low memory, resource constraint, model switch,
 * preemption, or recording Stop without ever disturbing `OpusCapture`.
 *
 * `OUT_OF_MEMORY` ends precomputation for the rest of the recording. `LOW_MEMORY` only pauses it: each such stop in
 * one recording doubles the cooldown, up to a bound, and the retry then waits until [Parts.memoryRecovered]. After the
 * first one, a yield to the resource guard or to the worker's own sampler counts too: both see pressure before the OS.
 */
class RecordingPrecomputeController(
    private val parts: Parts,
) {
    /** Collaborators and observable gates driving recording-time precomputation. */
    @Suppress("LongParameterList") // One seam per observable lifecycle gate.
    class Parts(
        val scope: CoroutineScope,
        val recordingState: StateFlow<RecordingState>,
        val transcriptionMode: Flow<TranscriptionMode.ParseResult>,
        val visible: StateFlow<Boolean>,
        val throttled: StateFlow<Boolean>,
        val foregroundBusy: StateFlow<Boolean>,
        val speechModel: Flow<SpeechModel?>,
        val deviceTotalRamBytes: () -> Long = { ParakeetSuggestion.MIN_TOTAL_BYTES },
        val resourceConstrained: StateFlow<Boolean> = MutableStateFlow(false),
        val resourceBackoffCooldownMs: Long = DEFAULT_RESOURCE_COOLDOWN_MS,
        /** Fresh check of the resource guard's higher resume threshold; read only after a low-memory cooldown. */
        val memoryRecovered: () -> Boolean,
        val onRecordingEnded: () -> Unit = {},
        val runPrecompute: suspend (noteId: String, shouldContinue: () -> Boolean) -> PrecomputeStopReason,
    )

    private data class Snapshot(
        val recording: RecordingState,
        val mode: TranscriptionMode.ParseResult,
        val visible: Boolean,
        val throttled: Boolean,
        val foregroundBusy: Boolean,
        val speechModel: SpeechModel?,
        val resourceConstrained: Boolean,
        val cooldownActive: Boolean,
    )

    private val lock = Mutex()
    private val cooldownLock = Any()
    private val allowed = AtomicBoolean(false)
    private val cooldownActive = MutableStateFlow(false)
    private var worker: Job? = null
    private var cooldownJob: Job? = null
    private var activeNoteId: String? = null
    private var activeSpeechModel: SpeechModel? = null

    @Volatile private var suppressedNoteId: String? = null

    @Volatile private var failedCohereNoteId: String? = null

    @Volatile private var cooldownNoteId: String? = null

    /** Memory stops of the recording [cooldownNoteId], from its first `LOW_MEMORY` on; written under [cooldownLock]. */
    @Volatile private var lowMemoryStops = 0

    private val watcher: Job = parts.scope.launch {
        val inputs = combine(
            parts.recordingState,
            parts.transcriptionMode,
            parts.visible,
            parts.throttled,
            parts.foregroundBusy,
        ) { r, m, v, t, f ->
            Snapshot(r, m, v, t, f, speechModel = null, resourceConstrained = false, cooldownActive = false)
        }
        combine(
            inputs,
            parts.speechModel,
            parts.resourceConstrained,
            cooldownActive,
        ) { snap, model, constrained, cooling ->
            snap.copy(speechModel = model, resourceConstrained = constrained, cooldownActive = cooling)
        }.collect { snap -> reconcile(snap) }
    }

    /** Immediately signals and cancels any running precompute follower (non-blocking). */
    fun preempt() {
        allowed.set(false)
        worker?.cancel(CancellationException("Preempted"))
    }

    /** Signals cancellation and waits until any active precompute follower has released its resources. */
    suspend fun stopAndJoin() {
        allowed.set(false)
        val running = lock.withLock {
            val current = worker
            worker = null
            activeNoteId = null
            activeSpeechModel = null
            current
        }
        running?.cancelAndJoin()
    }

    /** Stops observing and cancels any running precompute follower. */
    fun close() {
        allowed.set(false)
        clearCooldown()
        watcher.cancel()
        worker?.cancel()
    }

    private suspend fun reconcile(snap: Snapshot) {
        val active = snap.recording as? RecordingState.Active
        updateLifecycleState(snap, active)

        val targetNote = active?.noteId
        val wasRunningForTarget = lock.withLock {
            worker?.isActive == true && activeNoteId == targetNote
        }
        if (targetNote != null && snap.resourceConstrained && wasRunningForTarget) {
            startResourceCooldown(targetNote)
        }

        val targetModel = snap.speechModel
        if (!shouldRun(snap) || targetNote == null) {
            stopAndJoin()
            return
        }

        val needsRestart = lock.withLock {
            worker?.isActive != true || activeNoteId != targetNote || activeSpeechModel != targetModel
        }
        if (!needsRestart) return

        stopAndJoin()
        launchWorker(snap, targetNote, targetModel)
    }

    private fun updateLifecycleState(snap: Snapshot, active: RecordingState.Active?) {
        if (active == null) {
            suppressedNoteId = null
            failedCohereNoteId = null
            clearCooldown()
            if (snap.recording is RecordingState.Idle || snap.recording is RecordingState.Ended) {
                parts.onRecordingEnded()
            }
        } else if (cooldownNoteId != null && cooldownNoteId != active.noteId) {
            clearCooldown()
        }
    }

    private suspend fun launchWorker(snap: Snapshot, targetNote: String, targetModel: SpeechModel?) {
        lock.withLock {
            if (!shouldRun(snap)) return@withLock
            allowed.set(true)
            activeNoteId = targetNote
            activeSpeechModel = targetModel
            worker = parts.scope.launch {
                val reason = try {
                    parts.runPrecompute(targetNote) { allowed.get() && !parts.resourceConstrained.value }
                } catch (_: CancellationException) {
                    PrecomputeStopReason.CANCELLED
                }
                // Nobody asked for the stop, so the worker's own sampler did. Closing the model already freed its memory.
                val yieldedByItself = allowed.get() && parts.visible.value && !parts.throttled.value
                val yieldedForMemory = yieldedByItself && lowMemoryStops > 0
                if (reason == PrecomputeStopReason.OUT_OF_MEMORY) {
                    suppressedNoteId = targetNote
                } else if (reason == PrecomputeStopReason.LOW_MEMORY) {
                    startResourceCooldown(targetNote, lowMemory = true)
                } else if (reason == PrecomputeStopReason.DECODE_ERROR && targetModel == SpeechModel.COHERE_NANO) {
                    // Cohere replays from zero. Retrying on every elapsed-time tick repeats the same failing span.
                    failedCohereNoteId = targetNote
                } else if (reason == PrecomputeStopReason.YIELDED && (parts.resourceConstrained.value || yieldedForMemory)) {
                    startResourceCooldown(targetNote)
                }
            }
        }
    }

    /**
     * The first [lowMemory] cooldown replaces a running one, because it must also see memory recover. Later stops of the
     * same recording use the low-memory cooldown too, except for heat, and count once each.
     */
    private fun startResourceCooldown(noteId: String, lowMemory: Boolean = false) {
        if (!lowMemory && parts.resourceBackoffCooldownMs <= 0L) return
        synchronized(cooldownLock) {
            if (cooldownNoteId != noteId) lowMemoryStops = 0
            val afterLowMemory = lowMemoryStops > 0
            val cooling = cooldownNoteId == noteId && cooldownActive.value
            if (cooling && (afterLowMemory || !lowMemory)) return
            val forMemory = lowMemory || (afterLowMemory && !parts.throttled.value)
            val doublings = if (forMemory) minOf(lowMemoryStops++, MAX_LOW_MEMORY_DOUBLINGS) else 0
            cooldownJob?.cancel()
            cooldownNoteId = noteId
            cooldownActive.value = true
            cooldownJob = parts.scope.launch {
                delay(parts.resourceBackoffCooldownMs shl doublings)
                while (forMemory && !parts.memoryRecovered()) delay(RecordingResourceGuard.SAMPLE_INTERVAL_MS)
                synchronized(cooldownLock) {
                    // Cancelled under the same lock when another cooldown replaces this one.
                    if (isActive) cooldownActive.value = false
                }
            }
        }
    }

    private fun clearCooldown() {
        synchronized(cooldownLock) {
            cooldownJob?.cancel()
            cooldownJob = null
            cooldownNoteId = null
            lowMemoryStops = 0
            cooldownActive.value = false
        }
    }

    private fun shouldRun(snap: Snapshot): Boolean {
        val active = snap.recording as? RecordingState.Active
        if (active == null || !isEligible(snap, active)) return false
        val deviceSupportsPrecompute = snap.speechModel != SpeechModel.PARAKEET ||
            !snap.mode.fellBackToDefault ||
            parts.deviceTotalRamBytes() >= ParakeetSuggestion.MIN_TOTAL_BYTES
        val decision = TranscriptionMode.evaluate(
            rawMode = if (snap.mode.fellBackToDefault) null else snap.mode.mode.canonical,
            hasForegroundSavedJob = snap.foregroundBusy,
            manualTranscribeRequested = false,
            platformSupportsPrecompute = active.format == CaptureFormat.OPUS && deviceSupportsPrecompute,
        )
        return decision.spawnWorkerDuringRecording
    }

    private fun isEligible(snap: Snapshot, active: RecordingState.Active): Boolean {
        val inCooldown = cooldownNoteId == active.noteId && (snap.cooldownActive || cooldownActive.value)
        return active.pause == null &&
            suppressedNoteId != active.noteId &&
            (snap.speechModel != SpeechModel.COHERE_NANO || failedCohereNoteId != active.noteId) &&
            snap.visible &&
            !snap.throttled &&
            !snap.resourceConstrained &&
            !inCooldown
    }

    companion object {
        /** Cooldown before restarting precomputation after a resource-guard yield, preventing thrashing. */
        const val DEFAULT_RESOURCE_COOLDOWN_MS: Long = 30_000L

        /** Bounds the low-memory cooldown to 16 times the first one: 8 minutes with the default. */
        private const val MAX_LOW_MEMORY_DOUBLINGS = 4
    }
}
