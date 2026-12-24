package io.codemyriad.zirmeto.core.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JobSpeedTest {
    @Test fun aWholeJobGivesItsSpeed() {
        // Five minutes in 80 s on a Galaxy A16.
        assertEquals(3_750L, JobSpeed.measured(300_000, 80_000, unbroken = true))
    }

    @Test fun jobsThatDoNotShowTheirRealTimeDoNotCount() {
        assertNull("resumed", JobSpeed.measured(300_000, 80_000, unbroken = false))
        assertNull("short", JobSpeed.measured(JobSpeed.MIN_AUDIO_MS - 1, 20_000, unbroken = true))
        assertNull("no time", JobSpeed.measured(300_000, 0, unbroken = true))
    }

    @Test fun oneJobMovesTheSpeedByAQuarter() {
        assertEquals(4_000L, JobSpeed.folded(null, 4_000))
        assertEquals(3_500L, JobSpeed.folded(4_000, 2_000))
    }

    @Test fun theExpectedTimeFollowsTheSpeed() {
        assertEquals(960_000L, JobSpeed.expectedMs(3_600_000, 3_750))
        assertEquals(3_600_000_000L, JobSpeed.expectedMs(3_600_000, 0))
    }
}
