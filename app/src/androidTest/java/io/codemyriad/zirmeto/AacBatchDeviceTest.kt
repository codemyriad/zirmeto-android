package io.codemyriad.zirmeto

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.audio.AacLc
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.CodecUse
import io.codemyriad.zirmeto.test.CiSmoke
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** AAC packets in batches give the same 16 kHz samples as one packet in each buffer, bit for bit. */
@CiSmoke
class AacBatchDeviceTest {
    private val context get() = Background.context

    @Test fun aFileThatFfmpegWrote() {
        val file = Background.assetCopy("fleurs-it-short.m4a")
        try {
            for (included in listOf(false, true)) batched("FFmpeg, included $included", file, included = included)
        } finally {
            file.delete()
        }
    }

    @Test fun encoderDelayAndPadding() {
        val speech = encodeAac(speech(48_000), 48_000, 1, 126_000, CodecProfileLevel.AACObjectLC)
        batched("delay and padding", speech.copy(delay = 2112, padding = 700))
        batched("padding alone", speech.copy(padding = 1023))
    }

    /** Sixteen of these packets need more than the 8192 bytes that the decoder asks for itself. */
    @Test fun stereoAtAHighRate() {
        val speech = encodeAac(speech(44_100, 2), 44_100, 2, 256_000, CodecProfileLevel.AACObjectLC)
        val packetBytes = speech.packets.sumOf { it.size } / speech.packets.size
        assertTrue("The packets are too small for this test", packetBytes > 512)
        batched("stereo", speech.copy(delay = 2112, padding = 960))
    }

    /** Without a limit on the packets, 8192 bytes of these would be more than the decoder can hold. */
    @Test fun aLowRate() {
        val speech = encodeAac(speech(48_000), 48_000, 1, 32_000, CodecProfileLevel.AACObjectLC)
        batched("low rate", speech)
    }

    @Test fun aGapInTheTimes() {
        val speech = encodeAac(speech(48_000), 48_000, 1, 96_000, CodecProfileLevel.AACObjectLC)
        batched("gap inside a batch", speech.copy(gapAfter = IN_A_BATCH, gapFrames = 30_000))
        batched("gap between batches", speech.copy(gapAfter = 159, gapFrames = 30_000, delay = 1024))
    }

    @Test fun aDamagedPacketIsReadAgainOneByOne() {
        val damaged = damaged()
        batched("damaged packet", damaged, replays = 1)
        batched("damaged packet after a resume", damaged, start = 16_000L * 2, replays = 1)
    }

    /** The new decoder first gives audio that was passed on already. A stop must not wait for the end of that. */
    @Test fun aStopWhileADamagedFileIsReadAgain() {
        if (!google) return
        val file = File(context.cacheDir, "aac-stop.m4a")
        try {
            file.writeBytes(damaged().bytes())
            val options = AudioDecoder.Options(batchAac = false)
            val single = AudioDecoder(context.contentResolver, context.cacheDir, options = options)
            val whole = single.decode(Uri.fromFile(file)).samples
            var heard = 0
            assertThrows(Stopped::class.java) {
                AudioDecoder(context.contentResolver, context.cacheDir).stream(Uri.fromFile(file), { block, count ->
                    if (count == 0) throw Stopped()
                    assertArrayEquals(whole.copyOfRange(heard, heard + count), block.copyOf(count), 0f)
                    heard += count
                })
            }
            assertTrue("Stopped after $heard of ${whole.size} samples", heard in 1 until whole.size)
        } finally {
            file.delete()
        }
    }

    private class Stopped : RuntimeException()

    private fun damaged(): M4a {
        val speech = encodeAac(speech(48_000), 48_000, 1, 96_000, CodecProfileLevel.AACObjectLC).copy(delay = 1024)
        val packets = speech.packets.toMutableList()
        packets[IN_A_BATCH] = packets[IN_A_BATCH].let { it.copyOf(it.size / 2) }
        return speech.copy(packets = packets)
    }

    @Test fun heAacKeepsItsWay() {
        val encoded = encodeAac(speech(48_000), 48_000, 1, 40_000, CodecProfileLevel.AACObjectHE)
        // The encoder of Android 11 ignores the profile and writes plain AAC-LC.
        if (AacLc.parse(encoded.config) != null) return
        val speech = encoded.copy(packetFrames = 2048)
        compare("HE-AAC", speech, batches = false)
        // The same packets in a track that says plain AAC-LC at the core rate. Only the first packets show the SBR.
        val hidden = speech.copy(config = byteArrayOf(0x13, 0x08), rate = 24_000, packetFrames = 1024)
        compare("hidden SBR", hidden, batches = true)
    }

    @Test fun aResumeFromTwoPlaces() {
        val speech = encodeAac(speech(48_000), 48_000, 1, 126_000, CodecProfileLevel.AACObjectLC)
        for (file in listOf(speech.copy(delay = 1024), speech.copy(delay = 2112, padding = 700))) {
            for (start in listOf(16_000L * 5, 16_000L * 11 + 4321)) {
                batched("delay ${file.delay}, resume at $start", file, start)
            }
        }
    }

