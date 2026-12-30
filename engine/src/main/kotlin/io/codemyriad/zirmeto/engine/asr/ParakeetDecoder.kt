package io.codemyriad.zirmeto.engine.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.asr.TokenWords
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.requireUser
import java.io.File
import java.io.IOException

/** The files of an installed Parakeet TDT transducer: three ONNX graphs and the token table. */
data class ParakeetFiles(val encoder: String, val decoder: String, val joiner: String, val tokens: String) {
    /** Whether every file exists. The native loader aborts the process on a missing file instead of throwing. */
    fun present() = listOf(encoder, decoder, joiner, tokens).all { File(it).isFile }
}

/**
 * One native recognizer, owned and closed by the decoding thread. The caller holds
 * [io.codemyriad.zirmeto.engine.job.NativeBudget] from before construction until after [close].
 */
class ParakeetDecoder(models: ParakeetFiles) : NativeWordDecoder {
    companion object {
        private const val MIN_THREADS = 2
        private const val MAX_THREADS = 4
        private const val FAST_CORE = 1.5
        private val CPU = Regex("cpu[0-9]+")

        /**
         * One thread for each fast core, from 2 to 4. Every step waits for its slowest thread, so a thread on a small
         * core makes the whole transcription slower. A fast core has more than 1.5 times the capacity of the slowest
         * one, as the kernel reports it. Two threads where the cores are alike or the kernel does not tell: phones
         * without small cores were no faster with four.
         */
        fun threads(root: File = File("/sys/devices/system/cpu")): Int {
            val capacities = root.listFiles { file -> file.name.matches(CPU) }.orEmpty().mapNotNull { cpu ->
                try {
                    File(cpu, "cpu_capacity").readText().trim().toIntOrNull()
                } catch (_: IOException) {
                    null
                }
            }
            val slowest = capacities.minOrNull() ?: return MIN_THREADS
            return capacities.count { it > slowest * FAST_CORE }.coerceIn(MIN_THREADS, MAX_THREADS)
        }

        fun config(models: ParakeetFiles, threads: Int = threads()) = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 128, dither = 0f),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = models.encoder,
                    decoder = models.decoder,
                    joiner = models.joiner,
                ),
                tokens = models.tokens,
                modelType = "nemo_transducer",
                provider = "cpu",
                numThreads = threads,
            ),
            decodingMethod = "greedy_search",
        )
    }

    internal val threadCount: Int
    private val recognizer: OfflineRecognizer
    private var closed = false
    init {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        threadCount = threads()
        recognizer = OfflineRecognizer(config = config(models, threadCount))
    }
    override fun decode(audio: PcmAudio, start: Int, length: Int, headPad: Int, tailPad: Int): List<TimedWord> {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        val stream = recognizer.createStream()
        try {
            // The decoder delivers the feature rate, so sherpa does not resample again.
            stream.acceptWaveform(if (headPad == 0 && tailPad == 0 && start == 0 && length == audio.samples.size) audio.samples
                else FloatArray(headPad + length + tailPad).also { audio.samples.copyInto(it, headPad, start, start + length) }, audio.sampleRate)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            requireUser(result.text.isBlank() || result.tokens.isNotEmpty(), Failure.TIMINGS)
            return TokenWords.timedWordsFromTokens(result.tokens, result.timestamps, result.durations)
        } finally {
            stream.release()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        recognizer.release()
    }
}
