package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test

class AdtsBatchesTest {
    @Test fun onlyPlainAacLcIsRead() {
        assertEquals(AacLc(48000, 1), AacLc.parse(bytes(0x11, 0x88)))
        assertEquals(AacLc(44100, 2), AacLc.parse(bytes(0x12, 0x10)))
        val ffmpeg = bytes(0x14, 0x08, 0x56, 0xe5, 0x00)
        assertEquals("FFmpeg says that there is no SBR", AacLc(16000, 1), AacLc.parse(ffmpeg))
        val others = mapOf(
            "empty" to bytes(),
            "one byte" to bytes(0x11),
            "SBR after LC" to bytes(0x13, 0x08, 0x56, 0xe5, 0x98),
            "HE-AAC" to bytes(0x2b, 0x09, 0x88, 0x00),
            "a rate outside the table" to bytes(0x17, 0x80, 0x5d, 0xc0, 0x08),
            "no channel count" to bytes(0x11, 0x80),
            "5.1" to bytes(0x11, 0xb0),
            "960 frames in a packet" to bytes(0x11, 0x8c),
            "a core coder" to bytes(0x11, 0x8a),
            "an unknown end" to bytes(0x11, 0x88, 0x01),
        )
        for ((name, config) in others) assertNull(name, AacLc.parse(config))
    }

    @Test fun theHeaderNamesTheTrackAndTheLength() {
        assertArrayEquals(bytes(0xff, 0xf1, 0x4c, 0x40, 0x26, 0x7f, 0xfc), AacLc(48000, 1).header(300))
        assertArrayEquals(bytes(0xff, 0xf1, 0x50, 0x80, 0xc0, 0xff, 0xfc), AacLc(44100, 2).header(1536))
        for ((index, rate) in RATES.withIndex()) {
            for (channels in 1..2) {
                for (size in listOf(0, 1, 100, 2041, 8184)) {
                    val header = AacLc(rate, channels).header(size).map { it.toInt() and 0xff }
                    assertEquals(index, header[2] shr 2 and 15)
                    assertEquals(channels, (header[2] and 1 shl 2) or (header[3] shr 6))
                    // As Google's decoder reads the length.
                    assertEquals(size + 7, (header[3] and 3 shl 11) or (header[4] shl 3) or (header[5] shr 5))
                }
            }
        }
    }

    @Test fun aBatchHasSixteenPacketsAndStaysInsideItsBuffer() {
        val batches = AdtsBatches(AacLc(44100, 2), 0)
        assertEquals(16 * (7 + 1536), batches.bufferBytes)
        var room = batches.bufferBytes
        repeat(16) {
            assertFalse(batches.full)
            batches.add(it.toLong(), 1536, room)
            room -= 7 + 1536
        }
        assertTrue("Sixteen of the largest packets fit", batches.full && room == 0)
        assertThrows(IllegalStateException::class.java) { batches.add(16, 1, 100) }
        batches.close()
        assertFalse(batches.full)
        assertThrows(IllegalStateException::class.java) { batches.add(16, 94, 100) }
        assertEquals(7, batches.add(16, 93, 100).size)
        assertThrows("The header has 13 bits for the length", IllegalStateException::class.java) {
            batches.add(17, 8185, 100_000)
        }
    }

    @Test fun theTrimShortensTheFirstPacketsAfterAStartAndAFlush() {
        for (rate in RATES) {
            for (channels in 1..2) {
                val batches = AdtsBatches(AacLc(rate, channels), 2112L + 500)
                repeat(2) {
                    batches.fill(0 until 16)
                    batches.fill(16 until 20)
                    // 2612 frames: two whole packets and 564 frames of the third.
                    val first = batches.take(0, 16 * 1024 - 2612, rate, channels)
                    assertEquals(DecodedPacket(2, 460), first.first())
                    assertEquals((3L until 16).map { DecodedPacket(it, 1024) }, first.drop(1))
                    assertEquals(4, batches.take(16, 4 * 1024, rate, channels).size)
                    batches.end()
                    batches.fill(20 until 36)
                    batches.flush()
                    batches.end()
                }
            }
        }
    }

    @Test fun aBatchThatIsTrimmedAwayGivesNoBuffer() {
        val batches = AdtsBatches(AacLc(48000, 1), 20 * 1024L)
        batches.fill(0 until 16)
        batches.fill(16 until 32)
        assertEquals((20L until 32).map { DecodedPacket(it, 1024) }, batches.take(16, 12 * 1024, 48000, 1))
        batches.end()
    }

    @Test fun everyOtherAnswerOfTheDecoderIsRefused() {
        val whole = 16 * 1024
        fun refused(name: String, answer: AdtsBatches.() -> Unit) {
            val batches = AdtsBatches(AacLc(24000, 1), 0)
            batches.fill(0 until 16)
            assertThrows(name, IllegalStateException::class.java) { batches.answer() }
        }
        refused("a packet is missing") { take(0, whole - 1024, 24000, 1) }
        refused("hidden SBR doubles the frames") { take(0, 2 * whole, 24000, 1) }
        refused("hidden SBR doubles the rate") { take(0, whole, 48000, 1) }
        refused("hidden stereo") { take(0, whole, 24000, 2) }
        refused("another batch") { take(16, whole, 24000, 1) }
        refused("no answer until the end") { end() }
        refused("one answer too many") {
            take(0, whole, 24000, 1)
            take(0, whole, 24000, 1)
        }
    }

    @Test fun batchesPutEveryFrameWhereSinglePacketsPutIt() {
        for (rate in listOf(16000, 44100, 48000)) {
            for ((delay, padding) in listOf(0 to 0, 1024 to 0, 2112 to 700, 1105 to 1023, 0 to 300)) {
                for (packets in listOf(3, 16, 17, 70)) {
                    val file = Recording(rate, packets, delay, padding)
                    same(file)
                    same(file.copy(gapAfter = packets / 2))
                }
            }
        }
    }

