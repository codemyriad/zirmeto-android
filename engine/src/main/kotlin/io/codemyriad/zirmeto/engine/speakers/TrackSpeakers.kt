package io.codemyriad.zirmeto.engine.speakers

import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.engine.job.SpeechTrack
import io.codemyriad.zirmeto.engine.job.StreamingDiarizer

/**
 * Speaker turns of a finished track. Every model call encodes the speaker cache again, so one call per speech window
 * spends most of its time on repeated context. This follows the track itself in 24 s steps instead, with the pauses
 * and the look-ahead that the model expects, and gives each window the turns inside it. It skips audio before the next
 * speech window. The diarizer can be ahead of the words: its checkpoint says how far.
 */
class TrackSpeakers(private val track: SpeechTrack, private val diarizer: StreamingDiarizer) {
    private var position = diarizer.trackSamples ?: track.doneSample
    private var next = 0

    /** The turns inside [audio], which starts at [startMs], relative to that start. */
    fun window(audio: PcmAudio, startMs: Long, checkActive: () -> Unit = {}): List<SpeakerTurn> {
        val end = minOf(track.samples, startMs * Limits.ASR_RATE / MS + audio.samples.size)
        while (position < end) {
            checkActive()
            step()
        }
        return diarizer.turns.mapNotNull { turn ->
            val from = maxOf(turn.startMs - startMs, 0)
            val to = minOf(turn.endMs - startMs, audio.durationMs)
            if (to > from) SpeakerTurn(from, to, turn.speaker) else null
        }
    }

    private fun step() {
        while (next < track.spans.size && track.spans[next].endSample <= position) next++
        val start = maxOf(position, track.spans.getOrNull(next)?.startSample ?: position)
        val stop = minOf(track.samples, start + SpeakerBudget.TRACK_CALL_SAMPLES)
        val keep = if (stop < track.samples) SpeakerBudget.TRACK_KEEP_SAMPLES else (stop - start).toInt()
        diarizer.processTrack(PcmAudio(track.read(start, stop), Limits.ASR_RATE), start, keep)
        position = start + keep
    }

    private companion object {
        const val MS = 1000L
    }
}
