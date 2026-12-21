package io.codemyriad.zirmeto

import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.engine.asr.WhistleDeviceCapability
import io.codemyriad.zirmeto.engine.cohere.COHERE_REFERENCE_BUILD
import io.codemyriad.zirmeto.engine.cohere.CohereDecoder
import io.codemyriad.zirmeto.engine.cohere.ReferenceNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeSession
import io.codemyriad.zirmeto.engine.cohere.TranscribeWords
import io.codemyriad.zirmeto.engine.cohere.WeightVerification
import io.codemyriad.zirmeto.qualification.CohereComparableBenchmark
import io.codemyriad.zirmeto.qualification.HandsetQualificationAudit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opt-in real-model benchmark. Build with -PcohereBenchmark and select this test explicitly. */
class CohereInferenceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val power = context.getSystemService(PowerManager::class.java)
    private val args = InstrumentationRegistry.getArguments()

    private external fun hasI8mm(): Boolean

    @Test
    fun pairedInference() {
        check(ReferenceNative.available && TranscribeNative.available)
        check(ReferenceNative.version() == TranscribeNative.version())
        val i8mm = hasI8mm()
        check(COHERE_REFERENCE_BUILD != "dotprod" || i8mm) { "benchmark-sdot requires ASIMDDP and I8MM" }
        val path = modelPath()
        val checks = if (args.getString("cohereMeasureChecks").toBoolean()) measureModelChecks(File(path)) else JSONArray()
        val cancellation = JSONObject()
        val threads = args.getString("cohereThreads", "4").toInt().also { require(it in 1..8) }
        val pairs = args.getString("coherePairs", "6").toInt().also { require(it in 2..20 && it % 2 == 0) }
        val short = pcm("cohere-final-v1/italian.wav")
        val long = pcm("fleurs-it-short.wav")
        val cases = listOf(
            Clip(short.copyOf(40_000), false),
            Clip(short, true),
            Clip(long, false),
        )
        val rows = JSONArray()
        ReferenceNative.open(path, threads).use { reference ->
            TranscribeNative.open(path, threads).use { candidate ->
                for (clip in cases) {
                    // Both libraries have their own sessions and the OS file cache is shared.
                    // Exclude warm-up. Reverse the order on alternate pairs to balance drift.
                    val expected = clip.run(reference)
                    clip.run(candidate).checkSame(expected)
                    repeat(pairs) { index ->
                        val first = index % 2 == 0
                        val a = clip.run(if (first) reference else candidate)
                        val b = clip.run(if (first) candidate else reference)
                        a.checkSame(expected)
                        b.checkSame(expected)
                        rows.put(
                            JSONObject()
                                .put("samples", clip.samples.size)
                                .put("verbatim", clip.verbatim)
                                .put("words", expected.words.texts.size)
                                .put("referenceFirst", first)
                                .put("referenceUs", if (first) a.us else b.us)
                                .put("candidateUs", if (first) b.us else a.us)
                                .put("referenceCpuMs", if (first) a.cpuMs else b.cpuMs)
                                .put("candidateCpuMs", if (first) b.cpuMs else a.cpuMs)
                                .put("thermal", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1),
                        )
                    }
                    // Out-of-range JNI calls must discard the result before the next clip.
                    check(candidate.run(clip.samples, clip.samples.size + 1, null, false) != 0)
                    check(candidate.words().texts.isEmpty())
                    check(candidate.fullText() == null)
                }
                if (args.getString("cohereCancel").toBoolean()) {
                    cancellation.put("reference", timeAbort(reference, long))
                    cancellation.put("candidate", timeAbort(candidate, long))
                }
                candidate.abort()
                check(candidate.run(short, short.size, null, false) == CohereWords.STATUS_ABORTED)
                check(candidate.words().texts.isEmpty())
                check(candidate.fullText() == null)
            }
        }
        val report = JSONObject()
            .put("benchmark", "cohere-paired-v1")
            .put("referenceBuild", COHERE_REFERENCE_BUILD)
            .put("i8mmAvailable", i8mm)
            .put("device", Build.MODEL)
            .put("api", Build.VERSION.SDK_INT)
            .put("cpu", WhistleDeviceCapability.cpu().name)
            .put("threads", threads)
            .put("revision", ModelCatalog.COHERE_NANO_REVISION)
            .put("version", TranscribeNative.version())
            .put("modelChecks", checks)
            .put("pairs", rows)
        if (cancellation.length() > 0) report.put("cancellation", cancellation)
        HandsetQualificationAudit.ReportStore.append(context.filesDir, report)
        val stream = "\nZIRMETO_HANDSET_QUAL_BEGIN:cohere\n$report\nZIRMETO_HANDSET_QUAL_END:cohere\n"
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", stream) })
    }

    /**
     * Cross-platform comparable benchmark on the pinned transcribe.cpp public fixtures (`samples/fleurs-en.wav` and
     * `samples/jfk.wav`) using Nano Q4_K_M, auto language, Verbatim, word timestamps, one warm-up per clip, and at
     * least three measured passes (D-1684). Independent of the Pixel TPU prototype.
     */
    @Test
    fun comparableInference() {
        check(TranscribeNative.available) { "libzirmeto_transcribe is not available" }
        val i8mm = if (ReferenceNative.available) hasI8mm() else null
        val cpu = WhistleDeviceCapability.cpu()
        val cpuPath = CohereComparableBenchmark.resolveCpuPath(cpu, i8mm)
        val physicalCores = CohereDecoder.physicalCores()
        val requestedThreadsArg = args.getString("cohereThreads")?.toInt()
        val requestedThreads = requestedThreadsArg ?: CohereComparableBenchmark.DEFAULT_THREADS
        val actualThreads = CohereComparableBenchmark.resolveThreads(requestedThreadsArg, physicalCores)
        val passes = args.getString("coherePasses", CohereComparableBenchmark.MIN_MEASURED_PASSES.toString())
            .toInt()
            .also {
                require(it >= CohereComparableBenchmark.MIN_MEASURED_PASSES) {
                    "coherePasses must be at least ${CohereComparableBenchmark.MIN_MEASURED_PASSES}, got $it"
                }
            }

        val path = modelPath()
        // Decode pinned public WAV fixtures outside the inference timers.
        val clips = CohereComparableBenchmark.FIXTURES.map { fixture ->
            val bytes = instrumentation.context.assets.open(fixture.assetPath).use { it.readBytes() }
            fixture to CohereComparableBenchmark.decodeMono16kPcm16Wav(bytes)
        }

        val thermalBeforeLoad = thermalStatus()
        val loadCpuStart = Process.getElapsedCpuTime()
        val loadStartNs = SystemClock.elapsedRealtimeNanos()
        val session = TranscribeNative.open(path, actualThreads)
        val loadUs = (SystemClock.elapsedRealtimeNanos() - loadStartNs) / 1_000L
        val loadCpuMs = Process.getElapsedCpuTime() - loadCpuStart
        val thermalAfterLoad = thermalStatus()

        val clipMeasurements = session.use { active ->
            clips.map { (fixture, samples) ->
                val clip = Clip(samples, verbatim = true)
                val warmupResult = clip.run(active)
                val expected = CohereComparableBenchmark.WordSnapshot(
                    fullText = warmupResult.fullText,
                    texts = warmupResult.words.texts,
                    startsMs = warmupResult.words.startsMs,
                    endsMs = warmupResult.words.endsMs,
                )
                check(!expected.fullText.isNullOrBlank()) {
                    "${fixture.name} warm-up produced no full transcript"
                }
                check(CohereWords.fromRun(expected.texts, expected.startsMs, expected.endsMs).isNotEmpty()) {
                    "${fixture.name} warm-up produced no timed words"
                }
                val warmupPass = CohereComparableBenchmark.PassMeasurement(
                    pass = 0,
                    wallUs = warmupResult.us,
                    cpuMs = warmupResult.cpuMs,
                    thermalStatus = thermalStatus(),
                    wordCount = expected.texts.size,
                )
                val measuredPasses = (1..passes).map { passIndex ->
                    val runResult = clip.run(active)
                    val actual = CohereComparableBenchmark.WordSnapshot(
                        fullText = runResult.fullText,
                        texts = runResult.words.texts,
                        startsMs = runResult.words.startsMs,
                        endsMs = runResult.words.endsMs,
                    )
                    CohereComparableBenchmark.verifyWordStability(expected, actual, fixture.name, passIndex)
                    CohereComparableBenchmark.PassMeasurement(
                        pass = passIndex,
                        wallUs = runResult.us,
                        cpuMs = runResult.cpuMs,
                        thermalStatus = thermalStatus(),
                        wordCount = actual.texts.size,
                    )
                }
                CohereComparableBenchmark.ClipMeasurement(
                    name = fixture.name,
                    samples = samples.size,
                    warmup = warmupPass,
                    measuredPasses = measuredPasses,
                    wordCount = expected.texts.size,
                    stableAcrossPasses = true,
                )
            }
        }

        val environment = CohereComparableBenchmark.Environment(
            device = Build.MODEL,
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            hardware = Build.HARDWARE,
            socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "",
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            api = Build.VERSION.SDK_INT,
            physicalCores = physicalCores,
            cpuPath = cpuPath,
            backend = CohereComparableBenchmark.BACKEND_CPU,
            runtimeVersion = TranscribeNative.version(),
            runtimeCommit = CohereComparableBenchmark.TRANSCRIBE_COMMIT_PIN,
            modelFile = ModelCatalog.COHERE_NANO_FILE,
            modelRevision = ModelCatalog.COHERE_NANO_REVISION,
            requestedThreads = requestedThreads,
            actualThreads = actualThreads,
        )
        val loading = CohereComparableBenchmark.LoadMeasurement(
            loadUs = loadUs,
            loadCpuMs = loadCpuMs,
            thermalStatusBefore = thermalBeforeLoad,
            thermalStatusAfter = thermalAfterLoad,
        )
        val report = CohereComparableBenchmark.buildReport(environment, loading, clipMeasurements)
        HandsetQualificationAudit.ReportStore.append(context.filesDir, report)
        val stream = CohereComparableBenchmark.formatStream(report)
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", stream) })
    }

    private fun thermalStatus(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else -1

    /** Run last. A session stays cancelled until it is closed. Always join the sender before closing. */
    private fun timeAbort(session: TranscribeSession, pcm: FloatArray): JSONObject = runBlocking {
        val request = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            delay(35)
            SystemClock.elapsedRealtimeNanos().also { session.abort() }
        }
        val start = SystemClock.elapsedRealtimeNanos()
        val status = session.run(pcm, pcm.size, null, false)
        val end = SystemClock.elapsedRealtimeNanos()
        val sent = request.await()
        val result = JSONObject().put("requestAfterUs", (sent - start) / 1_000).put("status", status)
        if (status == CohereWords.STATUS_ABORTED) {
            check(session.words().texts.isEmpty())
            check(session.fullText() == null)
            result.put("returnAfterUs", (end - sent) / 1_000)
        } else {
            // A late request can miss the run entirely. Never count that as a fast abort.
            check(status == CohereWords.STATUS_OK) { session.describe(status) }
        }
        result
    }

    /** Compare warm-file preflight costs independently of model loading, decoding and the download. */
    private fun measureModelChecks(file: File): JSONArray {
        val root = AppPaths(context.filesDir, context.cacheDir).modelRoot
        val model = ModelCatalog.COHERE_NANO
        val checks = JSONArray()
        repeat(6) { index ->
            val checker = ModelCheck()
            val start = SystemClock.elapsedRealtimeNanos()
            WeightVerification.verifyFileSha256(file, ModelCatalog.COHERE_NANO_REVISION, "Cohere")
            val hashed = SystemClock.elapsedRealtimeNanos()
            checker.require(model, root)
            check(model.ready(root))
            val ready = SystemClock.elapsedRealtimeNanos()
            checks.put(
                JSONObject()
                    .put("iteration", index)
                    .put("sha256Us", (hashed - start) / 1_000)
                    .put("installedUs", (ready - hashed) / 1_000),
            )
        }
        return checks
    }

    private fun modelPath(): String {
        val root = AppPaths(context.filesDir, context.cacheDir).modelRoot
        val model = ModelCatalog.COHERE_NANO
        if (!model.ready(root) && args.getString("downloadModels") == "true") {
            val store = (context.applicationContext as ZirmetoApplication).graph.models
            store.installSession(model) {
                if (!model.ready(root)) store.installModelBlocking(model) { _, _ -> }
            }
        }
        check(model.ready(root)) { "Install Cohere Nano or pass -e downloadModels true" }
        val path = model.path(root, ModelCatalog.COHERE_NANO_FILE)
        WeightVerification.verifyFileSha256(File(path), ModelCatalog.COHERE_NANO_REVISION, "Cohere")
        return path
    }

    private class Result(val fullText: String?, val words: TranscribeWords, val us: Long, val cpuMs: Long) {
        fun checkSame(expected: Result) {
            check(!fullText.isNullOrBlank())
            check(fullText == expected.fullText) { "Transcript mismatch" }
            check(words.texts.isNotEmpty())
            check(words.texts.contentEquals(expected.words.texts)) { "Word mismatch" }
            check(words.startsMs.contentEquals(expected.words.startsMs)) { "Start timestamp mismatch" }
            check(words.endsMs.contentEquals(expected.words.endsMs)) { "End timestamp mismatch" }
        }
    }

    private class Clip(val samples: FloatArray, val verbatim: Boolean) {
        fun run(session: TranscribeSession): Result {
            val cpuStart = Process.getElapsedCpuTime()
            val start = SystemClock.elapsedRealtimeNanos()
            val status = session.run(samples, samples.size, null, verbatim)
            check(status == 0) { session.describe(status) }
            val words = session.words()
            val us = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
            val cpuMs = Process.getElapsedCpuTime() - cpuStart
            val fullText = session.fullText()
            return Result(fullText, words, us, cpuMs)
        }
    }

    private fun pcm(path: String): FloatArray {
        // Both pinned mono 16 kHz PCM16 fixtures have a LIST chunk before their samples.
        val bytes = instrumentation.context.assets.open(path).use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        check(buf.getShort(22).toInt() == 1 && buf.getInt(24) == 16_000 && buf.getShort(34).toInt() == 16)
        buf.position(12)
        while (buf.remaining() >= 8) {
            val chunk = buf.int
            val size = buf.int
            if (chunk == 0x61746164) return FloatArray(size / 2) { buf.short / 32768f }
            buf.position(buf.position() + size + size % 2)
        }
        error("No WAV data chunk")
    }
}
