// The numbers are the bit layouts of the MPEG-4 AudioSpecificConfig and of the ADTS header (ISO/IEC 14496-3).
@file:Suppress("MagicNumber")

package io.codemyriad.zirmeto.core.audio

/** A track of plain AAC-LC: one or two channels, 1024 frames in each packet, no SBR. */
data class AacLc(val sampleRate: Int, val channels: Int) {
    init { require(sampleRate in RATES && channels in 1..2) }

    /** The ADTS header before a packet of [size] bytes, without a checksum. */
    fun header(size: Int): ByteArray {
        val length = HEADER_BYTES + size
        require(size >= 0 && length <= MAX_LENGTH)
        val rate = RATES.indexOf(sampleRate)
        return intArrayOf(
            0xff,
            0xf1, // MPEG-4, no checksum
            (OBJECT_TYPE - 1 shl 6) or (rate shl 2), // the high bit of the channel count is 0
            (channels shl 6) or (length shr 11),
            length shr 3 and 0xff,
            (length and 7 shl 5) or 0x1f,
            0xfc,
        ).let { bytes -> ByteArray(HEADER_BYTES) { bytes[it].toByte() } }
    }

    companion object {
        const val HEADER_BYTES = 7

        /** The header has 13 bits for the length, header included. */
        const val MAX_LENGTH = 8191

        /** The most bytes that a packet has for each channel: 6144 bits. */
        const val MAX_CHANNEL_BYTES = 768
        private const val OBJECT_TYPE = 2
        private val RATES =
            listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        /** The end that FFmpeg writes: a sync extension that says "no SBR". */
        private val NO_SBR = listOf(0x56, 0xe5, 0x00)

        /** Reads the AudioSpecificConfig of a track (`csd-0`). Null for everything that is not plain AAC-LC. */
        fun parse(config: ByteArray): AacLc? {
            val bytes = config.map { it.toInt() and 0xff }
            if (bytes.size < 2 || (bytes.size > 2 && bytes.drop(2) != NO_SBR)) return null
            val bits = (bytes[0] shl 8) or bytes[1]
            val rate = RATES.getOrNull(bits shr 7 and 15)
            val channels = bits shr 3 and 15
            // The last three bits are 0 for 1024 frames in a packet and no extensions.
            val plain = bits shr 11 == OBJECT_TYPE && bits and 7 == 0 && channels in 1..2
            return if (plain && rate != null) AacLc(rate, channels) else null
        }
    }
}

/** What one packet gives after decoding: its own time in the file, and the frames that are left of it. */
data class DecodedPacket(val timeUs: Long, val frames: Int)

/**
 * Puts several AAC packets into one codec buffer, and says how to cut the decoded buffer back into these packets.
 *
 * Android drops the encoder delay at the start and holds the encoder padding back. Together these are [trim] frames, and
 * they are missing from the first packets after a start or a flush. Every later packet gives all its frames.
 *
 * Every batch but the last has [MAX_PACKETS] packets. Android 10 to 12 can damage the audio that it holds back when a
 * buffer is larger than all buffers before it.
 *
 * [add], [take] and [end] throw an [IllegalStateException] when a packet does not fit or the decoder gave something
 * else. Then nothing of that buffer may be used, and the caller decodes the file one packet at a time.
 */
class AdtsBatches(private val track: AacLc, private val trim: Long) {
    private val waiting = ArrayDeque<List<DecodedPacket>>()
    private var filling = mutableListOf<DecodedPacket>()
    private var packets = 0L

    init { require(trim >= 0) }

    /** The size to ask for: a full batch of the largest packets that the format allows. */
    val bufferBytes = MAX_PACKETS * (AacLc.HEADER_BYTES + AacLc.MAX_CHANNEL_BYTES * track.channels)

    val full: Boolean get() = filling.size == MAX_PACKETS

    /** Adds a packet of [size] bytes to a batch with [room] bytes left. Returns the header to write before it. */
    fun add(timeUs: Long, size: Long, room: Int): ByteArray {
        val fits = AacLc.HEADER_BYTES + size <= minOf(room, AacLc.MAX_LENGTH)
        check(!full && fits) { "A packet of $size bytes, $room bytes left" }
        val frames = kept(packets + 1) - kept(packets)
        packets++
        filling.add(DecodedPacket(timeUs, frames.toInt()))
        return track.header(size.toInt())
    }

    /** Ends the batch: its buffer goes to the decoder. */
    fun close() {
        // The decoder gives no audio for a batch that is trimmed away completely.
        if (filling.any { it.frames > 0 }) waiting.addLast(filling)
        filling = mutableListOf()
    }

    /** The packets in the next decoded buffer, which must have the time of its first packet and all their frames. */
    fun take(timeUs: Long, frames: Int, sampleRate: Int, channels: Int): List<DecodedPacket> {
        val batch = checkNotNull(waiting.removeFirstOrNull()) { "$frames frames without a batch" }
        val expected = batch.sumOf { it.frames }
        check(frames == expected) { "$frames frames for a batch of $expected" }
        check(timeUs == batch.first().timeUs) { "The time of another batch" }
        check(sampleRate == track.sampleRate && channels == track.channels) { "$sampleRate Hz and $channels channels" }
        return batch.filter { it.frames > 0 }
    }

    /** The decoder reached the end of the stream: no batch may be missing. */
    fun end() = check(waiting.isEmpty()) { "${waiting.size} batches without audio" }

    /** The decoder was flushed: forget what it had, and expect the trim again. */
    fun flush() {
        waiting.clear()
        filling.clear()
        packets = 0
    }

    private fun kept(packets: Long) = (packets * FRAMES - trim).coerceAtLeast(0)

    companion object {
        /**
         * Google's decoder keeps up to 131,072 samples and silently drops the input that does not fit. In stereo, 16
         * packets are a quarter of that, and the decoder can hold two batches at once.
         */
        const val MAX_PACKETS = 16

        /** The frames in a packet of AAC-LC. */
        const val FRAMES = 1024
    }
}
