package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PcmFileTest {
    @Test fun diskAudioKeepsTheClockAndReadsAcrossIoBoundaries() {
        val file = File.createTempFile("pcm-test", ".pcm")
        PcmFile(file).use { audio ->
            val block = FloatArray(4096) { it / 4096f }
            repeat(1000) { audio.append(block, block.size) }
            assertEquals(4_096_000, audio.sampleCount)
            assertEquals(256_000L, audio.durationMs)
            assertEquals(audio.sampleCount * 4L, file.length())
            val read = audio.read(4090, 16000)
            assertArrayEquals(FloatArray(16000) { block[(4090 + it) % block.size] }, read, 0f)
            // Reusing the decoder's borrowed array cannot change previously written samples.
            block.fill(-1f)
            assertEquals(0f, audio.read(0, 1)[0], 0f)
        }
        assertFalse(file.exists())
    }

    @Test fun twoThreadsCanReadDifferentWindowsAtOnce() {
        val samples = FloatArray(400_000) { it.toFloat() }
        PcmFile(File.createTempFile("pcm-test", ".pcm")).use { audio ->
            audio.append(samples, samples.size)
            val wrong = java.util.concurrent.atomic.AtomicInteger()
            val readers = listOf(0, 200_000).map { base ->
                kotlin.concurrent.thread {
                    repeat(300) { i ->
                        val start = base + i * 100
                        val expected = samples.copyOfRange(start, start + 100_000)
                        if (!audio.read(start, 100_000).contentEquals(expected)) wrong.incrementAndGet()
                    }
                }
            }
            readers.forEach { it.join() }
            assertEquals(0, wrong.get())
        }
    }

    @Test fun bulkPcmPreservesLittleEndianSamplesAndWindowOffsets() {
        val file = File.createTempFile("pcm-test", ".pcm")
        val samples = FloatArray(240_009) { (it % 256 - 128) / 128f }
        samples[0] = 1f
        samples[1] = -0f
        PcmFile(file).use { audio ->
            audio.append(samples, samples.size - 1)
            assertArrayEquals(byteArrayOf(0, 0, -128, 63, 0, 0, 0, -128), file.inputStream().use { it.readNBytes(8) })
            val out = FloatArray(240_002) { 2f }
            audio.readInto(5, 128_000, out, 1)
            audio.readInto(128_005, 112_000, out, 128_001)
            assertEquals(2f, out.first(), 0f)
            assertEquals(2f, out.last(), 0f)
            assertArrayEquals(samples.copyOfRange(5, 240_005), out.copyOfRange(1, 240_001), 0f)
            audio.readInto(audio.sampleCount, 0, out, out.size)
            assertThrows(IllegalArgumentException::class.java) { audio.readInto(0, 160_001, out, 0) }
            assertThrows(IllegalArgumentException::class.java) { audio.readInto(0, 1, out, Int.MAX_VALUE) }
            assertThrows(IllegalArgumentException::class.java) { audio.readInto(audio.sampleCount, 1, out, 0) }
        }
    }

    @Test fun readsAreBoundedAndFailureDeletesTemporaryAudio() {
        val file = File.createTempFile("pcm-test", ".pcm")
        try {
            PcmFile(file).use { audio ->
                audio.append(FloatArray(11 * Limits.ASR_RATE), 11 * Limits.ASR_RATE)
                audio.read(0, 11 * Limits.ASR_RATE)
                fail("Readers must not allocate recording-sized slices")
            }
        } catch (_: IllegalArgumentException) { }
        assertFalse(file.exists())
    }
}
