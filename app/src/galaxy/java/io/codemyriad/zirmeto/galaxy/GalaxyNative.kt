package io.codemyriad.zirmeto.galaxy

import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.engine.cohere.TranscribeWords

/** Loaded only in the worker. As with the CPU bridge, word text uses UTF-8 rather than modified UTF-8. */
internal object GalaxyNative {
    fun open(model: String, threads: Int): Long {
        System.loadLibrary(packagedGpu.library)
        val status = IntArray(1)
        val handle = nativeLoad(model, threads, status)
        check(status[0] == CohereWords.STATUS_OK && handle != 0L)
        return handle
    }

    fun decode(handle: Long, pcm: FloatArray, language: String?, verbatim: Boolean): EncoderReply? {
        if (nativeRun(handle, pcm, pcm.size, language, verbatim) != CohereWords.STATUS_OK) return null
        val text = checkNotNull(nativeFullText(handle)).decodeToString(throwOnInvalidSequence = true)
        val tokens = nativeWordTexts(handle).map { it.decodeToString(throwOnInvalidSequence = true) }.toTypedArray()
        val times = nativeWordTimes(handle)
        // The worker turns inconsistent native replies into a failed request.
        check(times.size == tokens.size * 2)
        val words = TranscribeWords(
            tokens,
            LongArray(tokens.size) { times[2 * it] },
            LongArray(tokens.size) { times[2 * it + 1] },
        )
        return EncoderReply(text, words).takeIf { it.valid(pcm.size) }
    }

    @JvmStatic private external fun nativeLoad(model: String, threads: Int, status: IntArray): Long

    @JvmStatic private external fun nativeRun(handle: Long, pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int

    @JvmStatic private external fun nativeFullText(handle: Long): ByteArray?

    @JvmStatic private external fun nativeWordTexts(handle: Long): Array<ByteArray>

    @JvmStatic private external fun nativeWordTimes(handle: Long): LongArray
}
