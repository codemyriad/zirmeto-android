package io.codemyriad.zirmeto

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.IncrementalTranscript
import io.codemyriad.zirmeto.core.asr.SileroInputFilter
import io.codemyriad.zirmeto.core.asr.Span
import io.codemyriad.zirmeto.core.audio.FlacStructure
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmBuilder
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.engine.asr.IncrementalRecognizer
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.asr.SileroDetector
import io.codemyriad.zirmeto.engine.job.NativeBudget
import io.codemyriad.zirmeto.engine.opus.StreamingOpusEncoder
import io.codemyriad.zirmeto.engine.speakers.SortformerStream
import io.codemyriad.zirmeto.test.CiSmoke
import io.codemyriad.zirmeto.test.Manual
import io.codemyriad.zirmeto.test.NeedsModels
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DeviceSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun fixture(name: String = "fleurs-it-short.wav"): File = File(context.cacheDir, name).also { file ->
        instrumentation.context.assets.open(name).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
    }

    /**
     * The YouTube clip that tools/fetch-youtube-audio.sh writes. It is never committed, so the tests that read it are
     * Manual, and they skip when it is not in the test APK.
     */
    private fun youtubeFixture(): File {
        val present = instrumentation.context.assets.list("").orEmpty().contains(YOUTUBE_SMOKE)
        assumeTrue("Fetch $YOUTUBE_SMOKE with tools/fetch-youtube-audio.sh", present)
        return fixture(YOUTUBE_SMOKE)
    }

    @CiSmoke
    @Test fun importsCompressedAudioOnTheSameClock() {
        val reference = audioDecoder(context).decode(Uri.fromFile(fixture()))
        val names = listOf("fleurs-it-short.m4a", "fleurs-it-short.mp3", "fleurs-it-short.opus", "fleurs-it-short.flac")
        for (name in names) {
            val file = fixture(name)
            try {
                val audio = audioDecoder(context).decode(Uri.fromFile(file))
                assertTrue("$name duration ${audio.durationMs}", kotlin.math.abs(audio.durationMs - reference.durationMs) <= 100)
                fun onset(pcm: PcmAudio) = pcm.samples.indexOfFirst { kotlin.math.abs(it) > .1f } * 1000L / pcm.sampleRate
                assertTrue("$name speech onset shifted", kotlin.math.abs(onset(audio) - onset(reference)) <= 100)
                if (name.endsWith(".mp3")) assertMp3OnTheWavClock(reference, audio)
            } finally { file.delete() }
        }
    }

    /**
     * The MP3 fixture has a LAME tag (written by FFmpeg: delay 576, padding 576). The decoder trims the audio to exactly
     * the samples of the WAV, and the waveform lines up sample for sample, on every Android version. Before the trim,
     * API 26 and 29 kept the delay and the padding (15945 ms), and on API 34 the timestamps added 72 ms of silence at
     * the start. The message gives the error at the shifts of those faults (529: the decoder delay; 576: the encoder
     * delay).
     */
    private fun assertMp3OnTheWavClock(reference: PcmAudio, audio: PcmAudio) {
        val expected = reference.samples
        val found = audio.samples
        assertEquals("mp3 samples (WAV ${expected.size})", expected.size, found.size)
        val margin = 1_200
        fun error(shift: Int) = (margin until expected.size - margin)
            .sumOf { j -> val d = expected[j] - found[j + shift]; d.toDouble() * d } / (expected.size - 2 * margin)
        val signal = expected.sumOf { it.toDouble() * it } / expected.size
        val errors = listOf(-1_152, -576, -529, -1, 0, 1, 529, 576, 1_152).associateWith { error(it) / signal }
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "mp3 error / signal by shift: $errors\n") })
        // At shift 0 FFmpeg's decode differs from the WAV by 0.4 % of the signal; one sample off, by 10 %.
        assertTrue("mp3 waveform is not on the WAV clock: $errors", errors.getValue(0) < .01)
    }

    @CiSmoke
    @Test fun compressedAudioFeedsRecognitionBeforeEndOfFile() {
        val file = File(context.cacheDir, "incremental-tone.m4a")
        try {
            encodeAacTone(file, 35)
            var returned = false
            var firstRecognitionMs: Long? = null
            var firstProgressMs: Long? = null
            var decodedMs = 0L
            val emitted = PcmBuilder(35 * Limits.ASR_RATE)
            val pipeline = IncrementalTranscript { audio, startMs ->
                if (firstRecognitionMs == null) {
                    assertFalse("First recognition must run before full decoding returns", returned)
                    firstRecognitionMs = startMs + audio.durationMs
                }
                Transcript(listOf(Word("spk_1", 0, 100, "word")))
            }
            val audio = audioDecoder(context).decode(Uri.fromFile(file), onSamples = { samples, count ->
                emitted.append(samples, count)
                pipeline.accept(samples, count) { _, _ -> if (firstProgressMs == null) firstProgressMs = decodedMs }
            }) { done, _ -> decodedMs = done }
            returned = true
            pipeline.finish()
            assertEquals(28_000L, firstRecognitionMs)
            assertNotNull(firstProgressMs)
            assertTrue(firstProgressMs!! < audio.durationMs)
            assertArrayEquals(audio.samples, emitted.build(), 0f)
            assertTrue(kotlin.math.abs(audio.durationMs - 35_000) <= 100)
        } finally { file.delete() }
    }

    /** The microphone format: 48 kHz AAC, whose 1024-sample frames last a fractional 21333.3 µs. */
    private fun encodeAacTone(file: File, seconds: Int = 3) {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 96000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo(); val total = 48000 * seconds
            var cursor = 0; var queuedEos = false; var eos = false; var track = -1
            while (!eos) {
                val input = if (queuedEos) -1 else codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val buffer = codec.getInputBuffer(input)!!.apply { clear(); order(ByteOrder.LITTLE_ENDIAN) }
                    val n = minOf(buffer.remaining() / 2, total - cursor)
                    // Offset from zero so that silence can only come from misplaced decoder output.
                    repeat(n) { buffer.putShort(((.4 + .3 * sin(2 * PI * 440 * (cursor + it) / 48000)) * 32767).toInt().toShort()) }
                    codec.queueInputBuffer(input, 0, n * 2, cursor * 1_000_000L / 48000, if (n == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    cursor += n; queuedEos = n == 0
                }
                val output = codec.dequeueOutputBuffer(info, 10_000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start() }
                else if (output >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, codec.getOutputBuffer(output)!!, info)
                    eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(output, false)
                }
            }
            codec.stop(); muxer.stop()
        } finally { codec.release(); muxer.release() }
    }

    @CiSmoke
    @Test fun compressedFramesStayContiguousAtTheRecordingRate() {
        val file = File(context.cacheDir, "tone-48k.m4a")
        try {
            encodeAacTone(file)
            val samples = audioDecoder(context).decode(Uri.fromFile(file)).samples
            assertTrue("Decoded ${samples.size} samples", samples.size > Limits.ASR_RATE * 2)
            // Codec timestamps are whole microseconds. Placing frames by a truncated time leaves single silent samples.
            val holes = (4096 until samples.size - 4096).filter { samples[it] == 0f && abs(samples[it - 1]) > .05f && abs(samples[it + 1]) > .05f }
            assertTrue("${holes.size} silent samples inside a continuous tone, first at ${holes.take(4)}", holes.isEmpty())
        } finally { file.delete() }
    }

    @CiSmoke
    @Test fun importsRealItalianAudioAndPreservesItsDuration() {
        val file = fixture()
        try {
            val audio = audioDecoder(context).decode(Uri.fromFile(file))
            assertEquals(16000, audio.sampleRate)
            assertTrue(audio.durationMs in 15000..16000)
            assertTrue(audio.samples.any { kotlin.math.abs(it) > .01f })
        } finally { file.delete() }
    }

    @NeedsModels
    @Test fun speechDetectorFindsOrderedSpansInsideTheRecording() {
        installModelsIfAsked(context, ModelPart.SPEECH)
        assumeTrue("Install the speech detector first", ModelCatalog.VAD.ready(context.filesDir))
        val file = fixture()
        try {
            val speech = audioDecoder(context).decode(Uri.fromFile(file))
            // The same recording at the microphone's rate, so spans must come back on that clock.
            val upsampled = PcmAudio(FloatArray(speech.samples.size * 3) { speech.samples[it / 3] }, speech.sampleRate * 3)
            SileroDetector(ModelCatalog.VAD.path(context.filesDir, ModelCatalog.sileroVad.name)).use { detector ->
                for (audio in listOf(speech, upsampled)) {
                    val spans = ArrayList<Span>()
                    val paddedTailMs = detector.detect(audio) { spans += it }
                    assertTrue("${audio.sampleRate} Hz: $spans", spans.isNotEmpty())
                    assertTrue(spans.all { it.start >= 0 && it.end <= audio.samples.size && it.start < it.end })
                    assertTrue(spans.zipWithNext().all { (a, b) -> a.end <= b.start })
                    assertTrue("Most of this recording is speech", spans.sumOf { it.length.toLong() } * 2 > audio.samples.size)
                    assertTrue(paddedTailMs in 0..32)
                }
                val silence = ArrayList<Span>()
                detector.detect(PcmAudio(FloatArray(48000), 48000)) { silence += it }
                assertTrue("Silence has no speech: $silence", silence.isEmpty())
            }
        } finally { file.delete() }
    }

    /**
     * D26.1 on the shared vector `dc-quiet-jfk-v1` (fixtures/README.md): quiet speech under a DC offset of -2060 LSB,
     * the regime of a real failing microphone. The vector is its control file less exactly 2060 LSB, so the control is
     * rebuilt here by adding the offset back. With the high-passed input the detector finds the same speech in both
     * (DC invariance); without it, the offset changes what it finds. Android's resampler and sherpa threshold (0.30 on
     * Silero v6.3) differ from the GNOME and Mac SpeechGate, so neither their exact segments nor iOS's "none without
     * the filter" apply here.
     */
    @NeedsModels
    @Test fun aDcOffsetNoLongerChangesWhatTheDetectorFinds() {
        installModelsIfAsked(context, ModelPart.SPEECH)
        assumeTrue("Install the speech detector first", ModelCatalog.VAD.ready(context.filesDir))
        val file = fixture(DC_VECTOR)
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            assertEquals(DC_VECTOR_SHA256, digest.joinToString("") { "%02x".format(it) })
            val vector = audioDecoder(context).decode(Uri.fromFile(file))
            val offset = DC_OFFSET_LSB / PCM16_SCALE
            val control = PcmAudio(FloatArray(vector.samples.size) { vector.samples[it] + offset }, vector.sampleRate)
            val model = ModelCatalog.VAD.path(context.filesDir, ModelCatalog.sileroVad.name)
            fun spans(audio: PcmAudio, filter: SileroInputFilter?): List<Span> = SileroDetector(model, filter).use {
                ArrayList<Span>().also { found -> it.detect(audio) { found += it } }
            }
            val filtered = spans(vector, SileroInputFilter())
            val filteredControl = spans(control, SileroInputFilter())
            val raw = spans(vector, filter = null)
            val rawControl = spans(control, filter = null)
            val report = "filtered $filtered, control $filteredControl; raw $raw, control $rawControl"
            // Compare the speech each input covers, not span by span. The filtered inputs differ only by the filter's
            // start-up step and float rounding, but this clip is very quiet, so a boundary where the probability
            // hovers at the threshold can move, and a pause right at the 0.5 s minimum silence can split in one input
            // and not the other: the v6.3 Models run (D-1226) split a 0.49 s pause in the control only, 0.65 s of
            // difference in all, while without the filter the offset changes 21.4 s of the 37.8 s clip.
            val tolerance = DC_TOLERANCE_SECONDS * vector.sampleRate
            fun edges(spans: List<Span>, which: Int) =
                spans.flatMap { listOf(Triple(it.start, 1, which), Triple(it.end, -1, which)) }

            /** Samples that exactly one of [a] and [b] covers. */
            fun difference(a: List<Span>, b: List<Span>): Long {
                var inA = 0
                var inB = 0
                var last = 0
                var total = 0L
                for ((at, step, which) in (edges(a, 0) + edges(b, 1)).sortedBy { it.first }) {
                    if ((inA > 0) != (inB > 0)) total += at - last
                    last = at
                    if (which == 0) inA += step else inB += step
                }
                return total
            }
            fun close(a: List<Span>, b: List<Span>) = difference(a, b) <= tolerance
            assertTrue("the high-passed input finds speech: $report", filtered.isNotEmpty())
            assertTrue("the offset no longer changes what is found: $report", close(filtered, filteredControl))
            assertFalse("without the filter the offset changes what is found: $report", close(raw, rawControl))
        } finally { file.delete() }
    }

    @Manual // needs the models and the local YouTube clip
    @Test fun streamingDiarizationPreservesAnAbsentSpeakerSlot() {
        val models = InstalledModels(context.filesDir)
        assumeTrue("Install the speaker model", models.ready(ModelCatalog.DIARIZATION))
        val first = audioDecoder(context).decode(Uri.fromFile(fixture("fleurs-it-short.wav")))
        val second = audioDecoder(context).decode(Uri.fromFile(youtubeFixture()))
        val combined = first.samples + FloatArray(16000) + second.samples
        NativeBudget.acquire()
        try {
            SortformerStream(models.path(ModelCatalog.DIARIZATION)).use { diarizer ->
                val initialChunk = PcmAudio(combined.copyOfRange(0, 28 * 16000), 16000)
                val initial = diarizer.process(initialChunk, 0, overlapping = true)
                fun dominant(turns: List<SpeakerTurn>, start: Long, end: Long) = turns.groupBy { it.speaker }
                    .maxByOrNull { (_, runs) -> runs.sumOf { maxOf(0, minOf(end, it.endMs) - maxOf(start, it.startMs)) } }!!.key
                val firstSlot = dominant(initial, 1000, first.durationMs - 1000)
                val secondSlot = dominant(initial, first.durationMs + 2000, 27000)
                assertNotEquals(firstSlot, secondSlot)
                val continuedChunk = PcmAudio(combined.copyOfRange(26 * 16000, combined.size), 16000)
                val continued = diarizer.process(continuedChunk, 26000, overlapping = true)
                assertEquals("The sole speaker in a later chunk must keep its slot", secondSlot, dominant(continued, 1000, 18000))
                val returned = diarizer.process(first, 52000, overlapping = true)
                assertEquals("A returning voice must keep its original slot", firstSlot, dominant(returned, 1000, first.durationMs - 1000))
            }
        } finally { NativeBudget.release() }
    }

    @CiSmoke
    @Test fun opusEncodingRunsInTheDecodePassAndTrimsLookahead() {
        for (name in listOf("fleurs-it-short.m4a", "fleurs-it-short.wav", "fleurs-it-short.flac")) {
            val file = fixture(name)
            val opus = File(context.cacheDir, "same-pass.opus")
            try {
                val duration = StreamingOpusEncoder(opus).use { encoder ->
                    audioDecoder(context).stream(Uri.fromFile(file), encoder::accept).also { encoder.finish() }
                }
                val info = OggOpus.scan(opus)
                assertTrue(info.validFraming)
                assertEquals(duration, info.durationMs)
                val decoded = audioDecoder(context).decode(Uri.fromFile(opus))
                assertEquals(duration, decoded.durationMs)
            } finally { file.delete(); opus.delete() }
        }
    }


    @CiSmoke
    @Test fun nativeFlacResumeReachesTheSameEnd() {
        val file = fixture("fleurs-it-short.flac")
        try {
            val duration = audioDecoder(context).stream(Uri.fromFile(file), { _, _ -> })
            val resumedDuration = audioDecoder(context).stream(Uri.fromFile(file), { _, _ -> }, startSample = 8 * 16000)
            assertEquals(duration, resumedDuration)
        } finally { file.delete() }
    }

    @CiSmoke
    @Test fun nativeFlacWithMissingMiddleFramesCannotFinishEncoding() {
        val file = fixture("fleurs-it-short.flac")
        val opus = File(context.cacheDir, "incomplete-flac.opus")
        try {
            val bytes = file.readBytes()
            // Drop an interior frame. Valid first/final frames still pass the bounded structure check;
            // the decoder must detect missing PCM, rather than silently seal a shorter document.
            val frames = (8286 until bytes.size - 1).filter {
                bytes[it].toInt() and 255 == 255 && bytes[it + 1].toInt() and 254 == 248
            }
            assertTrue(frames.size > 3)
            file.writeBytes(bytes.copyOfRange(0, frames[1]) + bytes.copyOfRange(frames[2], bytes.size))
            assertNotNull(FlacStructure.validated(file))
            var failed = false
            try {
                StreamingOpusEncoder(opus).use { encoder ->
                    audioDecoder(context).stream(Uri.fromFile(file), encoder::accept)
                    encoder.finish()
                }
            } catch (_: UserFacingException) {
                failed = true
            }
            assertTrue("Missing FLAC frames must fail before encoder.finish", failed)
            assertTrue("The source must remain available after failure", file.isFile)
        } finally { file.delete(); opus.delete() }
    }

    /** Encodes the fixture once straight through and once with a checkpoint, a process death and a resume. */
    private fun encodeAcrossACheckpoint(check: (split: Int, original: File, resumed: File) -> Unit) {
        val file = fixture("fleurs-it-short.m4a")
        val original = File(context.cacheDir, "opus-uninterrupted.opus")
        val resumed = File(context.cacheDir, "opus-resumed.opus")
        try {
            val samples = audioDecoder(context).decode(Uri.fromFile(file)).samples
            StreamingOpusEncoder(original).use { it.accept(samples, samples.size); it.finish() }
            val split = 7 * 16000 + 177
            val state = StreamingOpusEncoder(resumed).use { it.accept(samples.copyOfRange(0, split), split); it.checkpoint() }
            // Mimic work written after the latest commit, then a process death.
            resumed.appendBytes(ByteArray(313))
            StreamingOpusEncoder(resumed, JSONObject(state.toString())).use {
                it.accept(samples.copyOfRange(split, samples.size), samples.size - split); it.finish()
            }
            check(split, original, resumed)
        } finally { file.delete(); original.delete(); resumed.delete() }
    }

    // libopus encoder state is not checkpointed (docs/native-runtime.md): the resumed encoder is primed
    // with the last two frames only, so its later packets need not match an uninterrupted encode.
    @Ignore("libopus state is not checkpointed, so packets after a resume can differ; see docs/native-runtime.md")
    @Test
    fun opusCheckpointContinuesIdenticalPacketsAfterClosingTheEncoder() = encodeAcrossACheckpoint { _, original, resumed ->
        assertEquals(OggOpus.scan(original).digest(), OggOpus.scan(resumed).digest())
        assertEquals(OggOpus.scan(original).durationMs, OggOpus.scan(resumed).durationMs)
        assertArrayEquals(
            audioDecoder(context).decode(Uri.fromFile(original)).samples,
            audioDecoder(context).decode(Uri.fromFile(resumed)).samples,
            0f,
        )
    }

    /** What a resume does guarantee: the packets before the checkpoint, the clock, and the same audio. */
    @CiSmoke
    @Test
    fun opusCheckpointContinuesTheSameStreamAfterClosingTheEncoder() = encodeAcrossACheckpoint { split, original, resumed ->
        val whole = OggOpus.read(original.readBytes())
        val continued = OggOpus.read(resumed.readBytes())
        assertTrue(continued.validFraming)
        assertArrayEquals(whole.head, continued.head)
        assertEquals(whole.audio.size, continued.audio.size)
        assertEquals(whole.finalGranule, continued.finalGranule)
        assertEquals(whole.durationMs, continued.durationMs)
        val encoded = split / 320
        for (i in 0 until encoded) {
            assertArrayEquals("packet $i precedes the checkpoint", whole.audio[i], continued.audio[i])
        }
        val firstDifference = whole.audio.indices.firstOrNull { !whole.audio[it].contentEquals(continued.audio[it]) }
        val expected = audioDecoder(context).decode(Uri.fromFile(original)).samples
        val found = audioDecoder(context).decode(Uri.fromFile(resumed)).samples
        assertEquals(expected.size, found.size)
        val error = expected.indices.sumOf { j -> val d = expected[j] - found[j]; d.toDouble() * d } / expected.size
        val signal = expected.sumOf { it.toDouble() * it } / expected.size
        val report = "opus resume: ${whole.audio.size} packets, first difference at $firstDifference " +
            "(checkpoint after $encoded), error=$error signal=$signal\n"
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", report) })
        assertTrue("resumed audio departs from the uninterrupted encode: $report", error < signal * .01)
    }

    @CiSmoke
    @Test fun seekingToCheckpointKeepsTheDecodedClockAndSuffix() {
        for (name in listOf("fleurs-it-short.wav", "fleurs-it-short.m4a", "fleurs-it-short.opus")) {
            val file = fixture(name)
            try {
                val all = audioDecoder(context).decode(Uri.fromFile(file)).samples
                val split = 7 * 16000 + 177
                val suffix = PcmBuilder(all.size - split)
                val duration = audioDecoder(context).stream(Uri.fromFile(file), suffix::append, split.toLong())
                assertEquals("$name", all.size * 1000L / 16000, duration)
                val expected = all.copyOfRange(split, all.size)
                val found = suffix.build()
                assertEquals(expected.size, found.size)
                val errors = (-4..4).associateWith { shift ->
                    (10 until expected.size - 10).sumOf { j -> val d = expected[j] - found[j + shift]; d.toDouble() * d } / (expected.size - 20)
                }
                val signal = expected.sumOf { it.toDouble() * it } / expected.size
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$name suffix error=$errors signal=$signal\n") })
                if (name.endsWith("wav")) assertArrayEquals(expected, found, 0f)
                else assertTrue("$name seek preserves waveform and sample alignment: $errors", errors.getValue(0) < signal * .001)
            } finally { file.delete() }
        }
    }

    @Manual // needs the models and the local YouTube clip
    @Test fun diarizationCheckpointRestoresTheSameSpeakerSlotsAndTurns() {
        val models = InstalledModels(context.filesDir)
        assumeTrue(models.ready(ModelCatalog.DIARIZATION))
        val first = audioDecoder(context).decode(Uri.fromFile(fixture("fleurs-it-short.wav")))
        val second = audioDecoder(context).decode(Uri.fromFile(youtubeFixture()))
        val all = first.samples + FloatArray(16000) + second.samples
        NativeBudget.acquire()
        try {
            lateinit var saved: JSONObject
            lateinit var expected: List<SpeakerTurn>
            lateinit var history: List<SpeakerTurn>
            val nextChunk = PcmAudio(all.copyOfRange(26 * 16000, all.size), 16000)
            SortformerStream(models.path(ModelCatalog.DIARIZATION)).use {
                it.process(PcmAudio(all.copyOfRange(0, 28 * 16000), 16000), 0, overlapping = true)
                saved = JSONObject(CheckpointState.json(it.checkpoint()).toString())
                expected = it.process(nextChunk, 26000, overlapping = true)
                history = it.turns
            }
            SortformerStream(models.path(ModelCatalog.DIARIZATION), CheckpointState.diarizer(saved)).use {
                assertEquals(expected, it.process(nextChunk, 26000, overlapping = true))
                assertEquals(history, it.turns)
            }
        } finally { NativeBudget.release() }
    }

    @CiSmoke
    @Test fun streamingDecodeAndDiskEncodingKeepTheAudioClock() {
        val file = fixture("fleurs-it-short.m4a")
        val pcm = File.createTempFile("stream-test", ".pcm", context.cacheDir)
        val opus = File(context.cacheDir, "stream-test.opus")
        try {
            val expected = audioDecoder(context).decode(Uri.fromFile(file))
            PcmFile(pcm).use { audio ->
                val duration = audioDecoder(context).stream(Uri.fromFile(file), audio::append)
                assertEquals(expected.durationMs, duration)
                assertEquals(expected.samples.size, audio.sampleCount)
                var offset = 0
                while (offset < audio.sampleCount) {
                    val n = minOf(16000, audio.sampleCount - offset)
                    assertArrayEquals(expected.samples.copyOfRange(offset, offset + n), audio.read(offset, n), 0f)
                    offset += n
                }
                encodeOpus(audio, opus)
                assertTrue(kotlin.math.abs(audioDecoder(context).decode(Uri.fromFile(opus)).durationMs - duration) <= 1)
            }
            assertFalse(pcm.exists())
        } finally { file.delete(); pcm.delete(); opus.delete() }
    }

    /** The 0.2 encoder over a PCM file, a second at a time. */
    private fun encodeOpus(audio: PcmFile, opus: File) = StreamingOpusEncoder(opus).use { encoder ->
        var at = 0
        while (at < audio.sampleCount) {
            val n = minOf(Limits.ASR_RATE, audio.sampleCount - at)
            encoder.accept(audio.read(at, n), n)
            at += n
        }
        encoder.finish()
    }

    @Manual // needs the models and the local YouTube clip
    @Test fun incrementalParakeetPublishesWordsBeforeAudioImportCompletes() {
        val models = InstalledModels(context.filesDir)
        assumeTrue("Install Parakeet before running native inference", models.ready(ModelCatalog.PARAKEET))
        val file = youtubeFixture()
        try {
            var imported = false
            var sawEarlyWords = false
            var progressCount = 0
            val detector = InstalledModels(context.filesDir).detector()
            NativeBudget.holding {
                IncrementalRecognizer(models.parakeet(), detector) { progress ->
                    progressCount++
                    if (!imported && progress.words.isNotEmpty()) sawEarlyWords = true
                }.use { recognition ->
                    recognition.totalMs = 30_000
                    val audio = audioDecoder(context).decode(Uri.fromFile(file), onSamples = recognition::accept)
                    imported = true
                    val transcript = recognition.finish(audio.durationMs)
                    assertTrue("Draft words must appear before AudioDecoder returns", sawEarlyWords)
                    assertTrue(progressCount >= 2)
                    assertTrue(transcript.words.size >= 10)
                    assertTrue(transcript.words.all { it.startMs >= 0 && it.endMs >= it.startMs && it.endMs <= audio.durationMs })
                    assertTrue("Final chunk must be recognized", transcript.words.any { it.startMs >= 28_000 })
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("stream", "Incremental: ${transcript.words.size} words, $progressCount updates, early words=$sawEarlyWords\n")
                    })
                }
            }
        } finally { file.delete() }
    }

    @NeedsModels
    @Test fun nativeParakeetProducesTimedItalianWords() {
        val arguments = InstrumentationRegistry.getArguments()
        val models = InstalledModels(context.filesDir)
        installModelsIfAsked(context, ModelPart.SPEECH)
        assumeTrue("Download Parakeet in the app before running native inference test", models.ready(ModelCatalog.PARAKEET))
        val detector = InstalledModels(context.filesDir).detector()
        val sample = arguments.getString("audioSample")
        val youtube = sample == "youtube" || sample == "youtube-long"
        val file = fixture(when (sample) {
            "youtube-long" -> "youtube-long.wav"
            "youtube" -> "youtube-smoke.wav"
            else -> "fleurs-it-short.wav"
        })
        try {
            val audio = audioDecoder(context).decode(Uri.fromFile(file))
            if (sample == "youtube-long") assertEquals(180000L, audio.durationMs)
            val began = System.nanoTime()
            val steps = ArrayList<Parakeet.Progress>()
            val transcript = Parakeet.transcribe(audio, models.parakeet(), detector) { steps += it }
            val elapsedMs = (System.nanoTime() - began) / 1_000_000
            // Pieces are decoded one after another: the position only moves forward and ends at the recording's end.
            assertTrue(steps.zipWithNext().all { (a, b) -> b.doneMs >= a.doneMs && b.elapsedMs >= a.elapsedMs })
            assertEquals(audio.durationMs, steps.last().doneMs)
            assertEquals("Final filtered words must be visible before packaging", transcript.words, steps.last().words)
            assertTrue("Words should exist while part of the recording is still to be decoded",
                steps.any { it.words.isNotEmpty() && it.doneMs in 1 until audio.durationMs } || audio.durationMs < 20_000)
            val peakRssKiB = File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("VmHWM:") }?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
            val text = transcript.words.joinToString(" ") { it.text }
            File(context.filesDir, "device-smoke.${ModelCatalog.PARAKEET_PRECISION}.words.json").writeText(transcript.json())
            val metrics = JSONObject()
                .put("audioDurationMs", audio.durationMs).put("inferenceMs", elapsedMs)
                .put("precision", ModelCatalog.PARAKEET_PRECISION).put("peakRssKiB", peakRssKiB)
                .put("audioSample", when (sample) {
                    "youtube-long" -> "YouTube UmZwQf5TV3c, 28–208 seconds"
                    "youtube" -> "YouTube UmZwQf5TV3c, 28–58 seconds"
                    else -> "FLEURS Italian dev"
                })
                .put("text", text).toString(2)
            File(context.filesDir, "device-smoke.${ModelCatalog.PARAKEET_PRECISION}.metrics.json").writeText(metrics)
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$metrics\n") })
            assertTrue("Recognized: $text", transcript.words.size >= 10)
            if (!youtube) assertTrue("Recognized: $text", text.contains("settentrionale", ignoreCase = true))
            assertTrue(transcript.words.all { it.startMs >= 0 && it.endMs >= it.startMs })
            assertTrue(transcript.words.all { it.startMs <= audio.durationMs + 500 })
            if (sample == "youtube-long") assertTrue("Long sample should reach its final 30 seconds",
                transcript.words.any { it.startMs >= 150000 })
        } finally { file.delete() }
    }
}

private const val YOUTUBE_SMOKE = "youtube-smoke.wav"

/** The shared D26.1 vector (coordination ux-draft/dc), committed as fixtures/audio/dc-quiet-jfk-v1.wav. */
private const val DC_VECTOR = "dc-quiet-jfk-v1.wav"
private const val DC_VECTOR_SHA256 = "071f051241d394587c85463272e9414f133ee18c4bb835d1382b662e4154efda"

/** The vector's offset: the control file is the vector plus exactly this much (`y = ((x + 64) >> 7) - 2060`). */
private const val DC_OFFSET_LSB = 2060f
private const val PCM16_SCALE = 32768f
private const val DC_TOLERANCE_SECONDS = 2
