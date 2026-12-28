package io.codemyriad.zirmeto.recorder

import io.codemyriad.zirmeto.core.audio.WavDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class StreamingWavPrefixReaderTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun oneReadHandleServesPartialHeadersResumeRetriesAndMultipleBlocks() {
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 80_000)
        val part = File(temp.root, "growing.wav.part")
        val opened = mutableListOf<FileDescriptor>()
        val reader = StreamingWavPrefixReader(part, included = false, startSample = 32_000L) { file ->
            RandomAccessFile(file, "r").also { opened += it.fd }
        }
        reader.use {
            assertEquals(0, reader.poll { _, _ -> error("No file yet") })
            part.writeBytes(wav.copyOf(20))
            assertEquals(0, reader.poll { _, _ -> error("Incomplete header") })
            part.appendBytes(wav.copyOfRange(20, 44))
            assertEquals(0, reader.poll { _, _ -> error("Resume offset not available") })
            part.appendBytes(wav.copyOfRange(44, wav.size - 1))
            var emitted = 0
            val collect = { _: FloatArray, n: Int -> emitted += n }
            assertEquals(32_768, reader.poll(collect))
            assertEquals(31_231, reader.poll(collect))
            assertEquals(0, reader.poll(collect))
            part.appendBytes(byteArrayOf(wav.last()))
            assertEquals(1, reader.poll(collect))
            reader.finish(collect)
            assertEquals(48_000, emitted)
            assertTrue(opened.single().valid())
        }
        assertFalse(opened.single().valid())
        reader.close()
        assertEquals(0, reader.poll { _, _ -> error("Closed reader") })
        assertEquals(1, opened.size)
    }

    @Test fun streamingWavPrefixReaderMatchesWavDecoderBitForBit() {
        assertDecoderParity(channels = 1)
        assertDecoderParity(channels = 2)
    }

    private fun assertDecoderParity(channels: Int) {
        val frames = 16_000 * 3
        val wav = buildPcmWav(sampleRate = 16_000, channels = channels, frames = frames)
        val fullFile = temp.newFile("full-ch$channels.wav").apply { writeBytes(wav) }
        val expected = RandomAccessFile(fullFile, "r").use {
            WavDecoder.decodeWav(it, retainPcm = true, included = false)
        }

        val partFile = temp.newFile("part-ch$channels.wav.part")
        val staleHeader = buildWavHeader(dataBytes = 1024, sampleRate = 16_000, channels = channels)
        partFile.writeBytes(staleHeader)

        val collected = ArrayList<Float>(frames)
        val collect = { samples: FloatArray, n: Int -> for (i in 0 until n) collected += samples[i] }
        StreamingWavPrefixReader(partFile, included = false).use { reader ->
            assertEquals(0, reader.poll(collect))

            var cursor = 44
            val chunks = listOf(513, 19_001, wav.size - 44 - 513 - 19_001)
            for (step in chunks) {
                partFile.appendBytes(wav.copyOfRange(cursor, cursor + step))
                cursor += step
                while (reader.poll(collect) > 0) {
                    // Drain all full 4096-sample resampler blocks emitted for this chunk.
                }
            }
            reader.finish(collect)
        }

        assertEquals("channels=$channels sample count", expected.samples.size, collected.size)
        assertArrayEquals(expected.samples, collected.toFloatArray(), 0f)
    }
}

internal fun buildPcmWav(sampleRate: Int, channels: Int, frames: Int): ByteArray {
    val dataBytes = frames * channels * 2
    val header = buildWavHeader(dataBytes, sampleRate, channels)
    val out = ByteArray(44 + dataBytes)
    header.copyInto(out)
    val buf = ByteBuffer.wrap(out, 44, dataBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (f in 0 until frames) {
        repeat(channels) { ch ->
            val sample = (((f * (17 + ch * 13)) % 12000) - 6000).toShort()
            buf.putShort(sample)
        }
    }
    return out
}

internal fun buildWavHeader(dataBytes: Int, sampleRate: Int, channels: Int): ByteArray {
    val out = ByteArray(44)
    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
    "RIFF".toByteArray(Charsets.US_ASCII).forEach(buf::put)
    buf.putInt(36 + dataBytes)
    "WAVE".toByteArray(Charsets.US_ASCII).forEach(buf::put)
    "fmt ".toByteArray(Charsets.US_ASCII).forEach(buf::put)
    buf.putInt(16)
    buf.putShort(1)
    buf.putShort(channels.toShort())
    buf.putInt(sampleRate)
    buf.putInt(sampleRate * channels * 2)
    buf.putShort((channels * 2).toShort())
    buf.putShort(16)
    "data".toByteArray(Charsets.US_ASCII).forEach(buf::put)
    buf.putInt(dataBytes)
    return out
}
