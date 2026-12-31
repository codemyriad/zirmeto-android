package io.codemyriad.zirmeto.engine.decode

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.DecoderResampler
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The two readers that use the app's own decoder, with a decoder that needs no native library. */
class AppOpusStreamTest {
    @get:Rule val temp = TemporaryFolder()

    /** Every sample depends on the packet and on all packets before it, as in a real Opus stream. */
    private class FakeDecoder(private val refuse: Int = -1, private val shortBy: Int = 0) : OpusPacketDecoder {
        private var state = 1
        private var packets = 0
        var closed = 0

        override fun decode(packet: ByteArray, pcm: ShortArray): Int {
            check(closed == 0)
            if (packets++ == refuse) return if (shortBy > 0) OggOpus.packetSamples(packet) - shortBy else -4
            packet.forEach { state = state * 31 + it }
            val size = OggOpus.packetSamples(packet)
            for (i in 0 until size) {
                state = state * 1_103_515_245 + 12_345
                pcm[i] = (state shr 16).toShort()
            }
            return size
        }

        override fun close() {
            closed++
        }
    }

    private fun head(channels: Int = 1) = ByteArray(19).also {
        "OpusHead".toByteArray().copyInto(it)
        it[8] = 1
        it[9] = channels.toByte()
        it[10] = PRE_SKIP.toByte()
        it[11] = (PRE_SKIP shr 8).toByte()
        OggOpus.put32(it, 12, 48_000)
    }

    /** 20 ms packets, with one of 10 ms and one of 60 ms among them. */
    private fun packet(index: Int) = ByteArray(40 + index % 7) { ((index * 17 + it) and 0xff).toByte() }.also {
        it[0] = when (index) {
            5 -> 0x70
            9 -> 0x58
            else -> 0x78
        }
    }

    private fun recording(samples: Long, packets: Int = PACKETS, headBytes: ByteArray = head(), finish: Boolean = true): File {
        val file = temp.newFile()
        file.outputStream().buffered().use { out ->
            val muxer = OggOpus.LiveMuxer(out, headBytes, ZirmetoDocument.tagsPacket(emptyList()), serial = 7)
            repeat(packets) { muxer.add(packet(it)) }
            if (finish) muxer.finish(PRE_SKIP + samples)
        }
        return file
    }

    private class Sink : (FloatArray, Int) -> Unit {
        private val parts = ArrayList<FloatArray>()
        val all: FloatArray get() = parts.fold(FloatArray(0)) { all, part -> all + part }

        override fun invoke(samples: FloatArray, size: Int) {
            parts += samples.copyOf(size)
        }
    }

    private fun finished(
        file: File,
        start: Long = 0,
        decoder: OpusPacketDecoder = FakeDecoder(),
        included: Boolean = true,
    ): FloatArray {
        val sink = Sink()
        val info = OggOpus.scan(file).also { it.digest() }
        assertTrue(AppOpusStream.decode(file, info, { decoder }, start, included, sink) { _, _ -> })
        return sink.all
    }

    /** The whole stream decoded in one array, cut by hand, then resampled in one call. */
    private fun expected(samples: Int, included: Boolean, packets: Int = PACKETS): FloatArray {
        val decoder = FakeDecoder()
        val pcm = ShortArray(5760)
        val raw = ArrayList<Float>()
        repeat(packets) { index -> repeat(decoder.decode(packet(index), pcm)) { raw += pcm[it] / 32_768f } }
        val sink = Sink()
        DecoderResampler(48_000, 0, 0, included, sink).apply {
            push(raw.subList(PRE_SKIP, PRE_SKIP + samples).toFloatArray(), 0, samples)
            finish()
        }
        return sink.all
    }

