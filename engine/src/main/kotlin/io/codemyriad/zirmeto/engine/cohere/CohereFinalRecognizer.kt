package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.asr.CohereLanguage
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.asr.IncrementalState
import io.codemyriad.zirmeto.core.asr.SileroInputFilter
import io.codemyriad.zirmeto.core.asr.TrackPlacement
import io.codemyriad.zirmeto.core.asr.whistle.WhistleSpeechGate
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.checkpoint.CohereResume
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.checkpoint.SpeechGateState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import io.codemyriad.zirmeto.engine.asr.NativeWordDecoder
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.SpeechTrack
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import java.io.File
import java.util.Collections

/**
 * Replays canonical 16 kHz PCM in `[startSample, endSample)` into `sink`, reporting source progress to `onProgress`.
 * For a voice message, `nativeOpusImport` selects the same decoder that supplied the saved samples.
 */
fun interface CohereReplay {
    fun replay(
        startSample: Long,
        endSample: Long,
        sink: (FloatArray, Int) -> Unit,
        onProgress: (Long, Long?) -> Unit,
        nativeOpusImport: Boolean,
    )
}

/**
 * [Recognizer] adapter for Cohere Transcribe 2 Nano following GNOME's approved final transcription contract
 * (`docs/cohere-final.md`, D-1352).
 *
 * Streams canonical 16 kHz PCM into a temporary [PcmFile] while running Silero VAD v6.3 + desktop SpeechGate
 * (100 Hz Butterworth high-pass on VAD input only). On [finish], executes [CohereFinalPipeline] (`cohere-vad-final-v1`,
 * the single canonical profile since D-1394), reusing verified raw PCM-keyed cache entries if present,
 * passing each emitted segment to [callbacks.onChunk] for speaker attribution, and labeling the emitted text offline
 * with `lid.176.ftz`.
 *
 * With [recognizeWhileReading], [accept] already publishes closed spans through the same steps. The decoder works
 * beside the reader only while [mayDecodeAhead] allows it; otherwise the two take turns. Set it only when
 * `openDecoder` ignores the remaining speech, which is known no earlier than [finish].
 */
