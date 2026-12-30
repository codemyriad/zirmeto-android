package io.codemyriad.zirmeto.core.audio

import io.codemyriad.zirmeto.core.audio.whistle.WhistleResampler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DecoderResamplerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun resumingTheCanonicalDecoderKeepsTheExactSamplesAndBlockBoundaries() {
        // Compare with the original policy of converting from zero and dropping the prefix.
        val random = kotlin.random.Random(297)
        for (rate in listOf(8000, 16000, 22050, 32000, 44100, 44101, 96000)) {
            val input = FloatArray(rate + 7) { random.nextFloat() * 2 - 1 }
            val full = resampleTo16k(input, rate)
            for (resume in listOf(0, 1, 4095, 4096, 4097, 8195, full.size - 1, full.size, full.size + 1)) {
                val blocks = mutableListOf<Int>()
                val resumed = mutableListOf<Float>()
                val stream = DecoderResampler(rate, 0, resume.toLong(), true) { samples, size ->
                    blocks += size
                    resumed += samples.take(size)
                }
                var at = 0
                while (at < input.size) {
                    val n = minOf(input.size - at, random.nextInt(1, 1800))
                    stream.push(input, at, n)
                    at += n
                }
                stream.finish()
                val sizes = (0 until full.size step 4096).mapNotNull { start ->
                    (minOf(full.size, start + 4096) - maxOf(start, resume)).takeIf { it > 0 }
                }
                assertEquals("$rate Hz from $resume", sizes, blocks)
                val tail = full.copyOfRange(minOf(resume, full.size), full.size)
                assertArrayEquals("$rate Hz from $resume", tail, resumed.toFloatArray(), 0f)
            }
        }
    }

    @Test fun wavDecoderSelectsDesktopFirAndResumeReproducesTheSameTail() {
        val source = ShortArray(48001) { ((it * 193) % 16384 - 8192).toShort() }
        val header = ByteBuffer.allocate(44 + source.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + source.size * 2).put("WAVEfmt ".toByteArray())
        header.putInt(16).putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(source.size * 2)
        for (sample in source) header.putShort(sample)
        val file = folder.newFile("speech.wav").also { it.writeBytes(header.array()) }
        val expected = ArrayList<Float>()
        val fir = WhistleResampler(48000) { samples, size -> expected.addAll(samples.take(size)) }
        fir.accept(FloatArray(source.size) { source[it] / 32768f })
        fir.finish()
        val included = RandomAccessFile(file, "r").use { WavDecoder.decodeWav(it, included = true).samples }
        val legacy = RandomAccessFile(file, "r").use { WavDecoder.decodeWav(it).samples }
        assertArrayEquals(expected.toFloatArray(), included, 0f)
        assertFalse(legacy.contentEquals(included))
        val resumed = ArrayList<Float>()
        RandomAccessFile(file, "r").use {
            WavDecoder.decodeWav(
                it,
                onSamples = { samples, size -> resumed.addAll(samples.take(size)) },
                retainPcm = false,
                startSample = 10000,
                included = true,
            )
        }
        assertArrayEquals(included.copyOfRange(10000, included.size), resumed.toFloatArray(), 0f)
    }
}
