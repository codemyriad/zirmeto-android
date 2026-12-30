package io.codemyriad.zirmeto.core.audio

import java.nio.ShortBuffer

/** Converts one block of interleaved PCM16 to mono. Each reader reuses its own scratch space. */
class Pcm16Mono {
    private var pcm = ShortArray(0)

    /** Consume [frames] frames from [source] at its current position. Leave the tail of [output] alone. */
    fun read(source: ShortBuffer, frames: Int, channels: Int, output: FloatArray) {
        require(channels in 1..2)
        require(frames in 0..output.size && frames <= source.remaining() / channels)
        val count = frames * channels
        if (pcm.size < count) pcm = ShortArray(count)
        val block = pcm
        source.get(block, 0, count)
        if (channels == 1) {
            for (i in 0 until frames) output[i] = block[i] * SCALE
        } else {
            // The sum fits in 17 signed bits, so Float represents it exactly. Both scales are powers of two.
            for (i in 0 until frames) output[i] = (block[2 * i] + block[2 * i + 1]) * STEREO_SCALE
        }
    }

    private companion object {
        const val SCALE = 1f / 32768f
        const val STEREO_SCALE = SCALE / 2
    }
}
