package io.codemyriad.zirmeto.core.format

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

class OggOpusStreamTest {
    @get:Rule val folder = TemporaryFolder()
    private val head = "OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 1, -128, -69, 0, 0, 0, 0, 0)

    /** The whole-buffer muxer as it shipped before streaming, kept verbatim as the golden reference. */
    private fun legacyMux(stream: OggOpus.Stream, tags: ByteArray, serial: Int): ByteArray {
        val out = ByteArrayOutputStream(); var seq = 0
        fun packet(bytes: ByteArray, flags: Int, granule: Long) {
            val laces = MutableList(bytes.size / 255) { 255 }.also { it += bytes.size % 255 }
            var offset = 0
            laces.chunked(255).forEachIndexed { index, group ->
                val size = group.sum()
                val page = ByteArray(27 + group.size + size)
                "OggS".toByteArray().copyInto(page)
                page[5] = ((if (index > 0) 1 else flags and 2) or
                    (if (offset + size == bytes.size && group.last() < 255) flags and 4 else 0)).toByte()
                val last = offset + size == bytes.size && group.last() < 255
                OggOpus.le64(if (last) granule else -1).copyInto(page, 6)
                OggOpus.put32(page, 14, serial); OggOpus.put32(page, 18, seq++)
                page[26] = group.size.toByte()
                group.forEachIndexed { i, n -> page[27 + i] = n.toByte() }
                bytes.copyInto(page, 27 + group.size, offset, offset + size)
                OggOpus.put32(page, 22, OggOpus.crc(page)); out.write(page); offset += size
            }
        }
        packet(stream.head, 2, 0); packet(tags, 0, 0)
        var granule = 0L
        stream.audio.forEachIndexed { i, bytes ->
            granule += OggOpus.packetSamples(bytes)
            packet(bytes, if (i == stream.audio.lastIndex) 4 else 0, if (i == stream.audio.lastIndex) stream.finalGranule else granule)
        }
        return out.toByteArray()
    }

    /** Packet sizes straddle the 255-byte lacing edges; the tags span several pages. */
    private fun fixture(random: Random = Random(7)): ByteArray {
        val audio = listOf(1, 254, 255, 256, 510, 1275, 4000, 65025, 65026, 3).map { n ->
            ByteArray(n).also { random.nextBytes(it); it[0] = -8 }
        }
        val tags = ZirmetoDocument.tagsPacket(listOf("TITLE=fixture", "X_BIG=" + "x".repeat(70000)))
        return legacyMux(OggOpus.Stream(head, tags, audio, audio.size * 960L + 312 - 100, true), tags, 0x1234)
    }

    private fun fixtures(): List<ByteArray> {
        val directory = File(System.getProperty("zirmeto.conformance", "../third_party/zirmeto-format/spec/conformance")!!)
        val vectors = directory.walk().filter { it.isFile && it.extension == "opus" }.map { it.readBytes() }
            .filter { runCatching { OggOpus.read(it).validFraming && OggOpus.read(it).audio.isNotEmpty() }.getOrDefault(false) }.toList()
        return vectors + fixture()
    }

    @Test fun rewriteIsByteIdenticalToTheLegacyMux() {
        val tags = ZirmetoDocument.tagsPacket(listOf("TITLE=rewritten", "X_PAD=" + "y".repeat(300)))
        for (bytes in fixtures()) {
            val stream = OggOpus.read(bytes)
            val expected = legacyMux(stream, tags, 99)
            val out = ByteArrayOutputStream()
            val info = OggOpus.rewrite(ByteArrayInputStream(bytes), tags, out, 99)
            assertArrayEquals(expected, out.toByteArray())
            assertArrayEquals(expected, OggOpus.mux(stream, tags, 99))
            assertEquals(stream.digest(), info.digest()); assertEquals(stream.sampleCount, info.sampleCount)
            val source = folder.newFile().also { it.writeBytes(bytes) }; val target = folder.newFile()
            assertEquals(stream.digest(), OggOpus.rewrite(source, tags, target, 99).digest())
            assertArrayEquals(expected, target.readBytes())
        }
    }

    @Test
    fun resumedFinalPacketKeepsTheLegacyBytesAtEveryPageBoundary() {
        val tags = "OpusTags".toByteArray() + ByteArray(2 * 65_025 - 8)
        val first = byteArrayOf(-8, 1)
        for (size in listOf(254, 255, 256, 510, 65_024, 65_025, 65_026, 65_536)) {
            val last = ByteArray(size) { it.toByte() }.also { it[0] = -8 }
            val stream = OggOpus.Stream(head, tags, listOf(first, last), 1680, true)
            val expected = legacyMux(stream, tags, 51)
            val out = ByteArrayOutputStream()
            val live = OggOpus.LiveMuxer(out, head, tags, 51)
            live.add(first)
            live.add(last)
            OggOpus.LiveMuxer(out, head, tags, 51, live.checkpoint()).finish(stream.finalGranule)
            assertArrayEquals("Final packet of $size bytes", expected, out.toByteArray())
            assertEquals(stream.digest(), OggOpus.read(out.toByteArray()).digest())
        }
    }