    @Test fun removesThePreSkipAndTheEnd() {
        // The last packet ends one sample in, in the middle, and exactly at its end.
        val total = (0 until PACKETS).sumOf { OggOpus.packetSamples(packet(it)) } - PRE_SKIP
        for (samples in listOf(total, total - 1, total - 480, total - 959)) {
            val file = recording(samples.toLong())
            for (included in MODELS) {
                val audio = finished(file, included = included)
                assertArrayEquals("$samples samples, included $included", expected(samples, included), audio, 0f)
            }
        }
    }

    @Test fun aPreSkipLongerThanAPacketIsRemovedInFull() {
        val file = temp.newFile()
        val long = head().also {
            it[10] = (1500 and 255).toByte()
            it[11] = (1500 shr 8).toByte()
        }
        file.outputStream().use { out ->
            val muxer = OggOpus.LiveMuxer(out, long, ZirmetoDocument.tagsPacket(emptyList()))
            repeat(4) { muxer.add(packet(it)) }
            muxer.finish(null)
        }
        assertEquals((4 * 960 - 1500) / 3, finished(file).size)
    }

    @Test fun aResumeGivesTheRestOfTheSameAudio() {
        val file = recording(SAMPLES)
        for (included in MODELS) {
            val whole = finished(file, included = included)
            for (start in listOf(1L, 319L, 320L, 5_000L, whole.size - 1L)) {
                val rest = finished(file, start, included = included)
                assertArrayEquals("from $start, $included", whole.copyOfRange(start.toInt(), whole.size), rest, 0f)
            }
        }
    }

    @Test fun aGrowingRecordingGivesTheFinishedAudio() {
        val bytes = recording(SAMPLES).readBytes()
        for ((included, start) in MODELS.flatMap { listOf(it to 0L, it to 777L) }) {
            val whole = finished(recording(SAMPLES), included = included)
            val growing = temp.newFile()
            val sink = Sink()
            val fake = FakeDecoder()
            CommittedOggOpusDecoder(growing, included, start, 1) { fake }.use { reader ->
                var at = 0
                // Pieces that end inside pages, as a write in progress does.
                while (at < bytes.size) {
                    val size = minOf(333, bytes.size - at)
                    growing.appendBytes(bytes.copyOfRange(at, at + size))
                    at += size
                    reader.poll(sink)
                }
                assertTrue(reader.sawEos)
                assertFalse(reader.corrupt)
            }
            val live = sink.all
            // Parakeet's resampler passes on whole blocks, so up to one more block can wait for the next page.
            val waiting = if (included) 2_000 else 2_000 + PARAKEET_BLOCK
            assertTrue("Decoded only ${live.size}, included $included", live.size > whole.size - start - waiting)
            assertArrayEquals(whole.copyOfRange(start.toInt(), start.toInt() + live.size), live, 0f)
            assertEquals(1, fake.closed)
        }
    }

    @Test fun aPacketThatDoesNotDecodeFailsInsteadOfLeavingAGap() {
        val file = recording(SAMPLES)
        for (decoder in listOf(FakeDecoder(refuse = 12), FakeDecoder(refuse = 12, shortBy = 120))) {
            val error = assertThrows(UserFacingException::class.java) { finished(file, decoder = decoder) }
            assertEquals(Failure.AUDIO, error.failure)
            assertEquals(1, decoder.closed)
        }
        val growing = FakeDecoder(refuse = 12)
        CommittedOggOpusDecoder(file, true, 0, 1) { growing }.use { reader ->
            assertThrows(UserFacingException::class.java) { while (reader.poll(Sink()) > 0) Unit }
        }
        assertEquals(1, growing.closed)
    }

    @Test fun cancellationStopsAndCloses() {
        val file = recording(SAMPLES)
        val decoder = FakeDecoder()
        val info = OggOpus.scan(file)
        try {
            val error = assertThrows(UserFacingException::class.java) {
                val interrupt = { _: FloatArray, _: Int -> Thread.currentThread().interrupt() }
                AppOpusStream.decode(file, info, { decoder }, 0, true, interrupt) { _, _ -> }
            }
            assertEquals(Failure.CANCELLED, error.failure)
        } finally {
            assertTrue(Thread.interrupted())
        }
        assertEquals(1, decoder.closed)
    }

