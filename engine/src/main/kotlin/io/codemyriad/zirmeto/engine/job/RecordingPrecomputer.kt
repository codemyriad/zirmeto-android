package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.ProcessingPaused
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.checkpoint.CheckpointOrigin
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.CommittedPrefix
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.core.speakers.Diarization
import io.codemyriad.zirmeto.core.speakers.VoiceClipCache
import io.codemyriad.zirmeto.engine.cohere.usableGate
import io.codemyriad.zirmeto.engine.decode.CommittedOggOpusDecoder
import io.codemyriad.zirmeto.engine.decode.CommittedPrefixDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Why a recording-time precomputation session stopped. */
enum class PrecomputeStopReason {
    /** Yielded cleanly (pause, backgrounding, thermal throttling, preemption, mode change, or Stop). */
    YIELDED,

    /** Underlying Ogg Opus stream exposed EOS (recording finished). */
    EOS_REACHED,

    /** Skipped because the required speech model was not ready locally (never downloads during recording). */
    MODEL_NOT_READY,

    /** Skipped because low-memory preflight refused inference. */
    LOW_MEMORY,

    /** Stopped cleanly after catching `OutOfMemoryError`. */
    OUT_OF_MEMORY,

    /** Stopped cleanly after container framing corruption or decode error; post-Stop batch decode will handle it. */
    DECODE_ERROR,

    /** Cancelled by coordinator or lifecycle teardown. */
    CANCELLED,
}

/**
 * Recording-time head-start precomputation follower (D-1124 / `contract/HEAD-START-TRANSCRIPTION.md`).
 *
 * Reads ONLY already-flushed, CRC-valid non-EOS Ogg Opus pages from disk via [CommittedPrefixDecoder]
 * (`RandomAccessFile(..., "r")`) at background thread priority under [NativeBudget]. Populates Android's
 * existing `work/checkpoint.json` (with `origin = "precompute"` and `committedPrefix`), `work/words.log`,
 * `work/clips.pcm`, and the segment cache of Whistle (`work/whistle-segments.json`) or Cohere
 * (`work/cohere-segments/`) so post-Stop [TranscriptionJob] resumes seamlessly from the last committed window/segment.
 *
 * Never shares locks, queues, observers, or allocations with `OpusCapture`, never triggers model downloads,
 * and never fails or disturbs recording on any error or OOM.
 */
