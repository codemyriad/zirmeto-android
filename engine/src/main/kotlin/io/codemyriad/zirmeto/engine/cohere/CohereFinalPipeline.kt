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

private data class PreparedSpan(val pcm: FloatArray, val words: List<Word>, val decodeMs: Long?)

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
    @Suppress("LongParameterList", "LongMethod")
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
    ): CohereFinalResult {
        if (skipGroups !in 0..originalSpans.size) {
            throw RecognitionCheckpointMismatch("Invalid skipGroups=$skipGroups for ${originalSpans.size}")
        }
        val evidence = CohereLanguage.Evidence(languageProvider)
        val allWords = initialWords.toPersistentList().builder()
        if (initialWords.isNotEmpty()) evidence.addWords(0, initialWords)
        val emittedSegments = ArrayList<CohereSpan>()
        var cacheHits = 0
        var decodedSegments = 0

        fun recognise(index: Int): PreparedSpan {
            val span = originalSpans[index]
            val pcm = readSlice(span.startSample, span.endSample)
            val pcmHash = if (cache === CohereRawCache.Empty) null else CohereSegmentKey.pcmSha256(pcm)
            val cached = pcmHash?.let { cache.get(modelIdentity, it, pcm.size) }
            val decoded = if (cached == null) decodeRaw(pcm) else null
            if (decoded?.complete == true && pcmHash != null) cache.put(modelIdentity, pcmHash, pcm.size, decoded.words)
            val rawWords = cached ?: checkNotNull(decoded).words
            val placed = TrackPlacement.placeWords(
                rawWords = rawWords,
                span = span,
                sampleCount = pcm.size.toLong(),
                offsetMs = trackContext.offsetMs,
                audioEndMs = audioEndMs,
                speaker = speaker,
            )
            val present = TrackPlacement.keepWords(
                placed,
                trackContext.presence,
                trackContext.offsetMs,
                trackContext.ownershipWindows,
            )
            return PreparedSpan(pcm, present, decoded?.elapsedMs)
        }

        processCohereWindows(
            skipGroups until originalSpans.size,
            decodeAhead,
            checkActive,
            ::recognise,
        ) { index, result ->
            if (result.decodeMs == null) {
                cacheHits++
            } else {
                decodedSegments++
                onDecoded(result.decodeMs)
            }
            val span = originalSpans[index]
            val published = onSegment(span, result.pcm, result.words)
            emittedSegments += span
            allWords += published
            evidence.addWords(0, published)
            onGroupComplete(index + 1, allWords.build(), evidence.snapshot())
        }

        val finalLanguage = evidence.finish()
        return CohereFinalResult(
            transcript = Transcript(allWords.build(), finalLanguage),
            segments = emittedSegments,
            cacheHits = cacheHits,
            decodedSegments = decodedSegments,
        )
    }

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
