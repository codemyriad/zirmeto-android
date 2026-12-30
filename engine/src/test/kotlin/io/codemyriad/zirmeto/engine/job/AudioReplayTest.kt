package io.codemyriad.zirmeto.engine.job

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioReplayTest {
    @Test fun onlySamplesAfterTheSavedPositionReachTheEncoder() {
        val audio = FloatArray(32_000) { it.toFloat() }
        val from = 16_000
        for (end in listOf(16_001, 18_999, 19_000, 19_001, 24_000, 31_999, 32_000)) {
            val earlier = ArrayList<Float>()
            val later = ArrayList<Float>()
            val replay = AudioReplay(from.toLong(), end.toLong()) { block, n ->
                for (i in 0 until n) earlier += block[i]
            }
            val start = replay.startFor(end.toLong()).toInt()
            assertEquals(from, start)
            for (at in start until audio.size step 3000) {
                val count = minOf(3000, audio.size - at)
                val block = FloatArray(3000)
                audio.copyInto(block, startIndex = at, endIndex = at + count)
                replay.accept(block, count) { suffix, n ->
                    if (at >= end) assertSame(block, suffix)
                    for (i in 0 until n) later += suffix[i]
                }
                block.fill(Float.NaN)
            }
            replay.requireComplete()
            assertArrayEquals(audio.copyOfRange(from, end), earlier.toFloatArray(), 0f)
            assertArrayEquals(audio.copyOfRange(end, audio.size), later.toFloatArray(), 0f)
        }
    }

    @Test fun anEmptyBlockStillLetsTheCurrentReaderNoticeAStop() {
        val calls = mutableListOf<String>()
        val replay = AudioReplay(100L, 101L) { _, n -> calls += "earlier $n" }
        for (size in listOf(0, 1, 0, 1)) {
            replay.accept(FloatArray(size), size) { _, n -> calls += "later $n" }
        }
        assertEquals(listOf("earlier 0", "earlier 1", "later 0", "later 1"), calls)
    }

    @Test fun aShortReadOrAnInconsistentPositionCannotBecomeANewCheckpoint() {
        val replay = AudioReplay(2_900_000_000L, 3_000_000_000L) { _, _ -> }
        assertThrows(RecognitionCheckpointMismatch::class.java) { replay.startFor(3_000_000_001L) }
        assertEquals(2_900_000_000L, replay.startFor(3_000_000_000L))
        replay.accept(FloatArray(19), 19) { _, _ -> error("no new samples") }
        assertThrows(RecognitionCheckpointMismatch::class.java) { replay.requireComplete() }
    }
}
