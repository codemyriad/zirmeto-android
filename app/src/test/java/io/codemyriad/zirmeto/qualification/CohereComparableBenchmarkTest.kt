package io.codemyriad.zirmeto.qualification

import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.WhistleCpu
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Deterministic offline JVM unit tests for [CohereComparableBenchmark] (D-1684):
 * verifies thread selection, CPU path labels, WAV decoding, word-stability checks without transcript logging,
 * median/throughput arithmetic, and machine-readable JSON serialization.
 */
class CohereComparableBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun resolvesThreadsAndCpuPath() {
        assertEquals(4, CohereComparableBenchmark.resolveThreads(requestedThreads = null, physicalCores = 8))
        assertEquals(4, CohereComparableBenchmark.resolveThreads(requestedThreads = null, physicalCores = 4))
        assertEquals(2, CohereComparableBenchmark.resolveThreads(requestedThreads = null, physicalCores = 2))
        assertEquals(1, CohereComparableBenchmark.resolveThreads(requestedThreads = null, physicalCores = 0))
        assertEquals(6, CohereComparableBenchmark.resolveThreads(requestedThreads = 6, physicalCores = 8))

        assertThrows(IllegalArgumentException::class.java) {
            CohereComparableBenchmark.resolveThreads(requestedThreads = 0, physicalCores = 8)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CohereComparableBenchmark.resolveThreads(requestedThreads = 9, physicalCores = 8)
        }

