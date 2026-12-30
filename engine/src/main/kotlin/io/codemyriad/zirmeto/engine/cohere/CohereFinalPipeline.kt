package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.asr.CohereLanguage
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.asr.CohereSegmentKey
import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.asr.CohereTrackContext
import io.codemyriad.zirmeto.core.asr.SileroInputFilter
import io.codemyriad.zirmeto.core.asr.TrackPlacement
import io.codemyriad.zirmeto.core.asr.whistle.WhistleSpeechGate
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import kotlinx.collections.immutable.toPersistentList

/** Partial words can be published, but only complete runs can replace later inference. */
data class CohereDecode<T>(val words: List<T>, val complete: Boolean, val elapsedMs: Long = 0L)

private class PreparedSpan(val pcm: FloatArray, val rawWords: List<Word>, val decodeMs: Long?)

/** Result of finalizing one track through [CohereFinalPipeline]. */
data class CohereFinalResult(
    val transcript: Transcript,
    val segments: List<CohereSpan>,
    val cacheHits: Int,
    val decodedSegments: Int,
)

/**
 * Portable Cohere final transcription pipeline (`docs/cohere-final.md`, D-1352).
 *
 * Implements `cohere-vad-final-v1`, the single canonical Cohere finalization profile (the `cohere-final-v1` selective
 * context joining profile was retired, D-1394), with exact GNOME parity: Silero VAD v6.3 with 100 Hz Butterworth
 * high-pass (VAD-only), desktop SpeechGate spans decoded one by one, raw PCM-keyed cache reuse (replacing inference
 * only), exact placement/clamping/presence filtering, and offline `lid.176.ftz` final-text labeling.
 */
object CohereFinalPipeline {
    /**
     * Collects original SpeechGate spans on canonical 16 kHz [samples] without modifying [samples].
     * Resets [vad] before scanning so track boundaries never leak recurrent state.
     */
    fun detectSpans(samples: FloatArray, vad: FrameProbabilityVad): List<CohereSpan> {
        vad.reset()
        val filter = SileroInputFilter()
        val spans = ArrayList<CohereSpan>()
        val gate = WhistleSpeechGate(
            probability = { frame -> vad.probability(filter.process(frame)) },
            onSegment = { seg -> spans += CohereSpan(seg.startSample, seg.endSample, seg.reason) },
        )
        gate.accept(samples, samples.size)
        gate.finish()
        return spans
    }

    /**
     * Finalizes one track from its detected [originalSpans], decoding each span on its own.
     *
     * [readSlice] reads `[startSample, endSample)` of the exact unmodified 16 kHz float32 PCM.
     * [decodeRaw] runs `transcribe.cpp` (frozen job style, word timestamps, `language = null`, zero padding = 0)
     * and returns segment-relative words. If supplied, [decodeAhead] owns the reads, cache lookups and
     * native calls. [onDecoded] reports inference time on the caller only as each result is consumed.
     * [skipGroups] spans were already finalized into [initialWords] (resume).
     */
    @Suppress("LongParameterList")
    fun finalizeTrack(
        originalSpans: List<CohereSpan>,
        readSlice: (startSample: Long, endSample: Long) -> FloatArray,
        decodeRaw: (FloatArray) -> CohereDecode<Word>,
        modelIdentity: String = SpeechModel.COHERE_NANO.identity,
        trackContext: CohereTrackContext = CohereTrackContext(),
        cache: CohereRawCache = CohereRawCache.Empty,
        speaker: String = "source",
        audioEndMs: Long? = null,
        languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
        onSegment: (span: CohereSpan, pcm: FloatArray, words: List<Word>) -> List<Word> = { _, _, words -> words },
        skipGroups: Int = 0,
        initialWords: List<Word> = emptyList(),
        checkActive: () -> Unit = {},
        decodeAhead: CohereDecodeAhead? = null,
        onDecoded: (Long) -> Unit = {},
        onGroupComplete: (completedGroups: Int, allWords: List<Word>, language: String) -> Unit = { _, _, _ -> },
    ): CohereFinalResult = CohereFinalTrack(
        spans = originalSpans,
        readSlice = readSlice,
        decodeRaw = decodeRaw,
        modelIdentity = modelIdentity,
        trackContext = trackContext,
        cache = cache,
        speaker = speaker,
        languageProvider = languageProvider,
        onSegment = onSegment,
        skipGroups = skipGroups,
        initialWords = initialWords,
        checkActive = checkActive,
        decodeAhead = decodeAhead,
        onDecoded = onDecoded,
        onGroupComplete = onGroupComplete,
    ).finish(audioEndMs)

    /** Convenience entry point for an in-memory canonical 16 kHz track. */
    @Suppress("LongParameterList")
    fun run(
        samples: FloatArray,
        vad: FrameProbabilityVad,
        decodeRaw: (FloatArray) -> CohereDecode<Word>,
        modelIdentity: String = SpeechModel.COHERE_NANO.identity,
        trackContext: CohereTrackContext = CohereTrackContext(),
        cache: CohereRawCache = CohereRawCache.Empty,
        speaker: String = "source",
        audioEndMs: Long? = null,
        languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
    ): CohereFinalResult {
        val spans = detectSpans(samples, vad)
        return finalizeTrack(
            originalSpans = spans,
            readSlice = { start, end -> samples.copyOfRange(start.toInt(), end.toInt()) },
            decodeRaw = decodeRaw,
            modelIdentity = modelIdentity,
            trackContext = trackContext,
            cache = cache,
            speaker = speaker,
            audioEndMs = audioEndMs,
            languageProvider = languageProvider,
        )
    }
}

