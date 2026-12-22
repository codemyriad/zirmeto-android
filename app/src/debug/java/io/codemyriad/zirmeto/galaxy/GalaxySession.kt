package io.codemyriad.zirmeto.galaxy

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.engine.cohere.TranscribeException
import io.codemyriad.zirmeto.engine.cohere.TranscribeSession
import io.codemyriad.zirmeto.engine.cohere.TranscribeWords

/** The disposable worker never publishes a partial transcript. A missing reply means the host must replay the span. */
internal interface EncoderWorker : AutoCloseable {
    fun decode(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): EncoderReply?
    fun cancel()
}

internal class EncoderReply(val text: String, val words: TranscribeWords) {
    fun valid(samples: Int): Boolean {
        val n = words.texts.size
        if (n > MAX_WORDS || words.startsMs.size != n || words.endsMs.size != n) return false
        // A speech detector can pass a short noise burst to Nano. An explicit successful
        // decode with no text and zero timed words is a normal result on both backends.
        return if (n == 0) {
            // Long detector-positive spans can contain a whole sentence.
            // Have the CPU verify those instead of trusting an empty GPU result.
            text.isEmpty() && samples in 1..MAX_SILENCE_SAMPLES
        } else {
            text.isNotBlank() && text.length <= MAX_CHARS &&
                words.texts.sumOf { it.length.toLong() } <= MAX_CHARS && validTimes(samples)
        }
    }

    private fun validTimes(samples: Int): Boolean {
        val duration = (samples * SECOND_MS + CohereFinal.RATE - 1) / CohereFinal.RATE
        return words.texts.indices.all { index ->
            val start = words.startsMs[index]
            val previous = if (index == 0) 0L else words.startsMs[index - 1]
            start in previous..duration && words.endsMs[index] in start..duration && words.texts[index].isNotEmpty()
        }
    }

    companion object {
        private const val SECOND_MS = 1_000L
        private const val MAX_SILENCE_SAMPLES = 4 * CohereFinal.RATE
        private const val MAX_WORDS = 1_024
        private const val MAX_CHARS = 16_384

        // Require all four fields even for silence. Missing fields mean a failed or incomplete reply.
        fun unpack(text: String?, words: Array<String>?, starts: LongArray?, ends: LongArray?): EncoderReply? {
            if (text == null || words == null) return null
            return if (starts == null || ends == null) {
                null
            } else {
                EncoderReply(text, TranscribeWords(words, starts, ends))
            }
        }
    }
}

/**
 * Open either model on the first run, after CohereDecoder registers cancellation.
 * The decoder owns one span at a time. Only abort can race run. Never hold the CPU
 * lifetime lock while binding, loading a model or waiting for the worker.
 */
internal class GalaxySession(
    private val worker: EncoderWorker,
    private val openCpu: () -> TranscribeSession,
    private val usedGpu: (Boolean) -> Unit,
) : TranscribeSession {
    @Volatile private var cancelled = false
    private var retired = false
    private var closed = false
    private var reply: EncoderReply? = null
    private var cpu: TranscribeSession? = null
    private var published = false

    private fun stopped() = cancelled || Thread.currentThread().isInterrupted

    // Each blocking call can race cancellation. Stop before opening or invoking another runtime.
    @Suppress("ReturnCount")
    override fun run(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int {
        check(!closed)
        reply = null
        published = false
        usedGpu(false)
        if (stopped()) return CohereWords.STATUS_ABORTED
        if (!retired) {
            val candidate = worker.decode(pcm, count, language, verbatim)
            if (stopped()) {
                retireWorker()
                return CohereWords.STATUS_ABORTED
            }
            if (candidate != null && candidate.valid(count)) {
                published = true
                reply = candidate
                usedGpu(true)
                return CohereWords.STATUS_OK
            }
            retireWorker()
        }
        if (stopped()) return CohereWords.STATUS_ABORTED
        val session = cpu ?: loadCpu() ?: return CohereWords.STATUS_ABORTED
        if (stopped()) return CohereWords.STATUS_ABORTED
        val status = session.run(pcm, count, language, verbatim)
        if (stopped()) return CohereWords.STATUS_ABORTED
        published = CohereWords.resultBearing(status)
        return status
    }

    private fun loadCpu(): TranscribeSession? {
        return try {
            val fresh = openCpu()
            synchronized(this) { cpu = fresh }
            fresh
        } catch (error: TranscribeException) {
            if (stopped()) return null
            throw UserFacingException(Failure.MODEL, error.message ?: "transcribe.cpp load").apply { initCause(error) }
        }
    }

    private fun retireWorker() {
        if (!retired) {
            retired = true
            worker.close()
        }
    }

    override fun fullText(): String? = if (!published) null else reply?.text ?: cpu?.fullText()

    override fun words(): TranscribeWords = if (!published) EMPTY else reply?.words ?: cpu?.words() ?: EMPTY

    override fun describe(status: Int): String = cpu?.describe(status) ?: "Encoder stopped"

    @Synchronized
    override fun abort() {
        if (!closed && !cancelled) {
            cancelled = true
            worker.cancel()
            cpu?.abort()
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            cpu?.close()
            cpu = null
        }
        retireWorker()
        reply = null
        published = false
        usedGpu(false)
    }

    private companion object {
        val EMPTY = TranscribeWords(emptyArray(), longArrayOf(), longArrayOf())
    }
}
