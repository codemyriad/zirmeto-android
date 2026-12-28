package io.codemyriad.zirmeto.adapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerThreadsTest {
    @Test fun onlyMeasuredChargingDevicesWithThermalHeadroomUseFourThreads() {
        for (soc in listOf("Tensor G4", "Tensor G5", "SM7675", "s5e8835")) {
            assertEquals(4, speakerThreads(soc, charging = true, saver = false, cool = true))
            assertEquals(2, speakerThreads(soc, charging = false, saver = false, cool = true))
            assertEquals(2, speakerThreads(soc, charging = true, saver = true, cool = true))
            assertEquals(2, speakerThreads(soc, charging = true, saver = false, cool = false))
        }
        // Four threads used much more CPU for little time saved on the Galaxy S25 Ultra.
        for (soc in listOf("unknown", "SM8750", "s5e8835-other")) {
            assertEquals(2, speakerThreads(soc, charging = true, saver = false, cool = true))
        }
    }

    @Test fun wordsAndSpeakersTakeTurnsOnFewCoresInBatterySaverWhenHotOrWithLowMemory() {
        assertTrue(speakersDuringWords(cores = 8, saver = false, hot = false, lowMemory = false))
        assertFalse(speakersDuringWords(cores = 4, saver = false, hot = false, lowMemory = false))
        assertFalse(speakersDuringWords(cores = 8, saver = true, hot = false, lowMemory = false))
        assertFalse(speakersDuringWords(cores = 8, saver = false, hot = true, lowMemory = false))
        assertFalse(speakersDuringWords(cores = 8, saver = false, hot = false, lowMemory = true))
    }
}