/**
 * One track on its way through [CohereFinalPipeline.finalizeTrack], which explains the parameters. [readOn] publishes
 * phrases while the caller still reads the track and adds to [spans]; [finish] publishes the rest. Both take the same
 * steps in the same order. The decoder thread reads [spans] too, so a list that still grows must be synchronized.
 */
@Suppress("LongParameterList")
internal class CohereFinalTrack(
    private val spans: List<CohereSpan>,
    private val readSlice: (startSample: Long, endSample: Long) -> FloatArray,
    private val decodeRaw: (FloatArray) -> CohereDecode<Word>,
    private val modelIdentity: String,
    private val trackContext: CohereTrackContext = CohereTrackContext(),
    private val cache: CohereRawCache,
    private val speaker: String,
    languageProvider: () -> CohereLanguage.Classifier?,
    private val onSegment: (span: CohereSpan, pcm: FloatArray, words: List<Word>) -> List<Word>,
    skipGroups: Int,
    initialWords: List<Word>,
    private val checkActive: () -> Unit,
    private val decodeAhead: CohereDecodeAhead?,
    private val onDecoded: (Long) -> Unit,
    private val onGroupComplete: (completedGroups: Int, allWords: List<Word>, language: String) -> Unit,
) : AutoCloseable {
    private val evidence = CohereLanguage.Evidence(languageProvider)
    private val allWords = initialWords.toPersistentList().builder()
    private val emittedSegments = ArrayList<CohereSpan>()
    private var cacheHits = 0
    private var decodedSegments = 0

    /** The first span that is not published. */
    private var next = skipGroups
    private val windows = decodeAhead?.let { CohereWindowsAhead(it, ::recognise) }

    init {
        if (initialWords.isNotEmpty()) evidence.addWords(0, initialWords)
    }

    /**
     * Keeps the decoder busy with the closed spans, and publishes the next one when it is ready and [mayPublish]
     * agrees. At most one, so that the caller goes on reading. The caller waits only for a span that the phone does
     * not decode beside other work.
     */
    fun readOn(mayPublish: (CohereSpan) -> Boolean) {
        val last = spans.lastIndex
        if (windows == null || next > last) return
        windows.fill(next, last)
        if (windows.isSettled && mayPublish(spans[next])) {
            // A closed span lies inside the audio read so far, so the end of the audio cannot cut its words.
            windows.publish(next, last, checkActive) { index, result -> publish(index, result, audioEndMs = null) }
        }
    }

    /** Publishes the spans that are left. The track has been read, and [spans] is complete. */
    fun finish(audioEndMs: Long?): CohereFinalResult {
        if (next !in 0..spans.size) {
            throw RecognitionCheckpointMismatch("Invalid skipGroups=$next for ${spans.size}")
        }
        processCohereWindows(next until spans.size, decodeAhead, checkActive, ::recognise, windows) { index, result ->
            publish(index, result, audioEndMs)
        }
        val finalLanguage = evidence.finish()
        return CohereFinalResult(
            transcript = Transcript(allWords.build(), finalLanguage),
            segments = emittedSegments,
            cacheHits = cacheHits,
            decodedSegments = decodedSegments,
        )
    }

    /** Drops what the decoder has ahead, and waits until it no longer uses the audio. */
    override fun close() {
        windows?.drain()
    }

    private fun recognise(index: Int): PreparedSpan {
        val span = spans[index]
        val pcm = readSlice(span.startSample, span.endSample)
        val pcmHash = if (cache === CohereRawCache.Empty) null else CohereSegmentKey.pcmSha256(pcm)
        val cached = pcmHash?.let { cache.get(modelIdentity, it, pcm.size) }
        val decoded = if (cached == null) decodeRaw(pcm) else null
        if (decoded?.complete == true && pcmHash != null) cache.put(modelIdentity, pcmHash, pcm.size, decoded.words)
        return PreparedSpan(pcm, cached ?: checkNotNull(decoded).words, decoded?.elapsedMs)
    }

    private fun publish(index: Int, result: PreparedSpan, audioEndMs: Long?) {
        if (result.decodeMs == null) {
            cacheHits++
        } else {
            decodedSegments++
            onDecoded(result.decodeMs)
        }
        val span = spans[index]
        val published = onSegment(span, result.pcm, place(span, result, audioEndMs))
        emittedSegments += span
        allWords += published
        evidence.addWords(0, published)
        next = index + 1
        onGroupComplete(next, allWords.build(), evidence.snapshot())
    }

    private fun place(span: CohereSpan, result: PreparedSpan, audioEndMs: Long?): List<Word> {
        val placed = TrackPlacement.placeWords(
            rawWords = result.rawWords,
            span = span,
            sampleCount = result.pcm.size.toLong(),
            offsetMs = trackContext.offsetMs,
            audioEndMs = audioEndMs,
            speaker = speaker,
        )
        return TrackPlacement.keepWords(
            placed,
            trackContext.presence,
            trackContext.offsetMs,
            trackContext.ownershipWindows,
        )
    }
}
