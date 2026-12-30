package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class ResamplerTest {
    private val rates = listOf(8000, 11025, 22050, 32000, 44100, 48000, 88200, 96000)
    private fun tone(hz: Double, rate: Int, seconds: Double = 1.0) =
        FloatArray((rate * seconds).toInt()) { (0.5 * sin(2 * PI * hz * it / rate)).toFloat() }
    /** RMS away from both edges, where the kernel is truncated. */
    private fun rms(samples: FloatArray, skip: Int = 400) =
        sqrt(samples.drop(skip).dropLast(skip).sumOf { it.toDouble() * it } / (samples.size - 2 * skip))

    @Test fun speechBandToneKeepsItsLevelAndPhase() {
        for (rate in rates) {
            val output = resampleTo16k(tone(1000.0, rate), rate)
            val gainDb = 20 * log10(rms(output) / (0.5 / sqrt(2.0)))
            assertEquals("$rate Hz gain", 0.0, gainDb, 0.1)
            for (j in 400 until output.size - 400) {
                assertEquals("$rate Hz sample $j", 0.5 * sin(2 * PI * 1000 * j / 16000), output[j].toDouble(), 0.01)
            }
        }
    }

    @Test fun tonesAboveEightKilohertzAreAttenuated() {
        for (rate in rates.filter { it > 16000 }) for (hz in listOf(8500.0, 10000.0, 15000.0, rate * 0.45).filter { it < rate / 2 }) {
            val level = rms(resampleTo16k(tone(hz, rate), rate)) / (0.5 / sqrt(2.0))
            assertTrue("$rate Hz input, $hz Hz tone at ${20 * log10(level)} dB", 20 * log10(level) < -35)
        }
    }

    @Test fun lengthIsTheRoundedRateRatio() {
        for (rate in rates) for (n in listOf(0, 1, 2, 3, 511, 512, 44099, 48000, 1_234_567)) {
            val output = resampleTo16k(FloatArray(n), rate)
            assertTrue("$rate Hz, $n samples -> ${output.size}", abs(output.size - n * 16000.0 / rate) <= 0.5)
        }
        val unchanged = FloatArray(1000)
        assertSame(unchanged, resampleTo16k(unchanged, 16000))
    }

    @Test fun constantSignalKeepsItsLevelUpToTheEdges() {
        for (rate in rates) {
            val output = resampleTo16k(FloatArray(rate / 10) { 0.25f }, rate)
            output.forEachIndexed { j, value -> assertEquals("$rate Hz sample $j", 0.25, value.toDouble(), 1e-5) }
        }
    }

    private fun streamed(input: FloatArray, rate: Int, random: kotlin.random.Random): FloatArray {
        val out = mutableListOf<Float>()
        val resampler = StreamingResampler(rate) { chunk, n -> repeat(n) { out += chunk[it] } }
        var at = 0
        while (at < input.size) {
            val n = minOf(input.size - at, random.nextInt(0, 5000))
            if (random.nextInt(8) == 0) resampler.push(FloatArray(n + 3).also { input.copyInto(it, 3, at, at + n) }, 3, n)
            else resampler.push(input.copyOfRange(at, at + n))
            at += n
        }
        val length = resampler.finish()
        assertEquals(length, out.size.toLong())
        assertEquals(length, resampler.produced)
        return out.toFloatArray()
    }

    @Test fun streamingInRandomBlocksEqualsWholeArray() {
        val random = kotlin.random.Random(7)
        for (rate in rates + listOf(16000, 24000, 44101)) for (n in listOf(0, 1, 37, 44100, 123_457)) {
            val input = FloatArray(n) { random.nextFloat() * 2 - 1 }
            val expected = resampleTo16k(input, rate)
            val actual = streamed(input, rate, random)
            assertArrayEquals("$rate Hz, $n samples", expected, actual, 0f)
        }
    }

    @Test fun theSamePhaseCanHaveDifferentWeightsLaterInALongRecording() {
        // At 44.1 kHz the phase repeats every 160 outputs. The two positions here straddle
        // input frame 2^32, where multiplying by the step rounds to a different fraction.
        val rate = 44100
        val first = 1_558_264_619L
        val next = first + 160
        val base = firstNeededFrame(rate, first)
        val impulse = FloatArray(520)
        impulse[(firstNeededFrame(rate, next) - base).toInt() + 37] = 1f
        fun from(output: Long): FloatArray {
            val result = mutableListOf<Float>()
            val stream = StreamingResampler(rate, base, output) { samples, size -> result += samples.take(size) }
            stream.push(impulse)
            stream.finish()
            return result.toFloatArray()
        }
        // Starting at the second window computes its own weights without any cached phase.
        val together = from(first)
        val alone = from(next)
        assertTrue(alone.first() > 0f)
        assertArrayEquals(alone, together.copyOfRange(160, together.size), 0f)
    }

    @Test fun streamingSilenceMatchesZeros() {
        val out = mutableListOf<Float>()
        StreamingResampler(44100) { chunk, n -> repeat(n) { out += chunk[it] } }.apply {
            push(FloatArray(1000) { 0.25f }); silence(10_000); push(FloatArray(1000) { -0.25f }); finish()
        }
        val expected = resampleTo16k(FloatArray(1000) { 0.25f } + FloatArray(10_000) + FloatArray(1000) { -0.25f }, 44100)
        assertArrayEquals(expected, out.toFloatArray(), 1e-6f)
    }
    @Test fun resumingAfterTheNeededHistoryDoesNotFail() {
        // A seek that lands 0.67 s past the frame a resumed output needs, as Android's extractor did on a phone.
        val output = mutableListOf<Float>()
        val stream = StreamingResampler(48000, initialFrame = 15 * 48000 + 31985, firstOutput = 15 * 16000L) { samples, size ->
            for (i in 0 until size) output += samples[i]
        }
        val input = tone(440.0, 48000, 2.0)
        stream.push(input)
        val total = stream.finish()
        assertEquals(total - 15 * 16000L, output.size.toLong())
        assertTrue(output.all { it.isFinite() })
    }

    @Test fun sixteenKilohertzInputThatStartsLateKeepsItsClock() {
        val output = mutableListOf<Float>()
        val stream = StreamingResampler(16000, initialFrame = 1000 + 250, firstOutput = 1000) { samples, size ->
            for (i in 0 until size) output += samples[i]
        }
        stream.push(FloatArray(500) { 0.5f })
        assertEquals(1000L + 250 + 500, stream.finish())
        assertEquals(750, output.size)
        assertTrue(output.take(250).all { it == 0f })
        assertTrue(output.drop(250).all { it == 0.5f })
    }

    @Test fun resumingFromTheFirstNeededFrameEqualsTheWholeConversion() {
        val random = kotlin.random.Random(3)
        for (rate in rates + 16000) {
            val input = FloatArray(rate * 3) { random.nextFloat() * 2 - 1 }
            val expected = resampleTo16k(input, rate)
            val resumeAt = 16000L + 123
            val from = firstNeededFrame(rate, resumeAt)
            assertTrue(from <= resumeAt * rate / 16000)
            val output = mutableListOf<Float>()
            StreamingResampler(rate, from, resumeAt) { samples, size -> for (i in 0 until size) output += samples[i] }.apply {
                push(input, from.toInt(), input.size - from.toInt()); finish()
            }
            assertEquals("$rate Hz", expected.size - resumeAt.toInt(), output.size)
            for (j in output.indices) assertEquals("$rate Hz sample $j", expected[resumeAt.toInt() + j], output[j], 1e-5f)
        }
    }
}
