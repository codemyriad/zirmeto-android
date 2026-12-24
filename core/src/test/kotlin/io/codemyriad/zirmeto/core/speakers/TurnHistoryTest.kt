package io.codemyriad.zirmeto.core.speakers

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnHistoryTest {
    @Test fun theFirstWindowIsKeptOnTheRecordingClock() {
        val history = TurnHistory()
        history.add(listOf(SpeakerTurn(500, 9000, 0), SpeakerTurn(9000, 27000, 1)), 0, overlapping = true)
        assertEquals(listOf(SpeakerTurn(500, 9000, 0), SpeakerTurn(9000, 27000, 1)), history.turns)
    }

    @Test fun aLaterWindowReplacesTurnsFromOneSecondIntoIt() {
        val history = TurnHistory(
            listOf(SpeakerTurn(0, 10_000, 0), SpeakerTurn(20_000, 28_000, 1), SpeakerTurn(27_500, 28_000, 0))
        )
        // The window starts at 26 s; its turns are relative to that start.
        history.add(listOf(SpeakerTurn(0, 5000, 1), SpeakerTurn(5000, 9000, 0)), 26_000, overlapping = true)
        assertEquals(
            listOf(
                SpeakerTurn(0, 10_000, 0),
                SpeakerTurn(20_000, 27_000, 1),
                SpeakerTurn(27_000, 31_000, 1),
                SpeakerTurn(31_000, 35_000, 0),
            ),
            history.turns,
        )
    }

    @Test fun disjointSegmentsKeepBriefRepliesAfterSilenceAndAtDurationSplits() {
        val history = TurnHistory()
        history.add(listOf(SpeakerTurn(0, 600, 0)), 4_000, overlapping = false)
        history.add(listOf(SpeakerTurn(200, 15_000, 1)), 8_000, overlapping = false)
        val resumed = TurnHistory(history.turns)
        resumed.add(listOf(SpeakerTurn(0, 800, 0)), 23_000, overlapping = false)
        assertEquals(
            listOf(SpeakerTurn(4_000, 4_600, 0), SpeakerTurn(8_200, 23_000, 1), SpeakerTurn(23_000, 23_800, 0)),
            resumed.turns,
        )
    }

    @Test fun turnsThatEndBeforeTheCutAreDropped() {
        val history = TurnHistory()
        history.add(listOf(SpeakerTurn(0, 800, 0), SpeakerTurn(800, 3000, 1)), 26_000, overlapping = true)
        assertEquals(listOf(SpeakerTurn(27_000, 29_000, 1)), history.turns)
    }

    @Test fun turnsInsideAStretchAreCutToItAndRelativeToItsStart() {
        val turns = listOf(
            SpeakerTurn(20_000, 26_300, 1),
            SpeakerTurn(26_300, 28_000, 0),
            SpeakerTurn(26_810, 27_500, 2),
        )
        val history = TurnHistory(turns)
        assertEquals(
            listOf(SpeakerTurn(0, 300, 1), SpeakerTurn(300, 810, 0)),
            history.between(26_000, 26_810),
        )
        assertEquals(emptyList<SpeakerTurn>(), history.between(26_000, 26_000))
        assertEquals(turns, history.turns)
    }
}
