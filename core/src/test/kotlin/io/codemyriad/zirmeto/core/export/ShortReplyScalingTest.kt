package io.codemyriad.zirmeto.core.export

import io.codemyriad.zirmeto.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

class ShortReplyScalingTest {
    // Each five-second slot contains a two-block host with a short reply touching both blocks.
    // Alternating hosts keep the end of one paragraph separate from the start of the next.
    private fun conversation(count: Int): List<Word> = buildList(count * WORDS_PER_REPLY) {
        repeat(count) { index ->
            val start = index * 5_000L
            val host = if (index % 2 == 0) "A" else "C"
            repeat(6) { word ->
                val at = start + word * 200L
                add(Word(host, at, at + 170, "before"))
            }
            add(Word("B", start + 1120, start + 1310, "yes"))
            repeat(6) { word ->
                val at = start + 1300 + word * 200L
                add(Word(host, at, at + 170, "after"))
            }
        }
    }

    private fun checkReplies(reading: ReadingTranscript, count: Int) {
        assertEquals(count, reading.rows.size)
        reading.rows.forEachIndexed { index, row ->
            assertEquals(if (index % 2 == 0) "A" else "C", row.speaker)
            assertEquals(3, row.members.size)
            val first = index * WORDS_PER_REPLY
            assertEquals(ReadingMember(listOf(first + 6), "B"), row.members[1])
            assertEquals((first until first + WORDS_PER_REPLY).toList(), row.members.flatMap { it.wordIndices })
        }
    }

    // The JUnit timeout only protects against hangs. Measure CPU on the calling thread, outside fixture and result checks.
    @Test(timeout = 300_000L)
    fun twiceAsManyInterruptedTurnsStayBelowQuadraticGrowth() {
        val clock = ManagementFactory.getThreadMXBean()
        assertTrue("JDK 17 must provide calling-thread CPU time", clock.isCurrentThreadCpuTimeSupported)
        val wasEnabled = clock.isThreadCpuTimeEnabled
        if (!wasEnabled) clock.isThreadCpuTimeEnabled = true
        try {
            val short = conversation(REPLIES / 2)
            val long = conversation(REPLIES)
            val warm = conversation(REPLIES / 8)
            repeat(3) { checkReplies(ReadingTurns.of(warm, endsBoundedByAudio = true), REPLIES / 8) }
            val halfCpu = ArrayList<Long>()
            val fullCpu = ArrayList<Long>()
            repeat(SAMPLES) { round ->
                val order = if (round % 2 == 0) listOf(short, long) else listOf(long, short)
                for (input in order) {
                    val began = clock.currentThreadCpuTime
                    val reading = ReadingTurns.of(input, endsBoundedByAudio = true)
                    val elapsed = clock.currentThreadCpuTime - began
                    if (input === long) fullCpu += elapsed else halfCpu += elapsed
                    checkReplies(reading, input.size / WORDS_PER_REPLY)
                }
            }
            val small = halfCpu.sorted()[SAMPLES / 2]
            val large = fullCpu.sorted()[SAMPLES / 2]
            assertTrue("CPU clock must resolve both inputs", small > 0 && large > 0)
            val growth = large.toDouble() / small
            println("Short reply CPU ns half=$halfCpu full=$fullCpu growth=$growth")
            if (System.getenv("ZIRMETO_PERF_GATE") == "1") {
                assertTrue("Short reply CPU grew $growth times for twice the words", growth < MAX_CPU_GROWTH)
            }
        } finally {
            if (!wasEnabled) clock.isThreadCpuTimeEnabled = false
        }
    }

    private companion object {
        const val REPLIES = 7_920 // Eleven hours at one reply per five seconds, 102,960 words.
        const val WORDS_PER_REPLY = 13
        const val SAMPLES = 5
        const val MAX_CPU_GROWTH = 3.5
    }
}