    private fun batched(name: String, audio: M4a, start: Long = 0, replays: Int = 0) {
        val (single, batched) = compare(name, audio, start, batches = true)
        if (!google) return
        assertEquals("$name: replays", replays, batched.replays)
        if (start == 0L) assertEquals("$name: one packet in a buffer", audio.packets.size, single.inputBuffers)
        if (start == 0L && replays == 0) {
            assertEquals("$name: sixteen packets in a buffer", (audio.packets.size + 15) / 16, batched.inputBuffers)
        }
    }

    private fun batched(name: String, file: File, included: Boolean) {
        val (single, batched) = compare(name, file, 0, included, batches = true)
        if (!google) return
        assertEquals("$name: replays", 0, batched.replays)
        assertEquals("$name: sixteen packets in a buffer", (single.inputBuffers + 15) / 16, batched.inputBuffers)
    }

    private fun compare(name: String, audio: M4a, start: Long = 0, batches: Boolean): Pair<CodecUse, CodecUse> {
        val file = File(context.cacheDir, "aac-batches.m4a")
        try {
            file.writeBytes(audio.bytes())
            val trim = audio.delay to audio.padding
            if (google) assertEquals("$name: the delay and the padding that Android reads", trim, trim(file))
            return compare(name, file, start, false, batches)
        } finally {
            file.delete()
        }
    }

    private fun trim(file: File): Pair<Int, Int> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val format = extractor.getTrackFormat(0)
            fun frames(key: String) = if (format.containsKey(key)) format.getInteger(key) else 0
            return frames("encoder-delay") to frames("encoder-padding")
        } finally {
            extractor.release()
        }
    }

    /** [batches]: whether Google's decoder must get batches for this file, at least at first. */
    private fun compare(
        name: String,
        file: File,
        start: Long,
        included: Boolean,
        batches: Boolean,
    ): Pair<CodecUse, CodecUse> {
        val single = Reading(file, start, included, batched = false)
        val batched = Reading(file, start, included, batched = true)
        val api = Build.VERSION.SDK_INT
        Log.i("ZirmetoCompatibility", "API $api, AAC, $name, one packet in a buffer: $single")
        Log.i("ZirmetoCompatibility", "API $api, AAC, $name, batches allowed: $batched")
        if (Build.HARDWARE in EMULATORS && api >= Build.VERSION_CODES.R) {
            assertTrue("The emulator has ${single.codec.decoder}, so nothing would be tested", google)
        }
        assertFalse(single.codec.batched)
        assertEquals("$name: batches", google && batches, batched.codec.batched)
        assertTrue("$name: no audio", single.samples > 0)
        assertEquals("$name: length", single.samples, batched.samples)
        assertEquals("$name: samples", single.sha, batched.sha)
        return single.codec to batched.codec
    }

    /** Whether this device has the decoder that gets batches. */
    private val google by lazy {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && codec.name == "c2.android.aac.decoder"
        } finally {
            codec.release()
        }
    }

    private inner class Reading(file: File, start: Long, included: Boolean, batched: Boolean) {
        lateinit var codec: CodecUse
        var samples = 0L
        val cpuMs: Long
        val sha: String

        init {
            val sum = MessageDigest.getInstance("SHA-256")
            val before = Process.getElapsedCpuTime()
            val options = AudioDecoder.Options(batchAac = batched)
            AudioDecoder(context.contentResolver, context.cacheDir, included, options) { codec = it }.stream(
                Uri.fromFile(file),
                { block, count ->
                    val bytes = ByteBuffer.allocate(count * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                    bytes.asFloatBuffer().put(block, 0, count)
                    sum.update(bytes.array())
                    samples += count
                },
                start,
            )
            cpuMs = Process.getElapsedCpuTime() - before
            sha = sum.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        override fun toString() = "${codec.decoder}, batches ${codec.batched}, replays ${codec.replays}, " +
            "buffers in ${codec.inputBuffers} and out ${codec.outputBuffers}, app CPU $cpuMs ms, $samples samples, SHA-256 $sha"
    }

    /** The FLEURS clip (16 s) at [rate]. The second of two channels is quieter and 10 ms later. */
    private fun speech(rate: Int, channels: Int = 1): ShortArray {
        val source = Background.assetCopy("fleurs-it-short.wav")
        val clip = audioDecoder(context).decode(Uri.fromFile(source)).samples
        source.delete()
        fun at(frame: Int): Float {
            val place = frame.coerceAtLeast(0) * 16_000.0 / rate
            val index = place.toInt().coerceAtMost(clip.size - 2)
            return clip[index] + (clip[index + 1] - clip[index]) * (place - index).toFloat()
        }
        val frames = (clip.size.toLong() * rate / 16_000).toInt()
        return ShortArray(frames * channels) {
            val frame = it / channels
            val sample = if (it % channels == 0) at(frame) else at(frame - rate / 100) * .6f
            (sample * Short.MAX_VALUE).toInt().coerceIn(-Short.MAX_VALUE, Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private companion object {
        /** The seventh packet of its batch. */
        const val IN_A_BATCH = 20 * 16 + 6
        val EMULATORS = setOf("ranchu", "goldfish")
    }
}
