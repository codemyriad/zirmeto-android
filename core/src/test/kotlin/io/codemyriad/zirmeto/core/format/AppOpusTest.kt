package io.codemyriad.zirmeto.core.format

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AppOpusTest {
    private val tags = ZirmetoDocument.tagsPacket(listOf("TITLE=Weekly"))

    private fun head(change: (ByteArray) -> Unit = {}) = ByteArray(19).also {
        "OpusHead".toByteArray().copyInto(it)
        it[8] = 1
        it[9] = 1
        it[10] = 56
        it[11] = 1
        OggOpus.put32(it, 12, 48_000)
        change(it)
    }

    private fun vendorTags(vendor: String, length: Int = vendor.length): ByteArray {
        val bytes = "OpusTags".toByteArray() + ByteArray(4) + vendor.toByteArray() + ByteArray(4)
        OggOpus.put32(bytes, 8, length)
        return bytes
    }

    @Test fun acceptsWhatTheAppWrites() {
        assertTrue(AppOpus.writtenByApp(head(), tags))
        assertTrue(AppOpus.writtenByApp(head(), vendorTags("zirmeto-android/1.0")))
        assertTrue("The input rate is only a note", AppOpus.writtenByApp(head { OggOpus.put32(it, 12, 16_000) }, tags))
    }

    @Test fun refusesOtherShapes() {
        assertFalse("stereo", AppOpus.writtenByApp(head { it[9] = 2 }, tags))
        assertFalse("gain", AppOpus.writtenByApp(head { it[16] = 1 }, tags))
        assertFalse("negative gain", AppOpus.writtenByApp(head { it[17] = -1 }, tags))
        assertFalse("mapping family", AppOpus.writtenByApp(head { it[18] = 1 }, tags))
        assertFalse("version", AppOpus.writtenByApp(head { it[8] = 2 }, tags))
        assertFalse("longer head", AppOpus.writtenByApp(head() + ByteArray(2), tags))
        assertFalse("short head", AppOpus.writtenByApp(head().copyOf(18), tags))
        assertFalse("not Opus", AppOpus.writtenByApp(ByteArray(19), tags))
    }

    @Test fun refusesOtherWriters() {
        assertFalse(AppOpus.writtenByApp(head(), vendorTags("libopus 1.5.2")))
        assertFalse(AppOpus.writtenByApp(head(), vendorTags("WhatsApp")))
        assertFalse("length past the packet", AppOpus.writtenByApp(head(), vendorTags("zirmeto-android/0.3", 4000)))
        assertFalse("negative length", AppOpus.writtenByApp(head(), vendorTags("zirmeto-android/0.3", -1)))
        assertFalse("shorter length", AppOpus.writtenByApp(head(), vendorTags("zirmeto-android/0.3", 7)))
        assertFalse(AppOpus.writtenByApp(head(), "OpusTags".toByteArray()))
        assertFalse(AppOpus.writtenByApp(head(), ByteArray(0)))
    }

    /** An audio page. [laces] are the sizes of the segments in [body]. */
    private class Page(val granule: Long, val laces: List<Int>, val body: ByteArray, val continued: Boolean = false)

    /** A page of whole packets. */
    private fun page(granule: Long, vararg packets: ByteArray) = Page(
        granule,
        packets.flatMap { packet -> List(packet.size / 255) { 255 } + packet.size % 255 },
        packets.fold(ByteArray(0)) { all, packet -> all + packet },
    )

    /** A file as another writer makes it. */
    private fun file(
        vararg audio: Page,
        headBytes: ByteArray = head(),
        tagsGranule: Long = 0,
        ends: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val pages = listOf(page(0, headBytes), page(tagsGranule, vendorTags("Messenger"))) + audio
        pages.forEachIndexed { index, page ->
            val start = 27 + page.laces.size
            val bytes = ByteArray(start + page.body.size)
            "OggS".toByteArray().copyInto(bytes)
            val first = if (index == 0) 2 else 0
            val last = if (ends && index == pages.lastIndex) 4 else 0
            bytes[5] = ((if (page.continued) 1 else 0) or first or last).toByte()
            OggOpus.le64(page.granule).copyInto(bytes, 6)
            OggOpus.put32(bytes, 14, 7)
            OggOpus.put32(bytes, 18, index)
            bytes[26] = page.laces.size.toByte()
            page.laces.forEachIndexed { i, lace -> bytes[27 + i] = lace.toByte() }
            page.body.copyInto(bytes, start)
            OggOpus.put32(bytes, 22, OggOpus.crc(bytes))
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun reads(bytes: ByteArray) = AppOpus.readsFile(OggOpus.scan(ByteArrayInputStream(bytes)))

    /** One frame of 20 ms, 960 samples. */
    private val short = ByteArray(50).also { it[0] = 0x78 }

    /** The same length without audio (DTX): only the first byte. */
    private val silent = byteArrayOf(0x78)

    /** One frame of 60 ms, 2880 samples. */
    private val long = ByteArray(120).also { it[0] = 0x58 }

    /** Three frames of 20 ms in one packet. */
    private val three = ByteArray(150).also {
        it[0] = 0x7b
        it[1] = 3
    }

    /** Two frames of 60 ms in one packet, 5760 samples: the longest one, without a frame count. */
    private val longest = ByteArray(241).also { it[0] = 0x59 }

    @Test fun readsFilesOfOtherWritersWithCountedTimes() {
        assertTrue("one packet on a page", reads(file(page(960, short), page(1920, short), page(2880, short))))
        assertTrue("a trimmed end", reads(file(page(960, short), page(1920, short), page(2000, short))))
        assertTrue("the whole last packet trimmed", reads(file(page(960, short), page(1920, short), page(1920, short))))
        assertTrue("one page", reads(file(page(2000, short, short, short))))
        assertTrue("60 ms packets", reads(file(page(2880, long), page(8640, three, long), page(11_520, three))))
        assertTrue("120 ms packets", reads(file(page(11_520, longest, longest), page(17_280, longest))))
        assertTrue("silent packets", reads(file(page(2880, short, silent, silent), page(4800, silent, short))))
        assertTrue("a last page without packets", reads(file(page(1920, short, short), page(1920))))
        val packet = ByteArray(300).also { it[0] = 0x78 }
        val split = arrayOf(
            Page(960, listOf(50, 255), short + packet.copyOf(255)),
            Page(1920, listOf(45), packet.copyOfRange(255, 300), continued = true),
        )
        assertTrue("a packet on two pages", reads(file(*split)))
    }

    /** 13 h 20 min at 48 kHz crosses the largest Int. Each packet holds two silent 60 ms frames. */
    @Test fun aLongImportChecksTheTimesInTheSamePass() {
        val laces = List(200) { 1 }
        val body = ByteArray(laces.size) { 0x59 }
        val samples = 5_760L * laces.size
        val pages = Array(2_000) { Page((it + 1) * samples, laces, body) }
        val input = object : ByteArrayInputStream(file(*pages)) {
            var reads = 0

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                reads++
                return super.read(bytes, offset, length)
            }
        }
        val info = OggOpus.scan(input)
        assertTrue(AppOpus.readsFile(info))
        assertEquals(samples * pages.size - 312, info.sampleCount)
        // Each page needs only a header, its laces and its body, regardless of the packet count.
        assertTrue(input.reads <= 3 * (pages.size + 2) + 1)
    }

    @Test fun leavesOtherTimesToThePlatform() {
        assertFalse("a late start", reads(file(page(1320, short), page(2280, short), page(3240, short))))
        assertFalse("a late start on one page", reads(file(page(4800, short, short))))
        assertFalse("times without the pre-skip", reads(file(page(648, short), page(1608, short), page(2568, short))))
        assertFalse("times of the packets' starts", reads(file(page(0, short), page(960, short), page(1920, short))))
        assertFalse("a hole", reads(file(page(960, short), page(2880, short), page(3840, short))))
        assertFalse("an overlap", reads(file(page(960, short), page(1900, short), page(2860, short))))
        assertFalse("an end after the packets", reads(file(page(960, short), page(2000, short))))
        assertFalse("an end before the last page", reads(file(page(960, short), page(1920, short), page(1900, short))))
        assertFalse("tags with a time", reads(file(page(960, short), page(1920, short), tagsGranule = 960)))
        val packet = ByteArray(300).also { it[0] = 0x78 }
        val split = arrayOf(
            Page(-1, listOf(255), packet.copyOf(255)),
            Page(960, listOf(45), packet.copyOfRange(255, 300), continued = true),
        )
        assertFalse("a page on which no packet ends", reads(file(*split)))
    }

    @Test fun leavesWhatItCannotVerifyToThePlatform() {
        val good = file(page(960, short), page(1920, short))
        assertTrue(reads(good))
        assertFalse("two streams in a row", reads(good + good))
        assertFalse("no end", reads(file(page(960, short), page(1920, short), ends = false)))
        assertFalse("a changed byte", reads(good.copyOf().also { it[it.lastIndex] = 1 }))
        assertFalse("more than 120 ms", reads(file(page(6720, three.copyOf().also { it[1] = 7 }))))
        assertFalse("an empty packet", reads(file(page(960, short, ByteArray(0)))))
        val pages = arrayOf(page(960, short), page(1920, short))
        assertFalse("stereo", reads(file(*pages, headBytes = head { it[9] = 2 })))
        assertFalse("gain", reads(file(*pages, headBytes = head { it[16] = 1 })))
        assertFalse("mapping family", reads(file(*pages, headBytes = head { it[18] = 1 })))
    }

    @Test fun theAppsOwnFilesNeedNoCountedTimes() {
        val late = file(page(1320, short), page(2280, short))
        val rewritten = ByteArrayOutputStream()
        OggOpus.rewrite(ByteArrayInputStream(late), tags, rewritten)
        assertFalse(reads(late))
        assertTrue(reads(rewritten.toByteArray()))
    }
}
