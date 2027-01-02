package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmSource
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.checkpoint.EncoderState
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.speakers.PrintWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.core.speakers.TurnHistory
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.decode.OpusImport
import kotlinx.coroutines.Job
import java.io.File

// The native seams of TranscriptionJob (architecture section 2). Each interface covers what the job uses of one
// native class, so JVM tests drive the job with fakes; JobAdapters.kt has the thin adapters over the real classes.
// Every method runs on the inference thread (InferenceDispatcher) unless its KDoc says otherwise, and blocks.
// A method that sees the thread interrupted ends in UserFacingException(Failure.CANCELLED), as the native classes do.

/**
 * Incremental speech recognition over 28 s windows, as `IncrementalRecognizer`. The caller holds [NativeBudget] from
 * [RecognizerFactory.open] until after [close]. The model loads with the first window.
 */
interface Recognizer : AutoCloseable {
    /** The recording's length when known (0 = unknown); progress reports use it. Set by the decode loop. */
    var totalMs: Long

    /** Milliseconds spent in recognition, the restored amount included (`x-inferenceMs`). */
    val inferenceMs: Long

    /** Samples accepted so far, including restored ones. After [replay], new audio starts here. */
    val positionSamples: Long

    /** The part of an unfinished recognition job to reconstruct before accepting new audio. */
    val replay: AudioReplay? get() = null

    /** Recording time covered by decoded windows. */
    val doneMs: Long

    /** How the recording is cut, for the `x-segmentation` provenance. */
    val segmentation: String

    /** The BCP-47 tag of the language this run recognizes (D53.2): [Transcript.UNDETERMINED] for Parakeet. */
    val language: String

    /** Takes [count] borrowed 16 kHz samples; decodes every window they complete, calling the [Callbacks]. */
    fun accept(samples: FloatArray, count: Int)

    /** Decodes the last partial window and returns the merged transcript of the whole [durationMs], in [language]. */
    fun finish(durationMs: Long): Transcript

    /** The `recognition` member of checkpoint.json for the windows decoded so far. */
    fun checkpoint(): RecognitionState

    /** Releases the native recognizer. Safe to call twice. */
    override fun close()

    /**
     * What a recognizer reports, on the inference thread. [onChunk] receives each decoded window (its audio, its start
     * on the recording clock and its words) and returns the words to keep, with speakers. [onStage] reports a window's
     * span and whether the model is still loading for it. [onProgress] follows each window with every word so far.
     */
    @Suppress("LongParameterList") // Keep native cancellation independent of recording mode.
    class Callbacks(
        val onChunk: (PcmAudio, Long, Transcript) -> Transcript,
        val onStage: (Long, Long, Boolean) -> Unit,
        val onProgress: (Parakeet.Progress) -> Unit,
        val checkReplayActive: () -> Unit = {},
        val onCheckpoint: () -> Unit = {},
        // A finished recording offers its track before the first onChunk. Live audio has no look-ahead to offer.
        val onTrack: (SpeechTrack) -> Unit = {},
        val recordingJob: Job? = null,
        // Both modes can abort a native call. Only recordingJob selects live audio and cache writes.
        val cancellationJob: Job? = recordingJob,
        // The audio and start of a window whose words are about to be recognized. Only Parakeet reports it.
        val onAudio: (PcmAudio, Long) -> Unit = { _, _ -> },
        // Whether the job can label this closed span of a growing SpeechTrack without reading more audio.
        val speakersReady: (index: Int) -> Boolean = { false },
        // Only a phone recording and its saved job can share the result of a Parakeet call at Stop.
        val noteId: String? = null,
        // A batch Cohere decoder has loaded and is recognizing speech as the caller reads the track.
        val loadSpeakers: () -> Unit = {},
    )
}

/** A recognizer refused saved state; the job offers Start over instead of retrying the same incompatible prefix. */
class RecognitionCheckpointMismatch(message: String) : IllegalArgumentException(message)

/** Opens a [Recognizer] over the installed Parakeet (and the speech detector, when installed). */
fun interface RecognizerFactory {
    /** [restored] continues a checkpoint's windows. The caller already holds [NativeBudget]. */
    fun open(restored: RecognitionState?, callbacks: Recognizer.Callbacks): Recognizer
}

/**
 * Streaming Sortformer diarization, as `SortformerStream`: one instance keeps speaker ids across windows. The caller
 * holds [NativeBudget] from [DiarizerFactory.open] until after [close].
 */
interface StreamingDiarizer : AutoCloseable {
    /** Every turn found so far, on the recording clock. */
    val turns: List<SpeakerTurn>

    /** Turns inside this span, clipped to it and relative to its start. The native stream can skip older windows. */
    fun turnsBetween(startMs: Long, endMs: Long): List<SpeakerTurn> = TurnHistory(turns).between(startMs, endMs)

    /** Milliseconds spent in native diarization (`SpeakerAttribution.record`). */
    val elapsedMs: Long

    /** A single worker count for all the turns, if known. */
    val reportedThreads: Int? get() = null

    /**
     * Returns all turns relative to one 16 kHz window of at most 28 s starting at [startMs].
     * Only the saved history trims the shared prefix of [overlapping] windows. SpeechGate segments are disjoint.
     */
    fun process(audio: PcmAudio, startMs: Long, overlapping: Boolean): List<SpeakerTurn>

