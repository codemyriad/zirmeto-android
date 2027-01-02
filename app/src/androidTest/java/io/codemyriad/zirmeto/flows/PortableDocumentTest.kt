package io.codemyriad.zirmeto.flows

import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.audioDecoder
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.WordBodyBudget
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.engine.capture.CaptureFactory
import io.codemyriad.zirmeto.engine.opus.StreamingOpusEncoder
import io.codemyriad.zirmeto.notices.OpusLibrary
import io.codemyriad.zirmeto.test.CiSmoke
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The portable `.opus` document on the device (docs/architecture.md section 9): the Opus encoders of this device
 * give a clear outcome, a document written with the app's libopus encoder reads back verified, and (API 34 only)
 * the platform Opus encoder that recordings use keeps the duration and the speech clock of the source.
 */
@CiSmoke
class PortableDocumentTest {
    private val context get() = Background.context

    @Test fun theWordBodyMatchesAndroidJsonBytes() {
        // The JVM has a different org.json. Exercise the Android layout and quoting on every CI image.
        val words = listOf(
            Word("Alice", 988, 1100, "Caffè"),
            Word("声/1", 0, 1000, "A \n\"quote\""),
            Word("spk_3", 1101, 39600000, "</\t\\\u0000\u2028👩🏿‍💻"),
        )
        for (tag in listOf("", "it", "a\"b/c")) {
            for (count in 0..words.size) checkWordBody(Transcript(words.take(count), tag))
        }
        val values = (0..255).map { it.toChar().toString() } +
            listOf("", "</", "\u2028", "\u2029", "\uD800", "\uDC00", "\uDBFF\uDFFF", "a\tb\r\n")
        val edges = values.map { Word(it, Long.MIN_VALUE, Long.MAX_VALUE, it) }
        checkWordBody(Transcript(edges))
        checkWordBody(Transcript(edges.asReversed(), "a\"b/c"))
    }

    // Only the device suite can verify that the platform selects the direct writer.
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    private fun checkWordBody(body: Transcript) {
        val expected = androidWordBody(body.words, body.language)
        val actual = body.json()
        assertEquals(expected, actual)
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
        assertTrue(actual.toByteArray().size <= WordBodyBudget.bytes(body.words, body.language))
        if (body.words.size >= 2) {
            assertTrue(Transcript.sameLayout)
            assertEquals(expected, body.writeWords())
        }
    }

    private fun androidWordBody(words: List<Word>, tag: String): String {
        val items = JSONArray()
        for (word in words) {
            items.put(
                JSONObject().put("speaker", word.speaker)
                    .put("startMs", word.startMs).put("endMs", word.endMs).put("text", word.text),
            )
        }
        return JSONObject().put("format", "cassini.words.v1")
            .apply { if (tag.isNotEmpty()) put("language", tag) }
            .put("wordCount", words.size).put("items", items).toString(2)
    }

    @Test fun theEncoderCapabilityHasAClearOutcome() {
        val native = OpusLibrary.loads()
        val platform = CaptureFactory.platformOpusEncoderNow()
        val capture = runBlocking { CaptureFactory.extension() }
        Log.i(TAG, "API ${Build.VERSION.SDK_INT}: libzirmeto_opus=$native platform encoder=$platform capture=$capture")
        // scripts/ci-emulator-smoke.sh gives the encoder that each CI system image has, so a changed image fails here.
        InstrumentationRegistry.getArguments().getString(ARG_EXPECT_PLATFORM_OPUS)?.let { expectation ->
            val message = "Platform Opus encoder on API ${Build.VERSION.SDK_INT}"
            assertEquals(message, expectation.toBooleanStrict(), platform)
        }
        val expected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && platform) "opus" else "m4a"
        assertEquals("Recordings use Opus only with a platform encoder on API 29+", expected, capture)
        // The app packages libzirmeto_opus for every ABI it ships; without it the Library says NO_ENCODER.
        assertTrue("libzirmeto_opus loads", native)
        assertFalse("No NO_ENCODER notice", Flows.graph.notices.facts.value.encoderMissing)

