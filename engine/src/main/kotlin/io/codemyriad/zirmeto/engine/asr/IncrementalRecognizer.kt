package io.codemyriad.zirmeto.engine.asr

import io.codemyriad.zirmeto.core.asr.DecodePolicy
import io.codemyriad.zirmeto.core.asr.IncrementalTranscript
import io.codemyriad.zirmeto.core.asr.TrackSileroInput
import io.codemyriad.zirmeto.core.asr.WordDecoder
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.Transcript

/**
 * A native [WordDecoder] that the decoding thread owns and closes: Parakeet's sherpa-onnx recognizer or Cohere
 * Transcribe 2 Nano's transcribe.cpp session (D-1341).
 */
interface NativeWordDecoder : WordDecoder, AutoCloseable

/**
 * One recognizer reused while the container decoder supplies short PCM blocks: [IncrementalTranscript] cuts the
 * windows and each window is decoded through [Parakeet.transcribeWithDecoder]. The recognizer is loaded with the
 * first window, by [openDecoder]. The caller holds [io.codemyriad.zirmeto.engine.job.NativeBudget] from construction
 * until after [close].
 *
 * [restored] and [checkpoint] are the typed `recognition` member of checkpoint.json: no JSON at each window.
 * [onChunk] receives each decoded window (its audio, its start on the recording clock and its words) and returns
 * the words to keep, with speakers.
 * [onStage] reports a window's span and whether the recognizer is still loading for it. [onAudio] receives a window's
 * audio and start just before its words are recognized.
 */
@Suppress("LongParameterList") // One callback for each step of a window.
class IncrementalRecognizer(
    private val openDecoder: () -> NativeWordDecoder,
    private val detectorModel: String?,
    restored: RecognitionState? = null,
    private val onChunk: (PcmAudio, Long, Transcript) -> Transcript = { _, _, transcript -> transcript },
    private val onStage: (Long, Long, Boolean) -> Unit = { _, _, _ -> },
    private val onProgress: (Parakeet.Progress) -> Unit,
    private val onAudio: (PcmAudio, Long) -> Unit = { _, _ -> },
) : AutoCloseable {
    /** Parakeet's recognizer over its installed [models]. */
    constructor(
        models: ParakeetFiles,
        detectorModel: String?,
        restored: RecognitionState? = null,
        onChunk: (PcmAudio, Long, Transcript) -> Transcript = { _, _, transcript -> transcript },
        onStage: (Long, Long, Boolean) -> Unit = { _, _, _ -> },
        onProgress: (Parakeet.Progress) -> Unit,
    ) : this({ ParakeetDecoder(models) }, detectorModel, restored, onChunk, onStage, onProgress)

    private var decoder: NativeWordDecoder? = null
    private val began = System.nanoTime()
    var totalMs = 0L
    var inferenceMs = restored?.inferenceMs ?: 0L
        private set

    // D26.1: one detector-input filter state for the whole track, carried from window to window.
    private val vadInput = TrackSileroInput()
    private val chunks = IncrementalTranscript(restored?.chunks) { audio, startMs ->
        onStage(startMs, startMs + audio.durationMs, decoder == null)
        val recognizer = decoder ?: openDecoder().also { decoder = it }
        onStage(startMs, startMs + audio.durationMs, false)
        onAudio(audio, startMs)
        val started = System.nanoTime()
        val start = startMs * audio.sampleRate / MS_PER_SECOND
        val full = audio.samples.size == IncrementalTranscript.WINDOW_SAMPLES
        val next = if (full) audio.samples.size - IncrementalTranscript.OVERLAP_SAMPLES else null
        val transcript = Parakeet.transcribeWithDecoder(
            audio,
            recognizer,
            detectorModel,
            DecodePolicy.WHOLE_SPANS,
            Parakeet.cutting(detectorModel),
            onProgress = {},
            vadInput = vadInput.window(start, next),
        )
        inferenceMs += (System.nanoTime() - started) / 1_000_000
        onChunk(audio, startMs, transcript)
    }

    val positionSamples get() = chunks.positionSamples
    val doneMs get() = chunks.doneMs
    fun checkpoint(): RecognitionState = RecognitionState(inferenceMs, chunks.checkpoint())
    fun accept(samples: FloatArray, count: Int) {
        chunks.accept(samples, count) { doneMs, words ->
            onProgress(Parakeet.Progress(doneMs, totalMs.takeIf { it > 0 }?.let { maxOf(it, doneMs) } ?: 0, (System.nanoTime() - began) / 1_000_000, words))
        }
    }

    fun finish(durationMs: Long): Transcript {
        val transcript = chunks.finish()
        onProgress(Parakeet.Progress(durationMs, durationMs, (System.nanoTime() - began) / 1_000_000, transcript.words))
        return transcript
    }

    override fun close() { decoder?.close() }
}

private const val MS_PER_SECOND = 1000L
