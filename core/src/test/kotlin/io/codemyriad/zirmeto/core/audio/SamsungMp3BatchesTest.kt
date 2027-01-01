package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test

class SamsungMp3BatchesTest {
    @Test fun onlyTheCheckedFormats() {
        for (rate in listOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)) {
            for (channels in 0..3) {
                val expected = (rate == 44100 && channels in 1..2) || (rate == 16000 && channels == 1)
                assertEquals(expected, Mp3Batches.samsung(rate, channels) != null)
            }
        }
    }

    /** At 44.1 kHz, the second batch on the phone starts at 405964 µs. Google's decoder gives 405963. */
    @Test fun theTwoClocksStaySeparate() {
        fun firstTwoBatches(reader: Mp3Batches): Mp3Batches {
            repeat(32) {
                reader.add(it * 1152 * 1_000_000L / 44100, 418, reader.bufferBytes)
                if (reader.full) reader.close()
            }
            val first = reader.take(0L, 17903, 44100, 1)
            assertEquals(16, first.size)
            assertEquals(DecodedPacket(0, 623), first.first())
            return reader
        }
        fun samsung() = firstTwoBatches(checkNotNull(Mp3Batches.samsung(44100, 1)))
        fun google() = firstTwoBatches(Mp3Batches(44100, 1))
        assertEquals(DecodedPacket(405964, 1152), samsung().take(405964, 18432, 44100, 1).first())
        assertEquals(DecodedPacket(405963, 1152), google().take(405963, 18432, 44100, 1).first())
        assertThrows(IllegalStateException::class.java) { samsung().take(405963, 18432, 44100, 1) }
        assertThrows(IllegalStateException::class.java) { samsung().take(405965, 18432, 44100, 1) }
        assertThrows(IllegalStateException::class.java) { google().take(405964, 18432, 44100, 1) }
        assertThrows(IllegalStateException::class.java) { samsung().take(405964, 17280, 44100, 1) }
    }

    /** Group boundaries, shorter final buffers and the decoder's final zeros, as observed on device. */
    @Test fun fromTheBeginningThroughTheLastSample() {
        checkStream(44100, 1, 2298, 60017392)
        checkStream(44100, 2, 461, 12030453)
        checkStream(16000, 1, 336, 12062937)
    }

    private fun checkStream(rate: Int, channels: Int, count: Int, end: Long) {
        val (frame, delayUs) = when (rate) {
            44100 -> 1152 to 11995L
            16000 -> 576 to 33063L
            else -> error("No device observations at $rate Hz")
        }
        val batches = checkNotNull(Mp3Batches.samsung(rate, channels))
        var sent = 0
        while (sent < count) {
            val expected = mutableListOf<DecodedPacket>()
            while (!batches.full && sent < count) {
                val at = sent * frame * 1_000_000L / rate
                assertNotNull(batches.add(at, 128, batches.bufferBytes))
                expected.add(if (sent == 0) DecodedPacket(0, frame - 529) else DecodedPacket(at - delayUs, frame))
                sent++
            }
            batches.close()
            val actual = batches.take(expected.first().timeUs, expected.sumOf { it.frames }, rate, channels)
            assertEquals(expected, actual)
        }
        batches.close()
        assertEquals(listOf(DecodedPacket(end, 529)), batches.take(end, 529, rate, channels))
        batches.end()
    }

    @Test fun gapsAndSeeksRequireTheOrdinaryReader() {
        fun fresh() = checkNotNull(Mp3Batches.samsung(44100, 2))
        assertThrows(IllegalStateException::class.java) { fresh().add(1, 128, 128) }
        assertThrows(IllegalStateException::class.java) { fresh().flush() }
        for (bad in listOf(-1L, 0L, 26121L, 26123L, 52244L, Long.MAX_VALUE)) {
            val reader = fresh()
            reader.add(0, 128, 256)
            assertThrows(IllegalStateException::class.java) { reader.add(bad, 128, 128) }
        }
    }
}
