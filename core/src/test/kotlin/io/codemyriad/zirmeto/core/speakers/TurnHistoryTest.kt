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

    @Test fun aPhraseAcrossTheLastWindowKeepsEvenAnOutOfOrderReply() {
        val history = TurnHistory(listOf(SpeakerTurn(0, 3_000, 0)))
        history.add(listOf(SpeakerTurn(600, 1_000, 1), SpeakerTurn(0, 900, 2)), 3_000, overlapping = false)
        val before = history.turns
        history.add(listOf(SpeakerTurn(0, 500, 3)), 4_000, overlapping = false)
        assertEquals(
            listOf(SpeakerTurn(0, 200, 1), SpeakerTurn(0, 100, 2), SpeakerTurn(200, 400, 3)),
            history.between(3_800, 4_200),
        )
        assertEquals(listOf(SpeakerTurn(0, 500, 3)), history.between(4_000, 4_500))
        assertEquals(before, history.between(0, 4_000))
        assertEquals(3, before.size)
    }

    @Test fun aRewindDropsLaterCutsAndLeavesSnapshotsAlone() {
        val history = TurnHistory()
        repeat(5) { history.add(listOf(SpeakerTurn(0, 2_000, it)), it * 2_000L, overlapping = false) }
        val snapshot = history.turns
        history.add(emptyList(), 2_500, overlapping = false)
        history.add(listOf(SpeakerTurn(0, 1_500, 5)), 3_000, overlapping = true)
        val expected = listOf(SpeakerTurn(0, 2_000, 0), SpeakerTurn(2_000, 2_500, 1), SpeakerTurn(4_000, 4_500, 5))
        assertEquals(expected, history.turns)
        assertEquals(expected, history.between(0, 9_000))
        assertEquals(listOf(SpeakerTurn(0, 500, 5)), history.between(4_000, 8_000))
        assertEquals(emptyList<SpeakerTurn>(), history.between(8_000, 9_000))
        assertEquals(SpeakerTurn(8_000, 10_000, 4), snapshot.last())
    }

    @Test fun replacingTheLastWindowCanShortenTheOneBeforeIt() {
        val history = TurnHistory()
        history.add(listOf(SpeakerTurn(0, 3_000, 0)), 1_000, overlapping = false)
        history.add(listOf(SpeakerTurn(0, 4_000, 1)), 4_000, overlapping = false)
        history.add(listOf(SpeakerTurn(0, 3_000, 2)), 8_000, overlapping = false)
        history.add(listOf(SpeakerTurn(0, 4_000, 3)), 5_000, overlapping = true)
        assertEquals(
            listOf(SpeakerTurn(0, 500, 1), SpeakerTurn(500, 1_000, 3)),
            history.between(5_500, 6_500),
        )
        assertEquals(listOf(SpeakerTurn(0, 1_000, 3)), history.between(8_000, 9_000))
        assertEquals(history.turns, TurnHistory(history.turns).between(0, 11_000))
    }
}
