package io.codemyriad.zirmeto.core.audio.whistle

/**
 * Desktop zirmeto-fir-48k-16k-v1. Accepts mono 48 kHz or 16 kHz PCM; other rates need an explicit decoder policy.
 * The 97 fixed float32 taps accumulate in ascending order in binary64, without FMA, then round once to float32.
 * Only the true track edges are zero-padded. Call [finish] exactly once to emit the centred filter's delayed tail.
 *
 * Buffers are bounded independently of the track and decoder block sizes. [sink] borrows its array only during
 * the call and must copy any samples it retains. A sink failure aborts this instance; construct a new one to retry.
 * The first [skip] output samples are not passed on. At 48 kHz they are not computed either: each output depends only
 * on its own window of input, so the ones after them are the same.
 * This stage never high-passes recognizer PCM and does not change the legacy Parakeet resampler.
 */
class WhistleResampler(
    private val rate: Int,
    private var skip: Long = 0L,
    private val sink: (FloatArray, Int) -> Unit,
) {
    init { require(rate == INPUT_RATE || rate == OUTPUT_RATE) { "Whistle requires mono 16 or 48 kHz PCM" } }

    private val output = FloatArray(if (rate == INPUT_RATE) OUTPUT_BLOCK else 0)

    // Keep the 48 samples to the left of the first centre as zeroes. A complete window consumes
    // three input samples and leaves its remaining 94 (plus up to two pending samples) for the next one.
    private val buffer = FloatArray(if (rate == INPUT_RATE) OUTPUT_BLOCK * DECIMATION + TAPS - 1 else 0)
    private var buffered = HALF_TAPS
    private var used = 0
    private var finished = false
    private var failed = false

    fun accept(samples: FloatArray, size: Int = samples.size) {
        check(!finished && !failed) { "Whistle resampler is closed" }
        require(size in 0..samples.size)
        failed = true
        if (rate == OUTPUT_RATE) {
            val drop = minOf(skip, size.toLong()).toInt()
            skip -= drop
            if (drop == 0 && size > 0) sink(samples, size)
            if (drop in 1 until size) sink(samples.copyOfRange(drop, size), size - drop)
        } else {
            var offset = 0
            while (offset < size) {
                val count = minOf(size - offset, buffer.size - buffered)
                samples.copyInto(buffer, buffered, offset, offset + count)
                offset += count
                buffered += count
                filter()
            }
            flushOutput()
        }
        failed = false
    }

    fun finish() {
        check(!finished && !failed) { "Whistle resampler is closed" }
        finished = true
        if (rate == INPUT_RATE) {
            buffer.fill(0f, buffered, buffered + HALF_TAPS)
            buffered += HALF_TAPS
            filter()
            flushOutput()
        }
    }

    private fun filter() {
        if (buffered < TAPS) return
        val block = buffer
        val taps = coefficients
        var end = TAPS - 1
        if (skip > 0) {
            val drop = minOf(skip, (buffered - 1L - end) / DECIMATION + 1).toInt()
            skip -= drop
            end += drop * DECIMATION
        }
        // Four independent centres share each coefficient. Each sum keeps the specified tap order.
        while (end + LAST_OFFSET < buffered && used <= OUTPUT_BLOCK - PARALLEL_OUTPUTS) {
            var a = 0.0
            var b = 0.0
            var c = 0.0
            var d = 0.0
            for (tap in taps.indices) {
                val weight = taps[tap]
                val i = end - tap
                a += weight * block[i]
                b += weight * block[i + DECIMATION]
                c += weight * block[i + 2 * DECIMATION]
                d += weight * block[i + LAST_OFFSET]
            }
            output[used++] = a.toFloat()
            output[used++] = b.toFloat()
            output[used++] = c.toFloat()
            output[used++] = d.toFloat()
            end += PARALLEL_OUTPUTS * DECIMATION
            if (used == OUTPUT_BLOCK) flushOutput()
        }
        while (end < buffered) {
            var sum = 0.0
            for (tap in taps.indices) sum += taps[tap] * block[end - tap]
            output[used++] = sum.toFloat()
            end += DECIMATION
            if (used == OUTPUT_BLOCK) flushOutput()
        }
        val consumed = end - (TAPS - 1)
        block.copyInto(block, 0, consumed, buffered)
        buffered -= consumed
    }

    private fun flushOutput() {
        if (used == 0) return
        sink(output, used)
        used = 0
    }

    companion object {
        const val STAGE = "zirmeto-fir-48k-16k-v1"
        private const val INPUT_RATE = 48000
        private const val OUTPUT_RATE = 16000
        private const val DECIMATION = 3
        private const val PARALLEL_OUTPUTS = 4
        private const val LAST_OFFSET = (PARALLEL_OUTPUTS - 1) * DECIMATION
        private const val HALF_TAPS = 48
        private const val TAPS = 2 * HALF_TAPS + 1
        private const val OUTPUT_BLOCK = 1024

        // Exact float32 bit patterns from the published coefficient JSON (SHA-256 52423b16...204e74).
        // Do not recompute these with a platform libm. The test resource preserves the full source metadata.
        @Suppress("MagicNumber") // Pinned IEEE-754 coefficient bits, not calculated tuning parameters.
        private val coefficients = intArrayOf(
            923598676, 917747916, -1215253444, -1203777234, -1205448332, 938994545, 956507424,
            957722229, -1597423569, -1182901171, -1178704366, -1189377304, 968350128, 977298407,
            973723268, -1179701235, -1163808081, -1163666469, 571785603, 988036575, 991757453,
            980265136, -1157430602, -1149196826, -1154619186, 986810901, 1001925174, 1001550607,
            -1563469169, -1142559135, -1139212606, -1151282751, 1005686704, 1013455039, 1008346943,
            -1145611144, -1130369888, -1130712804, 590655647, 1019944099, 1024094180, 1012083874,
            -1125137491, -1116107867, -1120254107, 1023685049, 1041885781, 1048813202, 1050253817,
            1048813202, 1041885781, 1023685049, -1120254107, -1116107867, -1125137491, 1012083874,
            1024094180, 1019944099, 590655647, -1130712804, -1130369888, -1145611144, 1008346943,
            1013455039, 1005686704, -1151282751, -1139212606, -1142559135, -1563469169, 1001550607,
            1001925174, 986810901, -1154619186, -1149196826, -1157430602, 980265136, 991757453,
            988036575, 571785603, -1163666469, -1163808081, -1179701235, 973723268, 977298407,
            968350128, -1189377304, -1178704366, -1182901171, -1597423569, 957722229, 956507424,
            938994545, -1205448332, -1203777234, -1215253444, 917747916, 923598676,
        ).map { Float.fromBits(it).toDouble() }.toDoubleArray()
    }
}
