package io.codemyriad.zirmeto.recording

import android.util.Log
import androidx.annotation.VisibleForTesting
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.RecordingPolicy
import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.data.notes.NoteTitles
import io.codemyriad.zirmeto.engine.capture.MicrophoneCapture
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.components.WaveformLevels.Companion.BARS
import io.codemyriad.zirmeto.ui.components.WaveformLevels.Companion.BAR_MS
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The one recording of the process (architecture 5.8): the [MicrophoneCapture], [state], [levels] and the 1 s policy
 * loop. Every change runs on [Parts.dispatcher], a single thread, so `capture.stop()` and the row writes never run
 * on the main thread; the public calls only post work there and return at once.
 *
 * - [start] is called from the visible Recording screen (the Android 14 rule for a microphone service): it creates
 *   the LIVE_CAPTURE row, starts `RecordingService` and waits until it is in the foreground, then starts the capture,
 *   the wake lock (renewed each minute) and the policy loop. A failed start removes the row and its directory
 *   (CouldNotStart).
 * - Title edits are written to the row 500 ms after the last change; [finish] writes the final value.
 * - A recording has no time limit. The policy loop stops it only when the free space falls below the floor, or when
 *   an AAC file reaches its size limit (`RecordingPolicy`); the stop saves the audio first.
 * - [finish] stops the capture, makes the row PLAIN, hands the note to processing when transcription follows (with
 *   consent; never after a storage or file-limit stop or a microphone failure), then ends with
 *   [RecordingState.Ended].
 * - Another app that silences the capture pauses it (OTHER_APP); it stays paused until the user resumes.
 */
@Suppress("TooManyFunctions") // the recording API of architecture 5.8 plus one helper per step of start and finish
class RecordingController(private val parts: Parts) {
    /** What the controller is built from; `AppGraph` passes the app's implementations, tests pass fakes. */
    @Suppress("LongParameterList") // one seam per collaborator of architecture 5.8
    class Parts(
        val scope: CoroutineScope,
        /** A single thread: every change of the recording runs on it. */
        val dispatcher: CoroutineDispatcher,
        /** Waits for the startup work (`AppGraph.ready`). */
        val ready: suspend () -> Unit,
        val notes: suspend () -> RecordingNotes,
        val capture: CaptureSource,
        val platform: RecordingPlatform,
        val handoff: TranscriptionHandoff,
        val consent: RecordingConsent,
        /** The default title for a recording created at the given wall-clock time ("Voice note 8 Oct, 08:14"). */
        val defaultTitle: (Long) -> String,
        val clock: () -> Long = System::currentTimeMillis,
        val timing: Timing = Timing(),
        val transcribeRightAway: suspend () -> Boolean = { true },
        val onPreemptPrecompute: () -> Unit = {},
        val freezeStyle: suspend (String) -> Unit = {},
        val onStopping: suspend () -> Unit = {},
        val onUserStop: (noteId: String) -> Unit = {},
    )

    /** The intervals of architecture 5.8; tests shorten [tickMs]. */
    data class Timing(
        val tickMs: Long = 1_000,
        val titleDebounceMs: Long = 500,
        val levelSampleMs: Long = WaveformLevels.SAMPLE_MS,
        val serviceWaitMs: Long = 10_000,
        /** How often the policy loop renews the wake lock, in loop time (a paused recording also counts). */
        val wakeLockRenewMs: Long = 60_000,
        /** How long a silence must last before it pauses the recording; a "not silenced" in that time cancels it. */
        val silenceConfirmMs: Long = 250,
    )