@Suppress("LongParameterList", "TooManyFunctions") // The recognizer seam, and one helper per resume and span step.
class CohereFinalRecognizer(
    openDecoder: (remainingSpeechSamples: Long) -> NativeWordDecoder,
    private val openVad: () -> FrameProbabilityVad,
    private val callbacks: Recognizer.Callbacks,
    private val cache: CohereRawCache = CohereRawCache.Empty,
    private val modelIdentity: String = SpeechModel.COHERE_NANO.identity,
    private val languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
    pcmScratch: File? = null,
    restored: RecognitionState? = null,
    replay: CohereReplay? = null,
    private val style: TranscriptStyle = TranscriptStyle.CLEAN,
    mayDecodeAhead: (() -> Boolean)? = null,
    private val recognizeWhileReading: Boolean = false,
) : Recognizer {
    private val pcmFile = if (callbacks.recordingJob != null) {
        null
    } else {
        PcmFile(pcmScratch ?: File.createTempFile("zirmeto-cohere-pcm-", ".f32"), deleteOnClose = true)
    }

    /** Speech detection after a completed span. A resume with no usable state replays from the start. */
    private var gateState: SpeechGateState? = restored?.cohere?.usableGate()

    /** The first sample in [pcmFile] and the spans before it. The checkpoint holds everything earlier. */
    private val baseSample = gateState?.samples ?: 0L
    private val baseGroups = gateState?.groups ?: 0
    private val live = if (callbacks.recordingJob != null) LiveFrames(baseSample) else null
    private val savedGates = SavedSpeechGates(baseSample, ::speechGateState)
    private val filter = SileroInputFilter().apply { gateState?.let { restore(it.filter) } }

    /** Grows on the inference thread while the decoder thread reads it. */
    private val spans: MutableList<CohereSpan> = Collections.synchronizedList(ArrayList<CohereSpan>())
    private var vad: FrameProbabilityVad? = null
    private val session = CohereDecodeSession(
        // Loaded once, on the first uncached span. Finalization has already validated
        // the checkpoint. Live recognition has no plan for the rest of the recording.
        {
            val remaining = if (live == null && !recognizeWhileReading) {
                spans.subList(completedGroups - baseGroups, spans.size).sumOf { it.sampleCount }
            } else {
                0L
            }
            openDecoder(remaining)
        },
        callbacks.cancellationJob,
        mayDecodeAhead.takeIf { live == null },
    )
    private var decoderReady = false
    private val gate = WhistleSpeechGate(
        probability = { frame ->
            live?.append(frame)
            val detector = vad ?: openDetector().also { vad = it }
            detector.probability(filter.process(frame))
        },
        startSample = baseSample,
        onSegment = { seg ->
            val span = CohereSpan(seg.startSample, seg.endSample, seg.reason)
            if (live == null) {
                spans += span
                savedGates.closed(span, baseGroups + spans.size)
            } else {
                publishClosedSpan(span, live)
            }
        },
    )
    private val began = System.nanoTime()
    private var position = baseSample
    private var settledMs = 0L
    private var closed = false
    private var finalizedWords: List<Word> = emptyList()
    private var detectedLanguage: String = Transcript.UNDETERMINED
    private var completedGroups = 0
    private var closedLiveSpans = baseGroups

    /** The words of a finished recording. Opened with the first span to publish, or at [finish]. */
    private var track: CohereFinalTrack? = null

    /** The length of the audio, once all of it has been read. */
    private var durationMs = 0L

    /**
     * Set when a live span kept only part of its words (truncated or repeating output). The preview goes on, but this
     * worker saves nothing from there on: the final job decodes that span again and may get all of its words.
     */
    private var partialLiveSpan = false
    private var checkpointMs = 0L
    private var finished = false

    override var totalMs: Long = 0L
    override var inferenceMs: Long = 0L
        private set

    /** Where a resume reads on. A live worker goes back to its last closed span: the open one is not in a checkpoint. */
    override val positionSamples: Long get() = if (live == null) position else gateState?.samples ?: position

    /** What a checkpoint may cover: for a live worker, nothing from the first partial span on. */
    override val doneMs: Long get() = if (live == null) settledMs else checkpointMs
    override val segmentation: String
        get() = "desktop Silero v6.3 SpeechGate (${SileroInputFilter.STAGE}); profile ${CohereFinalProfile.VAD_FINAL.id}"
    override val language: String get() = detectedLanguage

    init {
        if (restored != null) {
            try {
                restoreState(restored, replay)
            } catch (
                @Suppress("TooGenericExceptionCaught")
                error: Throwable,
            ) {
                runCatching { close() }.onFailure { error.addSuppressed(it) }
                throw error
            }
        }
    }

    private fun openDetector(): FrameProbabilityVad {
        val detector = openVad()
        // Only the first frame opens it, so this is still the state that the filter and the gate began with.
        try {
            gateState?.let { detector.restore(it.detector) }
        } catch (
            @Suppress("TooGenericExceptionCaught") // The handle must not leak, whatever failed.
            error: Throwable,
        ) {
            detector.close()
            throw error
        }
        return detector
    }

    private fun restoreState(
        restored: RecognitionState,
        replay: CohereReplay?,
    ) {
        requireMatch(restored.whistle == null, "Whistle progress cannot resume through Cohere Transcribe 2 Nano")
        val resume = restored.cohere
        requireMatch(resume != null, "Not a Cohere checkpoint")
        val checked = checkNotNull(resume)
        requireMatch(checked.transcriptStyle == style.wire, "Different or unknown Cohere transcript style")
        requireMatch(
            checked.knownPcm,
            "Incompatible Cohere PCM pipeline version: ${checked.pcmVersion}",
        )
        // A checkpoint of the retired `cohere-final-v1` profile planned joined groups: its progress cannot continue.
        requireMatch(
            CohereFinalProfile.of(checked.profile) == CohereFinalProfile.VAD_FINAL,
            "Retired or unknown Cohere profile: ${checked.profile}",
        )
        inferenceMs = restored.inferenceMs
        finalizedWords = restored.chunks.words
        detectedLanguage = checked.language
        completedGroups = checked.completedGroups
        finished = checked.finished
        settledMs = finalizedWords.lastOrNull()?.endMs ?: 0L
        if (live != null) {
            // Without a gate state the follower reads the recording from its start again, and [publishClosedSpan]
            // skips the spans that the checkpoint holds.
            live.words += finalizedWords
            checkpointMs = settledMs
            return
        }
        position = restored.chunks.end
        requireMatch(position >= baseSample && completedGroups >= baseGroups, "Speech gate is ahead of the checkpoint")
        if (!finished && position > baseSample) {
            requireMatch(replay != null, "Cohere resume requires audio replay")
            checkNotNull(replay).replay(
                nativeOpusImport = checked.nativeOpusImport,
                startSample = baseSample,
                endSample = position,
                sink = { samples, count ->
                    callbacks.checkReplayActive()
                    hear(samples, count)
                },
                onProgress = { readMs, totalMs ->
                    callbacks.checkReplayActive()
                    callbacks.onReading(readMs, totalMs)
                },
            )
        }
    }

    private fun hear(samples: FloatArray, count: Int) {
        pcmFile?.append(samples, count)
        gate.accept(samples, count)
    }

    private fun requireMatch(condition: Boolean, message: String) {
        if (!condition) throw RecognitionCheckpointMismatch(message)
    }

    override fun accept(samples: FloatArray, count: Int) {
        check(!closed) { "CohereFinalRecognizer is closed" }
        require(count in 0..samples.size)
        if (count == 0) return
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        hear(samples, count)
        position += count
        if (!partialLiveSpan) checkpointMs = settledMs
        if (recognizeWhileReading && live == null) publishWhileReading()
    }

    /** After [position] has moved: a checkpoint saved here covers the audio and the encoder up to the same sample. */
    private fun publishWhileReading() {
        if (finished || completedGroups - baseGroups >= spans.size) return
        // The speaker calls for a span may look this far past it. See [SpeechTrack].
        openTrack().readOn { span -> position > span.endSample + SpeakerBudget.TRACK_CALL_SAMPLES }
    }

    private fun publishClosedSpan(span: CohereSpan, frames: LiveFrames) {
        callbacks.checkReplayActive()
        if (closedLiveSpans++ < completedGroups) return
        CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(span),
            readSlice = frames::read,
            decodeRaw = { pcm -> session.decode(pcm).also { if (!it.complete) partialLiveSpan = true } },
            onDecoded = ::recordDecode,
            modelIdentity = modelIdentity,
            cache = cache,
            speaker = DEFAULT_SPEAKER,
            languageProvider = { null },
            onSegment = { _, pcm, words -> emitSegment(span, pcm, words, 0L, frames.words) },
        )
        if (partialLiveSpan) return
        // The words, speakers, span count and gate move together: a checkpoint after this call holds the whole span.
        finalizedWords = frames.words.build()
        completedGroups = closedLiveSpans
        gateState = speechGateState(span.endSample, closedLiveSpans)
    }

    private fun speechGateState(samples: Long, groups: Int): SpeechGateState? = vad?.state()?.let {
        SpeechGateState(samples, groups, filter.state(), it, ModelCatalog.sileroVad.sha256)
    }

    override fun finish(durationMs: Long): Transcript {
        check(live == null) { "A recording follower must leave the open tail to batch" }
        check(!closed) { "CohereFinalRecognizer is closed" }
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        val transcript = if (finished) {
            Transcript(finalizedWords, detectedLanguage)
        } else {
            gate.finish()
            vad?.close()
            vad = null
            this.durationMs = durationMs
            val result = openTrack().finish(durationMs.takeIf { it > 0L })
            finalizedWords = result.transcript.words
            detectedLanguage = result.transcript.language
            finished = true
            result.transcript
        }
        settledMs = durationMs
        callbacks.onProgress(
            Parakeet.Progress(
                doneMs = durationMs,
                totalMs = durationMs,
                elapsedMs = (System.nanoTime() - began) / NANOS_PER_MS,
                words = finalizedWords,
            ),
        )
        return transcript
    }

    /** Only once the spans of the checkpoint have closed again: the speakers go on after the last of them. */
    private fun openTrack(): CohereFinalTrack {
        track?.let { return it }
        val emittedSoFar = finalizedWords.toPersistentList().builder()
        // [spans] begins after [baseGroups], so it is not indexed by the whole recording's count.
        val doneSample = spans.getOrNull(completedGroups - baseGroups - 1)?.endSample ?: baseSample
        callbacks.onTrack(SpeechTrack(spans, { position }, doneSample, ::readPcmSlice))
        return CohereFinalTrack(
            spans = spans,
            readSlice = ::readPcmSlice,
            decodeRaw = session::decode,
            decodeAhead = session.worker,
            onDecoded = ::recordDecode,
            modelIdentity = modelIdentity,
            cache = cache,
            speaker = DEFAULT_SPEAKER,
            languageProvider = languageProvider,
            onSegment = { span, pcm, placedWords -> emitSegment(span, pcm, placedWords, durationMs, emittedSoFar) },
            skipGroups = completedGroups - baseGroups,
            initialWords = finalizedWords,
            checkActive = {
                requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                callbacks.checkReplayActive()
            },
            onGroupComplete = { groupsDone, wordsSoFar, langSoFar ->
                completedGroups = baseGroups + groupsDone
                finalizedWords = wordsSoFar
                detectedLanguage = langSoFar
                gateState = savedGates.through(completedGroups) ?: gateState
                callbacks.onCheckpoint()
            },
        ).also { track = it }
    }

    private fun recordDecode(elapsedMs: Long) {
        decoderReady = true
        inferenceMs += elapsedMs
    }

    private fun emitSegment(
        span: CohereSpan,
        pcm: FloatArray,
        placedWords: List<Word>,
        durationMs: Long,
        emittedSoFar: PersistentList.Builder<Word>,
    ): List<Word> {
        val startMs = TrackPlacement.wordMs(0.0, span.startSample)
        val endMs = TrackPlacement.wordMs(0.0, span.endSample)
        callbacks.onStage(startMs, endMs, !decoderReady)
        val relativeWords = placedWords.map { w ->
            w.copy(startMs = maxOf(0L, w.startMs - startMs), endMs = maxOf(0L, w.endMs - startMs))
        }
        val assigned = callbacks.onChunk(PcmAudio(pcm, CohereFinal.RATE), startMs, Transcript(relativeWords))
        // A stop while the speaker model was running leaves the last full checkpoint in place.
        // Once this check passes, publish the words and their matching speaker state together.
        callbacks.checkReplayActive()
        val updated = assigned.words.map { w ->
            w.copy(startMs = w.startMs + startMs, endMs = w.endMs + startMs)
        }
        emittedSoFar += updated
        settledMs = endMs
        callbacks.onProgress(
            Parakeet.Progress(
                doneMs = settledMs,
                totalMs = totalMs.takeIf { it > 0L }?.let { maxOf(it, settledMs) } ?: durationMs,
                elapsedMs = (System.nanoTime() - began) / NANOS_PER_MS,
                words = emittedSoFar.build(),
            ),
        )
        return updated
    }

    override fun checkpoint(): RecognitionState = RecognitionState(
        inferenceMs = inferenceMs,
        chunks = IncrementalState(positionSamples, positionSamples, FloatArray(0), finalizedWords),
        cohere = CohereResume(
            profile = CohereFinalProfile.VAD_FINAL.id,
            finished = finished,
            completedGroups = completedGroups,
            language = detectedLanguage,
            pcmVersion = CohereResume.CURRENT_PCM_VERSION,
            transcriptStyle = style.wire,
            gate = gateState,
        ),
    )

    override fun close() {
        if (closed) return
        closed = true
        try {
            // First what is decoded ahead: a stop while reading must not wait for all of it.
            track?.close()
        } finally {
            try {
                vad?.close()
            } finally {
                closeDecoder()
            }
        }
    }

    private fun closeDecoder() {
        try {
            session.close()
        } finally {
            pcmFile?.close()
        }
    }

    private fun readPcmSlice(start: Long, end: Long): FloatArray {
        val total = (end - start).toInt()
        val source = checkNotNull(pcmFile)
        if (total <= READ_CHUNK_SAMPLES) return source.read((start - baseSample).toInt(), total)
        val out = FloatArray(total)
        var offset = 0
        while (offset < total) {
            val chunk = minOf(READ_CHUNK_SAMPLES, total - offset)
            source.readInto((start - baseSample + offset).toInt(), chunk, out, offset)
            offset += chunk
        }
        return out
    }

    companion object {
        private const val DEFAULT_SPEAKER = "spk_1"
        private const val NANOS_PER_MS = 1_000_000L
        private const val READ_CHUNK_SAMPLES = 8 * CohereFinal.RATE
    }
}

