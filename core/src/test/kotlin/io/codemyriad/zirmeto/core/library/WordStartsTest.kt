package io.codemyriad.zirmeto.core.library

import io.codemyriad.zirmeto.core.format.Word
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class WordStartsTest {
    @Test fun everyOrderingOfFiveStartsAndSilentWordsMatchesTheStableSort() {
        checkOrders(emptyList())
        // At each position choose one of three starts and either silence or a positive duration.
        repeat(7776) { code ->
            var remaining = code
            val words = List(5) { index ->
                val choice = remaining % 6
                remaining /= 6
                val start = choice / 2 * 100L
                Word("a", start, start + choice % 2, index.toString())
            }
            checkOrders(words)
        }
    }

    private fun checkOrders(words: List<Word>) {
        val copy = words.toList()
        val ordered = words.indices.sortedWith(compareBy<Int> { words[it].startMs }.thenBy { it })
        val audible = ordered.filter { words[it].endMs > words[it].startMs }
        assertArrayEquals(ordered.toIntArray(), words.indicesByStart())
        assertArrayEquals(audible.ifEmpty { ordered }.toIntArray(), words.audibleIndicesByStart())
        assertEquals(copy, words)
    }

    @Test fun lateTimesDoNotWrapOrChangeWhichTiedWordComesFirst() {
        val late = Int.MAX_VALUE.toLong() + 100
        val words = listOf(
            Word("speaker", late, late + 10, "first"),
            Word("speaker", 1, 1, "silent"),
            Word("speaker", late, late + 1, "second"),
            Word("speaker", 1, 2, "early"),
        )
        assertArrayEquals(intArrayOf(1, 3, 0, 2), words.indicesByStart())
        assertArrayEquals(intArrayOf(3, 0, 2), words.audibleIndicesByStart())
    }
}