    @Test fun anEmptyRecordingFails() {
        val decoder = FakeDecoder()
        val file = recording(0, packets = 1)
        val error = assertThrows(UserFacingException::class.java) { finished(file, decoder = decoder) }
        assertEquals(Failure.EMPTY, error.failure)
        assertEquals(1, decoder.closed)
    }

    @Test fun progressEndsAtTheDuration() {
        val file = recording(SAMPLES)
        val info = OggOpus.scan(file)
        val seen = ArrayList<Long>()
        AppOpusStream.decode(file, info, { FakeDecoder() }, 0, true, Sink()) { at, duration ->
            seen += at
            assertEquals(info.durationMs, duration)
        }
        assertEquals(seen.sorted(), seen)
        assertEquals(info.durationMs, seen.last())
    }

    @Test fun otherAudioIsLeftToThePlatform() {
        val never = OpusDecoderFactory { error("must not open") }
        val stereo = recording(SAMPLES, headBytes = head(channels = 2))
        for (file in listOf(stereo, startingLate(fromAnotherWriter()))) {
            assertFalse(refused(file, never))
        }
    }

    @Test fun aFileOfAnotherWriterGivesTheSameAudio() {
        val own = recording(SAMPLES)
        val other = fromAnotherWriter()
        for (included in MODELS) {
            for (start in listOf(0L, 5_000L)) {
                val expected = finished(own, start, included = included)
                assertArrayEquals(expected, finished(other, start, included = included), 0f)
            }
        }
        // The reader of a growing file cannot check the times that are still to come.
        val never = OpusDecoderFactory { error("must not open") }
        val info = OggOpus.scan(other)
        assertNull(AppOpusStream.open(info.head, info.tags, never, 0, true) { _, _ -> })
    }

    @Test fun olderPhonesKeepThePlatformForNewMessagesButRespectEitherSavedReader() {
        val other = OggOpus.scan(fromAnotherWriter())
        val own = OggOpus.scan(recording(SAMPLES))
        val decoder = FakeDecoder()
        assertTrue(other.platformPacketTimes)
        for (api in 26..29) {
            val fresh = OpusImport(sdk = api)
            assertNull(fresh.open(other) { error("Old Android should keep its reader") })
            assertFalse(fresh.native)
            assertEquals(decoder, OpusImport(true, api).open(other) { decoder })
            assertNull(OpusImport(false, api).open(other) { error("Do not switch a saved job") })
            assertEquals(decoder, OpusImport(sdk = api).open(own) { decoder })
        }
        for (api in 30..36) {
            assertEquals(decoder, OpusImport(sdk = api).open(other) { decoder })
            assertNull(OpusImport(false, api).open(other) { error("Do not switch after an OS update") })
        }
    }

    @Test fun importsWithKnownPlatformTimingErrorsKeepTheDirectReader() {
        fun message(skip: Int = PRE_SKIP, middle: ByteArray = packet(1)): OggOpus.Info {
            val file = temp.newFile()
            val header = head().apply {
                this[10] = skip.toByte()
                this[11] = (skip shr 8).toByte()
            }
            file.outputStream().use { out ->
                val tags = "OpusTags".toByteArray() + ByteArray(8)
                val muxer = OggOpus.LiveMuxer(out, header, tags, serial = 7)
                muxer.add(packet(0))
                muxer.add(middle)
                muxer.add(packet(2))
                muxer.finish()
            }
            return OggOpus.scan(file).also { assertTrue(it.timesCounted) }
        }

        assertTrue(message(skip = 957).platformPacketTimes) // Three samples before the next packet.
        assertTrue(message(middle = byteArrayOf(0x51, 0, 0)).platformPacketTimes) // 2 × 40 ms.
        val tricky = listOf(
            message(skip = 311), // Fractional nanoseconds.
            message(skip = 960), // A whole packet.
            message(middle = byteArrayOf(0x7b, 3, 0, 0, 0)), // Code 3, three 20 ms frames.
            message(middle = byteArrayOf(0x59, 0, 0)), // Code 1, two 60 ms frames.
        )
        val decoder = FakeDecoder()
        for (info in tricky) {
            assertFalse(info.platformPacketTimes)
            val fresh = OpusImport(sdk = 26)
            assertEquals(decoder, fresh.open(info) { decoder })
            assertTrue(fresh.native)
            assertNull(OpusImport(false, 26).open(info) { error("Keep the saved platform decoder") })
        }
    }