    private val timing = parts.timing
    private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Idle)
    private val mutableTitleSaveFailed = MutableStateFlow<TitleSaveFailure?>(null)
    private val mutableFailedFinalizations = MutableStateFlow<Map<String, RecordingOutcome.SaveFailed>>(emptyMap())
    private val active = MutableStateFlow<String?>(null)
    private val service = MutableStateFlow(Service.IDLE)

    /** Serialises start and end: a Finish during the start waits for it. */
    private val operations = Mutex()

    /** Serialises finalisation retries independently of [operations] so retries never block or overwrite [start]. */
    private val finalizeMutex = Mutex()
    private val pendingFinalizations = ConcurrentHashMap<String, PendingFinalization>()

    // Touched only on parts.dispatcher, except the capture, which the level sampler reads.
    @Volatile private var capture: MicrophoneCapture? = null
    private var policy: Job? = null

    /** Loop time since the last renewal of the wake lock. */
    private var sinceWakeLockMs = 0L
    private var titleWrite: Job? = null
    private var silence: SilenceWatch? = null

    /** The OTHER_APP pause that waits for [Timing.silenceConfirmMs]; a "not silenced" report cancels it. */
    private var silenceCheck: Job? = null
    private var fallbackTitle = ""
    private var lastStoredTitle = ""

    val state: StateFlow<RecordingState> = mutableState.asStateFlow()

    /** A final rename whose automatic retries were exhausted, surfaced for UI retry/dismissal. */
    val titleSaveFailed: StateFlow<TitleSaveFailure?> = mutableTitleSaveFailed.asStateFlow()

    /** Recordings whose finalisation failed; survives navigation and new captures until retry succeeds. */
    val failedFinalizations: StateFlow<Map<String, RecordingOutcome.SaveFailed>> =
        mutableFailedFinalizations.asStateFlow()

    /** The note that records now; the startup work leaves it alone (`AppGraph.bindActiveRecording`). */
    val activeNoteId: StateFlow<String?> = active.asStateFlow()

    /**
     * The waveform: [BARS] values in 0..1 for the last 7 s, 125 ms each ([BAR_MS]), each the maximum of the 100 ms
     * amplitude samples in it. The newest is last. Each value also has the captured time of its newest sample, so the
     * UI can scroll the bars between two samples. Bars follow the captured time, so they freeze while paused. The
     * sampler runs only while somebody collects.
     */
    val levels: StateFlow<WaveformLevels> = flow {
        while (true) {
            levelSampler.sample(capture)?.let { emit(it) }
            delay(timing.levelSampleMs)
        }
    }.distinctUntilChanged().stateIn(
        parts.scope,
        SharingStarted.WhileSubscribed(),
        WaveformLevels(List(BARS) { 0f }.toImmutableList()),
    )

    // The waveform's bars, kept across subscriptions; only the one sampler of [levels] touches them.
    private val levelSampler = RecordingLevelSampler()

    /** The captured time now (the notification's chronometer); 0 without a capture. */
    val elapsedNowMs: Long get() = capture?.elapsedMs ?: 0L

    /** D116 (D-1290): marks a moment at the current recording timestamp while actively recording or paused. */
    fun markMoment() {
        val current = mutableState.value as? RecordingState.Active ?: return
        val atMs = (capture?.elapsedMs ?: current.elapsedMs).coerceAtLeast(0L)
        parts.scope.launch(parts.dispatcher) {
            parts.notes().markMoment(current.noteId, atMs)
        }
    }

    // Actions. ----------------------------------------------------------------------------------------------------

    /** Starts a recording titled [title] (blank: the default). False when one is already in progress. */
    fun start(title: String): Boolean {
        while (true) {
            val current = mutableState.value
            if (current.inProgress) return false
            if (mutableState.compareAndSet(current, RecordingState.Starting(title))) break
        }
        mutableTitleSaveFailed.value = null
        work { operations.withLock { begin(title) } }
        return true
    }

    /**
     * Updates the title when the controller owns the capture (and matches [expectedNoteId] if supplied). Returns
     * `true` if the controller accepted the edit, or `false` if capture already ended or belongs to another note so
     * callers can fall back to repository rename.
     */
    fun setTitle(title: String, expectedNoteId: String? = null): Boolean {
        var accepted = false
        var schedule = false
        mutableState.update { current ->
            val updated = updatedTitleState(current, title, expectedNoteId)
            accepted = updated != null
            schedule = updated is RecordingState.Active
            updated ?: current
        }
        if (schedule) work { scheduleTitle() }
        return accepted
    }

    fun pause() = controlCapture { mic ->
        if (!mic.paused) mic.togglePause()
        update { it.copy(pause = RecordingPause.USER, elapsedMs = mic.elapsedMs) }
    }

    fun resume() = controlCapture { mic ->
        if (mic.paused) mic.togglePause()
        update { it.copy(pause = null) }
        silence?.resumed()
    }

    /** Checks both before posting and on the recorder thread; stale actions cannot reach another capture. */
    private fun controlCapture(action: (MicrophoneCapture) -> Unit) {
        val noteId = (mutableState.value as? RecordingState.Active)?.noteId ?: return
        work {
            if ((mutableState.value as? RecordingState.Active)?.noteId == noteId) capture?.let(action)
        }
    }

    /**
     * Retries finalising [noteId] after [RecordingNotes.finish] threw, moving the row out of LIVE_CAPTURE without
     * touching [state] or interfering with any concurrent recording. Returns the post-save action on success, or null
     * if finalisation failed again or was not pending.
     */
    suspend fun retryFinalize(noteId: String): AfterFinish? = withContext(parts.dispatcher) {
        finalizeMutex.withLock {
            val pending = pendingFinalizations[noteId] ?: return@withLock null
            runRetryFinalize(pending)
        }
    }

    private suspend fun runRetryFinalize(pending: PendingFinalization): AfterFinish? {
        val notes = parts.notes()
        var finished = false
        guarded("retry saving the recording") {
            notes.finish(pending.noteId, pending.elapsedMs)
            finished = true
        }
        if (!finished) return null
        val targetClean = NoteTitles.clean(pending.title) ?: pending.fallbackTitle
        if (targetClean != pending.expectedTitle) {
            guarded("save the final title") {
                notes.renameIfUnchanged(pending.noteId, pending.expectedTitle, targetClean)
            }
        }
        pendingFinalizations.remove(pending.noteId)
        mutableFailedFinalizations.update { it - pending.noteId }
        return if (pending.transcribe) next(pending.noteId, pending.elapsedMs) else AfterFinish.AUDIO_ONLY
    }

    /** Finish acknowledges Saving before dispatch; the recorder still stops and saves off the main thread. */
    fun finish(title: String? = null) {
        if (mutableState.value is RecordingState.Starting) {
            work { operations.withLock { end(Stop.USER, title) } }
            return
        }
        val saving = acknowledgeStop(title, user = true) ?: return
        work { operations.withLock { end(Stop.USER, null, saving.noteId) } }
    }

    /** Publishes the same saving transition for automatic stops, without changing their queued outcome. */
    private fun automaticStop(stop: Stop, noteId: String) {
        val starting = mutableState.value is RecordingState.Starting
        if (acknowledgeStop(null, noteId) != null || starting) {
            work { operations.withLock { end(stop, null, noteId) } }
        }
    }

    private fun acknowledgeStop(title: String?, expectedNoteId: String? = null, user: Boolean = false): RecordingState.Finishing? {
        while (true) {
            val current = mutableState.value
            val saving = when (current) {
                is RecordingState.Active -> RecordingState.Finishing(
                    current.noteId, title ?: current.title, current.elapsedMs, titleFinal = user,
                )
                is RecordingState.Finishing -> when {
                    !user -> current
                    current.titleFinal -> null
                    else -> current.copy(title = title ?: current.title, titleFinal = true)
                }
                else -> null
            }?.takeIf { expectedNoteId == null || it.noteId == expectedNoteId } ?: return null
            if (mutableState.compareAndSet(current, saving)) return saving
        }
    }

    /** The UI has handled [RecordingState.Ended]. */
    fun dismissEnded() {
        mutableState.update { if (it is RecordingState.Ended) RecordingState.Idle else it }
    }

    /** Retries a failed final rename for [noteId] conditionally against its last known stored title. */
    fun retryFailedTitle(noteId: String) {
        val failure = mutableTitleSaveFailed.value?.takeIf { it.noteId == noteId } ?: return
        mutableTitleSaveFailed.compareAndSet(failure, null)
        work {
            var succeeded = false
            guarded("retry failed recording title") {
                val clean = NoteTitles.clean(failure.title) ?: fallbackTitle
                parts.notes().renameIfUnchanged(failure.noteId, failure.expectedTitle, clean)
                succeeded = true
            }
            if (!succeeded) mutableTitleSaveFailed.value = failure
        }
    }

    /** Dismisses a surfaced final-title failure for [noteId] (or any note when null). */
    fun dismissTitleSaveFailed(noteId: String? = null) {
        mutableTitleSaveFailed.update { current ->
            if (noteId == null || current?.noteId == noteId) null else current
        }
    }

    /** Set by `RecordingService` right after its `startForeground` returned. */
    fun onServiceForeground() {
        service.value = Service.FOREGROUND
    }

    /** `RecordingService` could not enter the foreground: the start fails (CouldNotStart). */
    fun onServiceRefused() {
        service.value = Service.REFUSED
    }

    /** Returns once the work posted before this call has run (tests). */
    @VisibleForTesting
    internal suspend fun awaitPosted() = withContext(parts.dispatcher) {}

    /** Tests: returns when the pending OTHER_APP pause has paused the recording or was cancelled. */
    internal suspend fun awaitSilenceCheck() {
        withContext(parts.dispatcher) { silenceCheck }?.join()
    }

    // Start. ------------------------------------------------------------------------------------------------------

    @Suppress("TooGenericExceptionCaught") // every failure of the start ends in CouldNotStart and is cleaned up
    private suspend fun begin(title: String) {
        var noteId: String? = null
        try {
            parts.ready()
            val notes = parts.notes()
            val createdAt = parts.clock()
            fallbackTitle = parts.defaultTitle(createdAt)
            val format = parts.capture.format()
            val name = NoteTitles.clean(title)
            lastStoredTitle = name ?: fallbackTitle
            val id = if (name == null || name == fallbackTitle) {
                notes.create(fallbackTitle, createdAt, format)
            } else {
                notes.createNamed(name, createdAt, format)
            }
            noteId = id
            mutableState.update { state ->
                if (state is RecordingState.Starting) state.copy(noteId = id) else state
            }
            parts.freezeStyle(id)
            active.value = id
            enterForeground()
            val mic = parts.capture.start(File(notes.directory(id), "capture.${format.extension}")) {
                automaticStop(Stop.MICROPHONE, id)
            }
            capture = mic
            parts.platform.acquireWakeLock()
            sinceWakeLockMs = 0L
            silence = parts.platform.watchSilence(mic) { silenced ->
                work { if (capture === mic) onSilence(silenced) }
            }
            val usable = parts.platform.usableBytes(notes.directory(id))
            val initialSpace = space(mic, format, usable, format.nominalBytesPerSecond)
            var activeTitle = title
            mutableState.update { current ->
                val latest = (current as? RecordingState.Starting)?.title ?: title
                activeTitle = latest
                RecordingState.Active(
                    noteId = id,
                    title = latest,
                    defaultTitle = fallbackTitle,
                    format = format,
                    sampleRateHz = format.sampleRateHz,
                    elapsedMs = mic.elapsedMs,
                    pause = null,
                    space = initialSpace,
                    warning = null,
                )
            }
            if (activeTitle != title) scheduleTitle()
            policy = parts.scope.launch(parts.dispatcher) { policyLoop(id) }
        } catch (error: CancellationException) {
            // The application scope ends (tests only): recovery repairs the row at the next start.
            capture?.release()
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "The recording could not start", error)
            couldNotStart(noteId)
        }
    }

    /** Starts `RecordingService` and waits until it is in the foreground; throws when Android refused it. */
    private suspend fun enterForeground() {
        service.value = Service.WAITING
        check(parts.platform.startService()) { "Android refused to start the recording service" }
        val status = withTimeoutOrNull(timing.serviceWaitMs) { service.first { it != Service.WAITING } }
        check(status == Service.FOREGROUND) { "The recording service did not enter the foreground" }
    }

    @Suppress("TooGenericExceptionCaught") // cleanup is best effort; recovery repairs what is left
    private suspend fun couldNotStart(noteId: String?) {
        silence?.close()
        silence = null
        silenceCheck?.cancel()
        silenceCheck = null
        capture?.release()
        capture = null
        parts.platform.releaseWakeLock()
        if (noteId != null) {
            try {
                parts.notes().discard(noteId)
            } catch (error: Exception) {
                Log.w(TAG, "The row of a failed start stays for recovery", error)
            }
        }
        active.value = null
        service.value = Service.IDLE
        mutableState.value = RecordingState.Ended(null, RecordingOutcome.CouldNotStart)
    }

    // While recording. ----------------------------------------------------------------------------------------------

    private suspend fun policyLoop(noteId: String) {
        while (true) {
            delay(timing.tickMs)
            val stop = tick() ?: continue
            // A new coroutine: end() cancels this loop.
            automaticStop(stop, noteId)
            return
        }
    }

    /**
     * One policy decision (`RecordingPolicy`); returns the stop it asks for. Each minute it also renews the wake lock,
     * because a recording has no end that the lock could wait for.
     */
    private fun tick(): Stop? {
        val mic = capture
        val current = mutableState.value as? RecordingState.Active
        if (mic == null || current == null) return null
        val elapsedMs = mic.elapsedMs
        renewWakeLock()
        val usable = parts.platform.usableBytes(mic.file.parentFile ?: mic.file)
        val rate = bytesPerSecond(mic, current.format, elapsedMs)
        val decision = RecordingPolicy.decide(usable, rate, mic.file.length(), maxFileBytes(current.format))
        val warning = when (decision) {
            is RecordingPolicy.Decision.StorageLow -> RecordingWarning.StorageLow(decision.minutes)
            is RecordingPolicy.Decision.FileLimitNear -> RecordingWarning.FileLimitNear(decision.minutes)
            else -> null
        }
        update { it.copy(elapsedMs = elapsedMs, space = space(mic, current.format, usable, rate), warning = warning) }
        return when (decision) {
            RecordingPolicy.Decision.StopForSpace -> Stop.SPACE
            RecordingPolicy.Decision.StopAtFileLimit -> Stop.FILE_LIMIT
            else -> null
        }
    }

    /** Counts loop time, not captured time: a long pause must not let the lock expire. */
    private fun renewWakeLock() {
        sinceWakeLockMs += timing.tickMs
        if (sinceWakeLockMs < timing.wakeLockRenewMs) return
        sinceWakeLockMs = 0L
        parts.platform.acquireWakeLock()
    }

    /** The hint's estimate: the free space, or the room left in an AAC file when that is smaller. */
    private fun space(mic: MicrophoneCapture, format: CaptureFormat, usable: Long, rate: Long): RecordingSpace =
        RecordingSpace.of(usable, rate, maxFileBytes(format) - mic.file.length())

    private fun maxFileBytes(format: CaptureFormat): Long =
        if (format == CaptureFormat.M4A) RecordingPolicy.AAC_MAX_FILE_BYTES else Long.MAX_VALUE

    /** The nominal rate of [format], or the measured growth of the file once it has recorded for 10 s. */
    private fun bytesPerSecond(mic: MicrophoneCapture, format: CaptureFormat, elapsedMs: Long): Long {
        if (elapsedMs < MEASURE_AFTER_MS) return format.nominalBytesPerSecond
        val measured = mic.file.length() * MS_PER_SECOND / elapsedMs
        return if (measured > 0) measured else format.nominalBytesPerSecond
    }

    /**
     * A silence pauses the recording only when no "not silenced" report withdraws it within
     * [Timing.silenceConfirmMs]. After a call, Android's first configuration of the resumed capture can still say
     * silenced, and an update 1 ms later says it is not (pre-release gate of 0.4.0): that must not pause again. When
     * the other app lets go of a confirmed silence, the recording stays paused until the user resumes (architecture
     * 5.8).
     */
    private fun onSilence(silenced: Boolean) {
        silenceCheck?.cancel()
        silenceCheck = null
        val mic = capture
        if (mutableState.value !is RecordingState.Active) return
        if (!silenced || mic == null || mic.paused) return
        silenceCheck = parts.scope.launch(parts.dispatcher) {
            delay(timing.silenceConfirmMs)
            if (mutableState.value !is RecordingState.Active) return@launch
            if (capture !== mic || mic.paused) return@launch
            mic.togglePause()
            update { it.copy(pause = RecordingPause.OTHER_APP, elapsedMs = mic.elapsedMs) }
        }
    }

    private fun scheduleTitle() {
        val noteId = (mutableState.value as? RecordingState.Active)?.noteId ?: return
        titleWrite?.cancel()
        titleWrite = parts.scope.launch(parts.dispatcher) {
            delay(timing.titleDebounceMs)
            val typed = (mutableState.value as? RecordingState.Active)?.title ?: return@launch
            val name = NoteTitles.clean(typed) ?: return@launch
            guarded("write the title") {
                if (name == fallbackTitle) {
                    parts.notes().defaultName(noteId, name)
                } else {
                    parts.notes().rename(noteId, name)
                }
                lastStoredTitle = name
            }
        }
    }

    // End. --------------------------------------------------------------------------------------------------------

    private suspend fun end(stop: Stop, title: String?, expectedNoteId: String? = null) {
        val mic = capture ?: return
        val current = claimStop(mic, title, expectedNoteId) ?: return
        val typed = current.title
        // Claim both the capture and the title before any suspension. Other controls cannot touch the stopping mic.
        capture = null
        var stopEntered = false
        var cleanedUp = false
        var kept: String? = current.noteId
        var persistedTitle: String? = null
        var savedNotes: RecordingNotes? = null
        var outcome = initialOutcome(stop)
        try {
            if (stop == Stop.USER) parts.onUserStop(current.noteId)
            cancelActiveMonitors()
            parts.onPreemptPrecompute()
            val notes = parts.notes()
            savedNotes = notes
            stopEntered = true
            val file = stopCapture(mic)
            guarded("stop recording precomputation") { parts.onStopping() }
            if (file == null) {
                guarded("discard an empty recording") { notes.discard(current.noteId) }
                kept = null
                outcome = RecordingOutcome.MicrophoneFailed
            } else {
                val saved = saveRecording(notes, current.noteId, typed, mic.elapsedMs)
                persistedTitle = saved.persistedTitle
                if (!saved.finished) {
                    kept = null
                    outcome = recordSaveFailure(
                        current.noteId,
                        mic.elapsedMs,
                        outcome is RecordingOutcome.Saved,
                        typed,
                        persistedTitle,
                    )
                } else if (outcome is RecordingOutcome.Saved) {
                    outcome = outcome.copy(next = next(current.noteId, mic.elapsedMs))
                }
            }
            releaseEndingResources()
            cleanedUp = true
            val ended = RecordingState.Ended(kept, outcome, failedNoteId = current.noteId)
            transitionToEnded(savedNotes, current.noteId, persistedTitle, kept != null, ended)
        } finally {
            // If title cancellation failed before stop(), this owner must still release the capture it claimed.
            if (!stopEntered) guarded("release the recording") { mic.release() }
            if (!cleanedUp) releaseEndingResources()
            val state = mutableState.value
            if (state is RecordingState.Finishing && state.noteId == current.noteId) {
                mutableState.compareAndSet(state, RecordingState.Ended(kept, outcome, failedNoteId = current.noteId))
            }
        }
    }

    private suspend fun cancelActiveMonitors() {
        policy?.cancel()
        policy = null
        titleWrite?.cancelAndJoin()
        titleWrite = null
        silence?.close()
        silence = null
        silenceCheck?.cancel()
        silenceCheck = null
    }

    private fun recordSaveFailure(
        noteId: String,
        elapsedMs: Long,
        transcribe: Boolean,
        typed: String,
        persistedTitle: String?,
    ): RecordingOutcome.SaveFailed {
        val latestTitle = latestFinishingTitle(noteId, typed)
        val expectedClean = persistedTitle?.let { NoteTitles.clean(it) ?: fallbackTitle }
            ?: lastStoredTitle.ifEmpty { fallbackTitle }
        val outcome = RecordingOutcome.SaveFailed(elapsedMs, transcribe)
        pendingFinalizations[noteId] = PendingFinalization(
            noteId = noteId,
            elapsedMs = elapsedMs,
            transcribe = transcribe,
            title = latestTitle,
            expectedTitle = expectedClean,
            fallbackTitle = fallbackTitle,
        )
        mutableFailedFinalizations.update { it + (noteId to outcome) }
        return outcome
    }

    private fun releaseEndingResources() {
        parts.platform.releaseWakeLock()
        active.value = null
        service.value = Service.IDLE
    }

    private suspend fun saveRecording(
        notes: RecordingNotes,
        noteId: String,
        typed: String,
        elapsedMs: Long,
    ): SaveResult {
        var persisted = tryPersistFinalTitle(notes, noteId, typed)
        var finished = false
        guarded("save the recording") {
            notes.finish(noteId, elapsedMs)
            finished = true
        }
        if (finished) {
            val afterFinish = latestFinishingTitle(noteId, persisted ?: typed)
            if (afterFinish != persisted) {
                tryPersistFinalTitle(notes, noteId, afterFinish)?.let { persisted = it }
            }
        }
        return SaveResult(persisted, finished)
    }

    private suspend fun transitionToEnded(
        notes: RecordingNotes?,
        noteId: String,
        initialPersisted: String?,
        keepRow: Boolean,
        ended: RecordingState.Ended,
    ) {
        var persisted = initialPersisted
        var failures = 0
        var done = false
        while (!done) {
            val state = mutableState.value
            val finishing = (state as? RecordingState.Finishing)?.takeIf { it.noteId == noteId }
            val hasPending = finishing != null && finishing.title != persisted
            val retryable = hasPending && failures < FINAL_TITLE_ATTEMPTS
            if (finishing == null) {
                done = true
            } else if (notes != null && keepRow && retryable) {
                val saved = tryPersistFinalTitle(notes, noteId, finishing.title)
                if (saved != null) {
                    persisted = saved
                    failures = 0
                } else {
                    failures++
                }
            } else if (mutableState.compareAndSet(state, ended)) {
                if (notes != null && keepRow && hasPending) {
                    scheduleFinalTitleRetry(notes, noteId, finishing.title, persisted)
                }
                done = true
            }
        }
    }

    private suspend fun tryPersistFinalTitle(notes: RecordingNotes, noteId: String, target: String): String? {
        var written: String? = null
        guarded("save the final title") {
            written = persistLatestTitle(notes, noteId, target)
        }
        return written
    }

    private fun scheduleFinalTitleRetry(
        notes: RecordingNotes,
        noteId: String,
        pendingTitle: String,
        expectedTitle: String?,
    ) {
        val expectedClean = expectedTitle?.let { NoteTitles.clean(it) ?: fallbackTitle }
            ?: lastStoredTitle.ifEmpty { fallbackTitle }
        val targetClean = NoteTitles.clean(pendingTitle) ?: fallbackTitle
        parts.scope.launch(parts.dispatcher) {
            delay(timing.titleDebounceMs)
            var succeeded = false
            guarded("retry saving the final title") {
                notes.renameIfUnchanged(noteId, expectedClean, targetClean)
                succeeded = true
            }
            if (!succeeded) {
                mutableTitleSaveFailed.value = TitleSaveFailure(noteId, targetClean, expectedClean)
            }
        }
    }

    private suspend fun writeTitle(notes: RecordingNotes, noteId: String, rawTitle: String) {
        val name = NoteTitles.clean(rawTitle)
        if (name == null || name == fallbackTitle) {
            notes.defaultName(noteId, fallbackTitle)
            lastStoredTitle = fallbackTitle
        } else {
            notes.rename(noteId, name)
            lastStoredTitle = name
        }
    }

    private fun latestFinishingTitle(noteId: String, fallback: String): String =
        (mutableState.value as? RecordingState.Finishing)?.takeIf { it.noteId == noteId }?.title ?: fallback

    private suspend fun persistLatestTitle(notes: RecordingNotes, noteId: String, initial: String): String {
        var written: String? = null
        while (true) {
            val latest = latestFinishingTitle(noteId, initial)
            if (written != null && latest == written) return written
            writeTitle(notes, noteId, latest)
            written = latest
        }
    }

    private fun claimStop(mic: MicrophoneCapture, title: String?, expectedNoteId: String?): RecordingState.Finishing? {
        while (true) {
            val state = mutableState.value
            val current = when (state) {
                is RecordingState.Active -> RecordingState.Finishing(state.noteId, state.title, state.elapsedMs)
                is RecordingState.Finishing -> state
                else -> null
            }?.takeIf { expectedNoteId == null || it.noteId == expectedNoteId } ?: return null
            val typed = if (current.titleFinal) current.title else title ?: current.title
            val claimed = current.copy(title = typed, elapsedMs = mic.elapsedMs, titleFinal = true)
            if (mutableState.compareAndSet(state, claimed)) return claimed
        }
    }

    /**
     * After a saved recording: the hand-off with consent, else the consent question or Audio only. A recording longer
     * than one transcription takes ([Limits.MAX_TRANSCRIBE_MS]) stays Audio only, and the Note screen tells why.
     */
    private suspend fun next(noteId: String, durationMs: Long): AfterFinish {
        var next = AfterFinish.AUDIO_ONLY
        if (durationMs > Limits.MAX_TRANSCRIBE_MS) return next
        guarded("hand the recording to processing") {
            if (!parts.transcribeRightAway()) return@guarded
            next = when {
                parts.consent.consented() ->
                    if (parts.handoff.handOff(noteId)) AfterFinish.TRANSCRIBE else AfterFinish.AUDIO_ONLY
                parts.consent.declined() -> AfterFinish.AUDIO_ONLY
                else -> AfterFinish.ASK_CONSENT
            }
        }
        return next
    }

    // Helpers. ----------------------------------------------------------------------------------------------------

    private fun work(block: suspend () -> Unit) {
        parts.scope.launch(parts.dispatcher) { block() }
    }

    private fun update(change: (RecordingState.Active) -> RecordingState.Active) {
        mutableState.update { current -> if (current is RecordingState.Active) change(current) else current }
    }

    companion object {
        /** How long the wake lock lasts without a renewal; the policy loop renews it each [Timing.wakeLockRenewMs]. */
        const val WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
    }
}

