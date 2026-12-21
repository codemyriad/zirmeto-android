package io.codemyriad.zirmeto.adapters

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerThreadsTest {
    @Test fun onlyMeasuredChargingDevicesWithThermalHeadroomUseFourThreads() {
        for (soc in listOf("Tensor G5", "SM7675")) {
            assertEquals(4, speakerThreads(soc, charging = true, saver = false, cool = true))
            assertEquals(2, speakerThreads(soc, charging = false, saver = false, cool = true))
            assertEquals(2, speakerThreads(soc, charging = true, saver = true, cool = true))
            assertEquals(2, speakerThreads(soc, charging = true, saver = false, cool = false))
        }
        assertEquals(2, speakerThreads("unknown", charging = true, saver = false, cool = true))
    }
}
