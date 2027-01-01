package io.codemyriad.zirmeto.core.audio

import java.nio.ByteBuffer

/**
 * MP3 frames in batches for decoders that read every frame in a buffer.
 *
 * The decoder removes its own delay of [DELAY] frames from the first packet after a start or a flush, and adds as many
 * zeros at the end of the stream. Google's Codec2 counts time from the first packet. OMX outputs individual packets.
 * Samsung takes each input buffer's time and subtracts the decoder delay rounded to microseconds.
 *
 * It does not report one kind of damage. After a frame with a forbidden block type, the rest of the buffer is silent,
 * but it has the right length and time. Thus [inspect] must see each packet before the decoder gets it.
 */
class Mp3Batches private constructor(
    private val sampleRate: Int,
    private val channels: Int,
    separateOutputs: Boolean,
    private val samsung: Boolean,
) : PacketBatches(sampleRate, channels, separateOutputs) {
    constructor(sampleRate: Int, channels: Int, separateOutputs: Boolean = false) :
        this(sampleRate, channels, separateOutputs, samsung = false)

    private val packetFrames = Mp3Frame.samplesPerFrame(sampleRate)
    private var startUs = 0L

    /** The frames since the start. 0 before the first packet. */
    private var frames = 0L

    init { require(takes(sampleRate, channels)) }

    override val bufferBytes = packetsPerBuffer * Mp3Frame.MAX_BYTES

    /** A batch may have any number of packets, so one that does not fit waits for the next batch. */
    override fun add(timeUs: Long, size: Long, room: Int): ByteArray? {
        val fits = size <= room
        check(!full && (fits || !empty)) { "A packet of $size bytes, $room bytes left" }
        if (!fits) return null
        if (samsung) {
            // A whole, continuous stream from zero. A gap inside a batch could otherwise go unnoticed.
            val inputFrames = if (frames == 0L) 0L else frames + DELAY
            check(timeUs == inputFrames * SECOND_US / sampleRate) { "Unexpected MP3 packet time" }
        }
        if (frames == 0L) {
            startUs = timeUs
            append(packetFrames - DELAY, timeUs)
        } else {
            append(packetFrames, timeUs)
        }
        return NO_HEADER
    }

    override fun inspect(buffer: ByteBuffer, at: Int, size: Int) {
        check(size > Mp3Frame.HEADER_BYTES) { "A packet of $size bytes" }
        val head = ByteArray(minOf(size, Mp3Frame.HEAD_BYTES)) { buffer.get(at + it) }
        val frame = Mp3Frame.parse(head)
        check(frame != null && frame.bytes == size) { "A packet of $size bytes is not one MP3 frame" }
        check(frame.sampleRate == sampleRate && frame.channels == channels) { "A packet of another format" }
        check(!frame.hasForbiddenBlock(head)) { "A damaged packet" }
    }

    override fun close() {
        // The end of the file: the zeros of the decoder.
        if (empty && frames > 0) append(DELAY)
        super.close()
    }

    override fun flush() {
        check(!samsung) { "Samsung MP3 seeks need individual packets" }
        super.flush()
        frames = 0
    }

    // Only the decoder's final 529 zeros have no input packet. They carry the decoder's time.
    override fun outputPacket(packet: DecodedPacket, timeUs: Long): DecodedPacket =
        if (packet.frames == DELAY) DecodedPacket(timeUs, DELAY) else super.outputPacket(packet, timeUs)

    private fun append(count: Int, inputUs: Long = 0L) {
        val time = when {
            separateOutputs -> inputUs
            // Only the first buffer and the final zeros use the frame clock on Samsung.
            samsung && frames > 0 && count != DELAY -> inputUs - (DELAY * SECOND_US + sampleRate / 2) / sampleRate
            else -> startUs + frames * SECOND_US / sampleRate
        }
        append(DecodedPacket(time, count))
        frames += count
    }

    companion object {
        /** The delay of the decoder itself, in frames. The delay of the encoder is not in it ([Mp3Gapless]). */
        const val DELAY = 529
        private const val SECOND_US = 1_000_000L
        private const val MIN_RATE = 8_000
        private const val MAX_RATE = 48_000
        private const val CD_RATE = 44_100
        private const val SPEECH_RATE = 16_000
        private val NO_HEADER = ByteArray(0)

        /** Only the rates and channel counts checked against single-packet Samsung output. */
        fun samsung(sampleRate: Int, channels: Int): Mp3Batches? = when {
            (sampleRate == CD_RATE && channels in 1..2) || (sampleRate == SPEECH_RATE && channels == 1) ->
                Mp3Batches(sampleRate, channels, separateOutputs = false, samsung = true)
            else -> null
        }

        fun takes(sampleRate: Int, channels: Int): Boolean = sampleRate in MIN_RATE..MAX_RATE && channels in 1..2
    }
}
