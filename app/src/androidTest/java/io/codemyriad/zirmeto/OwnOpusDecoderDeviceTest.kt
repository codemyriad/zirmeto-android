package io.codemyriad.zirmeto

import android.net.Uri
import android.os.Build
import android.util.Log
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.format.AppOpus
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.CommittedOggOpusDecoder
import io.codemyriad.zirmeto.engine.decode.OpusDecoderLibrary
import io.codemyriad.zirmeto.engine.decode.OpusImport
import io.codemyriad.zirmeto.engine.job.DecoderAudioSource
import io.codemyriad.zirmeto.engine.opus.StreamingOpusEncoder
import io.codemyriad.zirmeto.test.CiSmoke
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/** The app's Opus decoder on this device, against Android's decoder on the same packets. */
@CiSmoke
class OwnOpusDecoderDeviceTest {
    private val context get() = Background.context

    private class Collector : (FloatArray, Int) -> Unit {
        var samples = FloatArray(1 shl 16)
            private set
        var size = 0
            private set

        override fun invoke(block: FloatArray, count: Int) {
            if (size + count > samples.size) samples = samples.copyOf(maxOf(samples.size * 2, size + count))
            block.copyInto(samples, size, 0, count)
            size += count
        }

        fun audio() = samples.copyOf(size)
    }

    /** With [platform], Android's decoder reads the file, whoever wrote it. */
    private fun decode(
        file: File,
        included: Boolean,
        start: Long = 0,
        platform: Boolean = false,
        choice: OpusImport? = null,
    ): FloatArray {
        val options = AudioDecoder.Options(platformOnly = platform)
        val decoder = AudioDecoder(context.contentResolver, context.cacheDir, included, options, choice)
        return Collector().also { decoder.stream(Uri.fromFile(file), it, start) }.audio()
    }

    @Test fun givesTheSamplesOfThePlatformDecoder() {
        assertTrue("libzirmeto_opus_decoder must load on every supported ABI", OpusDecoderLibrary.available)
        val source = Background.assetCopy("fleurs-it-short.wav")
        val own = File(source.parentFile, "own-decoder.opus")
        try {
            record(source, own)
            // Cohere's conversion to 16 kHz, then Parakeet's.
            for (included in listOf(true, false)) whileRecording(own, included, compare(own, included))
        } finally {
            listOf(source, own).forEach { it.delete() }
        }
    }

    /** The reader of a growing recording gives [direct], the audio of the finished file, up to its last pages. */
    private fun whileRecording(own: File, included: Boolean, direct: FloatArray) {
        val live = Collector()
        CommittedOggOpusDecoder(own, included).use { while (it.poll(live) > 0) Unit }
        assertTrue("Only the last pages wait for the end", live.size > direct.size - RESUME)
        assertArrayEquals("While recording", direct.copyOf(live.size), live.audio(), 0f)
    }

    /** Voice messages: other writers lay out the same audio in other packets and pages. */
    @Test fun readsTheFilesOfOtherWriters() {
        val source = Background.assetCopy("fleurs-it-short.wav")
        val own = File(source.parentFile, "own-writer.opus")
        val other = File(source.parentFile, "other-writer.opus")
        try {
            record(source, own)
            val stream = OggOpus.read(own.readBytes())
            val expected = decode(own, included = true)
            val long = joined(stream.audio, padding = PADDING)
            assertTrue("There are 60 ms packets", long.any { OggOpus.packetSamples(it) == LONG_PACKET })
            for (packets in listOf(stream.audio, long)) {
                for (perPage in listOf(1, PER_PAGE)) {
                    write(other, stream, packets, perPage)
                    val info = OggOpus.scan(other)
                    assertEquals(packets === stream.audio, info.platformPacketTimes)
                    val direct = compare(other, included = true, imported = true)
                    assertArrayEquals("$perPage packets on a page", expected, direct, 0f)
                    checkNewImport(other, expected, info.platformPacketTimes)
                }
            }
            // The padded 60 ms packets work with both readers, even on Android 8.
            write(other, stream, long, PER_PAGE)
            for (included in listOf(true, false)) {
                keepReader(other, included, native = false)
                keepReader(other, included, native = true)
            }
            // Android 8 can return no audio for the same packets without padding. A new import
            // and its resume must both give the original speech without relying on Android here.
            write(other, stream, joined(stream.audio, padding = 0), PER_PAGE)
            assertTrue("The app's decoder reads 60 ms packets", AppOpus.readsFile(OggOpus.scan(other)))
            assertArrayEquals("60 ms packets", expected, decode(other, included = true), 0f)
            for (included in listOf(true, false)) {
                val resumed = keepReader(other, included, native = true)
                val original = decode(own, included)
                assertArrayEquals("Unpadded resume", original.copyOfRange(RESUME, original.size), resumed, 0f)
            }
        } finally {
            listOf(source, own, other).forEach { it.delete() }
        }
    }