private const val TAG = "RecordingController"
private const val FINAL_TITLE_ATTEMPTS = 2
private const val MAX_AMPLITUDE = 32_767
private const val MEASURE_AFTER_MS = 10_000L
private const val MS_PER_SECOND = 1_000L

private enum class Stop { USER, SPACE, FILE_LIMIT, MICROPHONE }

private enum class Service { IDLE, WAITING, FOREGROUND, REFUSED }

private data class SaveResult(val persistedTitle: String?, val finished: Boolean)

private data class PendingFinalization(
    val noteId: String,
    val elapsedMs: Long,
    val transcribe: Boolean,
    val title: String,
    val expectedTitle: String,
    val fallbackTitle: String,
)

private fun initialOutcome(stop: Stop): RecordingOutcome = when (stop) {
    Stop.SPACE -> RecordingOutcome.StoppedForSpace
    Stop.FILE_LIMIT -> RecordingOutcome.StoppedAtFileLimit
    Stop.MICROPHONE -> RecordingOutcome.MicrophoneFailed
    Stop.USER -> RecordingOutcome.Saved(AfterFinish.AUDIO_ONLY)
}

private fun updatedTitleState(
    current: RecordingState,
    title: String,
    expectedNoteId: String?,
): RecordingState? = when (current) {
    is RecordingState.Starting ->
        if (expectedNoteId == null || current.noteId == expectedNoteId) current.copy(title = title) else null
    is RecordingState.Active ->
        if (expectedNoteId == null || current.noteId == expectedNoteId) current.copy(title = title) else null
    is RecordingState.Finishing ->
        if (expectedNoteId == null || current.noteId == expectedNoteId) {
            current.copy(title = title, titleFinal = true)
        } else {
            null
        }
    else -> null
}

