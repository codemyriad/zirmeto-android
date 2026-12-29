package io.codemyriad.zirmeto.processing

import io.codemyriad.zirmeto.engine.job.RecordingInference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic offline tests for [RecordingResourceGuard] CPU/memory/thermal/battery backoff policy (D-1337). */
class RecordingResourceGuardTest {
    private val healthy = RecordingResourceSnapshot(
        thermalThrottled = false,
        powerSaveMode = false,
        lowMemory = false,
        isLowRamDevice = false,
        availableRamBytes = 2L * 1024L * 1024L * 1024L,
        lowMemoryThresholdBytes = 200L * 1024L * 1024L,
    )

    @Test fun speakerWorkShedsInOrderAtMemoryBoundaries() {
        fun at(mib: Long, previous: RecordingInference = RecordingInference.OFF) = RecordingResourceGuard.inference(
            healthy.copy(availableRamBytes = mib * 1024 * 1024),
            29,
            true,
            previous,
        )
        assertEquals(RecordingInference.NAMING, at(384))
        assertEquals(RecordingInference.DIARIZATION, at(383))
        assertEquals(RecordingInference.ASR, at(319))
        assertEquals(RecordingInference.ASR, at(383, RecordingInference.ASR))
        assertEquals(RecordingInference.NAMING, at(384, RecordingInference.ASR))
        assertEquals(RecordingInference.OFF, at(255))
    }

    @Test fun olderApisBackgroundAndHardPressureDisableLiveSpeakers() {
        for (api in 26..28) assertEquals(RecordingInference.OFF, RecordingResourceGuard.inference(healthy, api, true))
        assertEquals(RecordingInference.OFF, RecordingResourceGuard.inference(healthy, 29, false))
        val limits = listOf(
            healthy.copy(isLowRamDevice = true),
            healthy.copy(thermalThrottled = true),
            healthy.copy(powerSaveMode = true),
        )
        for (limited in limits) {
            assertEquals(RecordingInference.OFF, RecordingResourceGuard.inference(limited, 29, true))
        }
    }

    @Test fun healthyDeviceAllowsLivePreview() {
        assertFalse(RecordingResourceGuard.shouldBackOff(healthy))
    }

    @Test fun thermalThrottlingBacksOff() {
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(thermalThrottled = true)))
    }

    @Test fun powerSaveModeBacksOff() {
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(powerSaveMode = true)))
    }

    @Test fun lowMemoryAndLowRamDeviceBackOff() {
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(lowMemory = true)))
        assertTrue(RecordingResourceGuard.shouldBackOff(healthy.copy(isLowRamDevice = true)))
    }

    @Test fun availableRamBelowFloorBacksOff() {
        val belowFloor = healthy.copy(
            availableRamBytes = RecordingResourceGuard.MIN_AVAILABLE_RAM_BYTES - 1L,
            lowMemoryThresholdBytes = 0L,
        )
        assertTrue(RecordingResourceGuard.shouldBackOff(belowFloor))

        val atFloor = healthy.copy(
            availableRamBytes = RecordingResourceGuard.MIN_AVAILABLE_RAM_BYTES,
            lowMemoryThresholdBytes = 0L,
        )
        assertFalse(RecordingResourceGuard.shouldBackOff(atFloor))
    }

    @Test fun availableRamBelowThresholdHeadroomBacksOff() {
        val threshold = 400L * 1024L * 1024L
        val required = threshold / 2L * 3L // 600 MiB
        assertTrue(
            RecordingResourceGuard.shouldBackOff(
                healthy.copy(availableRamBytes = required - 1L, lowMemoryThresholdBytes = threshold),
            ),
        )
        assertFalse(
            RecordingResourceGuard.shouldBackOff(
                healthy.copy(availableRamBytes = required, lowMemoryThresholdBytes = threshold),
            ),
        )
    }

    @Test fun hysteresisRequiresHigherRamHeadroomToResumeAfterBackoff() {
        val midFloor = healthy.copy(
            availableRamBytes = RecordingResourceGuard.MIN_AVAILABLE_RAM_BYTES,
            lowMemoryThresholdBytes = 0L,
        )
        assertFalse(RecordingResourceGuard.shouldBackOff(midFloor, currentlyConstrained = false))
        assertTrue(RecordingResourceGuard.shouldBackOff(midFloor, currentlyConstrained = true))

        val recoveredFloor = midFloor.copy(
            availableRamBytes = RecordingResourceGuard.RESUME_AVAILABLE_RAM_BYTES,
        )
        assertFalse(RecordingResourceGuard.shouldBackOff(recoveredFloor, currentlyConstrained = true))

        val threshold = 400L * 1024L * 1024L
        val betweenThresholds = healthy.copy(
            availableRamBytes = threshold / 2L * 3L, // 600 MiB (>= 1.5x, < 2.0x)
            lowMemoryThresholdBytes = threshold,
        )
        assertFalse(RecordingResourceGuard.shouldBackOff(betweenThresholds, currentlyConstrained = false))
        assertTrue(RecordingResourceGuard.shouldBackOff(betweenThresholds, currentlyConstrained = true))
        assertFalse(RecordingResourceGuard.hasRecovered(betweenThresholds))

        val recoveredThreshold = betweenThresholds.copy(availableRamBytes = threshold * 2L)
        assertFalse(RecordingResourceGuard.shouldBackOff(recoveredThreshold, currentlyConstrained = true))
        assertTrue(RecordingResourceGuard.hasRecovered(recoveredThreshold))
    }
}
