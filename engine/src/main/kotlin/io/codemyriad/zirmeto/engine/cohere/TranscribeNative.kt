package io.codemyriad.zirmeto.engine.cohere

import android.util.Log

/**
 * `libzirmeto_transcribe.so` (engine/src/main/cpp/transcribe): transcribe.cpp 0.6.0 behind a small JNI shim. It is
 * built for arm64-v8a only, so on another ABI, or in a build without the pinned source, [available] is false and the
 * app offers Cohere Transcribe 2 Nano as unavailable on the phone.
 */
@Suppress("TooManyFunctions") // One JNI entry point per C session function.
object TranscribeNative : TranscribeRuntime {
    override val available: Boolean by lazy {
        try {
            System.loadLibrary("zirmeto_transcribe")
            true
        } catch (missing: UnsatisfiedLinkError) {
            Log.i(TAG, "Cohere Transcribe 2 Nano runtime not packaged: ${missing.message}")
            false
        }
    }

    override fun open(model: String, threads: Int): TranscribeSession {
        check(available) { "libzirmeto_transcribe is not available" }
        val status = IntArray(1)
        val handle = nativeLoad(model, threads, status)
        if (handle == 0L) throw TranscribeException(status[0], "transcribe.cpp load: ${nativeStatusString(status[0])}")
        return NativeSession(handle)
    }

    /** The library's version string, for provenance and logs; empty when it is not available. */
    fun version(): String = if (available) nativeVersion() else ""

    private class NativeSession(private var handle: Long) : TranscribeSession {
        override fun run(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int =
            nativeRun(live(), pcm, count, language, verbatim)

        override fun fullText(): String? = nativeFullText(live())?.let { String(it, Charsets.UTF_8) }

        override fun words(): TranscribeWords {
            val texts = nativeWordTexts(live()).map { String(it, Charsets.UTF_8) }.toTypedArray()
            val times = nativeWordTimes(live())
            return TranscribeWords(
                texts,
                LongArray(texts.size) { times[2 * it] },
                LongArray(texts.size) { times[2 * it + 1] },
            )
        }

        override fun describe(status: Int): String = nativeStatusString(status)

        override fun abort() {
            val current = handle
            if (current != 0L) nativeAbort(current)
        }

        override fun close() {
            val current = handle
            handle = 0L
            if (current != 0L) nativeFree(current)
        }

        private fun live(): Long = handle.also { check(it != 0L) { "Session closed" } }
    }

    @JvmStatic private external fun nativeLoad(model: String, threads: Int, status: IntArray): Long

    @JvmStatic private external fun nativeRun(handle: Long, pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int

    @JvmStatic private external fun nativeFullText(handle: Long): ByteArray?

    @JvmStatic private external fun nativeWordTexts(handle: Long): Array<ByteArray>

    @JvmStatic private external fun nativeWordTimes(handle: Long): LongArray

    @JvmStatic private external fun nativeAbort(handle: Long)

    @JvmStatic private external fun nativeFree(handle: Long)

    @JvmStatic private external fun nativeStatusString(status: Int): String

    @JvmStatic private external fun nativeVersion(): String

    private const val TAG = "CohereNano"
}
