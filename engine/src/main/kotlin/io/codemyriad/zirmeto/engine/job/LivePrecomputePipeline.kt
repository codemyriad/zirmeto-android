package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.ProcessingPaused
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.checkpoint.CheckpointOrigin
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.CommittedPrefix
import io.codemyriad.zirmeto.core.checkpoint.EncoderState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.speakers.Diarization
import io.codemyriad.zirmeto.core.speakers.VoiceClipCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.io.File

/**
 * Speaker state and recognition callbacks for one phone or Bluetooth recording attempt. The caller owns the
 * recognizer and [clips]. This pipeline owns the diarizer and runs on the same inference thread under [NativeBudget].
 */
@Suppress("LongParameterList") // Both followers supply their own engines, gates and restored checkpoint.
class LivePrecomputePipeline(
    private val speechModel: SpeechModel,
    private val engines: JobEngines,
    private val env: JobEnvironment,
    models: ModelAccess,
    voices: JobVoices,
    private val clips: PcmFile,
    resumed: CheckpointState?,
    private val inference: () -> RecordingInference,
    private val autoName: Boolean,
    private val checkActive: () -> Unit,
    newSpeakerPrefix: () -> String = env.speakerPrefix,
) : AutoCloseable {
    private val began = env.nanoTime() - (resumed?.elapsedMs ?: 0L) * NANOS_PER_MS
    private val speakerPrefix = resumed?.speakerPrefix ?: newSpeakerPrefix()
    private val printsReady = models.ready(ModelPart.VOICES)
    private val clipCache = VoiceClipCache(clips, resumed?.voiceClips?.let(CheckpointState::json))
    private val voiceMatcher = RecordingVoiceMatcher(voices, engines.prints) {
        inference() == RecordingInference.NAMING
    }
    private var labels: Map<String, String> = emptyMap()

    private var diarizationShed = resumed?.diarizer != null && inference() < RecordingInference.DIARIZATION
    private var speakerFailure = diarizationShed || (resumed?.speakerFailure ?: !models.ready(ModelPart.SPEAKERS))
    private var diarizer = resumed?.diarizer?.takeUnless { diarizationShed }?.let(engines.diarizers::open)

    /** A missing speaker window invalidates this stream for batch reuse. Keep the last complete checkpoint. */
    fun shouldCheckpoint(doneMs: Long, previousSaved: Long): Boolean =
        !diarizationShed && doneMs > maxOf(previousSaved, 0L)

    fun callbacks(
        onWords: (Long, List<Word>, Map<String, String>) -> Unit,
        recordingJob: Job? = null,
        noteId: String? = null,
    ): Recognizer.Callbacks {
        val checkProgress = env.progressLimit(speechModel)
        return Recognizer.Callbacks(
            recordingJob = recordingJob,
            noteId = noteId,
            checkReplayActive = checkActive,
            onChunk = ::onWindow,
            onStage = { _, _, _ -> checkActive() },
            onProgress = { progress ->
                checkActive()
                checkProgress(progress.words)
                onWords(progress.doneMs, progress.words, labels)
            },
        )
    }

    private fun onWindow(chunk: PcmAudio, startMs: Long, words: Transcript): Transcript {
        checkActive()
        val level = limitSpeakerWork()
        if (speakerFailure) return oneVoice(words)
        return try {
            val stream = diarizer ?: engines.diarizers.open(null).also { diarizer = it }
            val overlapping = speechModel.overlappingWindows
            val found = stream.process(chunk, startMs, overlapping)
            val assigned = if (found.isEmpty()) {
                oneVoice(words).words
            } else {
                Diarization.assign(words.words, found, speakerPrefix, stableIds = true)
            }
            if (printsReady) clipCache.accept(chunk, found, assigned, startMs, overlapping)
            if (printsReady && autoName && level == RecordingInference.NAMING) {
                labels = voiceMatcher.labels(clips, clipCache.windows, checkActive)
            }
            words.copy(words = assigned)
        } catch (
            @Suppress("TooGenericExceptionCaught") // A failed speaker pass must leave speech recognition running.
            error: Exception,
        ) {
            degradeOrRethrow(words, error)
        }
    }

    private fun degradeOrRethrow(words: Transcript, error: Exception): Transcript {
        val cancelled = error is UserFacingException && error.failure == Failure.CANCELLED
        if (error is CancellationException || error is ProcessingPaused || cancelled) throw error
        labels = emptyMap()
        speakerFailure = true
        env.warn("Precompute speakers unavailable", error)
        return oneVoice(words)
    }

    private fun limitSpeakerWork(): RecordingInference {
        val level = inference()
        // Replay from the last complete speaker checkpoint before processing another window.
        if (level == RecordingInference.OFF || (diarizationShed && level >= RecordingInference.DIARIZATION)) {
            throw ProcessingPaused()
        }
        if (level < RecordingInference.NAMING) labels = emptyMap()
        if (level < RecordingInference.DIARIZATION) {
            releaseDiarizer()
            diarizationShed = true
            speakerFailure = true
        }
        return level
    }

    private fun oneVoice(words: Transcript): Transcript =
        words.copy(words = words.words.map { it.copy(speaker = "${speakerPrefix}1") })

    /** The phone follows committed Opus pages. The Bluetooth recorder stages a new Opus stream alongside its WAV. */
    fun checkpoint(
        recognizer: Recognizer,
        source: File,
        encoder: EncoderState? = null,
        committedPrefix: CommittedPrefix? = null,
    ): CheckpointState {
        val recognition = recognizer.checkpoint()
        return CheckpointState(
            source = source.name,
            signature = CheckpointState.signature(source),
            model = speechModel.identity,
            speakers = ModelCatalog.diarizationModel.sha256,
            recognition = recognition,
            encoder = encoder,
            diarizer = diarizer?.checkpoint(),
            speakerPrefix = speakerPrefix,
            speakerFailure = speakerFailure,
            clipSamples = clips.sampleCount,
            voiceClips = if (printsReady) CheckpointState.voiceClips(clipCache.checkpoint()) else null,
            positionSamples = recognizer.positionSamples,
            doneMs = recognizer.doneMs,
            durationMs = 0L,
            elapsedMs = (env.nanoTime() - began) / NANOS_PER_MS,
            origin = CheckpointOrigin.PRECOMPUTE,
            committedPrefix = committedPrefix?.copy(decodedPcmSha256 = recognition.whistle?.pcmSha256),
        )
    }

    private fun releaseDiarizer() {
        diarizer?.close()
        diarizer = null
    }

    override fun close() = releaseDiarizer()

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
