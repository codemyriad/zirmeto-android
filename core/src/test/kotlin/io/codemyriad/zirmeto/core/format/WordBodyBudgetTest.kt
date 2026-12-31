package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.checkpoint.LongRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordBodyBudgetTest {
    @Test fun revisingOrReusingAListAlwaysMatchesAFullCount() {
        val budget = WordBodyBudget.Revisions()
        val words = ArrayList<Word>()
        fun compare() = assertEquals(WordBodyBudget.bytes(words), budget.bytes(words))

        compare()
        repeat(24) { i -> words.add(Word("s1", i * 500L, i * 500L + 250, "東京 / 🙂")) }
        compare()
        words[21] = words[21].copy(text = "\n\t\"")
        compare()
        words[22] = words[22].copy(startMs = 99, endMs = 100, speaker = "another")
        compare()
        words.removeAt(words.lastIndex)
        compare()
        words.add(words[0])
        compare()
        words[1] = words[1].copy(text = "early")
        compare()
        words.reverse()
        compare()
        repeat(5) {
            words[0] = words.first().copy(text = "new first word $it")
            compare()
        }
        words[20] = words[20].copy(endMs = 20_000)
        compare()
        val other = java.util.LinkedList(words.take(3))
        assertEquals(WordBodyBudget.bytes(other), budget.bytes(other))
        compare()
        words.clear()
        compare()
    }

    @Test fun aRestoredDraftCanFirstGrowThenShrinkAcrossManyOverlaps() {
        val restored = LongRun().words(LongRun.HOUR_MS)
        val budget = WordBodyBudget.Revisions()
        val words = ArrayList(restored)
        repeat(60) { window ->
            words.subList(words.size - window, words.size).clear()
            repeat(60 - window) { words.add(restored[window].copy(text = "new / $window")) }
            assertEquals(WordBodyBudget.bytes(words), budget.bytes(words))
        }
        assertEquals(budget.bytes(words), WordBodyBudget.Revisions().bytes(words))
    }

    @Test fun liveBudgetReadsEachWordOnlyOnceAcrossElevenHoursOfProgress() {
        val words = LongRun().words(11 * LongRun.HOUR_MS)
        var visible = 0
        var reads = 0
        val progress = object : AbstractList<Word>() {
            override val size: Int get() = visible
            override fun get(index: Int): Word {
                reads++
                return words[index]
            }
        }
        val budget = WordBodyBudget.AppendOnly()
        assertEquals(WordBodyBudget.bytes(emptyList()), budget.bytes(progress))
        while (visible < words.size) {
            visible = minOf(words.size, visible + 12)
            budget.bytes(progress)
        }
        assertEquals(WordBodyBudget.bytes(words), budget.bytes(progress))
        assertEquals(words.size, reads)
    }

    private fun actual(words: List<Word>, language: String = "") =
        Transcript(words, language).json().toByteArray(Charsets.UTF_8).size.toLong()

    @Test fun theCountIsAnUpperBoundWithinOnePercent() {
        val words = LongRun().words(LongRun.HOUR_MS)
        val real = actual(words)
        val counted = WordBodyBudget.bytes(words)
        assertTrue("$counted < $real", counted >= real)
        assertTrue("$counted is far above $real", counted <= real + real / 100)
        assertTrue(WordBodyBudget.bytes(words, "it") >= actual(words, "it"))
    }

    @Test fun escapesAndWideCharactersCountAsTheyAreWritten() {
        val words = listOf(
            Word("s1", 0, 1, "\"quoted\""),
            Word("s1", 1, 2, "back\\slash"),
            Word("s1", 2, 3, "e/o"),
            Word("s1", 3, 4, "café"),
            Word("s1", 4, 5, "東京"),
            Word("s1", 5, 6, "😀"),
            Word("s1", 6, 7, "a\u0001b"),
        )
        assertTrue(WordBodyBudget.bytes(words) >= actual(words))
        val one = WordBodyBudget.bytes(listOf(Word("s1", 0, 0, "abc")))
        assertEquals(WordBodyBudget.bytes(emptyList()) + 87 + 2 + 1 + 1 + 3, one)
    }

    @Test fun eightHoursOfSpeechFitAndFourteenDoNot() {
        assertTrue(WordBodyBudget.fits(LongRun().words(8 * LongRun.HOUR_MS)))
        assertFalse(WordBodyBudget.fits(LongRun().words(14 * LongRun.HOUR_MS)))
    }

    /** A body at the budget is accepted by the payload codec and stays well inside the header limit once encoded. */
    @Test fun aBodyAtTheBudgetEncodes() {
        val all = LongRun().words(13 * LongRun.HOUR_MS)
        var low = 0
        var high = all.size
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (WordBodyBudget.fits(all.subList(0, mid))) low = mid else high = mid - 1
        }
        val words = all.subList(0, low)
        val body = Transcript(words).json()
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= ZirmetoPayload.MAX_RAW)
        val (ref, tags) = ZirmetoPayload.encode("CASSINI_TX_WORDS_PAYLOAD_", ZirmetoPayload.WORD_MIME, body)
        assertTrue(ref.getInt("chunkCount") <= 4096)
        assertTrue(tags.sumOf { it.length + 4 } < OggOpus.MAX_HEADER_BYTES / 4)
        assertTrue("${words.size} words", words.size in 100_000..120_000)
    }
}
