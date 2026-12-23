package io.codemyriad.zirmeto.engine.decode

import android.util.Log

/** Decodes consecutive 48 kHz mono Opus packets. One stream, one thread at a time. */
internal interface OpusPacketDecoder : AutoCloseable {
    /** Fills [pcm] with the packet's samples and returns how many, or a value below 1 when it cannot be decoded. */
    fun decode(packet: ByteArray, pcm: ShortArray): Int
}

/** Opens a decoder for one stream; null sends the whole stream to the platform's decoder. */
internal fun interface OpusDecoderFactory {
    fun open(): OpusPacketDecoder?
}

/**
 * libopus in its fixed-point build, called directly.
 *
 * MediaCodec needs at least one exchange with another process for each 20 ms packet, which on a mid-range phone
 * costs more than ten times the decoding itself. Android's own decoder is the same library in the same fixed-point
 * mode, so the samples are equal where the platform has not changed it.
 */
internal class NativeOpusDecoder private constructor(private var handle: Long) : OpusPacketDecoder {
    override fun decode(packet: ByteArray, pcm: ShortArray): Int {
        check(handle != 0L) { "Opus decoder is closed" }
        return OpusDecoderLibrary.decode(handle, packet, pcm)
    }

    override fun close() {
        val open = handle
        handle = 0L
        if (open != 0L) OpusDecoderLibrary.close(open)
    }

    companion object : OpusDecoderFactory {
        override fun open(): NativeOpusDecoder? {
            val handle = if (OpusDecoderLibrary.available) OpusDecoderLibrary.open() else 0L
            return if (handle != 0L) NativeOpusDecoder(handle) else null
        }
    }
}

/**
 * libzirmeto_opus_decoder binds `Java_io_codemyriad_zirmeto_engine_decode_OpusDecoderLibrary_*`, so the package and
 * name must match it. It is apart from `libzirmeto_opus`, which holds the floating-point encoder.
 */
object OpusDecoderLibrary {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("zirmeto_opus_decoder")
            true
        } catch (error: UnsatisfiedLinkError) {
            Log.w("Zirmeto", "The Opus decoder library is unavailable; using the platform decoder", error)
            false
        }
    }

    /** Returns 0 when no decoder can be made. */
    external fun open(): Long

    /** Returns the sample count, or libopus's negative error code. */
    external fun decode(handle: Long, packet: ByteArray, pcm: ShortArray): Int

    external fun close(handle: Long)
}
