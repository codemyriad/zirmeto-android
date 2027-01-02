package io.codemyriad.zirmeto.engine.job

import android.net.Uri
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmSource
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.checkpoint.EncoderState
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.speakers.PrintWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.engine.asr.IncrementalRecognizer
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.asr.ParakeetDecoder
import io.codemyriad.zirmeto.engine.asr.ParakeetFiles
import io.codemyriad.zirmeto.engine.asr.ParakeetStop
import io.codemyriad.zirmeto.engine.cohere.CohereDecoder
import io.codemyriad.zirmeto.engine.cohere.CohereFinalRecognizer
import io.codemyriad.zirmeto.engine.cohere.FrameProbabilityVad
import io.codemyriad.zirmeto.engine.cohere.SileroFrameVad
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeRuntime
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.OpusImport
import io.codemyriad.zirmeto.engine.opus.StreamingOpusEncoder
import io.codemyriad.zirmeto.engine.speakers.SortformerStream
import io.codemyriad.zirmeto.engine.speakers.VoiceprintExtractor
import java.io.File

// Thin adapters from the job seams (JobSeams.kt) to the native classes. They convert between the typed checkpoint
// members of :core and the JSON the native classes read and write, and add nothing else. :app builds them in AppGraph
// from the installed model paths; JVM tests use fakes instead.

/**
 * [Recognizer]s over `IncrementalRecognizer`. [parakeet] and [detector] are read at each [open], so a detector
 * installed by the job's own download is used; [detector] returns null when the speech detector is not installed.
 */
class ParakeetRecognizers(
    private val parakeet: () -> ParakeetFiles,
    private val detector: () -> String?,
    private val stopped: ParakeetStop? = null,
) : RecognizerFactory {
    override fun open(restored: RecognitionState?, callbacks: Recognizer.Callbacks): Recognizer {
        require(restored?.whistle == null) { "Whistle progress cannot resume through Parakeet" }
        val detectorModel = detector()
        // Fail early on a missing install. Recheck when the first audio window reaches sherpa-onnx.
        parakeet()
        val noteId = callbacks.noteId
        var windowMs = 0L
        val recognizer = IncrementalRecognizer(
            {
                val model = parakeet()
                val decoder = ParakeetDecoder(model)
                if (stopped != null && noteId != null) {
                    val source = ParakeetStop.Source(noteId, model, decoder.threadCount)
                    stopped.wrap(decoder, source, callbacks.recordingJob) { windowMs }
                } else {
                    decoder
                }
            },
            detectorModel,
            restored,
            callbacks.onChunk,
            callbacks.onStage,
            callbacks.onProgress,
            { audio, startMs ->
                windowMs = startMs
                callbacks.onAudio(audio, startMs)
            },
        )
        return IncrementalRecognizerSeam(recognizer, Parakeet.incrementalProvenance(detectorModel))
    }
}

/**
 * [Recognizer]s over Cohere Transcribe 2 Nano following GNOME's approved `cohere-vad-final-v1` final transcription
 * profile (D-1341 / D-1352; the `cohere-final-v1` selective context profile was retired, D-1394).
 *
 * [model] checks the installed GGUF when the job starts and when the decoder opens. Paths outside the installed
 * model store use [expectedModelSha256]. The Silero VAD keeps its own hash check before native load.
 */
@Suppress("LongParameterList")
class CohereRecognizers(
    private val model: () -> String,
    private val detector: () -> String?,
    private val runtime: TranscribeRuntime = TranscribeNative,
    private val warn: (String) -> Unit = {},
    private val cache: (Boolean) -> CohereRawCache = { CohereRawCache.Empty },
    private val expectedModelSha256: String? = ModelCatalog.COHERE_NANO_REVISION,
    private val openVad: (String?) -> FrameProbabilityVad = { vadPath ->
        val resolved = vadPath ?: throw UserFacingException(Failure.MODEL, "Silero VAD is required for Cohere")
        SileroFrameVad(resolved)
    },
    private val scratchDir: File? = null,
    private val style: TranscriptStyle = TranscriptStyle.CLEAN,
    private val mayDecodeAhead: (() -> Boolean)? = null,
    private val finalRuntime: ((remainingSpeechSamples: Long) -> TranscribeRuntime?)? = null,
) : RecognizerFactory {
    override fun open(restored: RecognitionState?, callbacks: Recognizer.Callbacks): Recognizer {
        val detectorModel = detector()
        // Check before reading audio. A recording may run for hours before the decoder opens.
        model()
        val recording = callbacks.recordingJob != null
        val segments = cache(recording)
        // The CPU may have already transcribed most of a recording. Reuse its
        // verified segments and keep one runtime for all cache misses.
        val select = finalRuntime?.takeIf { !recording && segments === CohereRawCache.Empty }
        // That choice needs all the speech, so such a phone reads the whole recording first.
        val whileReading = !recording && select == null && mayDecodeAhead != null
        val scratch = scratchDir?.takeUnless { recording }?.let { dir ->
            File.createTempFile("zirmeto-cohere-pcm-", ".f32", dir)
        }
        return CohereFinalRecognizer(
            mayDecodeAhead = mayDecodeAhead,
            recognizeWhileReading = whileReading,
            style = style,
            openDecoder = { remaining ->
                CohereDecoder(
                    model(),
                    select?.invoke(remaining) ?: runtime,
                    warn = warn,
                    expectedSha256 = expectedModelSha256,
                    style = style,
                    cancellationJob = callbacks.cancellationJob,
                )
            },
            openVad = { openVad(detectorModel) },
            callbacks = callbacks,
            cache = segments,
            pcmScratch = scratch,
            restored = restored,
        )
    }
}

