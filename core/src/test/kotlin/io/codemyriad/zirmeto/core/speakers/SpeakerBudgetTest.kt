package io.codemyriad.zirmeto.core.speakers

import org.junit.Assert.assertEquals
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
