package io.codemyriad.zirmeto.engine.decode

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.requireUser
import java.nio.ByteBuffer

/** The mean of the channels of decoded audio, in an array that is used again for the next packet. */
internal class CodecMono {
    var samples = FloatArray(0)
        private set
    private var pcm = ShortArray(0)

    /** Reads [frames] frames from the position of [buffer]. They are 16-bit integers, or floats if [float]. */
    fun read(buffer: ByteBuffer, frames: Int, channels: Int, float: Boolean) {
        if (samples.size < frames) samples = FloatArray(frames)
        if (float) {
            for (frame in 0 until frames) {
                var sum = 0f
                repeat(channels) {
                    val sample = buffer.float
                    requireUser(sample.isFinite(), Failure.AUDIO)
                    sum += sample
                }
                samples[frame] = sum / channels
            }
        } else {
            // One copy for the packet: a call for each sample of a codec buffer is slower.
            val size = frames * channels
            if (pcm.size < size) pcm = ShortArray(size)
            buffer.asShortBuffer().get(pcm, 0, size)
            var at = 0
            for (frame in 0 until frames) {
                var sum = 0f
                repeat(channels) { sum += pcm[at++] / PCM16_SCALE }
                samples[frame] = sum / channels
            }
        }
    }

    private companion object {
        const val PCM16_SCALE = 32768f
    }
}