    private fun checkNewImport(file: File, expected: FloatArray, platformPacketTimes: Boolean) {
        val fresh = OpusImport()
        val actual = decode(file, included = true, choice = fresh)
        val native = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || !platformPacketTimes
        assertEquals(native, fresh.native)
        val reference = if (native) expected else decode(file, included = true, platform = true)
        assertArrayEquals("New import", reference, actual, 0f)
        keepReader(file, included = true, native = native)
        if (!native) keepReader(file, included = true, native = true) // Paused on a previous app version.
    }

    /** Check the actual choice as well as the samples. The two readers can give identical audio. */
    private fun keepReader(file: File, included: Boolean, native: Boolean): FloatArray {
        var usedPlatform = false
        val decoder = AudioDecoder(context.contentResolver, context.cacheDir, included) { usedPlatform = true }
        val source = DecoderAudioSource(decoder)
        val start = RESUME.toLong()
        val choice = OpusImport(native)
        val samples = Collector()
        source.withOpusImport(choice).stream(file, start, samples) { _, _ -> }
        assertEquals(native, choice.native)
        assertEquals("Android's decoder", !native, usedPlatform)
        val expected = if (native) {
            val full = decode(file, included, choice = OpusImport(true))
            full.copyOfRange(RESUME, full.size)
        } else {
            decode(file, included, start, platform = true)
        }
        assertTrue("A resume must have samples", expected.isNotEmpty())
        val actual = samples.audio()
        assertArrayEquals("Native import $native", expected, actual, 0f)
        return actual
    }

    @Test fun aFileThatStartsLateKeepsItsSilence() {
        val source = Background.assetCopy("fleurs-it-short.wav")
        val own = File(source.parentFile, "own-start.opus")
        val late = File(source.parentFile, "late-start.opus")
        try {
            record(source, own)
            val stream = OggOpus.read(own.readBytes())
            write(late, stream, stream.audio, PER_PAGE, start = LATE)
            assertFalse("Only Android's decoder reads it", AppOpus.readsFile(OggOpus.scan(late)))
            val audio = decode(late, included = true)
            assertArrayEquals("The same audio", decode(late, included = true, platform = true), audio, 0f)
            assertFalse("The times count", audio.contentEquals(decode(own, included = true)))
        } finally {
            listOf(source, own, late).forEach { it.delete() }
        }
    }

    private fun record(source: File, target: File) = StreamingOpusEncoder(target).use { encoder ->
        audioDecoder(context).stream(Uri.fromFile(source), encoder::accept)
        encoder.finish()
    }

    /**
     * Joins each three 20 ms packets of one kind into one of 60 ms: RFC 6716, section 3.2.5, code 3 with a size for
     * each frame. [padding] is the number of bytes to add at the end. Android's reader takes the byte after the frame
     * count for the count itself. With padding, that byte is [padding], so 3 makes it count right.
     */
    private fun joined(packets: List<ByteArray>, padding: Int): List<ByteArray> =
        packets.chunked(FRAMES).flatMap { three ->
            val kind = three.first()[0].toInt() and BYTE
            val single = kind and CODE == 0
            val alike = single && three.size == FRAMES && three.all { it[0] == three.first()[0] }
            if (alike) listOf(join(kind, three.map { it.copyOfRange(1, it.size) }, padding)) else three
        }

    private fun join(kind: Int, frames: List<ByteArray>, padding: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(kind or CODE)
        out.write(VARIABLE or FRAMES or (if (padding > 0) PADDED else 0))
        if (padding > 0) out.write(padding)
        frames.dropLast(1).forEach { frame ->
            if (frame.size < TWO_BYTES) {
                out.write(frame.size)
            } else {
                val first = TWO_BYTES + frame.size % STEP
                out.write(first)
                out.write((frame.size - first) / STEP)
            }
        }
        frames.forEach { out.write(it) }
        out.write(ByteArray(padding))
        return out.toByteArray()
    }