private class IncrementalRecognizerSeam(
    private val recognizer: IncrementalRecognizer,
    override val segmentation: String,
) : Recognizer {
    override var totalMs: Long
        get() = recognizer.totalMs
        set(value) {
            recognizer.totalMs = value
        }
    override val inferenceMs: Long get() = recognizer.inferenceMs
    override val positionSamples: Long get() = recognizer.positionSamples
    override val doneMs: Long get() = recognizer.doneMs

    /** Neither Parakeet nor this Cohere build says which language it heard: no hint, no detected tag. */
    override val language: String = Transcript.UNDETERMINED

    override fun accept(samples: FloatArray, count: Int) = recognizer.accept(samples, count)

    override fun finish(durationMs: Long): Transcript = recognizer.finish(durationMs).copy(language = language)

    override fun checkpoint(): RecognitionState = recognizer.checkpoint()

    override fun close() = recognizer.close()
}

/** [StreamingDiarizer]s over `SortformerStream`, with the installed diarizer model at [model]. */
class SortformerDiarizers(
    private val threads: () -> Int = { 2 },
    private val together: () -> Boolean = { false },
    private val model: () -> String,
) : DiarizerFactory {
    override val duringWords: Boolean get() = together()

    override fun open(restored: DiarizerState?): StreamingDiarizer =
        SortformerSeam(SortformerStream(model(), restored, threads()))

    /** Four threads were only measured alone. Beside the recognizer they would compete with it for the fast cores. */
    override fun openBesideWords(restored: DiarizerState?): StreamingDiarizer =
        SortformerSeam(SortformerStream(model(), restored, THREADS_BESIDE_WORDS))

    private companion object {
        const val THREADS_BESIDE_WORDS = 2
    }
}

private class SortformerSeam(private val stream: SortformerStream) : StreamingDiarizer {
    override val turns: List<SpeakerTurn> get() = stream.turns
    override fun turnsBetween(startMs: Long, endMs: Long): List<SpeakerTurn> = stream.turnsBetween(startMs, endMs)
    override val elapsedMs: Long get() = stream.elapsedMs
    override val reportedThreads: Int? get() = stream.reportedThreads

    override fun process(audio: PcmAudio, startMs: Long, overlapping: Boolean): List<SpeakerTurn> =
        stream.process(audio, startMs, overlapping)

    override val trackSamples: Long? get() = stream.trackSamples
    override val speechWindows: Boolean get() = stream.speechWindows

    override fun processTrack(audio: PcmAudio, startSample: Long, keep: Int) =
        stream.processTrack(audio, startSample, keep)

    override fun checkpoint(): DiarizerState = stream.checkpoint()

    override fun close() = stream.close()
}

/**
 * [PrintExtractor] over the `VoiceprintExtractor` object with the installed CAM++ model at [model]. Every print it
 * returns has [DIMENSION] values; a print of another length (another model file) fails the call with an
 * IllegalStateException, which the job treats as "no names" (best effort). [extract] stands in for the native call in
 * tests.
 */
class VoiceprintPrints(
    private val model: () -> File,
    private val extract: (File, PcmSource, Map<String, List<PrintWindow>>, () -> Unit) -> Map<String, ExtractedPrint> =
        { file, audio, windows, active -> VoiceprintExtractor.compute(file, audio, windows, active) },
) : PrintExtractor {
    override fun compute(
        audio: PcmSource,
        windows: Map<String, List<PrintWindow>>,
        active: () -> Unit,
    ): Map<String, ExtractedPrint> {
        val prints = extract(model(), audio, windows, active)
        prints.forEach { (speaker, print) ->
            val size = print.first.size
            check(size == DIMENSION) { "Voiceprint of $speaker has $size values, expected $DIMENSION" }
        }
        return prints
    }

    companion object {
        /**
         * The length of a print of `3dspeaker_speech_campplus_sv_en_voxceleb_16k` ([ModelCatalog.voiceprintModel]):
         * the CAM++ embedding layer has 512 outputs. Saved voices store it as `dim`; `ModelCatalog.VOICEPRINT_DIM`
         * must agree (VoiceprintDimensionTest).
         */
        const val DIMENSION = 512
    }
}

/** [AudioSource] over `AudioDecoder.stream` for files in app storage (a file uri is read in place). */
class DecoderAudioSource(private val decoder: AudioDecoder) : AudioSource {
    override fun withOpusImport(choice: OpusImport) = DecoderAudioSource(decoder.withOpusImport(choice))

    override fun stream(
        file: File,
        startSample: Long,
        onSamples: (FloatArray, Int) -> Unit,
        onProgress: (Long, Long?) -> Unit,
    ): Long = decoder.stream(Uri.fromFile(file), onSamples, startSample, onProgress)
}

/** [OpusSink]s over `StreamingOpusEncoder`. */
class OpusEncoders : OpusSinkFactory {
    override fun open(file: File, restored: EncoderState?): OpusSink =
        OpusEncoderSeam(StreamingOpusEncoder(file, restored?.let(CheckpointState::json)))
}

private class OpusEncoderSeam(private val encoder: StreamingOpusEncoder) : OpusSink {
    override fun accept(samples: FloatArray, count: Int) = encoder.accept(samples, count)

    override fun checkpoint(): EncoderState = CheckpointState.encoder(encoder.checkpoint())

    override fun finish() = encoder.finish()

    override fun close() = encoder.close()
}
