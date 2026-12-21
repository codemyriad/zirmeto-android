package io.codemyriad.zirmeto.qualification

import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.core.models.WhistleCpu
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/**
 * Pure-Kotlin reporting, validation, and WAV-decoding logic for the comparable Cohere Transcribe 2 Nano handset
 * benchmark (`CohereInferenceDeviceTest#comparableInference`, D-1684).
 *
 * Kept free of Android framework dependencies so JVM unit tests (`:app:testDebugUnitTest`) verify the exact same
 * median, throughput, stability, and JSON serialization logic that runs on physical handsets. R8 strips unused
 * qualification helpers from minified release builds.
 */
object CohereComparableBenchmark {
    const val BENCHMARK_ID = "cohere-comparable-v1"
    const val REPORT_MARKER = "cohere-comparable"
    const val SAMPLE_RATE_HZ = 16_000
    const val DEFAULT_THREADS = 4
    const val MAX_THREADS = 8
    const val WARMUP_PASSES = 1
    const val MIN_MEASURED_PASSES = 3
    const val BACKEND_CPU = "cpu"
    const val TRANSCRIBE_COMMIT_PIN = "fcdf11ce393741db1bf7a84c9d3b6d74c6684866"
    const val MODEL_NAME = "cohere-transcribe-2-nano-q4_k_m"
    const val LANGUAGE_AUTO = "auto"
    const val STYLE_VERBATIM = "verbatim"

    private const val RIFF_CHUNK_ID = 0x46464952 // "RIFF"
    private const val WAVE_FORMAT_ID = 0x45564157 // "WAVE"
    private const val FMT_CHUNK_ID = 0x20746d66 // "fmt "
    private const val DATA_CHUNK_ID = 0x61746164 // "data"
    private const val WAV_HEADER_BYTES = 12
    private const val WAV_CHUNK_HEADER_BYTES = 8
    private const val WAV_MIN_FMT_BYTES = 16
    private const val PCM_AUDIO_FORMAT = 1
    private const val MONO_CHANNELS = 1
    private const val PCM16_BITS_PER_SAMPLE = 16
    private const val UINT16_MASK = 0xFFFF
    private const val PCM16_SCALE = 32_768f
    private const val US_PER_MS = 1_000.0
    private const val MS_PER_SEC = 1_000.0
    private const val TEN_MINUTES_SEC = 600.0
    private const val ROUND_SCALE = 1_000.0

    data class Fixture(
        val name: String,
        val assetPath: String,
    )

    val FIXTURES: List<Fixture> = listOf(
        Fixture(name = "samples/fleurs-en.wav", assetPath = "cohere-comparable/fleurs-en.wav"),
        Fixture(name = "samples/jfk.wav", assetPath = "cohere-comparable/jfk.wav"),
    )

    data class Environment(
        val device: String,
        val manufacturer: String,
        val brand: String,
        val hardware: String,
        val socModel: String,
        val abi: String,
        val api: Int,
        val physicalCores: Int,
        val cpuPath: String,
        val backend: String,
        val runtimeVersion: String,
        val runtimeCommit: String,
        val modelFile: String,
        val modelRevision: String,
        val requestedThreads: Int,
        val actualThreads: Int,
    )

    data class LoadMeasurement(
        val loadUs: Long,
        val loadCpuMs: Long,
        val thermalStatusBefore: Int,
        val thermalStatusAfter: Int,
    )

    data class PassMeasurement(
        val pass: Int,
        val wallUs: Long,
        val cpuMs: Long,
        val thermalStatus: Int,
        val wordCount: Int,
    )

    data class ClipMeasurement(
        val name: String,
        val samples: Int,
        val warmup: PassMeasurement,
        val measuredPasses: List<PassMeasurement>,
        val wordCount: Int,
        val stableAcrossPasses: Boolean,
    )

    /** Snapshot of one decode's full transcript, words, and timestamps for in-memory stability checks. Never logged. */
    class WordSnapshot(
        val fullText: String?,
        val texts: Array<String>,
        val startsMs: LongArray,
        val endsMs: LongArray,
    )

