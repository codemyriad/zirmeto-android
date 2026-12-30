// The numbers are the bit layouts of the MPEG audio frame header and of the Layer III side information (ISO/IEC 11172-3
// and 13818-3).
@file:Suppress("MagicNumber")

package io.codemyriad.zirmeto.core.audio

/** The header of an MP3 frame (Layer III). The whole frame has [bytes] bytes, and [crc] tells of a checksum in it. */
data class Mp3Frame(val sampleRate: Int, val channels: Int, val crc: Boolean, val bytes: Int) {
    private val mpeg1 get() = sampleRate >= MPEG1_RATE

    val sideInfoBytes: Int
        get() = when (channels) {
            1 -> if (mpeg1) 17 else 9
            else -> if (mpeg1) 32 else 17
        }

    /**
     * Whether a part of this frame switches its window but has block type 0, which the format forbids. [frame] starts
     * with the header and has at least [HEAD_BYTES] bytes, or the whole frame.
     */
    fun hasForbiddenBlock(frame: ByteArray): Boolean {
        // Before the first granule: the start of the main data, private bits and, in MPEG-1, the shared scale factors.
        val shared = if (mpeg1) 16 + 2 * channels else 8 + channels
        val start = 8 * (HEADER_BYTES + if (crc) CRC_BYTES else 0) + shared
        val granules = if (mpeg1) 2 * channels else channels
        val granuleBits = if (mpeg1) 59 else 63
        val switchBit = if (mpeg1) 33 else 38
        // The switch, then the two bits of the block type.
        return (0 until granules).any { bits(frame, start + it * granuleBits + switchBit, 3) == 0b100 }
    }

    private fun bits(bytes: ByteArray, at: Int, count: Int): Int =
        (at until at + count).fold(0) { value, bit ->
            (value shl 1) or ((bytes[bit shr 3].toInt() shr (7 - (bit and 7))) and 1)
        }

    companion object {
        const val HEADER_BYTES = 4
        private const val CRC_BYTES = 2

        /** The header, the checksum and the longest side information. */
        const val HEAD_BYTES = HEADER_BYTES + CRC_BYTES + 32

        /** The longest frame: 320 kbit/s at 32 kHz, or 160 kbit/s at 8 kHz, with padding. */
        const val MAX_BYTES = 1441

        /** The lowest rate of MPEG-1. All rates of MPEG-2 and 2.5 are lower. */
        private const val MPEG1_RATE = 32_000
        private val mpeg1Kilobits = listOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        private val mpeg2Kilobits = listOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

        fun samplesPerFrame(sampleRate: Int): Int = if (sampleRate >= MPEG1_RATE) 1152 else 576

        /** The Layer III frame header at [at], or null when there is none. Free-format frames give null too. */
        fun parse(bytes: ByteArray, at: Int = 0): Mp3Frame? =
            if (at in 0..bytes.size - HEADER_BYTES) parseHeader(bytes, at) else null

        private fun parseHeader(bytes: ByteArray, at: Int): Mp3Frame? {
            val b1 = bytes[at + 1].toInt() and 0xff
            val b2 = bytes[at + 2].toInt() and 0xff
            val version = (b1 shr 3) and 3 // 3: MPEG-1, 2: MPEG-2, 0: MPEG-2.5, 1: reserved
            val rateIndex = (b2 shr 2) and 3
            val sync = bytes[at].toInt() and 0xff == 0xff && b1 and 0xe0 == 0xe0
            val layer3 = (b1 shr 1) and 3 == 1 && version != 1
            val rates = b2 shr 4 in 1..14 && rateIndex != 3
            if (!(sync && layer3 && rates)) return null
            val mono = (bytes[at + 3].toInt() and 0xff) shr 6 == 3
            val sampleRate = intArrayOf(44100, 48000, 32000)[rateIndex] shr (3 - version).coerceAtMost(2)
            val kilobits = (if (version == 3) mpeg1Kilobits else mpeg2Kilobits)[(b2 shr 4) - 1]
            val padding = (b2 shr 1) and 1
            val length = samplesPerFrame(sampleRate) / 8 * 1000 * kilobits / sampleRate + padding
            return Mp3Frame(sampleRate, if (mono) 1 else 2, crc = b1 and 1 == 0, length)
        }
    }
}