    /** Writes [packets] as another writer does, [perPage] on a page. The first starts at [start], in 48 kHz samples. */
    private fun write(file: File, stream: OggOpus.Stream, packets: List<ByteArray>, perPage: Int, start: Long = 0) {
        file.outputStream().buffered().use { out ->
            out.write(page(0, 0, listOf(stream.head), flags = 2))
            out.write(page(1, 0, listOf("OpusTags".toByteArray() + ByteArray(EMPTY_TAGS))))
            val groups = packets.chunked(perPage)
            var granule = start
            groups.forEachIndexed { index, group ->
                granule += group.sumOf { OggOpus.packetSamples(it) }
                val last = index == groups.lastIndex
                val end = if (last) start + stream.finalGranule else granule
                out.write(page(index + 2, end, group, flags = if (last) 4 else 0))
            }
        }
    }

    private fun page(sequence: Int, granule: Long, packets: List<ByteArray>, flags: Int = 0): ByteArray {
        val laces = packets.flatMap { packet -> List(packet.size / BYTE) { BYTE } + packet.size % BYTE }
        val header = ByteArray(PAGE_HEADER + laces.size)
        "OggS".toByteArray().copyInto(header)
        header[5] = flags.toByte()
        OggOpus.le64(granule).copyInto(header, 6)
        OggOpus.put32(header, 14, 1)
        OggOpus.put32(header, 18, sequence)
        header[26] = laces.size.toByte()
        laces.forEachIndexed { i, lace -> header[PAGE_HEADER + i] = lace.toByte() }
        val page = packets.fold(header) { all, packet -> all + packet }
        OggOpus.put32(page, 22, OggOpus.crc(page))
        return page
    }

    /** Compares both decoders on [file] and returns the audio of the app's own. */
    private fun compare(file: File, included: Boolean, imported: Boolean = false): FloatArray {
        // Otherwise Android's decoder would be compared with itself.
        assertTrue("The app's decoder reads the file", AppOpus.readsFile(OggOpus.scan(file)))
        val before = System.nanoTime()
        val direct = decode(file, included, choice = if (imported) OpusImport(true) else null)
        val between = System.nanoTime()
        val platform = decode(file, included, platform = true)
        val after = System.nanoTime()
        val different = direct.indices.count { it < platform.size && direct[it] != platform[it] }
        val largest = direct.indices.maxOf { if (it < platform.size) abs(direct[it] - platform[it]) else 0f }
        Log.i(
            "ZirmetoCompatibility",
            "API ${Build.VERSION.SDK_INT}, included $included: own Opus ${(between - before) / NANOS_PER_MS} ms, " +
                "platform ${(after - between) / NANOS_PER_MS} ms, $different of ${direct.size} samples differ, largest $largest",
        )
        assertEquals("Both decoders give the same length", platform.size, direct.size)
        if (Build.VERSION.SDK_INT in SAME_LIBOPUS) {
            assertArrayEquals(platform, direct, 0f)
        } else {
            assertTrue("The largest difference is $largest", largest < CLOSE)
        }

        val resumed = decode(file, included, RESUME.toLong(), choice = if (imported) OpusImport(true) else null)
        assertArrayEquals("A resume", direct.copyOfRange(RESUME, direct.size), resumed, 0f)
        return direct
    }

    private companion object {
        const val EMPTY_TAGS = 8
        const val PAGE_HEADER = 27
        const val BYTE = 255

        /** Many packets on a page, as FFmpeg does it. */
        const val PER_PAGE = 17

        /** 100 ms at 48 kHz. */
        const val LATE = 4_800L

        /** The low bits of the first byte: 0 is one frame, 3 is a count in the next byte. */
        const val CODE = 3

        /** The packets of three frames, and the bits beside their count. */
        const val FRAMES = 3
        const val LONG_PACKET = 2_880
        const val PADDING = 3
        const val VARIABLE = 0x80
        const val PADDED = 0x40

        /** A frame size from here on takes two bytes. The second one counts in steps of four. */
        const val TWO_BYTES = 252
        const val STEP = 4
        const val NANOS_PER_MS = 1_000_000
        const val RESUME = 16_000

        /** Android versions whose decoder gave equal samples on the phones measured. */
        val SAME_LIBOPUS = 34..35
        const val CLOSE = 0.01f
    }
}