    /** End of the track audio already followed by [processTrack], or null when only speech windows were processed. */
    val trackSamples: Long? get() = null

    /** True when [process] found some of the [turns], in this session or before its checkpoint. */
    val speechWindows: Boolean get() = trackSamples == null

    /**
     * Follows continuous 16 kHz track [audio] from [startSample]. Only the first [keep] samples count: the rest is
     * look-ahead, which the next call supplies again. Adds the turns to [turns].
     */
    fun processTrack(audio: PcmAudio, startSample: Long, keep: Int)

    /** The `diarizer` member of checkpoint.json. */
    fun checkpoint(): DiarizerState

    override fun close()
}

/**
 * The 16 kHz track of a finished recording: its speech [spans] in order, and [read] for `[start, end)`. The words up
 * to [doneSample] came from a checkpoint.
 *
 * While the track is growing, publish a window only when its speaker calls will be the same as on the whole track.
 */
class SpeechTrack(
    val spans: List<CohereSpan>,
    private val readSoFar: () -> Long,
    val doneSample: Long,
    val read: (start: Long, end: Long) -> FloatArray,
) {
    val samples: Long get() = readSoFar()

    /** Can TrackSpeakers label the next closed span with the audio it has? [followed] includes any restored steps. */
    internal fun hasSpeakerAudio(index: Int, followed: Long?): Boolean {
        val span = spans[index]
        val position = followed ?: doneSample
        if (position >= span.endSample) return true
        // Once the earlier spans are covered, the next step skips any gap before this span.
        val caughtUp = index == 0 || position >= spans[index - 1].endSample
        val start = maxOf(position, span.startSample)
        // At equality this would be the last call. It would keep its look-ahead instead of reading it again.
        return caughtUp && span.endSample <= start + SpeakerBudget.TRACK_KEEP_SAMPLES &&
            samples > start + SpeakerBudget.TRACK_CALL_SAMPLES
    }
}

/** Opens a [StreamingDiarizer] over the installed diarizer model. */
fun interface DiarizerFactory {
    /** Whether the job may find the speakers of a window while it recognizes the words. Read before each window. */
    val duringWords: Boolean get() = false

    /** [restored] continues a checkpoint's speaker cache and turns. The caller already holds [NativeBudget]. */
    fun open(restored: DiarizerState?): StreamingDiarizer

    /** [open] for a diarizer that shares the cores with the recognizer ([duringWords]). */
    fun openBesideWords(restored: DiarizerState?): StreamingDiarizer = open(restored)
}

/**
 * CAM++ voiceprints, as the `VoiceprintExtractor` object. Each call loads and releases the model; the caller holds
 * [NativeBudget] around it.
 */
interface PrintExtractor {
    /** Recording-time extraction. Implementations can retain batch-equivalent results for Stop. */
    fun computeLive(
        audio: PcmSource,
        windows: Map<String, List<PrintWindow>>,
        active: () -> Unit,
    ): Map<String, ExtractedPrint> = compute(audio, windows, active)

    /**
     * The L2-normalised print and the seconds of speech behind it, per speaker, from the [windows] of [audio]. A
     * speaker without usable speech has no entry. [active] is called between native calls and throws to stop.
     */
    fun compute(
        audio: PcmSource,
        windows: Map<String, List<PrintWindow>>,
        active: () -> Unit,
    ): Map<String, ExtractedPrint>
}

/** One speaker's L2-normalised print and the seconds of speech behind it, as `VoiceprintExtractor` returns them. */
typealias ExtractedPrint = Pair<FloatArray, Double>

/** Decodes a note's audio file to 16 kHz mono, as `AudioDecoder.stream`. */
interface AudioSource {
    /** Bind the decoder choice to this read only. Sources without a choice of decoders need no adapter. */
    fun withOpusImport(choice: OpusImport): AudioSource = this

    /**
     * Streams [file] from [startSample] on: [onSamples] receives borrowed blocks (consume or copy them before
     * returning) and [onProgress] the source milliseconds read and the duration when the container tells it. An empty
     * block has no audio: it lets the receiver stop while the decoder reads audio again that it has given already.
     * Returns the decoded duration in milliseconds. Throws UserFacingException for unreadable, empty or too long audio.
     */
    fun stream(
        file: File,
        startSample: Long,
        onSamples: (FloatArray, Int) -> Unit,
        onProgress: (Long, Long?) -> Unit,
    ): Long
}

/**
 * The 24 kb/s libopus encoder of a non-Opus source, as `StreamingOpusEncoder`, writing `work/audio.opus.part`. Not
 * native-budgeted (libopus is small).
 */
interface OpusSink : AutoCloseable {
    fun accept(samples: FloatArray, count: Int)

    /** Flushes and fsyncs the file, then returns the `encoder` member of checkpoint.json. */
    fun checkpoint(): EncoderState

    /** Pads the last frame, ends the Ogg stream and fsyncs. Throws Failure.EMPTY without samples. */
    fun finish()

    override fun close()
}

/** Opens an [OpusSink]. */
fun interface OpusSinkFactory {
    /** A fresh stream into [file], or the checkpointed one when [restored] is set (the file is truncated to it). */
    fun open(file: File, restored: EncoderState?): OpusSink
}