    /**
     * Chooses the thread count: defaults to `min(4, physicalCores)` (at least 1) when [requestedThreads] is null,
     * or validates an explicit caller override in `1..8`.
     */
    fun resolveThreads(requestedThreads: Int?, physicalCores: Int): Int {
        if (requestedThreads != null) {
            require(requestedThreads in 1..MAX_THREADS) {
                "cohereThreads must be in 1..$MAX_THREADS, got $requestedThreads"
            }
            return requestedThreads
        }
        return CohereWords.threads(physicalCores.coerceAtLeast(1))
    }

    /** Maps detected ARM64 hardware capabilities to the CPU kernel path label used in benchmark reports. */
    fun resolveCpuPath(cpu: WhistleCpu, i8mmAvailable: Boolean?): String = when (cpu) {
        WhistleCpu.ARM64_DOTPROD -> if (i8mmAvailable == true) "I8MM" else "ASIMDDP"
        WhistleCpu.ARM64_BASELINE -> "BASELINE_NEON"
        WhistleCpu.OTHER_PROCESS -> "OTHER_PROCESS"
        WhistleCpu.UNKNOWN -> "UNKNOWN"
    }

    /**
     * Decodes a mono 16 kHz 16-bit PCM RIFF/WAVE file into normalized float samples in `[-1, 1)`.
     * Scans RIFF chunks cleanly so `LIST` or metadata chunks before or after `fmt ` are skipped.
     */
    @Suppress("CyclomaticComplexMethod")
    fun decodeMono16kPcm16Wav(bytes: ByteArray): FloatArray {
        require(bytes.size >= WAV_HEADER_BYTES) { "WAV input is too short (${bytes.size} bytes)" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(buf.int == RIFF_CHUNK_ID) { "WAV input missing RIFF header" }
        buf.int // riff chunk size
        require(buf.int == WAVE_FORMAT_ID) { "WAV input missing WAVE header" }

        var formatValidated = false
        var dataOffset = -1
        var dataSize = -1

        while (buf.remaining() >= WAV_CHUNK_HEADER_BYTES) {
            val chunkId = buf.int
            val chunkSize = buf.int
            require(chunkSize >= 0 && chunkSize <= buf.remaining()) {
                "WAV chunk size $chunkSize exceeds remaining ${buf.remaining()} bytes"
            }
            val chunkStart = buf.position()
            when (chunkId) {
                FMT_CHUNK_ID -> {
                    require(chunkSize >= WAV_MIN_FMT_BYTES) { "WAV fmt chunk too short ($chunkSize bytes)" }
                    val audioFormat = buf.short.toInt() and UINT16_MASK
                    val channels = buf.short.toInt() and UINT16_MASK
                    val sampleRate = buf.int
                    buf.int // byte rate
                    buf.short // block align
                    val bitsPerSample = buf.short.toInt() and UINT16_MASK
                    require(
                        audioFormat == PCM_AUDIO_FORMAT &&
                            channels == MONO_CHANNELS &&
                            sampleRate == SAMPLE_RATE_HZ &&
                            bitsPerSample == PCM16_BITS_PER_SAMPLE,
                    ) {
                        "Expected mono 16 kHz 16-bit PCM WAV " +
                            "(got format=$audioFormat, channels=$channels, rate=$sampleRate, bits=$bitsPerSample)"
                    }
                    formatValidated = true
                }
                DATA_CHUNK_ID -> {
                    dataOffset = chunkStart
                    dataSize = chunkSize
                }
            }
            val padded = chunkSize + (chunkSize and 1)
            val nextPosition = chunkStart + padded
            if (nextPosition > buf.limit()) break
            buf.position(nextPosition)
        }

        require(formatValidated) { "WAV input missing fmt chunk" }
        require(dataOffset >= 0 && dataSize > 0 && dataSize % 2 == 0) {
            "WAV input missing non-empty even-sized PCM16 data chunk"
        }
        buf.position(dataOffset)
        return FloatArray(dataSize / 2) { buf.short / PCM16_SCALE }
    }

    /**
     * Verifies that [actual] has non-empty full text and words and matches [expected] in full transcript, word count,
     * UTF-8 word text, start timestamps, and end timestamps without ever logging or embedding transcript text in error
     * messages.
     */
    fun verifyWordStability(expected: WordSnapshot, actual: WordSnapshot, clipName: String, passIndex: Int) {
        check(!expected.fullText.isNullOrBlank()) {
            "$clipName reference full transcript is empty"
        }
        check(!actual.fullText.isNullOrBlank()) {
            "$clipName pass $passIndex produced no full transcript"
        }
        check(actual.fullText == expected.fullText) {
            "$clipName pass $passIndex full transcript changed"
        }
        check(expected.texts.size == expected.startsMs.size && expected.texts.size == expected.endsMs.size) {
            "$clipName reference word arrays have mismatched lengths"
        }
        check(actual.texts.size == actual.startsMs.size && actual.texts.size == actual.endsMs.size) {
            "$clipName pass $passIndex word arrays have mismatched lengths"
        }
        check(actual.texts.isNotEmpty()) { "$clipName pass $passIndex produced no words" }
        check(actual.texts.size == expected.texts.size) {
            "$clipName pass $passIndex word count changed (${actual.texts.size} != ${expected.texts.size})"
        }
        for (i in expected.texts.indices) {
            check(actual.texts[i] == expected.texts[i]) {
                "$clipName pass $passIndex word text changed at index $i"
            }
            check(actual.startsMs[i] == expected.startsMs[i]) {
                "$clipName pass $passIndex word start timestamp changed at index $i " +
                    "(${actual.startsMs[i]} != ${expected.startsMs[i]})"
            }
            check(actual.endsMs[i] == expected.endsMs[i]) {
                "$clipName pass $passIndex word end timestamp changed at index $i " +
                    "(${actual.endsMs[i]} != ${expected.endsMs[i]})"
            }
        }
    }

    fun audioDurationMs(samples: Int): Double {
        require(samples > 0) { "samples must be positive, got $samples" }
        return samples * MS_PER_SEC / SAMPLE_RATE_HZ
    }

    fun median(values: List<Double>): Double {
        require(values.isNotEmpty()) { "median requires at least one value" }
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /** Real-time throughput multiplier: total audio duration divided by the sum of per-clip medians. */
    fun throughputX(totalAudioDurationMs: Double, sumMedianMs: Double): Double {
        require(totalAudioDurationMs > 0.0) { "totalAudioDurationMs must be positive" }
        require(sumMedianMs > 0.0) { "sumMedianMs must be positive" }
        return totalAudioDurationMs / sumMedianMs
    }

    @Suppress("LongMethod")
    fun buildReport(
        environment: Environment,
        loading: LoadMeasurement,
        clips: List<ClipMeasurement>,
    ): JSONObject {
        require(clips.isNotEmpty()) { "At least one clip measurement is required" }
        require(loading.loadUs >= 0L) { "loadUs must be non-negative" }
        val expectedPassCount = clips.first().measuredPasses.size
        require(expectedPassCount >= MIN_MEASURED_PASSES) {
            "Expected at least $MIN_MEASURED_PASSES measured passes per clip, got $expectedPassCount"
        }

        val clipsJson = JSONArray()
        var totalAudioMs = 0.0
        var sumMedianMs = 0.0
        var allStable = true
        var maxThermal = maxOf(loading.thermalStatusBefore, loading.thermalStatusAfter)

        for (clip in clips) {
            require(clip.samples > 0) { "Clip ${clip.name} must have positive sample count" }
            require(clip.wordCount > 0) { "Clip ${clip.name} must have positive word count" }
            require(clip.measuredPasses.size >= MIN_MEASURED_PASSES) {
                "Clip ${clip.name} requires at least $MIN_MEASURED_PASSES measured passes"
            }
            val durationMs = audioDurationMs(clip.samples)
            val wallMsValues = clip.measuredPasses.map { pass ->
                require(pass.wallUs > 0L) { "Clip ${clip.name} pass ${pass.pass} wallUs must be positive" }
                pass.wallUs / US_PER_MS
            }
            val cpuMsValues = clip.measuredPasses.map { it.cpuMs.toDouble() }
            val clipMedianMs = median(wallMsValues)
            val clipMinMs = wallMsValues.min()
            val clipMaxMs = wallMsValues.max()
            val clipMedianCpuMs = median(cpuMsValues)

            totalAudioMs += durationMs
            sumMedianMs += clipMedianMs
            allStable = allStable && clip.stableAcrossPasses
            maxThermal = maxOf(maxThermal, clip.warmup.thermalStatus)

            val passesJson = JSONArray()
            for (pass in clip.measuredPasses) {
                maxThermal = maxOf(maxThermal, pass.thermalStatus)
                passesJson.put(
                    JSONObject()
                        .put("pass", pass.pass)
                        .put("wallMs", round3(pass.wallUs / US_PER_MS))
                        .put("wallUs", pass.wallUs)
                        .put("cpuMs", pass.cpuMs)
                        .put("thermalStatus", pass.thermalStatus)
                        .put("wordCount", pass.wordCount),
                )
            }

            clipsJson.put(
                JSONObject()
                    .put("name", clip.name)
                    .put("samples", clip.samples)
                    .put("sampleRateHz", SAMPLE_RATE_HZ)
                    .put("audioDurationMs", round3(durationMs))
                    .put("audioDurationSec", round3(durationMs / MS_PER_SEC))
                    .put("wordCount", clip.wordCount)
                    .put("warmupMs", round3(clip.warmup.wallUs / US_PER_MS))
                    .put("warmupUs", clip.warmup.wallUs)
                    .put("warmupCpuMs", clip.warmup.cpuMs)
                    .put("medianMs", round3(clipMedianMs))
                    .put("minMs", round3(clipMinMs))
                    .put("maxMs", round3(clipMaxMs))
                    .put("medianCpuMs", round3(clipMedianCpuMs))
                    .put("stableAcrossPasses", clip.stableAcrossPasses)
                    .put("passes", passesJson),
            )
        }

        val throughput = throughputX(totalAudioMs, sumMedianMs)
        val estimatedTenMinuteSec = TEN_MINUTES_SEC / throughput

        return JSONObject()
            .put("benchmark", BENCHMARK_ID)
            .put(
                "hardware",
                JSONObject()
                    .put("device", environment.device)
                    .put("manufacturer", environment.manufacturer)
                    .put("brand", environment.brand)
                    .put("hardware", environment.hardware)
                    .put("socModel", environment.socModel)
                    .put("abi", environment.abi)
                    .put("api", environment.api)
                    .put("physicalCores", environment.physicalCores)
                    .put("cpuPath", environment.cpuPath),
            )
            .put(
                "runtime",
                JSONObject()
                    .put("backend", environment.backend)
                    .put("version", environment.runtimeVersion)
                    .put("commit", environment.runtimeCommit)
                    .put("model", MODEL_NAME)
                    .put("modelFile", environment.modelFile)
                    .put("modelRevision", environment.modelRevision),
            )
            .put(
                "settings",
                JSONObject()
                    .put("language", LANGUAGE_AUTO)
                    .put("style", STYLE_VERBATIM)
                    .put("wordTimestamps", true)
                    .put("requestedThreads", environment.requestedThreads)
                    .put("threads", environment.actualThreads)
                    .put("warmupPasses", WARMUP_PASSES)
                    .put("measuredPasses", expectedPassCount),
            )
            .put(
                "loading",
                JSONObject()
                    .put("loadMs", round3(loading.loadUs / US_PER_MS))
                    .put("loadUs", loading.loadUs)
                    .put("loadCpuMs", loading.loadCpuMs)
                    .put("thermalStatusBefore", loading.thermalStatusBefore)
                    .put("thermalStatusAfter", loading.thermalStatusAfter),
            )
            .put("clips", clipsJson)
            .put(
                "summary",
                JSONObject()
                    .put("totalAudioDurationMs", round3(totalAudioMs))
                    .put("totalAudioDurationSec", round3(totalAudioMs / MS_PER_SEC))
                    .put("sumMedianMs", round3(sumMedianMs))
                    .put("throughputX", round3(throughput))
                    .put("estimatedTenMinuteSec", round3(estimatedTenMinuteSec))
                    .put("allClipsStable", allStable)
                    .put("maxThermalStatus", maxThermal),
            )
    }

    fun formatStream(report: JSONObject): String =
        "\nZIRMETO_HANDSET_QUAL_BEGIN:$REPORT_MARKER\n$report\nZIRMETO_HANDSET_QUAL_END:$REPORT_MARKER\n"

    private fun round3(value: Double): Double = (value * ROUND_SCALE).roundToLong() / ROUND_SCALE
}
