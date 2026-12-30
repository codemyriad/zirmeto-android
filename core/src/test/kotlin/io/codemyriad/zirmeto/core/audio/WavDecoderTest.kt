package io.codemyriad.zirmeto.core.audio

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.format.OggOpus
import org.junit.Assert.*
import org.junit.Test

class WavDecoderTest {
    @Test fun truncatedFrameTimesStayContiguous() {
        for ((rate, frame) in listOf(48000 to 1024, 44100 to 1024, 44100 to 1152, 16000 to 1024, 48000 to 960)) {
            var next: Long? = null
            repeat(2000) { index ->
                val start = index.toLong() * frame
                // Extractors and codecs report whole microseconds, truncated.
                val position = WavDecoder.framePosition(start * 1_000_000 / rate, rate, next)
                assertEquals("$rate Hz frame $index", start, position)
                next = start + frame
            }
        }
    }

    /** Frame positions are Long: at 96 kHz, 36 h is more than 2^31 frames, and 48 kHz passes 2^31 after 12.4 h. */
    @Test fun framePositionsPastTwoToTheThirtyOneStayExact() {
        val hours36Us = Limits.MAX_TRANSCRIBE_MS * 1000
        assertEquals(12_441_600_000L, WavDecoder.framePosition(hours36Us, 96000, null))
        var next: Long? = null
        val firstUs = 13L * 3600 * 1_000_000
        repeat(100) { index ->
            val start = firstUs * 48 / 1000 + index * 1024L
            assertTrue(start > Int.MAX_VALUE)
            assertEquals(start, WavDecoder.framePosition(start * 1_000_000 / 48000, 48000, next))
            next = start + 1024
        }
    }

    @Test fun realContainerGapsAndOverlapsKeepTheirClock() {
        assertEquals(96000L, WavDecoder.framePosition(2_000_000, 48000, 48000))
        assertEquals(24000L, WavDecoder.framePosition(500_000, 48000, 48000))
        assertEquals(0L, WavDecoder.framePosition(-20_000, 48000, null))
        // A first buffer has nothing to continue, so even a sub-millisecond start offset is kept.
        assertEquals(43L, WavDecoder.framePosition(900, 48000, null))
        assertEquals(0L, WavDecoder.framePosition(900, 48000, 0))
        // Timestamp jitter below a millisecond is not a gap.
        assertEquals(48000L, WavDecoder.framePosition(1_000_900, 48000, 48000))
        assertEquals(48096L, WavDecoder.framePosition(1_002_000, 48000, 48000))
    }

    private fun wav(rate: Int, channels: Int, pcm: ShortArray, extraChunk: Boolean = true): java.io.File {
        val data = java.nio.ByteBuffer.allocate(pcm.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN).also { b -> pcm.forEach { b.putShort(it) } }.array()
        val out = java.io.ByteArrayOutputStream()
        fun u32(v: Int) = out.write(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun u16(v: Int) = out.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
        out.write("RIFF".toByteArray()); u32(0); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); u32(16); u16(1); u16(channels); u32(rate); u32(rate * channels * 2); u16(channels * 2); u16(16)
        if (extraChunk) { out.write("LIST".toByteArray()); u32(3); out.write(byteArrayOf(1, 2, 3, 0)) }
        out.write("data".toByteArray()); u32(data.size); out.write(data)
        return java.io.File.createTempFile("decoder", ".wav").also { it.writeBytes(out.toByteArray()); it.deleteOnExit() }
    }

    @Test fun blockWavReaderMatchesWholeFileConversion() {
        val random = kotlin.random.Random(3)
        for ((rate, channels) in listOf(48000 to 2, 44100 to 1, 16000 to 1, 8000 to 2)) {
            val frames = rate * 3 + 17
            val pcm = ShortArray(frames * channels) { random.nextInt(-32768, 32768).toShort() }
            // The previous whole-file reader: average channels at the source rate, then convert.
            val mono = FloatArray(frames) { f -> var sum = 0f; repeat(channels) { sum += pcm[f * channels + it] / 32768f }; sum / channels }
            val expected = resampleTo16k(mono, rate)
            val file = wav(rate, channels, pcm)
            val audio = java.io.RandomAccessFile(file, "r").use { it.seek(OggOpus.HEAD_BYTES.toLong()); WavDecoder.decodeWav(it) }
            assertEquals(16000, audio.sampleRate)
            assertArrayEquals("$rate Hz x$channels", expected, audio.samples, 1e-5f)
        }
    }