        val source = Background.assetCopy("fleurs-it-short.wav")
        val audio = File(source.parentFile, "portable-encoder.opus")
        val document = File(source.parentFile, "portable-document.opus")
        try {
            val durationMs = StreamingOpusEncoder(audio).use { encoder ->
                audioDecoder(context).stream(Uri.fromFile(source), encoder::accept).also { encoder.finish() }
            }
            val words = listOf(Word("S1", 100, 600, "Hello."), Word("S2", 8_000, 8_500, "Welcome."))
            ZirmetoDocument.create(
                audio,
                Transcript(words, "en"),
                "Portable",
                JSONObject().put("model", "test"),
                null,
                mapOf("S1" to "Ada"),
                document,
            )
            val read = ZirmetoDocument.readChecked(document)
            assertEquals("ok", read.state)
            assertEquals("Ada", read.speakerLabel("S1"))
            assertEquals(words, read.selected(null)?.transcript?.words)
            val info = OggOpus.scan(document)
            assertTrue(info.validFraming)
            assertEquals(durationMs, info.durationMs)
            assertEquals(OggOpus.scan(audio).digest(), info.digest())
        } finally {
            source.delete()
            audio.delete()
            document.delete()
        }
    }

    /** The platform encoder is a device feature that varies by API level; the CI matrix checks it on API 34 only. */
    @SdkSuppress(minSdkVersion = 34, maxSdkVersion = 34)
    @Test
    fun platformOpusKeepsTheDurationAndTheSpeechClock() {
        assertTrue("API 34 has a platform Opus encoder", CaptureFactory.platformOpusEncoderNow())
        val source = Background.assetCopy("fleurs-it-short.wav")
        val opus = File(source.parentFile, "platform-opus.opus")
        try {
            val original = audioDecoder(context).decode(Uri.fromFile(source))
            val samples = platformEncode(upsample(original), opus)
            val info = OggOpus.scan(opus)
            assertTrue(info.validFraming)
            assertEquals(samples, info.sampleCount)
            assertEquals(original.durationMs, info.durationMs)
            val decoded = audioDecoder(context).decode(Uri.fromFile(opus))
            assertEquals(original.durationMs, decoded.durationMs)
            assertTrue("Speech onset moved", abs(edge(original, false) - edge(decoded, false)) < EDGE_MS)
            assertTrue("Speech tail moved", abs(edge(original, true) - edge(decoded, true)) < EDGE_MS)

            // A pause can split a microphone read. End just before, on and after a packet boundary.
            val blocks = intArrayOf(1, 959, 311, 649, 648, 312, FRAME)
            for (tail in listOf(0, 1, 647, 648, 649)) {
                val count = platformEncode(ShortArray(8 * FRAME + tail) { it.toShort() }, opus, blocks)
                val stream = OggOpus.read(opus.readBytes())
                assertEquals(count, stream.sampleCount)
                val beforeLast = stream.audio.dropLast(1).sumOf { OggOpus.packetSamples(it).toLong() }
                assertTrue("The last page must cover real audio", beforeLast < stream.finalGranule)
            }
        } finally {
            source.delete()
            opus.delete()
        }
    }

    /** The 16 kHz decode at 48 kHz, by linear interpolation: the rate the recorder gives the platform encoder. */
    private fun upsample(audio: PcmAudio): ShortArray {
        val ratio = RATE / audio.sampleRate
        val input = audio.samples
        return ShortArray(input.size * ratio) { index ->
            val at = index / ratio
            val next = input.getOrElse(at + 1) { input[at] }
            val value = input[at] + (next - input[at]) * (index % ratio) / ratio
            (value.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort()
        }
    }

    /**
     * Encodes [pcm] (48 kHz mono) with the platform `audio/opus` encoder and muxes it as `OpusCapture` does: the
     * encoder's OpusHead, 20 ms frames, a zero frame to flush the lookahead and the end at pre-skip plus the input.
     */
    private fun platformEncode(pcm: ShortArray, target: File, blocks: IntArray = intArrayOf(FRAME)): Long {
        target.outputStream().buffered().use { out ->
            val encoder = PlatformOpus(out)
            try {
                var at = 0
                var index = 0
                while (at < pcm.size) {
                    val count = minOf(blocks[index % blocks.size], pcm.size - at)
                    index++
                    encoder.capture(pcm.copyOfRange(at, at + count))
                    at += count
                }
                encoder.finish()
            } finally {
                encoder.release()
            }
        }
        return pcm.size.toLong()
    }

    /** The platform Opus encoder (48 kHz mono, 48 kb/s) writing its packets to an Ogg stream on [out]. */
    private class PlatformOpus(private val out: java.io.OutputStream) {
        private val codec = MediaCodec.createEncoderByType("audio/opus").apply {
            val format = MediaFormat.createAudioFormat("audio/opus", RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 2)
            }
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        private val info = MediaCodec.BufferInfo()
        private var muxer: OggOpus.LiveMuxer? = null

        private var capturedSamples = 0L

        fun capture(frame: ShortArray) {
            queue(frame, 0)
            capturedSamples += frame.size
            drain(0)
        }

        /** Drain ready output if no input buffer is free. */
        private fun queue(frame: ShortArray, flags: Int) {
            var index = codec.dequeueInputBuffer(TIMEOUT_US)
            while (index < 0) {
                drain(0)
                index = codec.dequeueInputBuffer(TIMEOUT_US)
            }
            val input = checkNotNull(codec.getInputBuffer(index))
            input.clear()
            input.order(ByteOrder.LITTLE_ENDIAN)
            frame.forEach { input.putShort(it) }
            codec.queueInputBuffer(index, 0, frame.size * 2, capturedSamples * 1_000_000 / RATE, flags)
        }

        /** Moves every ready packet to the muxer; true once the encoder signalled the end of the stream. */
        private fun drain(timeoutUs: Long): Boolean {
            var index = codec.dequeueOutputBuffer(info, timeoutUs)
            while (index >= 0) {
                val buffer = checkNotNull(codec.getOutputBuffer(index))
                buffer.position(info.offset)
                val bytes = ByteArray(info.size).also { buffer.get(it) }
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (config && muxer == null) {
                    muxer = OggOpus.LiveMuxer(out, head(bytes), ZirmetoDocument.tagsPacket(emptyList()))
                } else if (!config && bytes.isNotEmpty()) {
                    checkNotNull(muxer) { "No OpusHead from the platform encoder" }.addCaptured(bytes, capturedSamples)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                index = codec.dequeueOutputBuffer(info, timeoutUs)
            }
            return false
        }

        /** Drain with the same uncounted silent frame as the recorder. */
        fun finish() {
            queue(ShortArray(FRAME), 0)
            queue(ShortArray(0), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            var ended = false
            while (!ended) ended = drain(TIMEOUT_US)
            val stream = checkNotNull(muxer)
            stream.finish(stream.preSkip + capturedSamples)
        }

        fun release() {
            codec.stop()
            codec.release()
        }

        /** The OpusHead inside the encoder's codec-specific data. */
        private fun head(bytes: ByteArray): ByteArray {
            val marker = "OpusHead".toByteArray()
            val start = (0..bytes.size - HEAD_BYTES).first { p -> marker.indices.all { bytes[p + it] == marker[it] } }
            return bytes.copyOfRange(start, start + HEAD_BYTES)
        }
    }

    /** The time of the first (or, [reverse], the last) sample above the speech level, in ms. */
    private fun edge(audio: PcmAudio, reverse: Boolean): Long {
        val indices = if (reverse) audio.samples.indices.reversed() else audio.samples.indices
        return (indices.firstOrNull { abs(audio.samples[it]) > SPEECH_LEVEL } ?: 0) * 1000L / audio.sampleRate
    }

    private companion object {
        const val TAG = "ZirmetoCompatibility"

        /** `true` or `false`: whether the device must have a platform Opus encoder (unset: either is accepted). */
        const val ARG_EXPECT_PLATFORM_OPUS = "expectPlatformOpus"

        const val RATE = 48_000
        const val FRAME = RATE / 50
        const val BIT_RATE = 48_000
        const val HEAD_BYTES = 19
        const val TIMEOUT_US = 10_000L
        const val EDGE_MS = 30
        const val SPEECH_LEVEL = 0.04f
    }
}
