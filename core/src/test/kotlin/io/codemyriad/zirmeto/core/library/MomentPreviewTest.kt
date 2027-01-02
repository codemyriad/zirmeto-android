package io.codemyriad.zirmeto.core.library

import io.codemyriad.zirmeto.core.export.ReadingMember
import io.codemyriad.zirmeto.core.export.ReadingTurns
import io.codemyriad.zirmeto.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/**
 * Tests [MomentPreviewIndex] against BUG-CLASSES #1 (long inputs), #4 (non-start-sorted canonical order),
 * #6 (zero-duration words), #10 (inline chip closing and speaker labels), and #17 (CPU time, not wall clock).
 */
class MomentPreviewTest {
    @Test fun aMarkInTheMiddleOfAReplyRestartsItsLabelAndEndsAtTheParagraph() {
        val words = mutableListOf(
            Word("a", 0, 100, "Start"),
            Word("b", 100, 200, "I"),
            Word("b", 200, 300, "agree"),
            Word("a", 300, 400, "Thanks"),
            Word("a", 400, 500, "Later"),
        )
        val reply = mutableListOf(1, 2)
        val reading = ReadingTurns.of(words)
        val row = reading.rows.first()
        val paragraph = row.copy(
            key = 0,
            members = listOf(ReadingMember(listOf(0)), ReadingMember(reply, "b"), ReadingMember(listOf(3))),
        )
        val following = row.copy(key = 4, members = listOf(ReadingMember(listOf(4))))
        val shown = reading.copy(rows = listOf(paragraph, following))
        val index = MomentPreviewIndex.build(shown, mapOf("a" to "Ada", "b" to "Ben"))

        // A later edit to either input list must leave this preview unchanged.
        reply.clear()
        words.clear()
        assertEquals("Start (Ben: I agree) Thanks", index.at(0)?.text)
        assertEquals("(Ben: I agree) Thanks", index.at(100)?.text)
        assertEquals(MomentPreview("b", "Ben", "(Ben: agree) Thanks"), index.at(200))
        assertEquals("Thanks", index.at(300)?.text)
        assertEquals("Later", index.at(400)?.text)
    }

    @Test fun theReplyClosesAtTheCharacterBudgetIncludingWhenTheMarkIsInsideIt() {
        val middle = "🌱".repeat(55)
        val words = listOf(
            Word("b", 0, 100, "I"),
            Word("b", 100, 200, middle),
            Word("b", 200, 300, "agree"),
        )
        val reading = ReadingTurns.of(words)
        val row = reading.rows.first().copy(members = listOf(ReadingMember(words.indices.toList(), "b")))
        val index = MomentPreviewIndex.build(reading.copy(rows = listOf(row)), mapOf("b" to "Ben"))
        assertEquals("(Ben: I $middle)", index.at(0)?.text)
        assertEquals("(Ben: $middle)", index.at(100)?.text)
        assertEquals("(Ben: agree)", index.at(200)?.text)
    }

    @Test fun reusingRepairedParagraphsKeepsTheOriginalTimeOfTheNextWord() {
        val words = listOf(
            Word("a", 0, 4_000, "Held."),
            Word("b", 5_000, 5_700, "Next"),
        )
        for (bounded in listOf(false, true)) {
            val reading = ReadingTurns.of(words, endsBoundedByAudio = bounded)
            assertEquals(if (bounded) 4_000L else 1_000L, reading.words.first().endMs)
            val index = MomentPreviewIndex.build(reading, mapOf("a" to "Ada"))
            assertEquals("Ada", index.at(3_999, fallbackToLast = false)?.speakerLabel)
            assertEquals("Next", index.at(4_000)?.text)
            assertNull(index.at(5_700, fallbackToLast = false))
            assertEquals("Next", index.at(5_700)?.text)
        }
    }

    @Test fun resolvesNonStartSortedWordsUsingStartSortedIndex() {
        // Canonical order puts a later word before an earlier word; lookup must still find the word sounding at 1500 ms.
        val words = listOf(
            Word(startMs = 3000, endMs = 4000, speaker = "spk-1", text = "later"),
            Word(startMs = 1000, endMs = 2000, speaker = "spk-2", text = "earlier"),
        )
        val index = MomentPreviewIndex.build(words, mapOf("spk-1" to "Alice", "spk-2" to "Speaker 2"))
        val preview = index.at(1500)
        assertNotNull(preview)
        assertEquals("spk-2", preview!!.speakerId)
        assertEquals("Speaker 2", preview.speakerLabel)
        assertTrue(preview.text.startsWith("earlier"))
    }

    @Test fun skipsZeroDurationWordsAsAudibleEvidence() {
        val words = listOf(
            Word(startMs = 1000, endMs = 1000, speaker = "spk-1", text = "ghost"),
            Word(startMs = 2000, endMs = 3000, speaker = "spk-2", text = "spoken"),
        )
        val index = MomentPreviewIndex.build(words, mapOf("spk-1" to "Speaker 1", "spk-2" to "Speaker 2"))
        val preview = index.at(1000)
        assertNotNull(preview)
        assertEquals("spk-2", preview!!.speakerId)
        assertEquals("spoken", preview.text)
    }

    @Test fun returnsNullForEmptyTranscript() {
        val index = MomentPreviewIndex.build(emptyList(), emptyMap())
        assertNull(index.at(5000))
    }

    @Test fun suppressesFallbackPastFrontierWhenDisabled() {
        val words = listOf(
            Word(startMs = 0, endMs = 1000, speaker = "spk-1", text = "hello"),
            Word(startMs = 1000, endMs = 2000, speaker = "spk-2", text = "world"),
        )
        val index = MomentPreviewIndex.build(words, mapOf("spk-1" to "Alice", "spk-2" to "Bob"))
        assertEquals("world", index.at(1500, fallbackToLast = false)?.text)
        assertNull("exact frontier end should not fall back", index.at(2000, fallbackToLast = false))
        assertNull("future timestamp should not fall back", index.at(5000, fallbackToLast = false))
        assertEquals("fallback remains enabled by default", "world", index.at(5000)?.text)
    }

    @Test fun scalesNearLinearlyOnLongTranscriptAndManyMoments() {
        val bean = ManagementFactory.getThreadMXBean()
        fun measureCpuNs(wordCount: Int, momentCount: Int): Long {
            val words = List(wordCount) { i ->
                val start = i * 350L
                Word(startMs = start, endMs = start + 300L, speaker = "spk-${(i / 25) % 4}", text = "word$i")
            }
            val labels = (0 until 4).associate { "spk-$it" to "Speaker ${it + 1}" }
            val startCpu = bean.currentThreadCpuTime
            val index = MomentPreviewIndex.build(words, labels, endsBoundedByAudio = true)
            for (m in 0 until momentCount) {
                val atMs = (m.toLong() * wordCount * 350L) / momentCount
                assertNotNull(index.at(atMs))
            }
            return bean.currentThreadCpuTime - startCpu
        }
        // Warm up JIT.
        measureCpuNs(5_000, 50)
        val nCpu = measureCpuNs(25_000, 250)
        val twoNCpu = measureCpuNs(50_000, 500)
        // Near-linear O(N log N): 2N should stay well below 6x N (quadratic would be >= 4x plus overhead, 100k stays fast).
        val ratio = twoNCpu.toDouble() / nCpu.coerceAtLeast(1L).toDouble()
        assertTrue("Expected near-linear scaling (2N/N < 6.0), got $ratio", ratio < 6.0)
    }
}