    @Test fun pcm16EndsWithOnlyTheFramesFromThePartialBlock() {
        for (channels in 1..2) {
            val count = 32768 / channels + 3
            val data = ShortArray(count * channels) { (it * 16339).toShort() }
            val expected = FloatArray(count) { i ->
                if (channels == 1) data[i] / 32768f else (data[2 * i] / 32768f + data[2 * i + 1] / 32768f) / 2
            }
            val file = wav(16000, channels, data, extraChunk = true)
            try {
                val output = java.io.RandomAccessFile(file, "r").use { WavDecoder.decodeWav(it, included = true) }
                assertArrayEquals(expected, output.samples, 0f)
            } finally {
                file.delete()
            }
        }
    }

    @Test fun canonicalWavResumeSeeksAndKeepsTheExactTail() {
        val random = kotlin.random.Random(83)
        val formats = listOf(
            8000 to 1,
            16000 to 2,
            22050 to 1,
            44100 to 2,
            44101 to 1,
            48000 to 1,
            48000 to 2,
            96000 to 1,
        )
        for ((rate, channels) in formats) {
            val pcm = ShortArray((rate * 10 + 7) * channels) { random.nextInt().toShort() }
            val file = wav(rate, channels, pcm)
            try {
                checkWavTail(file, "$rate Hz x$channels")
            } finally {
                file.delete()
            }
        }
    }

    private fun checkWavTail(file: java.io.File, format: String) {
        java.io.RandomAccessFile(file, "r").use { source ->
            val full = WavDecoder.decodeWav(source, included = true).samples
            for (resume in listOf(1, 9 * 16000 + 123, full.lastIndex, full.size, full.size + 1)) {
                val tail = PcmBuilder(full.size)
                var start = -1L
                var firstPosition = -1L
                WavDecoder.decodeWav(source, tail::append, false, resume.toLong(), true) { position, _ ->
                    if (start < 0) {
                        start = source.filePointer
                        firstPosition = position
                    }
                }
                val message = "$format from $resume"
                val expected = full.copyOfRange(minOf(resume, full.size), full.size)
                assertArrayEquals(message, expected, tail.build(), 0f)
                assertEquals(message, resume * 1000L / 16000, firstPosition)
                if (resume > 16000) assertTrue(message, start >= 64 * 1024)
            }
        }
    }

    @Test fun aLongWavResumeKeepsTheFilePositionInLongs() {
        val frames = 36L * 3600 * 16000
        val blockFrames = 32768
        val from = DecoderResampler.wavStart(16000, frames - 123, true, blockFrames, frames)
        assertTrue(from * 2 > Int.MAX_VALUE)
        assertEquals(0L, from % blockFrames)
        assertTrue(frames - 123 - from in 16000L until 16000L + blockFrames)
    }

    @Test fun wavProgressTracksDecodedFramesWithoutChangingAudio() {
        val file = wav(48000, 2, ShortArray(48000 * 2 * 3))
        val updates = mutableListOf<Pair<Long, Long?>>()
        val emitted = PcmBuilder(48000)
        try {
            val audio = java.io.RandomAccessFile(file, "r").use {
                WavDecoder.decodeWav(it, onSamples = emitted::append) { decoded, total -> updates.add(decoded to total) }
            }
            assertArrayEquals(audio.samples, emitted.build(), 0f)
            assertEquals(0L to 3000L, updates.first())
            assertEquals(audio.durationMs to 3000L, updates.last())
            assertTrue(updates.size > 2)
            assertTrue(updates.zipWithNext().all { (a, b) -> a.first <= b.first })
            assertTrue(updates.all { it.second == 3000L })
        } finally { file.delete() }
    }

    @Test fun growableBufferKeepsEverySampleAndTrimsOnlyWrongGuesses() {
        val builder = PcmBuilder(16000)
        val chunk = FloatArray(1000) { it.toFloat() }
        repeat(50) { builder.append(chunk, 1000) }
        assertEquals(50_000, builder.size)
        val samples = builder.build()
        assertEquals(50_000, samples.size)
        assertEquals(999f, samples[49_999])
        val exact = PcmBuilder(16000).apply { repeat(16) { append(chunk, 1000) } }
        assertSame(exact.build(), exact.build())
    }

    @Test fun durationCapAndMemoryGuard() {
        assertEquals(129_600_000L, Limits.MAX_TRANSCRIBE_MS)
        assertTrue((Limits.MAX_TRANSCRIBE_MS + 1000) * Limits.ASR_RATE / 1000 < Int.MAX_VALUE)
        assertTrue(Limits.memoryAllows(3_600_000, 400L shl 20))
        assertFalse(Limits.memoryAllows(3_600_000, 200L shl 20))
        try { Limits.requireDuration(Limits.MAX_TRANSCRIBE_MS + 1); fail() } catch (e: UserFacingException) { assertEquals(Failure.LONG, e.failure) }
    }
}
