package io.codemyriad.zirmeto.engine.speakers

import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationSortformerModelConfig
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.resampleTo16k
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.core.speakers.Diarization
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.core.speakers.TurnHistory
import io.codemyriad.zirmeto.engine.job.NativeBudget

/**
 * Streaming Sortformer diarization: one instance preserves speaker IDs across chunks. The caller holds
 * [NativeBudget] from construction until after [close]. [restored] and [checkpoint] are the `diarizer` member of
 * checkpoint.json; the saved native state is capped at [SpeakerBudget.DIARIZER_STATE_FLOATS] floats.
 */
class SortformerStream(
    model: String,
    restored: DiarizerState? = null,
    threads: Int = 2,
) : AutoCloseable {
    companion object {
        private const val MS_PER_SECOND = 1000L

        /** Speaker turns of a whole recording in one native call. Takes [NativeBudget] itself. */
        fun turns(audio: PcmAudio, model: String, threads: Int = 2, progress: (Int, Int) -> Unit = { _, _ -> }): List<SpeakerTurn> {
            require(threads > 0)
            requireUser(audio.samples.isNotEmpty(), Failure.AUDIO)
            NativeBudget.acquire()
            try {
                requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                // The decoder already yields finite 16 kHz samples, so this is the same array.
                val samples = resampleTo16k(audio.samples, audio.sampleRate)
                val diarizer = OfflineSpeakerDiarization(config = config(model, threads))
                try {
                    // The callback reports each 27 s chunk; its return value does not cancel computation.
                    // Never throw across JNI. Check interruption after it returns.
                    // The JNI looks up `invoke(IIJ)Ljava/lang/Integer;`, which only a class-compiled lambda has:
                    // Kotlin 2 compiles plain lambdas through invokedynamic, with only the erased invoke.
                    val result = diarizer.processWithCallback(
                        samples,
                        @JvmSerializableLambda { done, total, _ ->
                            if (!Thread.currentThread().isInterrupted) progress(done, total)
                            0
                        },
                    )
                    requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                    return result.filter { it.start.isFinite() && it.end.isFinite() && it.speaker >= 0 }.map {
                        SpeakerTurn((it.start * 1000).toLong().coerceIn(0, audio.durationMs),
                            (it.end * 1000).toLong().coerceIn(0, audio.durationMs), it.speaker)
                    }.filter { it.endMs > it.startMs }
                } finally { diarizer.release() }
            } finally { NativeBudget.release() }
        }

        private fun config(model: String, threads: Int) = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                sortformer = OfflineSpeakerSegmentationSortformerModelConfig(model = model, threshold = Diarization.THRESHOLD),
                numThreads = threads, provider = "cpu"),
            minDurationOn = Diarization.MIN_DURATION_ON, minDurationOff = Diarization.MIN_DURATION_OFF,
        )
    }

    private val diarizer = OfflineSpeakerDiarization(config = config(model, threads.also { require(it > 0) }))
    val reportedThreads = DiarizerState.consistentThreads(restored, threads)
    var elapsedMs = 0L
        private set

    /** See `StreamingDiarizer.trackSamples`. */
    var trackSamples: Long? = restored?.trackSamples
        private set

    /** See `StreamingDiarizer.speechWindows`. */
    var speechWindows = restored?.speechWindows ?: false
        private set
    private val history: TurnHistory
    init {
        try {
            restored?.let {
                require(it.cache.size <= SpeakerBudget.DIARIZER_STATE_FLOATS)
                require(diarizer.restoreStreamingState(it.cache))
                elapsedMs = it.elapsedMs
            }
            history = TurnHistory(restored?.turns.orEmpty())
        } catch (error: Throwable) {
            diarizer.release()
            throw error
        }
    }

    // JNI returns a fresh array and TurnHistory snapshots its list. Only the disk writer needs JSON.
    fun checkpoint(): DiarizerState {
        val cache = diarizer.saveStreamingState()
        require(cache.size <= SpeakerBudget.DIARIZER_STATE_FLOATS)
        return DiarizerState(cache, elapsedMs, history.turns, reportedThreads, trackSamples, speechWindows)
    }

    val turns: List<SpeakerTurn> get() = history.turns

    fun turnsBetween(startMs: Long, endMs: Long): List<SpeakerTurn> = history.between(startMs, endMs)

    /**
     * The turns of one window, relative to its start. A full window that overlaps the one before is a little longer than
     * one model call, so the model skips the first 0.81 s. The turns there are those of the window before.
     */
    fun process(audio: PcmAudio, startMs: Long, overlapping: Boolean): List<SpeakerTurn> {
        require(audio.sampleRate == Limits.ASR_RATE && audio.durationMs <= 28_000)
        val skip = SpeakerBudget.repeatToSkip(audio.samples.size, startMs, overlapping)
        val skipMs = skip * MS_PER_SECOND / Limits.ASR_RATE
        val found = history.between(startMs, startMs + skipMs) + infer(audio, skip)
        history.add(found, startMs, overlapping)
        trackSamples = null
        speechWindows = true
        return found
    }

    /** See `StreamingDiarizer.processTrack`. With look-ahead, [audio] is exactly [SpeakerBudget.TRACK_CALL_SAMPLES]. */
    fun processTrack(audio: PcmAudio, startSample: Long, keep: Int) {
        val size = audio.samples.size
        require(audio.sampleRate == Limits.ASR_RATE && size <= SpeakerBudget.TRACK_CALL_SAMPLES)
        require(keep == size || (keep == SpeakerBudget.TRACK_KEEP_SAMPLES && size == SpeakerBudget.TRACK_CALL_SAMPLES))
        val keepMs = keep * MS_PER_SECOND / Limits.ASR_RATE
        val found = infer(audio).filter { it.startMs < keepMs }.map { it.copy(endMs = minOf(it.endMs, keepMs)) }
        if (keep < size) {
            check(diarizer.restoreStreamingState(SpeakerBudget.forgetLookAhead(diarizer.saveStreamingState())))
        }
        history.add(found, startSample * MS_PER_SECOND / Limits.ASR_RATE, overlapping = false)
        trackSamples = startSample + keep
    }

    /** The turns after the first [skip] samples, relative to the start of [audio]. */
    private fun infer(audio: PcmAudio, skip: Int = 0): List<SpeakerTurn> {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        val began = System.nanoTime()
        val skipMs = skip * MS_PER_SECOND / Limits.ASR_RATE
        val samples = if (skip == 0) audio.samples else audio.samples.copyOfRange(skip, audio.samples.size)
        val found = diarizer.processStreamingChunk(samples).filter {
            it.start.isFinite() && it.end.isFinite() && it.speaker in 0 until SpeakerBudget.MAX_SPEAKERS
        }.map {
            val start = skipMs + (it.start * MS_PER_SECOND).toLong()
            val end = skipMs + (it.end * MS_PER_SECOND).toLong()
            SpeakerTurn(start.coerceIn(skipMs, audio.durationMs), end.coerceIn(skipMs, audio.durationMs), it.speaker)
        }.filter { it.endMs > it.startMs }
        elapsedMs += (System.nanoTime() - began) / 1_000_000
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        return found
    }

    override fun close() = diarizer.release()
}
