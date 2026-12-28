package io.codemyriad.zirmeto.core.asr

import org.junit.Assert.*
import org.junit.Test

class ProcessingSpeedTest {
    @Test fun realtimeSpeedIsAudioOverElapsedTime() {
        assertEquals(2.0, ProcessingSpeed.realtime(60000, 30000)!!, 0.0)
        assertEquals(0.5, ProcessingSpeed.realtime(30000, 60000)!!, 0.0)
        assertNull(ProcessingSpeed.realtime(60000, 0))
        assertNull(ProcessingSpeed.realtime(0, 30000))
        assertNull(ProcessingSpeed.realtime(-1, 30000))
        assertNull(ProcessingSpeed.realtime(60000, -1))
    }

    @Test fun emaUpdateAndRateRespectPlausibleRealtimeBounds() {
        assertEquals(4.0, ProcessingSpeed.update(null, 4.0)!!, 0.0)
        assertEquals(5.0, ProcessingSpeed.update(4.0, 8.0)!!, 0.0)
        assertEquals(4.0, ProcessingSpeed.update(4.0, 0.0)!!, 0.0)
        assertEquals(4.0, ProcessingSpeed.update(4.0, Double.NaN)!!, 0.0)
        assertEquals(4.0, ProcessingSpeed.update(4.0, Double.POSITIVE_INFINITY)!!, 0.0)
        assertEquals(4.0, ProcessingSpeed.update(4.0, 0.01)!!, 0.0)
        assertEquals(4.0, ProcessingSpeed.update(4.0, 500.0)!!, 0.0)
        assertNull(ProcessingSpeed.update(null, 0.01))
        assertNull(ProcessingSpeed.update(null, 500.0))
        assertEquals(0.5, ProcessingSpeed.rate(2.0)!!, 0.0)
        assertEquals(20.0, ProcessingSpeed.rate(ProcessingSpeed.MIN_REALTIME)!!, 1e-9)
        assertEquals(0.005, ProcessingSpeed.rate(ProcessingSpeed.MAX_REALTIME)!!, 1e-9)
        assertNull(ProcessingSpeed.rate(null))
        assertNull(ProcessingSpeed.rate(0.0))
        assertNull(ProcessingSpeed.rate(-1.0))
        assertNull(ProcessingSpeed.rate(Double.NaN))
        assertNull(ProcessingSpeed.rate(0.04))
        assertNull(ProcessingSpeed.rate(200.1))
    }
}
