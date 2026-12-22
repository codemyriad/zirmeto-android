package io.codemyriad.zirmeto.ui.note

import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WordUi
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DraftScrollContinuityTest {
    @Test fun coveredTurnIndexReturnsNullForEmptyPreSpeechGapAndPostSpeech() {
        val turns = listOf(
            turn("t0", startMs = 5_000L, endMs = 8_000L),
            turn("t1", startMs = 12_000L, endMs = 15_000L),
        )
        assertNull(coveredTurnIndex(emptyList(), 5_000L))
        assertNull("before first spoken turn", coveredTurnIndex(turns, 2_000L))
        assertNull("inside silence gap", coveredTurnIndex(turns, 10_000L))
        assertNull("at exclusive end of turn into gap", coveredTurnIndex(turns, 8_000L))
        assertNull("past latest transcribed word", coveredTurnIndex(turns, 20_000L))
        assertEquals(0, coveredTurnIndex(turns, 5_000L))
        assertEquals(0, coveredTurnIndex(turns, 6_500L))
        assertEquals(1, coveredTurnIndex(turns, 12_000L))
        assertEquals(1, coveredTurnIndex(turns, 14_999L))
    }

    @Test fun turnTimeIndexHandlesOverlappingTurnsZeroDurationWordsAndLongInput() {
        val overlapping = listOf(
            turn("t0", startMs = 1_000L, endMs = 9_000L),
            turn("t1", startMs = 3_000L, endMs = 5_000L),
            turn("t2", startMs = 10_000L, endMs = 10_000L),
            turn("t3", startMs = 12_000L, endMs = 15_000L),
        )
        val overlapIndex = TurnTimeIndex.build(overlapping)
        assertEquals(0, overlapIndex.coveredTurnIndex(4_000L))
        assertEquals(0, overlapIndex.coveredTurnIndex(7_000L))
        assertNull("gap after overlapping pair", overlapIndex.coveredTurnIndex(9_500L))
        assertEquals("zero-duration turn matches at exact start", 2, overlapIndex.coveredTurnIndex(10_000L))
        assertNull("past zero-duration turn", overlapIndex.coveredTurnIndex(10_001L))
        assertEquals(3, overlapIndex.coveredTurnIndex(12_500L))

        val manyTurns = List(2_000) { i ->
            val start = i * 5_000L
            turn("m$i", startMs = start, endMs = start + 3_000L)
        }
        val manyIndex = TurnTimeIndex.build(manyTurns)
        for (k in 0 until 500) {
            val idx = k * 4
            assertEquals(idx, manyIndex.coveredTurnIndex(idx * 5_000L + 1_500L))
            assertNull(manyIndex.coveredTurnIndex(idx * 5_000L + 4_000L))
        }
    }

    @Test fun turnTimeIndexAndRestoreHandleNonMonotonicOverlappingDisplayOrder() {
        // ReadingTurns can keep one speaker's paragraphs together across competing speech, so display order
        // is not guaranteed to be monotonic in startMs.
        val nonMonotonic = listOf(
            turn("a0", startMs = 1_000L, endMs = 2_000L),
            turn("a1", startMs = 10_000L, endMs = 15_000L),
            turn("b0", startMs = 3_000L, endMs = 5_000L),
        )
        val index = TurnTimeIndex.build(nonMonotonic)
        assertEquals(0, index.coveredTurnIndex(1_500L))
        assertEquals(
            "covered turn appearing later in display order must stay interactive",
            2,
            index.coveredTurnIndex(4_000L),
        )
        assertNull("gap between b0 and a1", index.coveredTurnIndex(7_000L))
        assertEquals(1, index.coveredTurnIndex(12_000L))
        assertNull("past latest end", index.coveredTurnIndex(16_000L))

        val overlappingNonMonotonic = listOf(
            turn("a0", startMs = 1_000L, endMs = 9_000L),
            turn("a1", startMs = 10_000L, endMs = 15_000L),
            turn("b0", startMs = 3_000L, endMs = 11_000L),
        )
        val overlapIndex = TurnTimeIndex.build(overlappingNonMonotonic)
        assertEquals("b0 bridges gap between a0 and a1", 2, overlapIndex.coveredTurnIndex(9_500L))
        assertEquals(1, overlapIndex.coveredTurnIndex(12_000L))

        assertEquals(
            "restore fallback picks greatest startMs <= anchor.startMs, not display-order last",
            1,
            findRestoredTurnIndex(nonMonotonic, DraftScrollAnchor("draft-missing", startMs = 12_000L, offset = 0)),
        )
        assertEquals(
            2,
            findRestoredTurnIndex(nonMonotonic, DraftScrollAnchor("draft-missing", startMs = 4_000L, offset = 0)),
        )
        assertNull(
            findRestoredTurnIndex(nonMonotonic, DraftScrollAnchor("draft-missing", startMs = 20_000L, offset = 0)),
        )
    }

    private fun turn(id: String, startMs: Long, endMs: Long) = TurnUi(
        id = id,
        speakerId = "s0",
        name = SpeakerNameUi.Named("Ada"),
        tone = SpeakerTone.One,
        startMs = startMs,
        endMs = endMs,
        words = persistentListOf(WordUi("Hello", startMs = startMs, endMs = endMs, canonicalIndex = 0)),
    )
}
