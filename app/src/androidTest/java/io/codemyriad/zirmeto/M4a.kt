package io.codemyriad.zirmeto

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** An MP4 audio file with exactly these AAC packets, times and edit list. MediaMuxer chooses the last two itself. */
internal data class M4a(
    val config: ByteArray,
    val packets: List<ByteArray>,
    val rate: Int,
    val channels: Int,
    val packetFrames: Int = 1024,
    /** The encoder delay and padding, in frames. The edit list tells players to leave them out. */
    val delay: Int = 0,
    val padding: Int = 0,
    /** The packet after which the times jump by [gapFrames]. */
    val gapAfter: Int = 0,
    val gapFrames: Int = 0,
) {
    private val frames = packets.size * packetFrames + gapFrames
    private val heard = frames - delay - padding

    /** The index comes last, as phones write it. */
    fun bytes(): ByteArray {
        val type = box("ftyp", ascii("M4A "), int32(0), ascii("isom"), ascii("mp42"))
        val audio = box("mdat", *packets.toTypedArray())
        return type + audio + box("moov", header(), track(firstPacketAt = type.size + 8))
    }

    private fun header() =
        box("mvhd", int32(0, 0, 0, rate, heard, 0x10000), int16(0x100, 0), int32(0, 0), MATRIX, ByteArray(24), int32(2))

    private fun track(firstPacketAt: Int): ByteArray {
        val track = box("tkhd", int32(7, 0, 0, 1, 0, heard, 0, 0), int16(0, 0, 0x100, 0), MATRIX, int32(0, 0))
        // One entry: its length in the recording, its start in the packets, and the normal speed.
        val edit = box("edts", box("elst", int32(0, 1, heard, delay, 0x10000)))
        val edits = if (delay + padding == 0) ByteArray(0) else edit
        val media = box(
            "mdia",
            box("mdhd", int32(0, 0, 0, rate, frames), int16(0x55c4, 0)),
            box("hdlr", int32(0, 0), ascii("soun"), ByteArray(13)),
            box(
                "minf",
                box("smhd", int32(0, 0)),
                box("dinf", box("dref", int32(0, 1), box("url ", int32(1)))),
                table(firstPacketAt),
            ),
        )
        return box("trak", track, edits, media)
    }

    private fun table(firstPacketAt: Int): ByteArray {
        // How many packets have which length. The gap is in the length of one packet.
        val times = if (gapFrames == 0) {
            int32(0, 1, packets.size, packetFrames)
        } else {
            int32(0, 3, gapAfter, packetFrames, 1, packetFrames + gapFrames) + int32(packets.size - gapAfter - 1, packetFrames)
        }
        val format = int16(channels, 16, 0, 0) + int32(rate shl 16)
        val sound = box("mp4a", ByteArray(6), int16(1), ByteArray(8), format, decoder())
        return box(
            "stbl",
            box("stsd", int32(0, 1), sound),
            box("stts", times),
            box("stsc", int32(0, 1, 1, packets.size, 1)),
            box("stsz", int32(0, 0, packets.size), int32(*packets.map { it.size }.toIntArray())),
            box("stco", int32(0, 1, firstPacketAt)),
        )
    }

    private fun decoder(): ByteArray {
        val settings = byteArrayOf(0x40, 0x15) + ByteArray(11) + descriptor(5, config)
        val stream = byteArrayOf(0, 1, 0) + descriptor(4, settings) + descriptor(6, byteArrayOf(2))
        return box("esds", int32(0), descriptor(3, stream))
    }

    private fun descriptor(tag: Int, content: ByteArray) = byteArrayOf(tag.toByte(), content.size.toByte()) + content

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(int32(8 + parts.sumOf { it.size }))
        out.write(ascii(type))
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private companion object {
        val MATRIX = int32(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)

        fun ascii(text: String) = text.toByteArray(Charsets.US_ASCII)

        fun int32(vararg values: Int): ByteArray =
            ByteBuffer.allocate(4 * values.size).also { buffer -> values.forEach { buffer.putInt(it) } }.array()

        fun int16(vararg values: Int): ByteArray {
            val buffer = ByteBuffer.allocate(2 * values.size)
            values.forEach { buffer.putShort(it.toShort()) }
            return buffer.array()
        }
    }
}

/** Encodes [pcm], with its [channels] interleaved, with the AAC encoder of the device. */
internal fun encodeAac(pcm: ShortArray, rate: Int, channels: Int, bitRate: Int, profile: Int): M4a {
    val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    try {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val packets = mutableListOf<ByteArray>()
        val info = MediaCodec.BufferInfo()
        var at = 0
        var fed = false
        var ended = false
        while (!ended) {
            val input = if (fed) -1 else codec.dequeueInputBuffer(0)
            if (input >= 0) {
                val count = codec.feed(input, pcm, at, at / channels * 1_000_000L / rate)
                fed = count == 0
                at += count
            }
            val output = codec.dequeueOutputBuffer(info, 10_000)
            if (output >= 0) {
                val sound = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                packets += listOfNotNull(codec.getOutputBuffer(output).takeIf { sound }?.let(::bytes))
                ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(output, false)
            }
        }
        val config = bytes(requireNotNull(codec.outputFormat.getByteBuffer("csd-0")))
        codec.stop()
        return M4a(config, packets, rate, channels)
    } finally {
        codec.release()
    }
}

/** Gives the samples from [at] on to the encoder, as many as fit. Returns how many: 0 ends the stream. */
private fun MediaCodec.feed(input: Int, pcm: ShortArray, at: Int, timeUs: Long): Int {
    val buffer = requireNotNull(getInputBuffer(input)).order(ByteOrder.LITTLE_ENDIAN)
    val count = minOf(buffer.remaining() / 2, pcm.size - at)
    buffer.asShortBuffer().put(pcm, at, count)
    queueInputBuffer(input, 0, count * 2, timeUs, if (count == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
    return count
}

private fun bytes(buffer: ByteBuffer): ByteArray {
    val copy = buffer.duplicate()
    return ByteArray(copy.remaining()).also { copy.get(it) }
}
