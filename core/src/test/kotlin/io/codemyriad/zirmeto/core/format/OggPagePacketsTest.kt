package io.codemyriad.zirmeto.core.format

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OggPagePacketsTest {
    private fun page(seq: Int, flags: Int, laces: List<Int>, payload: ByteArray): ByteArray {
        require(laces.sum() == payload.size && laces.size <= 255)
        val out = ByteBuffer.allocate(27 + laces.size + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(seq * 960L)
        out.putInt(42).putInt(seq).putInt(0).put(laces.size.toByte())
        for (size in laces) out.put(size.toByte())
        out.put(payload)
        out.putInt(22, OggOpus.crc(out.array()))
        return out.array()
    }

    private fun header(seq: Int, name: String) =
        page(seq, if (seq == 0) 2 else 0, listOf(name.length), name.toByteArray())

    private val first = header(0, "OpusHead") + header(1, "OpusTags")

    @Test fun packetsStayIndependentAcrossPagesAndZeroLengthTerminators() {
        val a = ByteArray(510) { it.toByte() }
        val b = ByteArray(256) { (it + 1).toByte() }
        val c = ByteArray(255) { (5 * it).toByte() }
        val data = first +
            page(2, 0, listOf(1, 255), byteArrayOf(3) + a.copyOf(255)) +
            page(3, 1, listOf(255, 0, 0, 255, 1, 255), a.copyOfRange(255, 510) + b + c) +
            page(4, 5, listOf(0, 1), byteArrayOf(9))
        val reader = OggOpus.Reader(data.inputStream())
        reader.headers()
        reader.page()!!.fill(0)
        assertArrayEquals(byteArrayOf(3), reader.pagePacket())
        assertNull(reader.pagePacket())
        reader.page()!!.fill(0)
        assertArrayEquals(a, reader.pagePacket())
        assertArrayEquals(ByteArray(0), reader.pagePacket())
        assertArrayEquals(b, reader.pagePacket())
        assertNull(reader.pagePacket())
        reader.page()!!.fill(0)
        assertArrayEquals(c, reader.pagePacket())
        assertArrayEquals(byteArrayOf(9), reader.packet())
        assertNull(reader.packet())
        assertTrue(reader.complete)
    }

    @Test fun limitIncludesTheBytesCarriedFromThePreviousPage() {
        val prior = ByteArray(65025) { it.toByte() }
        val prefix = first + page(2, 0, List(255) { 255 }, prior)
        for (extra in 0..2) {
            val suffix = ByteArray(510 + extra) { (it + 9).toByte() }
            val end = page(3, 5, listOf(255, 255, extra), suffix)
            val reader = OggOpus.Reader((prefix + end).inputStream())
            reader.headers()
            if (extra <= 1) {
                assertArrayEquals(prior + suffix, reader.packet())
                assertTrue(reader.complete)
            } else {
                assertThrows(IllegalArgumentException::class.java) { reader.packet() }
            }
        }
        val unfinished = OggOpus.Reader((prefix + page(3, 5, emptyList(), ByteArray(0))).inputStream())
        unfinished.headers()
        assertNull(unfinished.packet())
        assertFalse(unfinished.complete)
    }

    @Test fun shorterPagesIgnoreTheTailOfThePreviousPacketAndLeaveTheReturnedPageAlone() {
        val long = ByteArray(511) { it.toByte() }
        val larger = ByteArray(700) { (it + 3).toByte() }
        val keep = page(3, 0, listOf(2), byteArrayOf(21, 22))
        val data = first + page(2, 0, listOf(255, 255, 1), long) + keep +
            page(4, 0, listOf(255, 255, 190), larger) + page(5, 4, listOf(1), byteArrayOf(42))
        val reader = OggOpus.Reader(data.inputStream())
        reader.headers()
        val initial = reader.packet()
        val retained = reader.page()
        assertArrayEquals(byteArrayOf(21, 22), reader.pagePacket())
        assertArrayEquals(larger, reader.packet())
        assertArrayEquals(byteArrayOf(42), reader.packet())
        assertNull(reader.packet())
        assertArrayEquals(long, initial)
        assertArrayEquals(keep, retained)
        assertTrue(reader.complete)
    }

    @Test fun aShortPageStillChecksItsOwnCrcAfterTheBufferGrows() {
        val large = page(2, 0, listOf(255, 255, 0), ByteArray(510) { 5 })
        val damaged = page(3, 4, listOf(1), byteArrayOf(42)).also { it[it.lastIndex] = 43 }
        val reader = OggOpus.Reader((first + large + damaged).inputStream())
        reader.headers()
        assertArrayEquals(ByteArray(510) { 5 }, reader.packet())
        assertArrayEquals(byteArrayOf(43), reader.packet())
        assertFalse(reader.valid)
        assertFalse(reader.complete)
    }

    @Test fun captureBytesAndContinuationFlagsAreChecked() {
        for (offset in 0..3) {
            val corrupt = first.copyOf().apply { this[offset] = 0xff.toByte() }
            assertThrows(IllegalArgumentException::class.java) { OggOpus.Reader(corrupt.inputStream()).page() }
        }
        val data = first + page(2, 5, listOf(1), byteArrayOf(7))
        val reader = OggOpus.Reader(data.inputStream())
        reader.headers()
        assertArrayEquals(byteArrayOf(7), reader.packet())
        assertFalse(reader.valid)
        assertFalse(reader.complete)
    }
}