    @Test fun aDamagedPacketStartsOneReplay() {
        for (gap in listOf(null, 20)) {
            for (damaged in listOf(0, 7, 14, 40, 68)) {
                val file = Recording(48000, 70, 1024, 200, gapAfter = gap, damaged = damaged)
                assertEquals("Packet $damaged", 1, same(file).replays)
            }
            // Nothing follows these in their batches, so nothing is lost.
            for (damaged in listOf(15, 47, 69)) {
                assertEquals(0, same(Recording(48000, 70, 1024, 200, gapAfter = gap, damaged = damaged)).replays)
            }
        }
    }

    @Test fun aResumeKeepsItsPlaceInBatchesAndInAReplay() {
        for (delay in listOf(0, 1024)) {
            val file = Recording(48000, 200, delay, 0)
            for ((sample, packet) in listOf(16_000L to 0, 32_000L to 45, 50_001L to 99)) {
                assertEquals(0, same(file, sample, packet).replays)
                assertEquals(1, same(file.copy(damaged = packet + 50), sample, packet).replays)
            }
        }
    }

    @Test fun aSecondErrorEndsTheJob() {
        val file = Recording(48000, 40, 0, 0)
        val broken = object : Decoder(file) {
            override fun decode(packets: List<Int>): List<Int> = error("No decoder")
        }
        var decoders = 0
        assertThrows(IllegalStateException::class.java) { read(file, batched = true) { broken.also { decoders++ } } }
        assertEquals(2, decoders)
    }

    /** Both ways to read [file] give the same frames in the same places. Returns how the batches went. */
    private fun same(file: Recording, resume: Long = 0, from: Int = 0): Heard {
        val single = read(file, false, resume, from)
        val batched = read(file, true, resume, from)
        assertEquals("$file from $resume: length", single.end, batched.end)
        assertEquals("$file from $resume", single.frames, batched.frames)
        assertTrue(single.frames.isNotEmpty())
        return batched
    }

    /** Packet times are whole microseconds. The delay is before 0, as in a file with an edit list. */
    private data class Recording(
        val rate: Int,
        val packets: Int,
        val delay: Int,
        val padding: Int,
        val gapAfter: Int? = null,
        val damaged: Int? = null,
    ) {
        fun timeUs(packet: Int): Long {
            val gap = if (gapAfter != null && packet > gapAfter) 3000 else 0
            return (packet * 1024L + gap - delay) * 1_000_000 / rate
        }
    }

    /** Google's decoder and Android's trim. A damaged packet is silence, and the rest of its buffer is lost. */
    private open class Decoder(private val file: Recording) {
        private var skip = file.delay
        private val held = ArrayDeque<Int>()

        open fun decode(packets: List<Int>): List<Int> {
            for (packet in packets) {
                val damaged = packet == file.damaged
                repeat(1024) { if (skip > 0) skip-- else held.addLast(if (damaged) 0 else packet * 1024 + it + 1) }
                if (damaged) break
            }
            return List((held.size - file.padding).coerceAtLeast(0)) { held.removeFirst() }
        }
    }

    /** The audio passed on: the frames, with 0 for silence, and where they end. */
    private class Heard(resume: Long) {
        val position = ReadPosition(resume)
        val frames = mutableListOf<Int>()
        val end: Long get() = position.count
        var replays = 0

        fun pass(audio: List<Int>, packets: List<DecodedPacket>, rate: Int) {
            var offset = 0
            for (packet in packets) {
                val first = WavDecoder.framePosition(packet.timeUs, rate, position.next)
                assertTrue(position.begin(first, rate, earlier = false))
                position.read(first, packet.frames)
                val skip = position.skip(first, packet.frames)
                if (packet.frames > skip) {
                    repeat((first - position.count).toInt()) { frames.add(0) }
                    frames.addAll(audio.subList(offset + skip, offset + packet.frames))
                    position.passed(first + packet.frames)
                }
                offset += packet.frames
            }
        }
    }

    /** The loop of the app's AudioDecoder without Android: one buffer in, one buffer out, a replay after an error. */
    private fun read(
        file: Recording,
        batched: Boolean,
        resume: Long = 0,
        from: Int = 0,
        newDecoder: () -> Decoder = { Decoder(file) },
    ): Heard {
        val heard = Heard(resume)
        var batches = if (batched) AdtsBatches(AacLc(file.rate, 1), file.delay.toLong() + file.padding) else null
        var decoder = newDecoder()
        var at = from
        while (at < file.packets) {
            try {
                val packets = (at until minOf(file.packets, at + (if (batches == null) 1 else 16))).toList()
                at += packets.size
                packets.forEach { batches?.add(file.timeUs(it), 200, 10_000) }
                batches?.close()
                val audio = decoder.decode(packets)
                val timeUs = file.timeUs(packets.first())
                if (audio.isNotEmpty()) {
                    val decoded = batches?.take(timeUs, audio.size, file.rate, 1) ?: listOf(DecodedPacket(timeUs, audio.size))
                    heard.pass(audio, decoded, file.rate)
                }
                if (at == file.packets) batches?.end()
            } catch (error: IllegalStateException) {
                if (batches == null) throw error
                batches = null
                heard.replays++
                heard.position.restart()
                decoder = newDecoder()
                at = from
            }
        }
        return heard
    }

    private fun AdtsBatches.fill(packets: IntRange) {
        packets.forEach { add(it.toLong(), 200, 10_000) }
        close()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        val RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}
