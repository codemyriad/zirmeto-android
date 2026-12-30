package io.codemyriad.zirmeto.engine.decode

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.audio.Pcm16Mono
import io.codemyriad.zirmeto.core.requireUser
import java.nio.ByteBuffer

/** The mean of the channels of decoded audio, in an array that is used again for the next packet. */
internal class CodecMono {
    var samples = FloatArray(0)
        private set
    private val pcm = Pcm16Mono()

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
            pcm.read(buffer.asShortBuffer(), frames, channels, samples)
        }
    }
}
