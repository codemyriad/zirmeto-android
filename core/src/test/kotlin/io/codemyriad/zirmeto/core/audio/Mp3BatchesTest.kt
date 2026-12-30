package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class Mp3BatchesTest {
    @Test fun theHeaderTellsTheTrackAndTheLength() {
        assertEquals(Mp3Frame(44100, 2, crc = false, bytes = 417), Mp3Frame.parse(bytes(0xff, 0xfb, 0x90, 0x40)))
        assertEquals(Mp3Frame(44100, 1, crc = true, bytes = 418), Mp3Frame.parse(bytes(0xff, 0xfa, 0x92, 0xc0)))
        val fleurs = bytes(0, 0, 0xff, 0xf3, 0xa8, 0xc0)
        assertEquals(Mp3Frame(16000, 1, crc = false, bytes = 432), Mp3Frame.parse(fleurs, at = 2))
        val largest = listOf(bytes(0xff, 0xfb, 0xea, 0), bytes(0xff, 0xe3, 0xea, 0))
        assertEquals(listOf(32000, 8000), largest.map { Mp3Frame.parse(it)?.sampleRate })
        for (header in largest) assertEquals(Mp3Frame.MAX_BYTES, Mp3Frame.parse(header)?.bytes)
        val others = mapOf(
            "no sync word" to bytes(0xff, 0x1b, 0x90, 0x40),
            "Layer II" to bytes(0xff, 0xfd, 0x90, 0x40),
            "the reserved version" to bytes(0xff, 0xeb, 0x90, 0x40),
            "free format" to bytes(0xff, 0xfb, 0x00, 0x40),
            "no bit rate" to bytes(0xff, 0xfb, 0xf0, 0x40),
            "no sample rate" to bytes(0xff, 0xfb, 0x9c, 0x40),
        )
        for ((name, header) in others) assertNull(name, Mp3Frame.parse(header))
    }

    @Test fun aHeaderMustFitInTheInput() {
        val header = bytes(0xff, 0xfb, 0x90, 0x40)
        for (size in 0 until header.size) assertNull(Mp3Frame.parse(header.copyOf(size)))
        for (at in listOf(-1, 1, Int.MAX_VALUE)) assertNull(Mp3Frame.parse(header, at))
    }

    @Test fun aForbiddenBlockIsFoundInEachGranule() {
        for (rate in RATES) {
            for (channels in 1..2) {
                forbiddenBlocks(rate, channels, crc = false)
                forbiddenBlocks(rate, channels, crc = true)
            }
        }
    }

    private fun forbiddenBlocks(rate: Int, channels: Int, crc: Boolean) {
        val granules = if (rate >= 32000) 2 * channels else channels
        for (other in 0..1) {
            val name = "$rate Hz, $channels channels, checksum $crc, other bits $other"
            fun forbidden(blocks: List<Int?>): Boolean {
                val frame = frame(rate, channels, crc, blocks, other)
                return Mp3Frame.parse(frame)!!.hasForbiddenBlock(frame)
            }
            for (block in listOf(null, 1, 2, 3)) assertFalse("$name: $block", forbidden(List(granules) { block }))
            for (at in 0 until granules) {
                assertTrue("$name: granule $at", forbidden(List(granules) { if (it == at) 0 else null }))
            }
        }
    }

    @Test fun aBatchStaysInsideItsBuffer() {
        val batches = Mp3Batches(32000, 2)
        assertEquals(16 * 1441, batches.bufferBytes)
        var room = batches.bufferBytes
        repeat(16) {
            assertFalse(batches.full)
            assertEquals("No header", 0, batches.add(it * 36_000L, 1441, room)?.size)
            room -= 1441
        }
        assertTrue("Sixteen of the largest packets fit", batches.full && room == 0)
        assertThrows(IllegalStateException::class.java) { batches.add(16, 1, 100) }
        batches.close()
        assertThrows("Not even in an empty buffer", IllegalStateException::class.java) { batches.add(16, 1441, 1440) }
        assertNotNull(batches.add(16, 1000, 1440))
        assertNull("It waits for the next batch", batches.add(17, 441, 440))
        batches.close()
        assertNotNull(batches.add(17, 441, 1440))
        batches.close()
        assertEquals(16, batches.take(0, 16 * 1152 - 529, 32000, 2).size)
        assertEquals(1, batches.take((16 * 1152 - 529) * 1_000_000L / 32000, 1152, 32000, 2).size)
        assertEquals(1, batches.take((17 * 1152 - 529) * 1_000_000L / 32000, 1152, 32000, 2).size)
    }

    @Test fun theDelayOfTheDecoderMovesFromTheStartToTheEnd() {
        for ((rate, packet) in listOf(44100 to 1152, 16000 to 576)) {
            val batches = Mp3Batches(rate, 1)
            fun time(frames: Int) = 5000 + frames * 1_000_000L / rate
            repeat(2) {
                // The decoder ignores the times of all packets but the first.
                batches.fill(5000, 7, 7)
                val whole = 3 * packet - 529
                val first = listOf(
                    DecodedPacket(5000, packet - 529),
                    DecodedPacket(time(packet - 529), packet),
                    DecodedPacket(time(2 * packet - 529), packet),
                )
                assertEquals(first, batches.take(5000, whole, rate, 1))
                batches.close()
                assertEquals(listOf(DecodedPacket(time(whole), 529)), batches.take(time(whole), 529, rate, 1))
                batches.end()
                batches.fill(9)
                batches.flush()
                batches.end()
            }
        }
    }

    @Test fun aFileWithoutPacketsHasNoEnd() {
        val batches = Mp3Batches(44100, 2)
        batches.close()
        batches.end()
    }

    @Test fun everyOtherAnswerOfTheDecoderIsRefused() {
        val whole = 2 * 1152 - 529
        fun refused(name: String, answer: Mp3Batches.() -> Unit) {
            val batches = Mp3Batches(48000, 1)
            batches.fill(100, 24_100)
            assertThrows(name, IllegalStateException::class.java) { batches.answer() }
        }
        refused("a frame is missing") { take(100, whole - 1152, 48000, 1) }
        refused("the delay is still there") { take(100, whole + 529, 48000, 1) }
        refused("another time") { take(24_100, whole, 48000, 1) }
        refused("another rate") { take(100, whole, 24000, 1) }
        refused("stereo") { take(100, whole, 48000, 2) }
        refused("no answer until the end") { end() }
        refused("the zeros at the end are missing") {
            take(100, whole, 48000, 1)
            close()
            end()
        }
    }

    @Test fun packetsThatCouldSilenceTheirBatchAreRefused() {
        val good = frame(44100, 2, blocks = listOf(null, 1, 2, 3))
        inspect(good)
        val buffer = ByteBuffer.allocateDirect(good.size + 7)
        buffer.position(7)
        buffer.put(good)
        Mp3Batches(44100, 2).inspect(buffer, 7, good.size)
        val others = mapOf(
            "a forbidden block type" to frame(44100, 2, blocks = listOf(null, null, null, 0)),
            "half a frame" to good.copyOf(good.size / 2),
            "a byte too many" to good.copyOf(good.size + 1),
            "one channel" to frame(44100, 1, blocks = listOf(null, null)),
            "another rate" to frame(48000, 2, blocks = List(4) { null }),
            "no frame" to ByteArray(good.size),
            "nothing" to ByteArray(0),
        )
        for ((name, packet) in others) assertThrows(name, IllegalStateException::class.java) { inspect(packet) }
        assertThrows("The extractor read nothing", IllegalStateException::class.java) {
            Mp3Batches(44100, 2).inspect(ByteBuffer.allocate(8), 0, -1)
        }
    }

    private fun inspect(packet: ByteArray) = Mp3Batches(44100, 2).inspect(ByteBuffer.wrap(packet), 0, packet.size)

    @Test fun batchesPutEveryFrameWhereSinglePacketsPutIt() {
        for (rate in RATES) {
            for (packets in listOf(1, 3, 16, 17, 70)) {
                assertEquals(0, same(Recording(rate, packets)).replays)
                val delay = if (packets == 1) 20 else 576
                assertEquals(0, same(Recording(rate, packets, delay, padding = 540)).replays)
                assertEquals(0, same(Recording(rate, packets, delay, padding = 3)).replays)
            }
        }
    }

    @Test fun aDamagedPacketStartsOneReplay() {
        for (delay in listOf(null, 1105)) {
            for (damaged in listOf(0, 7, 15, 40, 69)) {
                val file = Recording(44100, 70, delay, padding = 800, damaged = damaged)
                assertEquals("Packet $damaged", 1, same(file).replays)
            }
        }
    }

    @Test fun aResumeKeepsItsPlaceInBatchesAndInAReplay() {
        for (delay in listOf(null, 576)) {
            val file = Recording(48000, 200, delay)
            for ((sample, packet) in listOf(16_000L to 0, 32_000L to 41, 50_001L to 88)) {
                assertEquals(0, same(file, sample, packet).replays)
                assertEquals(1, same(file.copy(damaged = packet + 50), sample, packet).replays)
            }
        }
    }

    /** Both ways to read [file] give the same frames in the same places. Returns how the batches went. */
    private fun same(file: Recording, resume: Long = 0, from: Int = 0): Heard {
        val single = read(file, false, resume, from)
        val batched = read(file, true, resume, from)
        assertEquals("$file from $resume: length", single.position.count, batched.position.count)
        assertEquals("$file from $resume", single.frames, batched.frames)
        assertTrue(single.frames.isNotEmpty())
        return batched
    }

    /** A mono file. It has a LAME tag if [delay] is not null. */
    private data class Recording(
        val rate: Int,
        val packets: Int,
        val delay: Int? = null,
        val padding: Int = 0,
        val damaged: Int? = null,
    ) {
        val packetFrames = if (rate >= 32000) 1152 else 576
        val end = delay?.let { packets.toLong() * packetFrames - it - padding }
        fun timeUs(packet: Int) = packet.toLong() * packetFrames * 1_000_000 / rate
    }

    /** Google's decoder. After a damaged frame the rest of its buffer is silent, and the length does not show it. */
    private class Decoder(private val file: Recording) {
        private var startUs: Long? = null
        private var given = 0L

        /** The time and the frames of the next buffer. No [packets] end the stream. */
        fun decode(packets: List<Int>): Pair<Long, List<Int>> {
            val size = file.packetFrames
            val bad = packets.indexOfFirst { it == file.damaged }
            val audio = packets.flatMapIndexed { index, packet ->
                List(size) { if (bad in 0..index) 0 else packet * size + it + 1 }
            }
            val first = startUs == null
            val start = startUs ?: file.timeUs(packets.first()).also { startUs = it }
            val frames = if (packets.isEmpty()) List(529) { 0 } else audio.drop(if (first) 529 else 0)
            val timeUs = start + given * 1_000_000 / file.rate
            given += frames.size
            return timeUs to frames
        }
    }

    /** The audio passed on, as the app's AudioDecoder does it. */
    private class Heard(private val file: Recording, resume: Long) {
        val position = ReadPosition(resume)
        val frames = mutableListOf<Int>()
        var replays = 0

        fun pass(audio: List<Int>, packets: List<DecodedPacket>) {
            var offset = 0
            for (packet in packets) {
                val first = if (file.delay == null) {
                    WavDecoder.framePosition(packet.timeUs, file.rate, position.next)
                } else {
                    position.next ?: (WavDecoder.framePosition(packet.timeUs, file.rate, null) - file.delay)
                }
                assertTrue(position.begin(first, file.rate, earlier = false))
                position.read(first, packet.frames)
                val left = file.end?.let { (it - first).coerceAtLeast(0) } ?: Long.MAX_VALUE
                val playable = minOf(packet.frames.toLong(), left).toInt()
                val skip = position.skip(first, playable)
                if (playable > skip) {
                    repeat((first - position.count).toInt()) { frames.add(0) }
                    frames.addAll(audio.subList(offset + skip, offset + playable))
                    position.passed(first + playable)
                }
                offset += packet.frames
            }
        }
    }

    /** The loop of the app's AudioDecoder without Android: one buffer in, one buffer out, a replay after an error. */
    private fun read(file: Recording, batched: Boolean, resume: Long, from: Int): Heard {
        val heard = Heard(file, resume)
        val blocks = if (file.rate >= 32000) 2 else 1
        val good = frame(file.rate, 1, blocks = List(blocks) { null })
        val bad = frame(file.rate, 1, blocks = List(blocks) { 0 })
        var batches = if (batched) Mp3Batches(file.rate, 1) else null
        var decoder = Decoder(file)
        var at = from
        var ended = false
        while (!ended) {
            try {
                val packets = (at until minOf(file.packets, at + (if (batches == null) 1 else 16))).toList()
                packets.forEach { batches?.put(file.timeUs(it), if (it == file.damaged) bad else good) }
                batches?.close()
                at += packets.size
                val (timeUs, audio) = decoder.decode(packets)
                val whole = listOf(DecodedPacket(timeUs, audio.size))
                heard.pass(audio, batches?.take(timeUs, audio.size, file.rate, 1) ?: whole)
                ended = packets.isEmpty()
                if (ended) batches?.end()
            } catch (error: IllegalStateException) {
                if (batches == null) throw error
                batches = null
                heard.replays++
                heard.position.restart()
                decoder = Decoder(file)
                at = from
            }
        }
        return heard
    }

    private fun Mp3Batches.put(timeUs: Long, packet: ByteArray) {
        assertNotNull(add(timeUs, packet.size.toLong(), 10_000))
        inspect(ByteBuffer.wrap(packet), 0, packet.size)
    }

    private fun Mp3Batches.fill(vararg timesUs: Long) {
        timesUs.forEach { add(it, 200, 10_000) }
        close()
    }

    /**
     * A frame of 64 kbit/s whose side information is written in the order in which the decoder reads it. [blocks] has
     * the block type of each granule and channel, or null where the window does not switch. Other bits are [other].
     */
    private fun frame(
        rate: Int,
        channels: Int,
        crc: Boolean = false,
        blocks: List<Int?>,
        other: Int = 1,
    ): ByteArray {
        val mpeg1 = rate >= 32000
        val bits = Bits(other)
        if (crc) bits.skip(16)
        // The start of the main data, the private bits and the shared scale factors.
        if (mpeg1) bits.skip(9, if (channels == 1) 5 else 3, 4 * channels) else bits.skip(8, channels)
        for (block in blocks) {
            // The length, the big values, the gain and the scale factors.
            bits.skip(12, 9, 8, if (mpeg1) 4 else 9)
            bits.put(1, if (block == null) 0 else 1)
            if (block == null) bits.skip(2) else bits.put(2, block)
            // The rest of the 22 bits for the window or the tables, then the last flags.
            bits.skip(20, if (mpeg1) 3 else 2)
        }
        return (header(rate, channels, crc) + bits.bytes()).copyOf((if (mpeg1) 144_000 else 72_000) * 64 / rate)
    }

    private fun header(rate: Int, channels: Int, crc: Boolean): ByteArray {
        val place = RATES.indexOf(rate)
        val version = listOf(3, 2, 0)[place / 3]
        val bitRate = if (version == 3) 5 else 8
        return bytes(
            0xff,
            0xe2 or (version shl 3) or (if (crc) 0 else 1),
            (bitRate shl 4) or (place % 3 shl 2),
            if (channels == 1) 0xc0 else 0,
        )
    }

    /** Whole bytes from values of a few bits each. */
    private class Bits(private val other: Int) {
        private val text = StringBuilder()

        fun put(count: Int, value: Int) {
            text.append(value.toString(2).padStart(count, '0'))
        }

        fun skip(vararg counts: Int) = repeat(counts.sum()) { put(1, other) }

        fun bytes() = text.chunked(8).map { it.toInt(2).toByte() }.toByteArray()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        /** In the order of their numbers in the header, for MPEG-1, 2 and 2.5. */
        val RATES = listOf(44100, 48000, 32000, 22050, 24000, 16000, 11025, 12000, 8000)
    }
}
