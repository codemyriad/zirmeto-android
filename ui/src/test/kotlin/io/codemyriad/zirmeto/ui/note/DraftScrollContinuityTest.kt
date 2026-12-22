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

    private fun turn(id: String, startMs: Long, endMs: Long) = TurnUi(
        id = id,
        speakerId = "s0",
        name = SpeakerNameUi.Named("Ada"),
        tone = SpeakerTone.One,
        startMs = startMs,
        words = persistentListOf(WordUi("Hello", startMs = startMs, endMs = endMs, canonicalIndex = 0)),
    )
}
