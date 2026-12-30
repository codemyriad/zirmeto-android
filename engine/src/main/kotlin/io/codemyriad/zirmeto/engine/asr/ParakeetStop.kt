package io.codemyriad.zirmeto.engine.asr

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.asr.CohereSegmentKey
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.requireUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * Stop can cancel a recording job inside a native decode. That call still returns its timed words. Offer just
 * that result to the saved job, without finishing a window, asking for speakers or writing a checkpoint at Stop.
 * The saved detector runs normally. After a restart its filter can pick different cuts within the same window.
 */
class ParakeetStop(private val scope: CoroutineScope) {
    internal data class Source(val noteId: String, val model: ParakeetFiles, val threads: Int)

    private data class Call(
        val source: Source,
        val windowMs: Long,
        val rate: Int,
        val start: Int,
        val length: Int,
        val headPad: Int,
        val tailPad: Int,
    )

    private class Result(val call: Call, val digest: String, val words: List<TimedWord>, val token: Any)
    private class Live(val noteId: String) {
        @Volatile var stopping = false
    }

    private val active = AtomicReference<Live?>(null)
    private val pending = AtomicReference<Result?>(null)

    /** The recording may already have left Saving when the live native call returns. Never wait for it here. */
    fun stopping(noteId: String) {
        active.get()?.takeIf { it.noteId == noteId }?.stopping = true
    }

    internal fun wrap(
        decoder: NativeWordDecoder,
        source: Source,
        recording: Job?,
        windowMs: () -> Long,
    ): NativeWordDecoder = object : NativeWordDecoder by decoder {
        private val live = recording?.let { Live(source.noteId).also { active.set(it) } }

        override fun close() {
            if (live != null) active.compareAndSet(live, null)
            decoder.close()
        }

        override fun decode(audio: PcmAudio, start: Int, length: Int, headPad: Int, tailPad: Int): List<TimedWord> {
            fun call() = Call(source, windowMs(), audio.sampleRate, start, length, headPad, tailPad)
            val last = if (recording == null) pending.get() else null
            if (last != null && last.call == call() &&
                last.digest == CohereSegmentKey.pcmSha256(audio.samples, start, length)
            ) {
                requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                if (pending.compareAndSet(last, null)) return last.words
            }
            val words = decoder.decode(audio, start, length, headPad, tailPad)
            if (recording?.isCancelled == true && live?.stopping == true && canKeep(words)) {
                keep(call(), CohereSegmentKey.pcmSha256(audio.samples, start, length), words)
            }
            return words
        }
    }

    private fun canKeep(words: List<TimedWord>): Boolean =
        words.size in 1..MAX_WORDS && words.sumOf { it.word.text.length.toLong() } <= MAX_CHARS

    private fun keep(call: Call, digest: String, words: List<TimedWord>) {
        val token = Any()
        pending.set(Result(call, digest, words.toList(), token))
        // Capture only the token. Consuming or replacing an entry releases the words right away.
        scope.launch { delay(EXPIRY_MS) }.invokeOnCompletion {
            val current = pending.get()
            if (current?.token === token) pending.compareAndSet(current, null)
        }
    }

    private companion object {
        const val EXPIRY_MS = 60_000L
        const val MAX_WORDS = 256
        const val MAX_CHARS = 8_192
    }
}
