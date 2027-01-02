package io.codemyriad.zirmeto.engine.speakers

import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.engine.job.SpeechTrack
import io.codemyriad.zirmeto.engine.job.StreamingDiarizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackSpeakersTest {
    private val rate = 16_000L

    /** One turn per call, over the whole kept part, so each window shows which calls it used. */
    private class Calls(override var trackSamples: Long? = null) : StreamingDiarizer {
        val made = mutableListOf<Triple<Long, Int, Int>>()
        override val turns = mutableListOf<SpeakerTurn>()
        override val elapsedMs = 0L

        override fun process(audio: PcmAudio, startMs: Long, overlapping: Boolean) = error("not one call per window")

        override fun processTrack(audio: PcmAudio, startSample: Long, keep: Int) {
            assertEquals(startSample.toFloat(), audio.samples.first())
            turns += SpeakerTurn(startSample / 16, (startSample + keep) / 16, made.size % SpeakerBudget.MAX_SPEAKERS)
            made += Triple(startSample, audio.samples.size, keep)
            trackSamples = startSample + keep
        }

        override fun checkpoint() = DiarizerState(floatArrayOf(), 0, turns, null, trackSamples)

        override fun close() = Unit
    }

    private fun track(seconds: Long, vararg spans: Pair<Long, Long>, done: Long = 0) = SpeechTrack(
        spans.map { (a, b) -> CohereSpan(a * rate, b * rate, "silence") },
        { seconds * rate },
        done * rate,
    ) { start, end -> FloatArray((end - start).toInt()) { (start + it).toFloat() } }

    private fun TrackSpeakers.window(from: Long, to: Long) =
        window(PcmAudio(FloatArray(((to - from) * rate).toInt()), rate.toInt()), from * 1000)

    private val full = SpeakerBudget.TRACK_CALL_SAMPLES
    private val kept = SpeakerBudget.TRACK_KEEP_SAMPLES

    @Test
    fun aStepNeedsOneMoreSampleSoItCannotKeepItsLookAhead() {
        var read = rate + full
        val spans = listOf(1L to 5L, 6L to 20L, 21L to 30L, 40L to 50L, 120L to 131L)
        val track = SpeechTrack(
            spans.map { (a, b) -> CohereSpan(a * rate, b * rate) },
            { read },
            0L,
        ) { start, end -> FloatArray((end - start).toInt()) { (start + it).toFloat() } }
        val calls = Calls()
        val speakers = TrackSpeakers(track, calls)
        assertFalse(track.hasSpeakerAudio(0, calls.trackSamples))
        read++
        assertTrue(track.hasSpeakerAudio(0, calls.trackSamples))
        speakers.window(1, 5)
        assertEquals(listOf(Triple(rate, full, kept)), calls.made)
        assertTrue(track.hasSpeakerAudio(1, calls.trackSamples))
        speakers.window(6, 20)
        assertEquals(1, calls.made.size)
        // The third span straddles the boundary. The next step starts at 25 s, not 21 s.
        read = 25 * rate + full
        assertFalse(track.hasSpeakerAudio(2, calls.trackSamples))
        read++
        assertTrue(track.hasSpeakerAudio(2, calls.trackSamples))
        speakers.window(21, 30)
        assertEquals(Triple(25 * rate, full, kept), calls.made.last())
        read = 49 * rate + full + 1
        speakers.window(40, 50)
        // Skip a long silence between the last step and the next span.
        read = 120 * rate + full
        assertFalse(track.hasSpeakerAudio(4, calls.trackSamples))
        read++
        assertTrue(track.hasSpeakerAudio(4, calls.trackSamples))
        speakers.window(120, 131)
        assertEquals(Triple(120 * rate, full, kept), calls.made.last())
    }

    @Test
    fun aRestoredStepCanCoverTheNextWordsAndAnIncompleteOneMustWait() {
        val next = track(31, 0L to 10L, 11L to 20L, 21L to 30L, done = 10)
        assertTrue(next.hasSpeakerAudio(1, 24 * rate))
        assertFalse(next.hasSpeakerAudio(2, 24 * rate))
        assertFalse(next.hasSpeakerAudio(1, null))
        assertTrue(track(39, 0L to 10L, 11L to 20L, done = 10).hasSpeakerAudio(1, null))
        assertFalse(track(50, 0L to 10L, 11L to 20L).hasSpeakerAudio(1, 9 * rate))
        assertFalse(track(50, 0L to 30L).hasSpeakerAudio(0, null))
    }

    @Test
    fun windowsInOneStepShareACallAndAWindowAcrossTwoStepsGetsBothTurns() {
        val calls = Calls()
        val speakers = TrackSpeakers(track(60, 1L to 5L, 6L to 20L, 21L to 30L, 40L to 50L), calls)
        assertEquals(listOf(SpeakerTurn(0, 4000, 0)), speakers.window(1, 5))
        assertEquals(listOf(SpeakerTurn(0, 14000, 0)), speakers.window(6, 20))
        assertEquals(1, calls.made.size)
        assertEquals(listOf(SpeakerTurn(0, 4000, 0), SpeakerTurn(4000, 9000, 1)), speakers.window(21, 30))
        assertEquals(listOf(Triple(rate, full, kept), Triple(rate + kept, full, kept)), calls.made)
    }

    @Test
    fun aLongPauseIsSkippedAndTheLastCallKeepsItsWholeTail() {
        val calls = Calls()
        val speakers = TrackSpeakers(track(310, 0L to 5L, 300L to 309L), calls)
        speakers.window(0, 5)
        assertEquals(listOf(SpeakerTurn(0, 9000, 1)), speakers.window(300, 309))
        assertEquals(listOf(Triple(0L, full, kept), Triple(300 * rate, 160_000, 160_000)), calls.made)
    }

    @Test
    fun aResumeContinuesWhereTheSpeakerCacheStoppedNotWhereTheWordsStopped() {
        val ahead = Calls(trackSamples = 24 * rate)
        ahead.turns += SpeakerTurn(0, 24_000, 5)
        val speakers = TrackSpeakers(track(100, 0L to 10L, 11L to 20L, 21L to 34L, done = 10), ahead)
        assertEquals(listOf(SpeakerTurn(0, 9000, 5)), speakers.window(11, 20))
        assertEquals(emptyList<Any>(), ahead.made)
        speakers.window(21, 34)
        assertEquals(listOf(Triple(24 * rate, full, kept)), ahead.made)
    }

    @Test
    fun aCheckpointFromSpeechWindowsContinuesAfterItsWords() {
        val calls = Calls()
        TrackSpeakers(track(100, 0L to 10L, 11L to 20L, done = 10), calls).window(11, 20)
        assertEquals(listOf(Triple(11 * rate, full, kept)), calls.made)
    }

    @Test
    fun aStopBetweenCallsKeepsThePositionOfTheLastCall() {
        val calls = Calls()
        val speakers = TrackSpeakers(track(100, 0L to 60L), calls)
        val stop = IllegalStateException("stop")
        assertThrows(IllegalStateException::class.java) {
            val audio = PcmAudio(FloatArray((60 * rate).toInt()), rate.toInt())
            speakers.window(audio, 0) { if (calls.made.size == 2) throw stop }
        }
        assertEquals(2L * kept, calls.checkpoint().trackSamples)
        speakers.window(0, 60)
        assertEquals(3, calls.made.size)
    }

    @Test
    fun aCoveredPhraseNeedsOnlyItsOwnTurns() {
        val calls = Calls(trackSamples = 24 * rate)
        val stream = object : StreamingDiarizer by calls {
            override val turns: List<SpeakerTurn> get() = error("No full history for a phrase")

            override fun turnsBetween(startMs: Long, endMs: Long): List<SpeakerTurn> {
                assertEquals(3_000L, startMs)
                assertEquals(8_000L, endMs)
                return listOf(SpeakerTurn(0, 2_000, 2), SpeakerTurn(1_500, 5_000, 1))
            }
        }
        val speakers = TrackSpeakers(track(30, 3L to 8L), stream)
        assertEquals(
            listOf(SpeakerTurn(0, 2_000, 2), SpeakerTurn(1_500, 5_000, 1)),
            speakers.window(3, 8),
        )
        assertTrue(calls.made.isEmpty())
    }
}
