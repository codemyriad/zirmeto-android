package io.codemyriad.zirmeto.core.speakers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SpeakerBudgetTest {
    @Test fun aFullOverlappingWindowSkipsOnlyWhatDoesNotFitInOneModelCall() {
        val full = 28 * 16_000
        assertEquals(12_960, SpeakerBudget.repeatToSkip(full, 26_000, overlapping = true))
        assertEquals(SpeakerBudget.ONE_CALL_SAMPLES, full - 12_960)
        assertEquals(0, SpeakerBudget.repeatToSkip(SpeakerBudget.ONE_CALL_SAMPLES, 26_000, overlapping = true))
        assertEquals(1, SpeakerBudget.repeatToSkip(SpeakerBudget.ONE_CALL_SAMPLES + 1, 26_000, overlapping = true))
        // Nothing labelled the start of the recording or the speech after a pause before.
        assertEquals(0, SpeakerBudget.repeatToSkip(full, 0, overlapping = true))
        assertEquals(0, SpeakerBudget.repeatToSkip(full, 26_000, overlapping = false))
        // The skipped part stays inside the prefix that belongs to the window before.
        assertEquals(16_000, SpeakerBudget.repeatToSkip(2 * full, 26_000, overlapping = true))
    }

    @Test fun lookAheadLeavesTheSavedStateAndTheSpeakerCacheStays() {
        val cache = FloatArray(3 * 2 + 3 * 8) { 10f + it }
        val header = floatArrayOf(1f, 2f, 8f, 3f, 40f, 1f, 24f)
        val kept = SpeakerBudget.forgetLookAhead(header + cache + FloatArray(40 * 2) { -1f })
        assertArrayEquals(floatArrayOf(1f, 2f, 8f, 3f, 0f, 1f, 24f) + cache, kept, 0f)
        header[4] = 39f
        assertThrows(IllegalStateException::class.java) {
            SpeakerBudget.forgetLookAhead(header + cache + FloatArray(39 * 2))
        }
    }

    @Test fun aFullTrackCallIsOneModelCall() {
        // The native code counts whole 10 ms frames, then size / 8 + 1 encoder frames, in chunks of 340.
        assertEquals(340, SpeakerBudget.TRACK_CALL_SAMPLES / 160 / 8 + 1)
        assertEquals(40 * 1280 - 160, SpeakerBudget.TRACK_CALL_SAMPLES - SpeakerBudget.TRACK_KEEP_SAMPLES)
    }

    /**
     * The patch is pinned by hash with the AAR, so it cannot name [SpeakerBudget]; this test keeps the two bounds
     * equal instead.
     */
    @Test fun theDiarizerStateCapIsTheBoundTheJniPatchEnforces() {
        val patch = File(System.getProperty("zirmeto.diarizationPatch", "../scripts/streaming-diarization.patch")!!)
        assertTrue("Missing $patch", patch.isFile)
        val restore = patch.readText().substringAfter("OfflineSpeakerDiarization_restoreStreamingState(")
        val bound = Regex("""if \(n > (\d+)\) return false;""").find(restore)
        assertTrue("No state bound in restoreStreamingState of $patch", bound != null)
        assertEquals(SpeakerBudget.DIARIZER_STATE_FLOATS, bound!!.groupValues[1].toInt())
    }
}