        assertEquals(
            "I8MM",
            CohereComparableBenchmark.resolveCpuPath(WhistleCpu.ARM64_DOTPROD, i8mmAvailable = true),
        )
        assertEquals(
            "ASIMDDP",
            CohereComparableBenchmark.resolveCpuPath(WhistleCpu.ARM64_DOTPROD, i8mmAvailable = false),
        )
        assertEquals(
            "ASIMDDP",
            CohereComparableBenchmark.resolveCpuPath(WhistleCpu.ARM64_DOTPROD, i8mmAvailable = null),
        )
        assertEquals(
            "BASELINE_NEON",
            CohereComparableBenchmark.resolveCpuPath(WhistleCpu.ARM64_BASELINE, i8mmAvailable = false),
        )
        assertEquals(
            "OTHER_PROCESS",
            CohereComparableBenchmark.resolveCpuPath(WhistleCpu.OTHER_PROCESS, i8mmAvailable = null),
        )
        assertEquals(
            "UNKNOWN",
            CohereComparableBenchmark.resolveCpuPath(WhistleCpu.UNKNOWN, i8mmAvailable = null),
        )
    }

    @Test
    fun computesMedianAudioDurationAndThroughput() {
        assertEquals(1_200.0, CohereComparableBenchmark.median(listOf(1_300.0, 1_100.0, 1_200.0)), 1e-6)
        assertEquals(1_250.0, CohereComparableBenchmark.median(listOf(1_400.0, 1_100.0, 1_200.0, 1_300.0)), 1e-6)
        assertEquals(10_560.0, CohereComparableBenchmark.audioDurationMs(168_960), 1e-6)
        assertEquals(11_000.0, CohereComparableBenchmark.audioDurationMs(176_000), 1e-6)

        // 21.56 s total audio divided by (1.00 s + 1.156 s) = 10.0x real-time
        val throughput = CohereComparableBenchmark.throughputX(
            totalAudioDurationMs = 10_560.0 + 11_000.0,
            sumMedianMs = 1_000.0 + 1_156.0,
        )
        assertEquals(10.0, throughput, 1e-6)
    }

    @Test
    fun verifiesWordStabilityWithoutLoggingTranscriptText() {
        val secret = "SUPER_SECRET_SPOKEN_TOKEN"
        val referenceFullText = "$secret, world!"
        val reference = CohereComparableBenchmark.WordSnapshot(
            fullText = referenceFullText,
            texts = arrayOf(secret, "world"),
            startsMs = longArrayOf(100L, 420L),
            endsMs = longArrayOf(380L, 710L),
        )
        val identical = CohereComparableBenchmark.WordSnapshot(
            fullText = referenceFullText,
            texts = arrayOf(secret, "world"),
            startsMs = longArrayOf(100L, 420L),
            endsMs = longArrayOf(380L, 710L),
        )
        CohereComparableBenchmark.verifyWordStability(reference, identical, "samples/fleurs-en.wav", passIndex = 1)

        val changedText = CohereComparableBenchmark.WordSnapshot(
            fullText = referenceFullText,
            texts = arrayOf("DIFFERENT_SECRET_TOKEN", "world"),
            startsMs = longArrayOf(100L, 420L),
            endsMs = longArrayOf(380L, 710L),
        )
        val textError = assertThrows(IllegalStateException::class.java) {
            CohereComparableBenchmark.verifyWordStability(
                expected = reference,
                actual = changedText,
                clipName = "samples/fleurs-en.wav",
                passIndex = 2,
            )
        }
        assertFalse(textError.message.orEmpty().contains(secret))
        assertFalse(textError.message.orEmpty().contains("DIFFERENT_SECRET_TOKEN"))

        val shiftedTime = CohereComparableBenchmark.WordSnapshot(
            fullText = referenceFullText,
            texts = arrayOf(secret, "world"),
            startsMs = longArrayOf(100L, 430L),
            endsMs = longArrayOf(380L, 710L),
        )
        val timeError = assertThrows(IllegalStateException::class.java) {
            CohereComparableBenchmark.verifyWordStability(
                expected = reference,
                actual = shiftedTime,
                clipName = "samples/fleurs-en.wav",
                passIndex = 3,
            )
        }
        assertFalse(timeError.message.orEmpty().contains(secret))
    }

    @Test
    fun rejectsFullTextDriftEvenWhenTimedWordsMatch() {
        val secret = "SUPER_SECRET_SPOKEN_TOKEN"
        val reference = CohereComparableBenchmark.WordSnapshot(
            fullText = "$secret, world!",
            texts = arrayOf(secret, "world"),
            startsMs = longArrayOf(100L, 420L),
            endsMs = longArrayOf(380L, 710L),
        )
        // Native alignment can omit standalone punctuation, so timed words may match even when the full transcript
        // changed. Stability verification must reject this without leaking transcript contents.
        val driftedFullText = CohereComparableBenchmark.WordSnapshot(
            fullText = "$secret -- world?",
            texts = arrayOf(secret, "world"),
            startsMs = longArrayOf(100L, 420L),
            endsMs = longArrayOf(380L, 710L),
        )
        val fullTextError = assertThrows(IllegalStateException::class.java) {
            CohereComparableBenchmark.verifyWordStability(
                expected = reference,
                actual = driftedFullText,
                clipName = "samples/fleurs-en.wav",
                passIndex = 2,
            )
        }
        assertFalse(fullTextError.message.orEmpty().contains(secret))
        assertFalse(fullTextError.message.orEmpty().contains("world"))

        val missingFullText = CohereComparableBenchmark.WordSnapshot(
            fullText = null,
            texts = arrayOf(secret, "world"),
            startsMs = longArrayOf(100L, 420L),
            endsMs = longArrayOf(380L, 710L),
        )
        val missingFullTextError = assertThrows(IllegalStateException::class.java) {
            CohereComparableBenchmark.verifyWordStability(
                expected = reference,
                actual = missingFullText,
                clipName = "samples/fleurs-en.wav",
                passIndex = 2,
            )
        }
        assertFalse(missingFullTextError.message.orEmpty().contains(secret))
    }

    @Test
    fun decodesMono16kPcm16WavWithOptionalListChunkAndRejectsInvalidFormats() {
        val samples = shortArrayOf(0, 16_384, -16_384, 32_767, -32_768)
        val wavWithList = buildWav(
            sampleRate = 16_000,
            channels = 1,
            bitsPerSample = 16,
            samples = samples,
            withList = true,
        )
        val decoded = CohereComparableBenchmark.decodeMono16kPcm16Wav(wavWithList)
        assertEquals(samples.size, decoded.size)
        assertEquals(0f, decoded[0], 1e-6f)
        assertEquals(0.5f, decoded[1], 1e-6f)
        assertEquals(-0.5f, decoded[2], 1e-6f)
        assertEquals(32_767f / 32_768f, decoded[3], 1e-6f)
        assertEquals(-1f, decoded[4], 1e-6f)

        val stereo = buildWav(
            sampleRate = 16_000,
            channels = 2,
            bitsPerSample = 16,
            samples = shortArrayOf(0, 0),
            withList = false,
        )
        assertThrows(IllegalArgumentException::class.java) {
            CohereComparableBenchmark.decodeMono16kPcm16Wav(stereo)
        }

        val wrongRate = buildWav(
            sampleRate = 48_000,
            channels = 1,
            bitsPerSample = 16,
            samples = shortArrayOf(0),
            withList = false,
        )
        assertThrows(IllegalArgumentException::class.java) {
            CohereComparableBenchmark.decodeMono16kPcm16Wav(wrongRate)
        }

        assertThrows(IllegalArgumentException::class.java) {
            CohereComparableBenchmark.decodeMono16kPcm16Wav(ByteArray(4))
        }
    }

    @Test
    fun buildsComparableReportWithSeparateLoadAndThroughput() {
        val loading = CohereComparableBenchmark.LoadMeasurement(
            loadUs = 148_500L,
            loadCpuMs = 95L,
            thermalStatusBefore = 0,
            thermalStatusAfter = 0,
        )
        val report = CohereComparableBenchmark.buildReport(sampleEnvironment(), loading, sampleClips())

        assertEquals(CohereComparableBenchmark.BENCHMARK_ID, report.getString("benchmark"))
        val hw = report.getJSONObject("hardware")
        assertEquals("Pixel 8", hw.getString("device"))
        assertEquals("I8MM", hw.getString("cpuPath"))
        assertEquals(35, hw.getInt("api"))

        val runtime = report.getJSONObject("runtime")
        assertEquals("cpu", runtime.getString("backend"))
        assertEquals("0.6.0", runtime.getString("version"))
        assertEquals(CohereComparableBenchmark.TRANSCRIBE_COMMIT_PIN, runtime.getString("commit"))
        assertEquals(ModelCatalog.COHERE_NANO_REVISION, runtime.getString("modelRevision"))

        val settings = report.getJSONObject("settings")
        assertEquals("auto", settings.getString("language"))
        assertEquals("verbatim", settings.getString("style"))
        assertTrue(settings.getBoolean("wordTimestamps"))
        assertEquals(4, settings.getInt("threads"))
        assertEquals(1, settings.getInt("warmupPasses"))
        assertEquals(3, settings.getInt("measuredPasses"))

        val loadObj = report.getJSONObject("loading")
        assertEquals(148.5, loadObj.getDouble("loadMs"), 1e-6)
        assertEquals(148_500L, loadObj.getLong("loadUs"))
        assertEquals(95L, loadObj.getLong("loadCpuMs"))

        val clipsJson = report.getJSONArray("clips")
        assertEquals(2, clipsJson.length())
        assertEquals(1_000.0, clipsJson.getJSONObject(0).getDouble("medianMs"), 1e-6)
        assertEquals(10_560.0, clipsJson.getJSONObject(0).getDouble("audioDurationMs"), 1e-6)
        assertEquals(1_156.0, clipsJson.getJSONObject(1).getDouble("medianMs"), 1e-6)
        assertEquals(11_000.0, clipsJson.getJSONObject(1).getDouble("audioDurationMs"), 1e-6)

        val summary = report.getJSONObject("summary")
        assertEquals(21_560.0, summary.getDouble("totalAudioDurationMs"), 1e-6)
        assertEquals(21.56, summary.getDouble("totalAudioDurationSec"), 1e-6)
        assertEquals(2_156.0, summary.getDouble("sumMedianMs"), 1e-6)
        assertEquals(10.0, summary.getDouble("throughputX"), 1e-6)
        assertEquals(60.0, summary.getDouble("estimatedTenMinuteSec"), 1e-6)
        assertTrue(summary.getBoolean("allClipsStable"))
        assertEquals(1, summary.getInt("maxThermalStatus"))
    }

    @Test
    fun persistsReportInStoreAndFormatsStreamMarkers() {
        val loading = CohereComparableBenchmark.LoadMeasurement(148_500L, 95L, 0, 0)
        val report = CohereComparableBenchmark.buildReport(sampleEnvironment(), loading, sampleClips())

        val filesDir = temp.newFolder("files")
        HandsetQualificationAudit.ReportStore.initialize(filesDir)
        HandsetQualificationAudit.ReportStore.append(filesDir, report)
        val stored = JSONArray(HandsetQualificationAudit.ReportStore.file(filesDir).readText(Charsets.UTF_8))
        assertEquals(1, stored.length())
        assertEquals(CohereComparableBenchmark.BENCHMARK_ID, stored.getJSONObject(0).getString("benchmark"))

        val stream = CohereComparableBenchmark.formatStream(report)
        assertTrue(stream.contains("ZIRMETO_HANDSET_QUAL_BEGIN:cohere-comparable"))
        assertTrue(stream.contains("ZIRMETO_HANDSET_QUAL_END:cohere-comparable"))
    }

    @Test
    fun rejectsFewerThanThreeMeasuredPasses() {
        val clip = CohereComparableBenchmark.ClipMeasurement(
            name = "samples/fleurs-en.wav",
            samples = 16_000,
            warmup = pass(0, 500_000L, 1_000L, 0, 5),
            measuredPasses = listOf(
                pass(1, 450_000L, 900L, 0, 5),
                pass(2, 460_000L, 910L, 0, 5),
            ),
            wordCount = 5,
            stableAcrossPasses = true,
        )
        assertThrows(IllegalArgumentException::class.java) {
            CohereComparableBenchmark.buildReport(
                environment = sampleEnvironment(),
                loading = CohereComparableBenchmark.LoadMeasurement(100_000L, 50L, 0, 0),
                clips = listOf(clip),
            )
        }
    }

    private fun sampleClips(): List<CohereComparableBenchmark.ClipMeasurement> = listOf(
        CohereComparableBenchmark.ClipMeasurement(
            name = "samples/fleurs-en.wav",
            samples = 168_960,
            warmup = pass(0, 1_120_000L, 4_200L, 0, 24),
            measuredPasses = listOf(
                pass(1, 1_050_000L, 4_000L, 0, 24),
                pass(2, 1_000_000L, 3_900L, 1, 24),
                pass(3, 980_000L, 3_850L, 0, 24),
            ),
            wordCount = 24,
            stableAcrossPasses = true,
        ),
        CohereComparableBenchmark.ClipMeasurement(
            name = "samples/jfk.wav",
            samples = 176_000,
            warmup = pass(0, 1_200_000L, 4_400L, 0, 22),
            measuredPasses = listOf(
                pass(1, 1_140_000L, 4_300L, 0, 22),
                pass(2, 1_156_000L, 4_320L, 0, 22),
                pass(3, 1_170_000L, 4_350L, 0, 22),
            ),
            wordCount = 22,
            stableAcrossPasses = true,
        ),
    )

    private fun pass(index: Int, wallUs: Long, cpuMs: Long, thermal: Int, words: Int) =
        CohereComparableBenchmark.PassMeasurement(
            pass = index,
            wallUs = wallUs,
            cpuMs = cpuMs,
            thermalStatus = thermal,
            wordCount = words,
        )

    private fun sampleEnvironment() = CohereComparableBenchmark.Environment(
        device = "Pixel 8",
        manufacturer = "Google",
        brand = "google",
        hardware = "shiba",
        socModel = "Tensor G3",
        abi = "arm64-v8a",
        api = 35,
        physicalCores = 9,
        cpuPath = "I8MM",
        backend = CohereComparableBenchmark.BACKEND_CPU,
        runtimeVersion = "0.6.0",
        runtimeCommit = CohereComparableBenchmark.TRANSCRIBE_COMMIT_PIN,
        modelFile = ModelCatalog.COHERE_NANO_FILE,
        modelRevision = ModelCatalog.COHERE_NANO_REVISION,
        requestedThreads = 4,
        actualThreads = 4,
    )

    private fun buildWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        samples: ShortArray,
        withList: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeAscii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        fun writeInt(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun writeShort(v: Int) =
            out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())

        val dataBytes = samples.size * 2
        val listPayload = if (withList) {
            "INFOISFT\u0004\u0000\u0000\u0000Lavf".toByteArray(Charsets.US_ASCII)
        } else {
            ByteArray(0)
        }
        val listChunkBytes = if (withList) 8 + listPayload.size else 0
        val riffSize = 4 + (8 + 16) + listChunkBytes + (8 + dataBytes)

        writeAscii("RIFF")
        writeInt(riffSize)
        writeAscii("WAVE")

        writeAscii("fmt ")
        writeInt(16)
        writeShort(1) // PCM
        writeShort(channels)
        writeInt(sampleRate)
        writeInt(sampleRate * channels * (bitsPerSample / 8))
        writeShort(channels * (bitsPerSample / 8))
        writeShort(bitsPerSample)

        if (withList) {
            writeAscii("LIST")
            writeInt(listPayload.size)
            out.write(listPayload)
        }

        writeAscii("data")
        writeInt(dataBytes)
        for (s in samples) writeShort(s.toInt())
        return out.toByteArray()
    }
}
