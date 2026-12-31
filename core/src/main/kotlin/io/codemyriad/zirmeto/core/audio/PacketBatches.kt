package io.codemyriad.zirmeto.core.audio

import java.nio.ByteBuffer

/** What one packet gives after decoding: its time in the file, and the frames that are left of it. */
data class DecodedPacket(val timeUs: Long, val frames: Int)

/**
 * Puts several packets of a track into one codec buffer, and says how to cut the decoded buffer back into these
 * packets: [AdtsBatches] for AAC and [Mp3Batches] for MP3.
 *
 * [add], [inspect], [take] and [end] throw an [IllegalStateException] when a packet does not fit or the decoder gave
 * something else. Then nothing of that buffer may be used, and the caller decodes the file one packet at a time.
 */
abstract class PacketBatches(
    private val sampleRate: Int,
    private val channels: Int,
    /** Google's older MP3 decoder returns a separate output buffer for each packet, even with grouped input. */
    val separateOutputs: Boolean = false,
) {
    private val waiting = ArrayDeque<List<DecodedPacket>>()
    private var filling = mutableListOf<DecodedPacket>()

    /** The size to ask for: a full batch of the largest packets that the format allows. */
    abstract val bufferBytes: Int

    protected val packetsPerBuffer = if (separateOutputs) OMX_PACKETS else MAX_PACKETS
    val full: Boolean get() = filling.size == packetsPerBuffer
    protected val empty: Boolean get() = filling.isEmpty()

    /**
     * Adds a packet of [size] bytes to a batch with [room] bytes left. Returns the header to write before it, or null
     * when the packet must wait for the next batch.
     */
    abstract fun add(timeUs: Long, size: Long, room: Int): ByteArray?

    /** Checks the packet that was added last. Its [size] bytes start at [at] in [buffer]. */
    open fun inspect(buffer: ByteBuffer, at: Int, size: Int) = Unit

    protected fun append(packet: DecodedPacket) {
        filling.add(packet)
    }

    /** Ends the batch: its buffer goes to the decoder. A batch without packets is the end of the file. */
    open fun close() {
        // The decoder gives no audio for a batch that is trimmed away completely.
        if (separateOutputs) {
            for (packet in filling) {
                if (packet.frames > 0) {
                    check(waiting.size < MAX_PENDING) { "Too many packets without audio" }
                    waiting.addLast(listOf(packet))
                }
            }
        } else if (filling.any { it.frames > 0 }) {
            waiting.addLast(filling)
        }
        filling = mutableListOf()
    }

    /** The packets in the next decoded buffer, which must have the time of its first packet and all their frames. */
    fun take(timeUs: Long, frames: Int, sampleRate: Int, channels: Int): List<DecodedPacket> {
        val batch = checkNotNull(waiting.removeFirstOrNull()) { "$frames frames without a batch" }
        val expected = batch.sumOf { it.frames }
        check(frames == expected) { "$frames frames for a batch of $expected" }
        check(sampleRate == this.sampleRate && channels == this.channels) { "$sampleRate Hz and $channels channels" }
        if (separateOutputs) return listOf(outputPacket(batch.single(), timeUs))
        check(timeUs == batch.first().timeUs) { "The time of another batch" }
        return batch.filter { it.frames > 0 }
    }

    /** The decoder rounds packet durations within an input buffer. Preserve the extractor's time. */
    protected open fun outputPacket(packet: DecodedPacket, timeUs: Long): DecodedPacket {
        check(minOf(packet.timeUs, timeUs) >= 0 && kotlin.math.abs(packet.timeUs - timeUs) <= OMX_ROUNDING_US) {
            "The time of another packet"
        }
        return packet
    }

    /** The decoder reached the end of the stream: no batch may be missing. */
    fun end() = check(waiting.isEmpty()) { "${waiting.size} batches without audio" }

    /** The decoder was flushed: forget what it had, and expect a new start. */
    open fun flush() {
        // OMX can retain state across a flush. Reopen at the original seek with single packets.
        check(!separateOutputs) { "A second seek needs a fresh decoder" }
        waiting.clear()
        filling.clear()
    }

    companion object {
        /**
         * Google's AAC decoder keeps up to 131,072 samples and silently drops the input that does not fit. In stereo,
         * 16 packets are a quarter of that, and the decoder can hold two batches at once. The MP3 decoder has no such
         * limit.
         */
        const val MAX_PACKETS = 16

        private const val OMX_PACKETS = 4
        private const val MAX_PENDING = 64
        private const val OMX_ROUNDING_US = 16L
    }
}