@Suppress("LongParameterList", "TooManyFunctions") // One explicit seam per collaborator and one helper per step.
class RecordingPrecomputer(
    val noteId: String,
    private val audioFile: File,
    private val speechModel: SpeechModel,
    private val storage: JobStorage,
    private val voices: JobVoices,
    private val models: ModelAccess,
    private val engines: JobEngines,
    private val env: JobEnvironment,
    private val openDecoder: (File, Boolean, Long) -> CommittedPrefixDecoder = { file, included, start ->
        CommittedOggOpusDecoder(file, included, start)
    },
    private val shouldContinue: () -> Boolean = { true },
    private val waitForMoreBytes: suspend () -> Boolean = { false },
    private val onCheckpointed: (Long) -> Unit = {},
    private val cohereReady: () -> Boolean = { false },
    private val inference: () -> RecordingInference = { RecordingInference.DIARIZATION },
    private val autoName: Boolean = true,
    private val onWords: (doneMs: Long, words: List<Word>, labels: Map<String, String>) -> Unit = { _, _, _ -> },
) {
    private val voiceMatcher = RecordingVoiceMatcher(voices, engines.prints) {
        inference() == RecordingInference.NAMING
    }

    /**
     * Runs until [shouldContinue] becomes false, [waitForMoreBytes] returns false, EOS is seen,
     * or a resource/error boundary yields cleanly. Never throws non-fatal errors to the recorder.
     */
    suspend fun run(): PrecomputeStopReason {
        return try {
            preflight() ?: NativeBudget.withBudget { runUnderBudget() }
        } catch (_: OutOfMemoryError) {
            PrecomputeStopReason.OUT_OF_MEMORY
        } catch (_: CancellationException) {
            if (!shouldContinue()) PrecomputeStopReason.YIELDED else PrecomputeStopReason.CANCELLED
        } catch (_: ProcessingPaused) {
            PrecomputeStopReason.YIELDED
        } catch (error: UserFacingException) {
            classifyUserFailure(error)
        } catch (
            @Suppress("TooGenericExceptionCaught") // Precompute is strictly best-effort and must never disturb capture.
            error: Exception,
        ) {
            env.warn("Recording precomputation stopped cleanly", error)
            PrecomputeStopReason.DECODE_ERROR
        }
    }

    private suspend fun preflight(): PrecomputeStopReason? {
        val modelReady = if (shouldContinue() && !env.lowMemory(null)) {
            withContext(env.io) {
                when (speechModel) {
                    SpeechModel.COHERE_NANO -> cohereReady()
                    SpeechModel.INCLUDED -> true
                    SpeechModel.PARAKEET -> models.ready(ModelPart.SPEECH)
                }
            }
        } else {
            false
        }
        return when {
            !shouldContinue() -> PrecomputeStopReason.YIELDED
            env.lowMemory(null) -> PrecomputeStopReason.LOW_MEMORY
            !modelReady -> PrecomputeStopReason.MODEL_NOT_READY
            else -> null
        }
    }

    private fun classifyUserFailure(error: UserFacingException): PrecomputeStopReason =
        if (error.failure == Failure.CANCELLED) {
            if (!shouldContinue()) PrecomputeStopReason.YIELDED else PrecomputeStopReason.CANCELLED
        } else {
            env.warn("Recording precomputation stopped cleanly", error)
            PrecomputeStopReason.DECODE_ERROR
        }

    private suspend fun runUnderBudget(): PrecomputeStopReason {
        if (!shouldContinue()) return PrecomputeStopReason.YIELDED
        val resumed = loadResumableCheckpoint()
        val generation = withContext(env.io) { voices.generationBlocking() }
        val owned = AtomicReference<Session?>(null)
        return try {
            val worker = currentCoroutineContext().job
            val session = onBackgroundInference { openSession(resumed, generation, owned, worker) }
            driveLoop(session)
        } finally {
            owned.getAndSet(null)?.let { closeSession(it) }
        }
    }

    private suspend fun driveLoop(session: Session): PrecomputeStopReason {
        var stopReason: PrecomputeStopReason? = null
        while (stopReason == null && currentCoroutineContext().isActive && shouldContinue()) {
            if (env.lowMemory(null)) {
                stopReason = PrecomputeStopReason.LOW_MEMORY
                break
            }
            stopReason = when (onBackgroundInference { step(session) }) {
                StepStatus.PROGRESSED -> null
                StepStatus.IDLE -> if (shouldContinue() && waitForMoreBytes()) null else PrecomputeStopReason.YIELDED
                StepStatus.EOS -> PrecomputeStopReason.EOS_REACHED
                StepStatus.CORRUPT -> PrecomputeStopReason.DECODE_ERROR
                StepStatus.YIELDED -> PrecomputeStopReason.YIELDED
            }
        }
        return stopReason ?: PrecomputeStopReason.YIELDED
    }

    private suspend fun closeSession(session: Session) {
        withContext(NonCancellable + env.inference) {
            try {
                session.close()
            } catch (
                @Suppress("TooGenericExceptionCaught") // Best-effort teardown; never leak cleanup errors to recording.
                _: RuntimeException,
            ) {
                // Best-effort teardown.
            }
        }
    }

    private suspend fun loadResumableCheckpoint(): CheckpointState? = when (val load = storage.loadCheckpoint(noteId)) {
        is CheckpointLoad.Valid -> load.state.takeIf { state ->
            state.model == speechModel.identity && isPrecomputeModelStateCompatible(state)
        }
        CheckpointLoad.Missing, is CheckpointLoad.Mismatch -> null
    }

    private suspend fun isPrecomputeModelStateCompatible(state: CheckpointState): Boolean {
        val (speakersReady, voicesReady) = withContext(env.io) {
            models.ready(ModelPart.SPEAKERS) to models.ready(ModelPart.VOICES)
        }
        val speakersMatch = speakersReady == !state.speakerFailure
        val voicesMatch = !voicesReady || state.voiceClips != null
        return speakersMatch && voicesMatch
    }

    private fun openSession(
        resumed: CheckpointState?,
        generation: Long,
        owned: AtomicReference<Session?>,
        worker: Job,
    ): Session {
        val files = storage.workFiles(noteId)
        if (resumed == null) {
            files.encodedAudio.delete()
            files.clips.delete()
        }
        val clips = PcmFile(files.clips, deleteOnClose = false)
        var decoder: CommittedPrefixDecoder? = null
        var diarizer: StreamingDiarizer? = null
        var session: Session? = null
        try {
            resumed?.let { clips.truncate(it.clipSamples) }
            if (resumed == null) {
                storage.mutateNames(noteId) { CheckpointNames(emptyMap(), emptyMap(), generation = generation) }
            }
            // Cohere without a saved speech gate rebuilds it from sample zero, and skips the spans that the checkpoint holds.
            val rebuild = speechModel == SpeechModel.COHERE_NANO && resumed?.recognition?.cohere?.usableGate() == null
            val start = if (rebuild) 0L else resumed?.positionSamples ?: 0L
            decoder = openDecoder(audioFile, !speechModel.needsParakeet, start)
            diarizer = resumed?.diarizer?.takeIf { inference() >= RecordingInference.DIARIZATION }?.let(engines.diarizers::open)
            val state = buildSession(resumed, files, clips, decoder, diarizer)
            state.diarizationShed = resumed?.diarizer != null && diarizer == null
            state.speakerFailure = state.speakerFailure || state.diarizationShed
            state.recognizer = engines.recognizers.open(resumed?.recognition, callbacks(state, worker))
            owned.set(state)
            session = state
            return state
        } finally {
            if (session == null) closePartial(diarizer, decoder, clips)
        }
    }

    private fun buildSession(
        resumed: CheckpointState?,
        files: WorkFiles,
        clips: PcmFile,
        decoder: CommittedPrefixDecoder,
        diarizer: StreamingDiarizer?,
    ): Session = Session(
        decoder = decoder,
        clips = clips,
        files = files,
        clipCache = VoiceClipCache(clips, resumed?.voiceClips?.let(CheckpointState::json)),
        speakerPrefix = resumed?.speakerPrefix ?: env.speakerPrefix(),
        speakerFailure = resumed?.speakerFailure ?: !models.ready(ModelPart.SPEAKERS),
        printsReady = models.ready(ModelPart.VOICES),
        diarizer = diarizer,
        previousSaved = resumed?.doneMs ?: -1L,
        began = env.nanoTime() - (resumed?.elapsedMs ?: 0L) * NANOS_PER_MS,
    )

    private fun callbacks(state: Session, worker: Job): Recognizer.Callbacks {
        val checkProgress = env.progressLimit(speechModel)
        return Recognizer.Callbacks(
            recordingJob = worker,
            checkReplayActive = { checkPrecomputeActive() },
            onChunk = { chunk, startMs, words -> onWindow(state, chunk, startMs, words) },
            onStage = { _, _, _ -> checkPrecomputeActive() },
            onProgress = { progress ->
                checkPrecomputeActive()
                checkProgress(progress.words)
                onWords(progress.doneMs, progress.words, state.labels)
            },
        )
    }

    private fun closePartial(diarizer: StreamingDiarizer?, decoder: CommittedPrefixDecoder?, clips: PcmFile) {
        try {
            diarizer?.close()
        } finally {
            try {
                decoder?.close()
            } finally {
                clips.close()
            }
        }
    }

    private enum class StepStatus { PROGRESSED, IDLE, EOS, CORRUPT, YIELDED }

    private fun step(session: Session): StepStatus {
        checkPrecomputeActive()
        if (session.decoder.corrupt) return StepStatus.CORRUPT
        val recognizer = requireNotNull(session.recognizer)
        val packets = session.decoder.poll { samples, count ->
            checkPrecomputeActive()
            recognizer.accept(samples, count)
            val progressed = recognizer.doneMs > maxOf(session.previousSaved, 0L)
            if (!session.diarizationShed && progressed && session.decoder.committedBytes > 0L) {
                saveCheckpoint(session, recognizer)
            }
        }
        return when {
            !shouldContinue() -> StepStatus.YIELDED
            session.decoder.corrupt -> StepStatus.CORRUPT
            session.decoder.sawEos -> StepStatus.EOS
            packets > 0 -> StepStatus.PROGRESSED
            else -> StepStatus.IDLE
        }
    }

    private fun onWindow(session: Session, chunk: PcmAudio, startMs: Long, words: Transcript): Transcript {
        checkPrecomputeActive()
        val level = limitSpeakerWork(session)
        if (session.speakerFailure) return oneVoice(session, words)
        return try {
            val diarizer = session.diarizer ?: engines.diarizers.open(null).also { session.diarizer = it }
            val overlapping = speechModel.overlappingWindows
            val found = diarizer.process(chunk, startMs, overlapping)
            val assigned = if (found.isEmpty()) {
                oneVoice(session, words).words
            } else {
                Diarization.assign(words.words, found, session.speakerPrefix, stableIds = true)
            }
            if (session.printsReady) session.clipCache.accept(chunk, found, assigned, startMs, overlapping)
            if (session.printsReady && autoName && level == RecordingInference.NAMING) {
                session.labels = voiceMatcher.labels(session.clips, session.clipCache.windows) { checkPrecomputeActive() }
            }
            words.copy(words = assigned)
        } catch (error: CancellationException) {
            throw error
        } catch (error: ProcessingPaused) {
            throw error
        } catch (
            @Suppress("TooGenericExceptionCaught") // Same best-effort speaker degradation as TranscriptionJob.
            error: Exception,
        ) {
            degradeOrRethrow(session, words, error)
        }
    }

    private fun limitSpeakerWork(session: Session): RecordingInference {
        val level = inference()
        // Replay from the last complete speaker checkpoint before processing another window.
        if (level == RecordingInference.OFF || (session.diarizationShed && level >= RecordingInference.DIARIZATION)) {
            throw ProcessingPaused()
        }
        if (level < RecordingInference.NAMING) session.labels = emptyMap()
        if (level < RecordingInference.DIARIZATION) {
            session.diarizer?.close()
            session.diarizer = null
            session.diarizationShed = true
            // A missing window invalidates this stream for batch reuse.
            session.speakerFailure = true
        }
        return level
    }

    private fun degradeOrRethrow(session: Session, words: Transcript, error: Exception): Transcript {
        if (error is UserFacingException && error.failure == Failure.CANCELLED) throw error
        session.labels = emptyMap()
        session.speakerFailure = true
        env.warn("Precompute speakers unavailable", error)
        return oneVoice(session, words)
    }

    private fun saveCheckpoint(session: Session, recognizer: Recognizer) {
        env.syncFile(session.files.clips) { session.clips.sync() }
        val recognition = recognizer.checkpoint()
        val committedBytes = session.decoder.committedBytes
        if (committedBytes <= 0L) return
        val prefix = CommittedPrefix(
            kind = CommittedPrefix.KIND_OGG_OPUS_BYTES,
            committedUnitCount = committedBytes,
            prefixSha256 = session.decoder.committedSha256(),
            decodedPcmSha256 = recognition.whistle?.pcmSha256,
        )
        val state = CheckpointState(
            source = audioFile.name,
            signature = CheckpointState.signature(audioFile),
            model = speechModel.identity,
            speakers = ModelCatalog.diarizationModel.sha256,
            recognition = recognition,
            encoder = null,
            diarizer = session.diarizer?.checkpoint(),
            speakerPrefix = session.speakerPrefix,
            speakerFailure = session.speakerFailure,
            clipSamples = session.clips.sampleCount,
            voiceClips = if (session.printsReady) CheckpointState.voiceClips(session.clipCache.checkpoint()) else null,
            positionSamples = recognizer.positionSamples,
            doneMs = recognizer.doneMs,
            durationMs = 0L,
            elapsedMs = (env.nanoTime() - session.began) / NANOS_PER_MS,
            origin = CheckpointOrigin.PRECOMPUTE,
            committedPrefix = prefix,
        )
        try {
            storage.saveCheckpoint(noteId, state)
            session.previousSaved = recognizer.doneMs
            onCheckpointed(recognizer.doneMs)
        } catch (error: IOException) {
            env.warn("Could not save precompute checkpoint", error)
            throw ProcessingPaused().apply { initCause(error) }
        }
    }

    private fun checkPrecomputeActive() {
        if (!shouldContinue()) throw ProcessingPaused()
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
    }

    private fun oneVoice(session: Session, words: Transcript): Transcript =
        words.copy(words = words.words.map { it.copy(speaker = "${session.speakerPrefix}1") })

    private suspend fun <T> onBackgroundInference(block: () -> T): T = runInterruptible(env.inference) {
        var result: Any? = null
        env.runAtBackgroundPriority {
            result = block()
        }
        @Suppress("UNCHECKED_CAST")
        result as T
    }

    private class Session(
        val decoder: CommittedPrefixDecoder,
        val clips: PcmFile,
        val files: WorkFiles,
        val clipCache: VoiceClipCache,
        val speakerPrefix: String,
        var speakerFailure: Boolean,
        val printsReady: Boolean,
        var diarizer: StreamingDiarizer?,
        var previousSaved: Long,
        val began: Long,
    ) : AutoCloseable {
        var diarizationShed = false
        var labels: Map<String, String> = emptyMap()
        var recognizer: Recognizer? = null

        override fun close() {
            try {
                recognizer?.close()
            } finally {
                try {
                    diarizer?.close()
                } finally {
                    try {
                        decoder.close()
                    } finally {
                        clips.close()
                    }
                }
            }
        }
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
