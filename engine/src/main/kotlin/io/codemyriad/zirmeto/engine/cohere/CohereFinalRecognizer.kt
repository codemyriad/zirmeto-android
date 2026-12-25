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
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.engine.asr.NativeWordDecoder
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.SpeechTrack
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import java.io.File

/**
 * [Recognizer] adapter for Cohere Transcribe 2 Nano following GNOME's approved final transcription contract
 * (`docs/cohere-final.md`, D-1352).
 *
 * Streams canonical 16 kHz PCM into a temporary [PcmFile] while running Silero VAD v6.3 + desktop SpeechGate
 * (100 Hz Butterworth high-pass on VAD input only). On [finish], executes [CohereFinalPipeline] (`cohere-vad-final-v1`,
 * the single canonical profile since D-1394), reusing verified raw PCM-keyed cache entries if present,
 * passing each emitted segment to [callbacks.onChunk] for speaker attribution, and labeling the emitted text offline
 * with `lid.176.ftz`.
 */
@Suppress("LongParameterList")
class CohereFinalRecognizer(
    openDecoder: (remainingSpeechSamples: Long) -> NativeWordDecoder,
    private val openVad: () -> FrameProbabilityVad,
    private val callbacks: Recognizer.Callbacks,
    private val cache: CohereRawCache = CohereRawCache.Empty,
    private val modelIdentity: String = SpeechModel.COHERE_NANO.identity,
    private val languageProvider: () -> CohereLanguage.Classifier? = CohereLanguage::defaultClassifier,
    pcmScratch: File? = null,
    restored: RecognitionState? = null,
    replay: ((Long, (FloatArray, Int) -> Unit) -> Unit)? = null,
    private val style: TranscriptStyle = TranscriptStyle.CLEAN,
    accelerated: (() -> Boolean)? = null,
) : Recognizer {
    private val pcmFile = if (callbacks.recordingJob != null) {
        null
    } else {
        PcmFile(pcmScratch ?: File.createTempFile("zirmeto-cohere-pcm-", ".f32"), deleteOnClose = true)
    }
    private val live = if (callbacks.recordingJob != null) LiveFrames() else null
    private val filter = SileroInputFilter()
    private val spans = ArrayList<CohereSpan>()
    private var vad: FrameProbabilityVad? = null
    private val session = CohereDecodeSession(
        // Loaded once, on the first uncached span. Finalization has already validated
        // the checkpoint. Live recognition has no plan for the rest of the recording.
        {
            val remaining = if (live == null) {
                spans.subList(completedGroups, spans.size).sumOf { it.sampleCount }
            } else {
                0L
            }
            openDecoder(remaining)
        },
        callbacks.cancellationJob,
        accelerated.takeIf { live == null },
    )
    private var decoderReady = false
    private val gate = WhistleSpeechGate(
        probability = { frame ->
            live?.append(frame)
            val detector = vad ?: openVad().also { vad = it }
            detector.probability(filter.process(frame))
        },
        onSegment = { seg ->
            val span = CohereSpan(seg.startSample, seg.endSample, seg.reason)
            if (live == null) spans += span else publishClosedSpan(span, live)
        },
    )
    private val began = System.nanoTime()
    private var position = 0L
    private var settledMs = 0L
    private var closed = false
    private var finalizedWords: List<Word> = emptyList()
    private var detectedLanguage: String = Transcript.UNDETERMINED
    private var completedGroups = 0
    private var closedLiveSpans = 0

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
    override val positionSamples: Long get() = position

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

    private fun restoreState(
        restored: RecognitionState,
        replay: ((Long, (FloatArray, Int) -> Unit) -> Unit)?,
    ) {
        requireMatch(restored.whistle == null, "Whistle progress cannot resume through Cohere Transcribe 2 Nano")
        val resume = restored.cohere
        requireMatch(resume != null, "Not a Cohere checkpoint")
        val checked = checkNotNull(resume)
        requireMatch(checked.transcriptStyle == style.wire, "Different or unknown Cohere transcript style")
        requireMatch(
            checked.pcmVersion == CohereResume.CURRENT_PCM_VERSION,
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
            // The follower reads the recording from its start again to rebuild the gate. [publishClosedSpan] skips
            // the spans that the checkpoint holds.
            live.words += finalizedWords
            checkpointMs = settledMs
            return
        }
        position = restored.chunks.end
        if (!finished && position > 0L) {
            requireMatch(replay != null, "Cohere resume requires audio replay")
            checkNotNull(replay).invoke(position) { samples, count ->
                callbacks.checkReplayActive()
                checkNotNull(pcmFile).append(samples, count)
                gate.accept(samples, count)
            }
        }
    }

    private fun requireMatch(condition: Boolean, message: String) {
        if (!condition) throw RecognitionCheckpointMismatch(message)
    }

    override fun accept(samples: FloatArray, count: Int) {
        check(!closed) { "CohereFinalRecognizer is closed" }
        require(count in 0..samples.size)
        if (count == 0) return
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        pcmFile?.append(samples, count)
        gate.accept(samples, count)
        position += count
        if (!partialLiveSpan) checkpointMs = settledMs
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
        // The words, speakers and span count move together: a checkpoint after this call holds the whole span.
        finalizedWords = frames.words.build()
        completedGroups = closedLiveSpans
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
            val emittedSoFar = finalizedWords.toPersistentList().builder()
            val doneSample = if (completedGroups in 1..spans.size) spans[completedGroups - 1].endSample else 0L
            callbacks.onTrack(SpeechTrack(spans, position, doneSample, ::readPcmSlice))
            val result = CohereFinalPipeline.finalizeTrack(
                originalSpans = spans,
                readSlice = ::readPcmSlice,
                decodeRaw = session::decode,
                decodeAhead = session.worker,
                onDecoded = ::recordDecode,
                modelIdentity = modelIdentity,
                cache = cache,
                speaker = DEFAULT_SPEAKER,
                audioEndMs = durationMs.takeIf { it > 0L },
                languageProvider = languageProvider,
                onSegment = { span, pcm, placedWords -> emitSegment(span, pcm, placedWords, durationMs, emittedSoFar) },
                skipGroups = completedGroups,
                initialWords = finalizedWords,
                checkActive = {
                    requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                    callbacks.checkReplayActive()
                },
                onGroupComplete = { groupsDone, wordsSoFar, langSoFar ->
                    completedGroups = groupsDone
                    finalizedWords = wordsSoFar
                    detectedLanguage = langSoFar
                    callbacks.onCheckpoint()
                },
            )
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
        chunks = IncrementalState(position, position, FloatArray(0), finalizedWords),
        cohere = CohereResume(
            profile = CohereFinalProfile.VAD_FINAL.id,
            finished = finished,
            completedGroups = completedGroups,
            language = detectedLanguage,
            pcmVersion = CohereResume.CURRENT_PCM_VERSION,
            transcriptStyle = style.wire,
        ),
    )

    override fun close() {
        if (closed) return
        closed = true
        try {
            vad?.close()
        } finally {
            try {
                session.close()
            } finally {
                pcmFile?.close()
            }
        }
    }

    private fun readPcmSlice(start: Long, end: Long): FloatArray {
        val total = (end - start).toInt()
        val source = checkNotNull(pcmFile)
        if (total <= READ_CHUNK_SAMPLES) return source.read(start.toInt(), total)
        val out = FloatArray(total)
        var offset = 0
        while (offset < total) {
            val chunk = minOf(READ_CHUNK_SAMPLES, total - offset)
            source.readInto((start + offset).toInt(), chunk, out, offset)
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

/** One raw frame per gate vote. SpeechGate closes at 15 s rounded up to a frame, including pre-roll. */
private class LiveFrames {
    // Earlier snapshots may still be on screen. Share their unchanged prefix on every publish.
    val words = persistentListOf<Word>().builder()
    private val ring = FloatArray(CohereFinal.RATE * CAPACITY_SECONDS)
    private var end = 0L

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
