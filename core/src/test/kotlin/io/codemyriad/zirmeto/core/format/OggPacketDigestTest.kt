package io.codemyriad.zirmeto.core.format

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class OggPacketDigestTest {
    private val head = "OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 1, -128, -69, 0, 0, 0, 0, 0)
    private val tags = "OpusTags".toByteArray() + ByteArray(8)

    @Test
    fun shortAndContinuedPacketsUseTheSameAudioIdentity() {
        // The header record uses 28 bytes. End just below, on or above 8 KiB, then
        // alternate short packets with ones that do not fit even in an empty buffer.
        for (first in listOf(8154, 8155, 8156, 8183, 8184, 65_536)) {
            val sizes = listOf(first, 1, 255, 65_025, 2, 8183, 8192, 20, 65_536, 3)
            val audio = sizes.mapIndexed { index, size ->
                ByteArray(size) { (it + index).toByte() }.apply { this[0] = 0x78 }
            }
            val granule = audio.size * 960L - 31
            val stream = OggOpus.Stream(head, tags, audio, granule, true)
            val expected = reference(audio, granule)
            assertEquals(expected, stream.digest())
            val source = OggOpus.mux(stream, tags, serial = 13)
            assertEquals(expected, OggOpus.scan(source.inputStream()).digest())
            val output = ByteArrayOutputStream()
            val copy = OggOpus.rewrite(source.inputStream(), tags + ByteArray(170), output, serial = 14)
            assertEquals(expected, copy.digest())
            assertEquals(expected, OggOpus.scan(output.toByteArray().inputStream()).digest())
        }
    }

    /** The portable audio identity as a single byte stream, independent of the app's buffer and integer helpers. */
    private fun reference(audio: List<ByteArray>, granule: Long): String {
        val records = ByteArrayOutputStream()
        fun number(n: Long) {
            val encoded = ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(n)
            records.write(encoded.array())
        }
        fun packet(tag: Char, bytes: ByteArray) {
            records.write(tag.code)
            number(bytes.size.toLong())
            records.write(bytes)
        }
        records.write("org.cassini.opus-packets/1\u0000".toByteArray())
        packet('H', head.copyOf().apply { fill(0, 12, 16) })
        for (bytes in audio) packet('A', bytes)
        records.write('E'.code)
        number(audio.size.toLong())
        number(granule - 312)
        val digest = MessageDigest.getInstance("SHA-256").digest(records.toByteArray())
        return digest.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