    @Test fun muxerStreamsTheSameBytesAndDropsFlushPackets() {
        val tags = ZirmetoDocument.tagsPacket(emptyList())
        for (bytes in fixtures()) {
            val stream = OggOpus.read(bytes)
            var covered = 0L
            val used = stream.audio.takeWhile { if (covered >= stream.finalGranule) false else { covered += OggOpus.packetSamples(it); true } }
            if (covered < stream.finalGranule) continue
            val out = ByteArrayOutputStream()
            val muxer = OggOpus.Muxer(out, stream.head, tags, stream.finalGranule, 7)
            (stream.audio + stream.audio.last()).forEach(muxer::add); muxer.finish()
            assertArrayEquals(legacyMux(stream.copy(audio = used), tags, 7), out.toByteArray())
        }
        val stream = OggOpus.read(fixture())
        val short = OggOpus.Muxer(ByteArrayOutputStream(), stream.head, tags, stream.finalGranule + 1_000_000, 7)
        stream.audio.forEach(short::add)
        try { short.finish(); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun aShortRecordingKeepsThePacketWithItsFirstSample() {
        val tags = ZirmetoDocument.tagsPacket(emptyList())
        val packet = byteArrayOf(0xf0.toByte()) // 10 ms
        assertEquals(480, OggOpus.packetSamples(packet))
        for (samples in listOf(0L, 1L, 168L, 169L)) {
            val out = ByteArrayOutputStream()
            val live = OggOpus.LiveMuxer(out, head, tags, 42)
            repeat(3) { live.addCaptured(packet, samples) }
            live.finish(live.preSkip + samples)
            val stream = OggOpus.read(out.toByteArray())
            assertEquals(samples, stream.sampleCount)
            assertEquals(if (samples <= 168L) 1 else 2, stream.audio.size)
        }
    }

    @Test fun liveCaptureKeepsOnlyPacketsNeededForTheRecordedDuration() {
        val tags = ZirmetoDocument.tagsPacket(emptyList())
        val packet = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte()) // 20 ms, 960 samples
        assertEquals(960, OggOpus.packetSamples(packet))
        // With a pre-skip of 312 the final sample crosses a packet boundary at 649.
        for (tail in listOf(0, 1, 311, 312, 313, 647, 648, 649, 959)) {
            val out = ByteArrayOutputStream()
            val live = OggOpus.LiveMuxer(out, head, tags, 42)
            val samples = 60L * 960 + tail
            val end = live.preSkip + samples
            val reference = ByteArrayOutputStream()
            val known = OggOpus.Muxer(reference, head, tags, end, 42)
            repeat(60) { index ->
                live.addCaptured(packet, (index + 1L) * 960)
                known.add(packet)
            }
            // Regardless of the encoder's padding, the last real packet belongs on the final page.
            while (!known.full) {
                known.add(packet)
                live.addCaptured(packet, samples)
            }
            val written = out.size()
            repeat(2) { live.addCaptured(packet, samples) }
            assertEquals(written, out.size())
            live.finish(end)
            known.finish()
            assertArrayEquals("tail=$tail", reference.toByteArray(), out.toByteArray())
            assertEquals(samples, OggOpus.read(out.toByteArray()).sampleCount)
        }
    }

    @Test fun liveCaptureAcceptsDelayedPacketsAndPreservesAShortRecording() {
        val out = ByteArrayOutputStream()
        val live = OggOpus.LiveMuxer(out, head, ZirmetoDocument.tagsPacket(emptyList()), 42)
        val packet = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte())
        // Real PCM can be queued long before its output packets arrive.
        repeat(3) { live.addCaptured(packet, 4_800L) }
        live.finish(live.preSkip + 4_800L)
        val recovered = OggOpus.read(out.toByteArray())
        assertEquals(3, recovered.audio.size)
        assertEquals(3 * 960L - live.preSkip, recovered.sampleCount)
    }

    @Test fun scanMatchesTheWholeBufferReader() {
        for (bytes in fixtures()) {
            val stream = OggOpus.read(bytes); val info = OggOpus.scan(ByteArrayInputStream(bytes))
            assertEquals(stream.digest(), info.digest())
            assertEquals(stream.sampleCount, info.sampleCount); assertEquals(stream.durationMs, info.durationMs)
            assertArrayEquals(stream.tags, info.tags)
        }
    }

    @Test fun corruptCrcIsRejectedWhileStreaming() {
        val bytes = fixture()
        val last = bytes.size - 1 // the final page's payload
        val changed = bytes.copyOf().also { it[last] = (it[last].toInt() xor 1).toByte() }
        val info = OggOpus.scan(ByteArrayInputStream(changed))
        assertFalse(info.validFraming)
        assertThrows(IllegalArgumentException::class.java) { info.digest() }
        assertThrows(IllegalArgumentException::class.java) { OggOpus.rewrite(ByteArrayInputStream(changed), info.tags, ByteArrayOutputStream()) }
        assertThrows(IllegalArgumentException::class.java) { OggOpus.scan(ByteArrayInputStream(bytes.copyOf(bytes.size - 1))) }
    }

    @Test fun fileDocumentsVerifyFromDiskAndHeadersOnlyStayUnverified() {
        val audio = folder.newFile().also { it.writeBytes(fixture()) }
        val target = File(folder.root, "doc.opus")
        val transcript = Transcript(listOf(Word("spk_1", 0, 20, "Hello")), "it")
        val doc = ZirmetoDocument.create(audio, transcript, "Streamed", JSONObject(), null, emptyMap(), target)
        assertEquals("ok", doc.state)
        assertEquals("ok", ZirmetoDocument.read(target).state)
        val headers = ZirmetoDocument.read(target, verify = false)
        assertEquals("unverified", headers.state); assertEquals(transcript, headers.selected(null)?.transcript)
        assertEquals(OggOpus.scan(audio).digest(), OggOpus.scan(target).digest())
    }
}
