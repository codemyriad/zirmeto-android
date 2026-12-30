package io.codemyriad.zirmeto.core.audio

import io.codemyriad.zirmeto.core.audio.whistle.WhistleResampler

/**
 * Explicit job decoder policy. Parakeet keeps its existing seek/kernel behavior. Included uses the original clock:
 * 48 kHz uses the desktop FIR; 16 kHz is unchanged; other supported rates use the existing sinc conversion.
 * Resume keeps the input history. The FIR skips earlier outputs. For the sinc, start at the block containing
 * the first wanted sample so the sink still gets the same partial first block, then the same full blocks.
 */
class DecoderResampler(
    rate: Int,
    initialFrame: Long,
    firstOutput: Long,
    included: Boolean,
    sink: (FloatArray, Int) -> Unit,
) {
    private val desktop = included && rate == SOURCE_RATE
    init {
        // Compressed streams start at zero. Only PCM WAV can supply a known absolute frame,
        // with a full second of lead-in for the filter and the partial first output block.
        if (included && initialFrame != 0L) {
            require(initialFrame in 0L..withLeadIn(rate, firstOutput))
            require(!desktop || initialFrame % DECIMATION == 0L)
        }
    }

    private var skip = if (included && !desktop) firstOutput % RESAMPLED_BLOCK else 0L
    private val output: (FloatArray, Int) -> Unit = { samples, size ->
        val drop = minOf(skip, size.toLong()).toInt()
        skip -= drop
        if (drop == 0) {
            sink(samples, size)
        } else if (drop < size) {
            sink(samples.copyOfRange(drop, size), size - drop)
        }
    }

    // The desktop filter numbers its outputs relative to the first input frame. The sinc uses absolute positions.
    private val fir = if (desktop) WhistleResampler(rate, firstOutput - initialFrame / DECIMATION, sink) else null
    private val legacy = if (fir == null) {
        StreamingResampler(
            rate,
            initialFrame,
            firstOutput - skip,
            output,
        )
    } else {
        null
    }

    fun push(samples: FloatArray, offset: Int, count: Int) {
        if (fir != null) {
            if (offset == 0) {
                fir.accept(samples, count)
            } else {
                fir.accept(samples.copyOfRange(offset, offset + count))
            }
        } else {
            requireNotNull(legacy).push(samples, offset, count)
        }
    }

    fun silence(count: Long) {
        val zeros = FloatArray(SILENCE_BLOCK)
        var remaining = count
        while (remaining > 0) {
            val size = minOf(remaining, zeros.size.toLong()).toInt()
            push(zeros, 0, size)
            remaining -= size
        }
    }

    fun finish() {
        if (fir != null) fir.finish() else legacy!!.finish()
    }

    companion object {
        private const val SOURCE_RATE = 48000
        private const val DECIMATION = SOURCE_RATE / VAD_SAMPLE_RATE
        private const val SILENCE_BLOCK = 4096

        private fun withLeadIn(rate: Int, firstOutput: Long): Long =
            (firstOutput * rate / VAD_SAMPLE_RATE - rate).coerceAtLeast(0L)

        /** Skip only whole WAV reads. At 48 kHz a group of three reads also preserves the FIR's phase. */
        internal fun wavStart(rate: Int, firstOutput: Long, included: Boolean, blockFrames: Int, frames: Long): Long {
            val seek = withLeadIn(rate, firstOutput)
            if (!included) return seek
            val stride = if (rate == SOURCE_RATE) blockFrames * DECIMATION else blockFrames
            return minOf(seek, frames - 1) / stride * stride
        }
    }
}