/** The gate state that this build's detector can continue from, if any. */
internal fun CohereResume.usableGate(): SpeechGateState? = gate?.takeIf {
    knownPcm && it.detectorModel == ModelCatalog.sileroVad.sha256
}

/** One raw frame per gate vote. SpeechGate closes at 15 s rounded up to a frame, including pre-roll. */
private class LiveFrames(startSample: Long) {
    // Earlier snapshots may still be on screen. Share their unchanged prefix on every publish.
    val words = persistentListOf<Word>().builder()
    private val ring = FloatArray(CohereFinal.RATE * CAPACITY_SECONDS)
    private var end = startSample

    fun append(frame: FloatArray) {
        val at = (end % ring.size).toInt()
        val first = minOf(frame.size, ring.size - at)
        frame.copyInto(ring, at, 0, first)
        frame.copyInto(ring, 0, first)
        end += frame.size
    }

    fun read(start: Long, until: Long): FloatArray {
        check(until == end && start >= end - ring.size)
        val out = FloatArray((end - start).toInt())
        val at = (start % ring.size).toInt()
        val first = minOf(out.size, ring.size - at)
        ring.copyInto(out, 0, at, at + first)
        ring.copyInto(out, first, 0, out.size - first)
        return out
    }

    private companion object {
        const val CAPACITY_SECONDS = 16
    }
}
