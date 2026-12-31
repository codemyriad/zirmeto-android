package io.codemyriad.zirmeto.engine.decode

import android.media.MediaExtractor
import io.codemyriad.zirmeto.core.audio.Mp3Frame
import io.codemyriad.zirmeto.core.audio.PacketBatches
import java.nio.ByteBuffer

/** Older extractors cannot always report a packet's size before reading it. One scratch buffer per stream. */
internal class OmxPacketReader {
    private val packet = ByteBuffer.allocate(Mp3Frame.MAX_BYTES)

    fun fill(buffer: ByteBuffer, batches: PacketBatches, extractor: MediaExtractor): Int {
        var used = 0
        while (!batches.full && extractor.sampleTime >= 0) {
            val size = read(extractor)
            val header = batches.add(extractor.sampleTime, size.toLong(), buffer.capacity() - used) ?: break
            buffer.clear()
            buffer.position(used)
            buffer.put(header)
            used += header.size
            buffer.put(packet.array(), 0, size)
            batches.inspect(buffer, used, size)
            used += size
            extractor.advance()
        }
        batches.close()
        return if (used > 0) used else -1
    }

    private fun read(extractor: MediaExtractor): Int {
        packet.clear()
        val size = try {
            extractor.readSampleData(packet, 0)
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException("Cannot stage a packet", error)
        }
        check(size in 1..packet.capacity()) { "A packet of $size bytes" }
        return size
    }
}