    @Test fun anImportKeepsTheDecoderThatReadItsPrefix() {
        val other = OggOpus.scan(fromAnotherWriter())
        val fresh = OpusImport()
        val decoder = FakeDecoder()
        assertEquals(decoder, fresh.open(other) { decoder })
        assertTrue(fresh.native)
        assertEquals(decoder, OpusImport(fresh.native).open(other) { decoder })
        assertNull(OpusImport(false).open(other) { error("Old imports must stay on MediaCodec") })

        val own = OggOpus.scan(recording(SAMPLES))
        val oldRecording = OpusImport(false)
        assertEquals(decoder, oldRecording.open(own) { decoder })
        assertFalse("A recording is not an import", oldRecording.native)
    }

    @Test fun aMissingLibraryCannotChangeTheDecoderOnResume() {
        val other = OggOpus.scan(fromAnotherWriter())
        val fallback = OpusImport()
        assertNull(fallback.open(other) { null })
        assertFalse(fallback.native)
        assertNull(OpusImport(fallback.native).open(other) { error("Already using MediaCodec") })
        val error = assertThrows(UserFacingException::class.java) {
            OpusImport(true).open(other) { null }
        }
        assertEquals(Failure.AUDIO, error.failure)
    }

    /** The packets of [recording] under another vendor's name. */
    private fun fromAnotherWriter(): File = temp.newFile().also {
        OggOpus.rewrite(recording(SAMPLES), "OpusTags".toByteArray() + ByteArray(8), it)
    }

    /** The same file with every page time 100 ms later. */
    private fun startingLate(file: File): File {
        val bytes = file.readBytes()
        var at = 0
        var index = 0
        while (at < bytes.size) {
            val laces = bytes[at + 26].toInt() and 255
            val size = 27 + laces + (0 until laces).sumOf { bytes[at + 27 + it].toInt() and 255 }
            // The first two pages hold the headers.
            if (index++ >= 2) {
                val page = bytes.copyOfRange(at, at + size)
                OggOpus.le64(OggOpus.i64(page, 6) + 4_800).copyInto(page, 6)
                OggOpus.put32(page, 22, 0)
                OggOpus.put32(page, 22, OggOpus.crc(page))
                page.copyInto(bytes, at)
            }
            at += size
        }
        return temp.newFile().also { it.writeBytes(bytes) }
    }

    @Test fun aMissingLibraryLeavesTheWholeStreamToThePlatform() {
        val file = recording(SAMPLES)
        assertFalse(refused(file) { null })
    }

    /** Nothing may be passed on before the platform's decoder takes over. */
    private fun refused(file: File, decoders: OpusDecoderFactory): Boolean =
        AppOpusStream.decode(file, OggOpus.scan(file), decoders, 0, false, { _, _ -> error("no audio") }) { _, _ ->
            error("no progress")
        }

    private companion object {
        /** Cohere's conversion to 16 kHz, then Parakeet's. */
        val MODELS = listOf(true, false)
        const val PARAKEET_BLOCK = 4_096
        const val PRE_SKIP = 312
        const val PACKETS = 40
        const val SAMPLES = 39_000L
    }
}
