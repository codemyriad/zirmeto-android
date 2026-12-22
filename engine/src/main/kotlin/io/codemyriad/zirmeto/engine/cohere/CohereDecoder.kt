package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.engine.asr.NativeWordDecoder
import kotlinx.coroutines.Job
import java.io.File

/**
 * Cohere Transcribe 2 Nano Q4_K_M behind the `WordDecoder` seam of the Parakeet pipeline (D-1341) and the
 * `CohereFinalPipeline` (D-1352). Each [decode] is one `transcribe_run` over the span; the words keep
 * transcribe.cpp's 10 ms boundaries and punctuation ([CohereWords]).
 *
 * The model loads in the constructor (memory-mapped, about 0.15 s warm) on `min(4, physical cores)` threads. The caller
 * holds [io.codemyriad.zirmeto.engine.job.NativeBudget] from before construction until after [close], including any decode
 * queued while the same job labels speakers with its separate Sortformer session. Only one call at a time
 * runs transcribe.cpp. [language] is the hint when known. A null value lets the model detect it.
 * [expectedSha256] verifies a caller-supplied path. The app passes null only for a checked catalog installation.
 */
@Suppress("LongParameterList")
class CohereDecoder(
    model: String,
    private val runtime: TranscribeRuntime = TranscribeNative,
    threads: Int = CohereWords.threads(physicalCores()),
    private val language: String? = null,
    private val warn: (String) -> Unit = {},
    expectedSha256: String? = ModelCatalog.COHERE_NANO_REVISION,
    cancellationJob: Job? = null,
    private val style: TranscriptStyle = TranscriptStyle.CLEAN,
) : NativeWordDecoder {
    private val session: TranscribeSession

    init {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        requireUser(runtime.available, Failure.MODEL)
        val file = File(model)
        requireUser(file.isFile && file.canRead(), Failure.MODEL)
        if (expectedSha256 != null) {
            WeightVerification.verifyFileSha256(file, expectedSha256, "Cohere Transcribe 2 Nano")
        }
        session = try {
            runtime.open(model, threads)
        } catch (refused: TranscribeException) {
            throw UserFacingException(Failure.MODEL, refused.message ?: "transcribe.cpp load").apply { initCause(refused) }
        }
    }

    private var closed = false

    // A child with no work observes cancellation even while the parent is blocked in JNI.
    // Complete it on normal teardown so it never holds up the worker.
    private val cancellation = cancellationJob?.let { parent ->
        Job(parent).also { signal ->
            signal.invokeOnCompletion { cause -> if (cause != null) abort() }
        }
    }

    override fun decode(audio: PcmAudio, start: Int, length: Int, headPad: Int, tailPad: Int): List<TimedWord> {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        val whole = headPad == 0 && tailPad == 0 && start == 0 && length == audio.samples.size
        val pcm = if (whole) {
            audio.samples
        } else {
            FloatArray(headPad + length + tailPad).also { audio.samples.copyInto(it, headPad, start, start + length) }
        }
        return decodeSpan(pcm).words
    }

    internal fun decodeSpan(pcm: FloatArray): CohereDecode<TimedWord> {
        requireUser(cancellation?.isCancelled != true && !Thread.currentThread().isInterrupted, Failure.CANCELLED)
        if (pcm.isEmpty()) return CohereDecode(emptyList(), complete = true)
        val status = session.run(pcm, pcm.size, language, style == TranscriptStyle.VERBATIM)
        requireUser(
            status != CohereWords.STATUS_ABORTED && cancellation?.isCancelled != true && !Thread.currentThread().isInterrupted,
            Failure.CANCELLED,
        )
        if (!CohereWords.resultBearing(status)) {
            throw UserFacingException(Failure.UNKNOWN, "transcribe_run: ${session.describe(status)} ($status)")
        }
        if (status != CohereWords.STATUS_OK) {
            warn("transcribe_run kept a partial transcript: ${session.describe(status)}")
        }
        val words = session.words()
        return CohereDecode(
            CohereWords.fromRun(words.texts, words.startsMs, words.endsMs),
            complete = status == CohereWords.STATUS_OK,
        )
    }

    /** Stops a run in flight on the inference thread (a cancelled job); the next [decode] fails as CANCELLED. */
    @Synchronized
    fun abort() {
        if (!closed) session.abort()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        cancellation?.complete()
        session.close()
    }

    companion object {
        /**
         * Physical cores as Linux lists them (distinct `core_id` per package in sysfs), falling back to the JVM's count.
         * ggml's spin barriers regress badly when threads exceed physical cores (zirmeto-ux POC doc, section 1).
         */
        fun physicalCores(root: File = File("/sys/devices/system/cpu")): Int {
            val cores = root.listFiles { file -> file.name.matches(CPU) }.orEmpty().mapNotNull { cpu ->
                val topology = File(cpu, "topology")
                val core = read(File(topology, "core_id"))
                core?.let { "${read(File(topology, "physical_package_id")) ?: "0"}:$it" }
            }.toSet()
            return if (cores.isEmpty()) Runtime.getRuntime().availableProcessors() else cores.size
        }

        /** A sysfs value, or null where SELinux or the kernel hides it. */
        private fun read(file: File): String? = try {
            file.takeIf { it.isFile }?.readText()?.trim()
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

        private val CPU = Regex("cpu[0-9]+")
    }
}
