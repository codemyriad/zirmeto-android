package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

class Pcm16MonoTest {
    @Test fun everyMonoValueAndStereoSumMatchesScalingEachSampleFirst() {
        val reader = Pcm16Mono()
        val left = ShortArray(65536) { (it + Short.MIN_VALUE).toShort() }
        val mono = FloatArray(left.size)
        reader.read(ShortBuffer.wrap(left), left.size, 1, mono)
        assertArrayEquals(FloatArray(left.size) { left[it] / 32768f }, mono, 0f)
        // Fixing the right channel at each extreme covers both halves of the range of sums, including zero.
        for (right in listOf(Short.MIN_VALUE, Short.MAX_VALUE)) {
            val stereo = ShortArray(2 * left.size) { if (it % 2 == 0) left[it / 2] else right }
            val expected = FloatArray(left.size) { (left[it] / 32768f + right / 32768f) / 2 }
            reader.read(ShortBuffer.wrap(stereo), left.size, 2, mono)
            assertArrayEquals(expected, mono, 0f)
        }
    }

    @Test fun readsOnlyTheRequestedFramesFromTheCurrentPosition() {
        val reader = Pcm16Mono()
        val bytes = ByteBuffer.allocateDirect(18).order(ByteOrder.LITTLE_ENDIAN)
        val input = bytes.asShortBuffer()
        input.put(shortArrayOf(123, 17, -16, 3, -5, Short.MIN_VALUE, 19, -20, 456))
        input.position(1)
        val mono = FloatArray(3) { 2f }
        reader.read(input, 2, 2, mono)
        assertArrayEquals(floatArrayOf(1f / 65536, -1f / 32768, 2f), mono, 0f)
        reader.read(input, 1, 1, mono)
        reader.read(input, 0, 1, mono)
        assertArrayEquals(floatArrayOf(-1f, -1f / 32768, 2f), mono, 0f)
        assertEquals(6, input.position())
        assertThrows(IllegalArgumentException::class.java) { reader.read(input, 2, 2, mono) }
        assertThrows(IllegalArgumentException::class.java) { reader.read(input, Int.MAX_VALUE, 2, mono) }
        assertThrows(IllegalArgumentException::class.java) { reader.read(input, 1, 3, mono) }
        assertThrows(IllegalArgumentException::class.java) { reader.read(input, 1, 1, FloatArray(0)) }
        assertEquals(6, input.position())
    }
}