/** Stops [mic] and returns its file, or null when nothing was captured. */
@Suppress("TooGenericExceptionCaught") // whatever the capture throws, the audio written so far is kept
private suspend fun stopCapture(mic: MicrophoneCapture): File? {
    val file = try {
        mic.stop()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "The capture did not stop cleanly; the audio so far is kept", error)
        mic.file
    }
    return file.takeIf { it.isFile && it.length() > 0 }
}

@Suppress("TooGenericExceptionCaught") // best effort: logged, and recovery repairs the row at the next start
private suspend fun guarded(what: String, block: suspend () -> Unit) {
    try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "Could not $what", error)
    }
}

/** One 100 ms amplitude sample into the bar of its captured time, with that time; null without a capture. */
private class RecordingLevelSampler {
    private val bars = FloatArray(BARS)
    private var barSource: MicrophoneCapture? = null
    private var lastBar = 0L

    fun sample(mic: MicrophoneCapture?): WaveformLevels? {
        if (mic == null) return null
        val capturedMs = mic.elapsedMs
        val bar = capturedMs / BAR_MS
        if (mic !== barSource) {
            bars.fill(0f)
            barSource = mic
            lastBar = bar
        }
        val shift = (bar - lastBar).coerceIn(0, BARS.toLong()).toInt()
        if (shift > 0) {
            System.arraycopy(bars, shift, bars, 0, BARS - shift)
            bars.fill(0f, BARS - shift, BARS)
            lastBar = bar
        }
        val level = mic.amplitude.coerceIn(0, MAX_AMPLITUDE) / MAX_AMPLITUDE.toFloat()
        bars[BARS - 1] = maxOf(bars[BARS - 1], level)
        return WaveformLevels(bars.asList().toImmutableList(), capturedMs)
    }
}
