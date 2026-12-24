package io.codemyriad.zirmeto.core.format

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
