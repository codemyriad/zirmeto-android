package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.checkpoint.SpeechGateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedSpeechGatesTest {
    private val interval = 15L * 16000
    private fun capture(end: Long, groups: Int) =
        SpeechGateState(end, groups, DoubleArray(4), FloatArray(SpeechGateState.DETECTOR_FLOATS), "test")

    @Test fun onlyCompletedGroupsBecomeUsableAndAFlushNeverDoes() {
        val history = SavedSpeechGates(interval, ::capture)
        for (i in 2..5) history.closed(CohereSpan((i - 1) * interval, i * interval), i)
        history.closed(CohereSpan(5 * interval, 6 * interval + 13, "flush"), 6)
        assertNull(history.through(1))
        assertEquals(2 * interval, history.through(2)!!.samples)
        assertNull(history.through(2))
        assertEquals(4, history.through(4)!!.groups)
        assertEquals(5, history.through(6)!!.groups)
        assertNull(history.through(6))
    }

    @Test fun theReaderCanBeThirtySixHoursAheadOfTheFirstWord() {
        val history = SavedSpeechGates(0, ::capture)
        val count = 36 * 3600 / 15
        for (i in 1..count) history.closed(CohereSpan((i - 1) * interval, i * interval), i)
        var retained = 0
        var latest = 0
        for (i in 1..count) {
            history.through(i)?.let {
                assertEquals(i, it.groups)
                assertEquals(i * interval, it.samples)
                retained++
                latest = i
            }
            assertTrue(i - latest <= count / 32)
        }
        assertTrue(retained in 1..64)
    }

    @Test fun aDetectorWithoutStateKeepsTheOriginalReplay() {
        val history = SavedSpeechGates(0) { _, _ -> null }
        history.closed(CohereSpan(0, interval), 1)
        assertNull(history.through(1))
    }
}
