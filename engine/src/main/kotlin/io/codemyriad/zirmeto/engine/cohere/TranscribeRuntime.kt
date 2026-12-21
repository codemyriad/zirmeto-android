package io.codemyriad.zirmeto.engine.cohere

/** One run's words as `transcribe_get_word` gives them: text, `t0_ms` and `t1_ms` from the start of the buffer. */
class TranscribeWords(val texts: Array<String>, val startsMs: LongArray, val endsMs: LongArray)

/**
 * The part of `transcribe.cpp` that Cohere Transcribe 2 Nano uses (D-1341). [TranscribeNative] is the JNI runtime of
 * the arm64 build; JVM tests stand in a fake, so CI never loads the native library or the model.
 */
interface TranscribeRuntime {
    /** Whether this process can run the model: the arm64 library is packaged and loaded. */
    val available: Boolean

    /**
     * Loads the GGUF at [model] (memory-mapped, CPU) and opens one session on [threads] threads. Throws
     * [TranscribeException] with the native status when the library refuses it.
     */
    fun open(model: String, threads: Int): TranscribeSession
}

/** One loaded model and its session. Single-threaded: one [run] at a time, on the inference thread. */
interface TranscribeSession : AutoCloseable {
    /**
     * Transcribes the first [count] samples of [pcm] (16 kHz mono float) with word timestamps and the job style, in
     * [language] (a short code such as `it`), or detecting it when null. Returns the native status.
     */
    fun run(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int

    /** The full transcript text of the last [run], or null when no result is published. */
    fun fullText(): String?

    /** The words of the last [run]. */
    fun words(): TranscribeWords

    /** The library's text for [status], for logs. */
    fun describe(status: Int): String

    /** Asks a [run] in flight on another thread to stop at its next check. Any thread. */
    fun abort()

    /** Frees the session and the model. Safe to call twice. */
    override fun close()
}

/** A native status other than success; [status] is the `transcribe_status` code. */
class TranscribeException(val status: Int, message: String) : IllegalStateException(message)
