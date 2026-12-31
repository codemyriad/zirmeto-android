package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test

class OmxBatchesTest {
    @Test fun fourPacketsGoInAndTheirAnswersComeOutOneAtATime() {
        for ((rate, count) in listOf(44100 to 1152, 16000 to 576)) {
            val batches = Mp3Batches(rate, 2, separateOutputs = true)
            val times = List(7) { 17L + it * count * 1_000_000L / rate }
            assertEquals(4 * Mp3Frame.MAX_BYTES, batches.bufferBytes)
            for (input in times.chunked(4)) {
                var room = batches.bufferBytes
                for (time in input) {
                    assertFalse(batches.full)
                    assertEquals(0, batches.add(time, Mp3Frame.MAX_BYTES.toLong(), room)?.size)
                    room -= Mp3Frame.MAX_BYTES
                }
                assertEquals(input.size == 4, batches.full)
                batches.close()
            }
            batches.close()
            for ((i, time) in times.withIndex()) {
                val frames = if (i == 0) count - Mp3Batches.DELAY else count
                val reported = time + if (i % 2 == 0) 1L else -1L
                val packet = batches.take(reported, frames, rate, 2).single()
                assertEquals(DecodedPacket(time, frames), packet)
            }
            assertThrows(IllegalStateException::class.java) { batches.end() }
            val tail = DecodedPacket(750_000L, Mp3Batches.DELAY)
            assertEquals(listOf(tail), batches.take(tail.timeUs, tail.frames, rate, 2))
            batches.end()
        }
    }

    @Test fun unexpectedBuffersAndASecondSeekRequireAnOrdinaryRead() {
        fun refused(answer: Mp3Batches.() -> Unit) {
            val batches = Mp3Batches(48_000, 1, separateOutputs = true)
            batches.add(100L, 192, batches.bufferBytes)
            batches.add(24_100L, 192, batches.bufferBytes - 192)
            batches.close()
            assertThrows(IllegalStateException::class.java) { batches.answer() }
        }
        val first = 1152 - Mp3Batches.DELAY
        refused { take(100, first + 1152, 48_000, 1) }
        refused { take(100, 1152, 48_000, 1) }
        refused { take(100, first, 44_100, 1) }
        refused { take(100, first, 48_000, 2) }
        refused { take(24_100, first, 48_000, 1) }
        refused { take(117, first, 48_000, 1) }
        refused { take(Long.MIN_VALUE, first, 48_000, 1) }
        refused { flush() }
        refused { end() }
    }

    @Test fun theQueueOfUnansweredPacketsIsBounded() {
        val batches = Mp3Batches(48_000, 1, separateOutputs = true)
        repeat(64) {
            batches.add(it * 24_000L, 192, batches.bufferBytes)
            batches.close()
        }
        batches.add(64 * 24_000L, 192, batches.bufferBytes)
        assertThrows(IllegalStateException::class.java) { batches.close() }
    }
}
