package io.codemyriad.zirmeto.core.export

import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingTurnsTest {
    @Test fun allSharedViewerVectorsMatchEveryNormativeField() {
        for (fixture in fixtures) {
            val words = Transcript.fromJson(resource("$fixture.words.json")).words
            val expected = JSONObject(resource("$fixture.expected.json"))
            assertEquals(REFERENCE, expected.getJSONObject("source").getString("commit"))
            val reading = ReadingTurns.of(words)
            val actual = reading.rows.map { row ->
                JSONObject().put("speaker", row.speaker).put("continuation", row.continuation)
                    .put("startMs", row.startMs).put("endMs", row.endMs)
                    .put("over", JSONArray(row.over)).put("crosstalk", row.crosstalk)
                    .put(
                        "members",
                        JSONArray(
                            row.members.map { member ->
                                JSONObject().put(
                                    "kind",
                                    if (member.interjectionSpeaker == null) "words" else "interjection",
                                )
                                    .put("wordIndices", JSONArray(member.wordIndices))
                                    .put("text", member.wordIndices.joinToString(" ") { reading.words[it].text })
                                    .apply {
                                        if (member.interjectionSpeaker != null) {
                                            put("speaker", member.interjectionSpeaker)
                                            put("crosstalk", member.crosstalk)
                                        }
                                    }
                            },
                        ),
                    )
            }
            assertTrue(
                "$fixture: expected ${expected.getJSONArray("rows")}, got $actual",
                expected.getJSONArray("rows").similar(JSONArray(actual)),
            )
            assertEquals(
                "$fixture: every canonical atom exactly once",
                words.indices.toList(),
                reading.rows.flatMap { it.members }.flatMap { it.wordIndices }.sorted(),
            )
            assertEquals(words.map { it.text }, reading.words.map { it.text })
            assertEquals(words.map { it.startMs }, reading.words.map { it.startMs })
            assertEquals("$fixture: statistics keep every whole run", reading.runs, ReadingTurns.wholeRuns(words))
            assertEquals(
                "$fixture: measured ends stay attested in whole runs",
                ReadingTurns.of(words, endsBoundedByAudio = true).runs,
                ReadingTurns.wholeRuns(words, endsBoundedByAudio = true),
            )
        }
    }

    @Test fun timingRepairIsDisplayOnlyAndRespectsMeasuredEnds() {
        val words = listOf(Word("a", 0, 4000, "Held.”"))
        assertEquals(1000L, ReadingTurns.of(words).words.single().endMs)
        assertEquals(4000L, ReadingTurns.of(words, endsBoundedByAudio = true).words.single().endMs)
        assertEquals(4000L, words.single().endMs)
    }

    @Test fun medianExcludesCandidatesAndFallsBackToMeetingThenSpeaker() {
        val reference = (0..7).map { Word("a", it * 2000L, it * 2000L + 600, "reference") }
        val candidate = Word("b", 20000, 25000, "Yes.")
        assertEquals(22400L, ReadingTurns.of(reference + candidate).words.last().endMs)
        val own = (0..7).map { Word("b", 30000 + it * 2000L, 30300 + it * 2000L, "reference") }
        assertEquals(21200L, ReadingTurns.of(reference + candidate + own).words[8].endMs)
    }

    @Test fun splitPunctuationUsesTheFullSpanEvenWhenTimesGoBackwards() {
        val words = listOf(
            Word("a", 1800, 2100, "答"),
            Word("a", 900, 1300, "。"),
            Word("a", 2000, 2050, "”\n"),
        )
        val repaired = ReadingTurns.of(words)
        assertEquals(listOf(1900L, 1300L, 2000L), repaired.words.map { it.endMs })
        assertEquals(listOf(2100L, 1300L, 2050L), words.map { it.endMs })
        assertEquals(repaired.runs, ReadingTurns.wholeRuns(words))
    }

    @Test fun wordStartsIncludeUnicodeNumbersAndSupplementaryLetters() {
        for (text in listOf("Ⅷ", "⅔", "𐐀", "٧", "東京", "café", "e\u0301")) {
            val words = listOf(Word("a", 0, 4000, "$text?"))
            assertEquals(text, 1000L, ReadingTurns.of(words).words.single().endMs)
        }
        for (text in listOf("end.x", "end!7", "end?字", "…", "🙂!", "")) {
            val words = listOf(Word("a", 0, 4000, text))
            assertEquals(text, 4000L, ReadingTurns.of(words).words.single().endMs)
        }
    }

    @Test fun aLongWordStillExcludesAllShortTerminalWordsFromItsBudget() {
        val samples = (0..7).map { Word("a", it * 1000L, it * 1000L + 600, "reference") }
        val short = (8..16).map { Word("a", it * 1000L, it * 1000L + 100, "yes,") }
        val long = Word("a", 17000, 22000, "done.")
        val repaired = ReadingTurns.of(samples + short + long).words
        assertEquals(samples + short, repaired.dropLast(1))
        assertEquals(19400L, repaired.last().endMs)
    }

    @Test fun shortAtomsKeepTheirTimesAndPunctuationStaysInsideItsOwnSpeakerBlock() {
        val words = mutableListOf(
            Word("a", 0, 500, "first"),
            Word("a", 700, 1000, "!"),
            Word("a", 1000, 4000, "second"),
            Word("b", 4100, 4150, "."),
        )
        val reading = ReadingTurns.of(words)
        assertEquals(words, reading.words)
        words.clear()
        assertEquals(listOf(500L, 1000L, 4000L, 4150L), reading.words.map { it.endMs })
    }

    @Test fun crosstalkExcludesChipWordsFromHostAndKeepsChipJudgement() {
        val words = Transcript.fromJson(resource("acknowledgment.words.json")).words
        val chip = setOf(7, 8)
        val reading = ReadingTurns.of(words, lowConfidenceWords = chip).rows.single()
        assertFalse(reading.crosstalk)
        assertTrue(reading.members.single { it.interjectionSpeaker != null }.crosstalk)
        val host = ReadingTurns.of(words, lowConfidenceWords = words.indices.toSet() - chip).rows.single()
        assertTrue(host.crosstalk)
        assertFalse(host.members.single { it.interjectionSpeaker != null }.crosstalk)
    }

    @Test fun interjectionAudibleLimitIsInclusive() {
        fun rows(duration: Long) = ReadingTurns.of(
            listOf(
                Word("a", 0, 1000, "before"),
                Word("b", 900, 900 + duration, "remark"),
                Word("a", 1000, 4000, "after"),
            ),
        ).rows
        assertEquals(1, rows(2000).size)
        assertEquals("b", rows(2000).single().members[1].interjectionSpeaker)
        assertEquals(2, rows(2001).size)
        assertEquals(listOf("b"), rows(2001).first().over)
    }

    @Test fun rejoinSeamIsInclusiveAndNeedsContinuity() {
        fun rows(gap: Long, middleStart: Long) = ReadingTurns.of(
            listOf(
                Word("a", 0, 1000, "before"),
                Word("b", middleStart, 1200, "remark"),
                Word("a", 1000 + gap, 3000, "after"),
            ),
        ).rows
        assertEquals(1, rows(400, 1000).size)
        assertEquals(3, rows(401, 1000).size)
        assertEquals(3, rows(400, 1050).size) // clean air on both sides is a reply, not continuity
    }

    @Test fun separatedSmallIntersectionsAccumulateBeforeTheCredibilityFloor() {
        val words = listOf(
            Word("a", 0, 100, "First"),
            Word("b", 0, 100, "Another"),
            Word("a", 200, 300, "part"),
            Word("b", 200, 300, "part"),
        )
        val rows = ReadingTurns.of(words).rows
        assertEquals(listOf(listOf("b"), listOf("a")), rows.map { it.over })
        assertEquals(listOf(listOf(0, 2), listOf(1, 3)), rows.map { row -> row.members.flatMap { it.wordIndices } })
    }

    @Test fun equalOverlapsKeepReferenceOrderWhenAudibleStartsDifferFromBlockOrder() {
        val rows = ReadingTurns.of(
            listOf(
                Word("a", 0, 0, "opening"),
                Word("a", 2000, 6000, "held"),
                Word("b", 100, 100, "opening"),
                Word("b", 1000, 7000, "held"),
                Word("c", 200, 200, "opening"),
                Word("c", 500, 6500, "held"),
            ),
            endsBoundedByAudio = true,
        ).rows.associateBy { it.speaker }
        assertEquals(listOf("b", "c"), rows.getValue("a").over)
        assertEquals(listOf("c", "a"), rows.getValue("b").over)
        assertEquals(listOf("b", "a"), rows.getValue("c").over)
    }

    @Test fun touchingAudibleEnvelopesDoNotCompete() {
        val rows = ReadingTurns.of(
            listOf(Word("a", 0, 3000, "first"), Word("b", 3000, 6000, "next")),
            endsBoundedByAudio = true,
        ).rows
        assertEquals(listOf(emptyList<String>(), emptyList<String>()), rows.map { it.over })
    }

    @Test fun expiringAShortRunKeepsALongerActiveRun() {
        val rows = ReadingTurns.of(
            listOf(
                Word("a", 0, 10000, "whole"),
                Word("b", 1000, 4000, "first"),
                Word("c", 5000, 8000, "next"),
            ),
            endsBoundedByAudio = true,
        ).rows.associateBy { it.speaker }
        assertEquals(listOf("b", "c"), rows.getValue("a").over)
        assertEquals(listOf("a"), rows.getValue("b").over)
        assertEquals(listOf("a"), rows.getValue("c").over)
    }

    @Test fun briefTwoWordAcknowledgementSpanningTwoHostFragmentsFoldsInline() {
        val words = listOf(
            Word("A", 287, 367, "it"),
            Word("A", 617, 927, "and,"),
            Word("B", 1019, 1289, "Ja,"),
            Word("A", 1087, 1337, "uh,"),
            Word("A", 1417, 1637, "because"),
            Word("B", 1519, 1979, "oké."),
            Word("A", 1637, 1747, "of"),
            Word("A", 1997, 2457, "conflicts."),
        )
        val reading = ReadingTurns.of(words)
        val row = reading.rows.single()
        assertEquals("A", row.speaker)
        assertEquals(287L, row.startMs)
        assertEquals(2457L, row.endMs)
        assertEquals(emptyList<String>(), row.over)
        assertFalse(row.continuation)
        assertFalse(row.crosstalk)
        assertEquals(
            listOf(
                ReadingMember(listOf(0, 1)),
                ReadingMember(listOf(2, 5), interjectionSpeaker = "B"),
                ReadingMember(listOf(3, 4)),
                ReadingMember(listOf(6, 7)),
            ),
            row.members,
        )
        assertEquals(words.indices.toList(), row.members.flatMap { it.wordIndices }.sorted())
        assertEquals(listOf(1019L, 1519L), row.members[1].wordIndices.map { reading.words[it].startMs })
    }

    @Test fun equalHostChoicesKeepTheFirstRunUntilAnEndOrDurationWins() {
        fun host(bFirstEnd: Long, bLastEnd: Long): String {
            val words = listOf(
                Word("A", 0, 2100, "I"),
                Word("B", 0, bFirstEnd, "we"),
                Word("C", 2000, 2250, "yes"),
                Word("A", 2200, 3900, "said"),
                Word("B", 2200, bLastEnd, "did"),
            )
            val reading = ReadingTurns.of(words, endsBoundedByAudio = true)
            return reading.rows.single { row -> row.members.any { it.interjectionSpeaker == "C" } }.speaker
        }
        assertEquals("A", host(2100, 3900))
        assertEquals("B", host(2100, 3901))
        assertEquals("B", host(2101, 3800))
        assertEquals("A", host(2099, 4000))
    }

    @Test fun lastEarlierAudibleBlockWinsAndEqualStartRepliesKeepTheirOrder() {
        // A's second block starts with a silent word. Its first audible word comes after the third block starts.
        val words = listOf(
            Word("A", 0, 3100, "one"),
            Word("B", 2870, 2980, "yes"),
            Word("A", 2880, 2880, "…"),
            Word("A", 3300, 3470, "two"),
            Word("C", 3090, 3250, "right"),
            Word("D", 3090, 3220, "ok"),
            Word("A", 3090, 3460, "three"),
            Word("E", 3091, 3160, "but"),
        )
        val reading = ReadingTurns.of(words, endsBoundedByAudio = true, lowConfidenceWords = setOf(5))
        assertEquals(listOf("A", "E"), reading.rows.map { it.speaker })
        assertEquals(
            listOf(
                ReadingMember(listOf(0)),
                ReadingMember(listOf(1), "B"),
                ReadingMember(listOf(4), "C"),
                ReadingMember(listOf(5), "D", crosstalk = true),
                ReadingMember(listOf(2, 3)),
                ReadingMember(listOf(6)),
            ),
            reading.rows.first().members,
        )
    }

    @Test fun aReplyToAnInlineSpeakerStaysSeparateEvenWithAnotherPossibleHost() {
        val words = listOf(
            Word("A", 0, 2500, "start"),
            Word("B", 2350, 2540, "of"),
            Word("C", 2500, 2510, "oh"),
            Word("B", 2530, 2750, "course"),
            Word("A", 2600, 3300, "here"),
        )
        val reading = ReadingTurns.of(words, endsBoundedByAudio = true)
        assertEquals(listOf("A", "C"), reading.rows.map { it.speaker })
        assertEquals(listOf("B"), reading.rows.first().members.mapNotNull { it.interjectionSpeaker })
        assertEquals(listOf(2), reading.rows.last().members.single().wordIndices)
    }

    @Test fun manyShortRepliesStayWithTheirOwnParagraph() {
        val count = 1024
        val words = (0 until count).flatMap {
            val at = it * 10_000L
            listOf(
                Word("A", at, at + 2100, "we"),
                Word("B", at + 2050, at + 2150, "yes"),
                Word("A", at + 2170, at + 2600, "can"),
            )
        }
        val reading = ReadingTurns.of(words, endsBoundedByAudio = true)
        assertEquals(count, reading.rows.size)
        reading.rows.forEachIndexed { index, row ->
            assertEquals(ReadingMember(listOf(3 * index + 1), "B"), row.members[1])
        }
        assertEquals(words.indices.toList(), reading.rows.flatMap { it.members }.flatMap { it.wordIndices })
    }

    @Test fun weavingTurnThroughHostSpeechStaysSeparate() {
        fun runs(resumeStartMs: Long) = ReadingTurns.of(
            listOf(
                Word("a", 0, 1000, "a1"),
                Word("b", 1000, 1300, "b1"),
                Word("a", 1300, 1600, "a2"),
                Word("b", 1600, 1900, "b2"),
                Word("a", 1900, 2200, "a3"),
                Word("b", 2200, 2500, "b3"),
                Word("a", resumeStartMs, 4000, "a4"),
            ),
            endsBoundedByAudio = true,
        ).rows
        for (resumeStartMs in listOf(2500L, 2510L)) {
            val rows = runs(resumeStartMs)
            assertEquals("resumeStart=$resumeStartMs should keep two turns", listOf("a", "b"), rows.map { it.speaker })
            assertTrue(rows.all { row -> row.members.none { it.interjectionSpeaker != null } })
        }
    }

    companion object {
        private const val REFERENCE = "1111155cb0017b47c072a8662c54f28ad7c44223"
        val fixtures =
            listOf("acknowledgment", "competing", "monologue", "overlapping-turns", "brief-reply", "seam-gap")
        fun resource(name: String): String =
            checkNotNull(ReadingTurnsTest::class.java.getResourceAsStream("/interjections/$name"))
                .bufferedReader().use { it.readText() }
    }
}
