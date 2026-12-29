package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.engine.asr.NativeWordDecoder
import kotlinx.coroutines.Job
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** One worker per batch, owned by its decoder. The calling thread still owns speaker and checkpoint state. */
class CohereDecodeAhead internal constructor(
    internal val executor: ExecutorService,
    internal val takeReady: () -> Boolean,
    internal val abandon: () -> Unit,
)

/** Windows decoded ahead: enough for the longest speaker call, and a bounded amount of audio (15 s each). */
internal const val COHERE_WINDOWS_AHEAD = 4

/** [value] is null when a window was not decoded ahead. [ready] tells if the next one can be. */
private class Decoded<T>(val value: T?, val ready: Boolean)

/**
 * While the caller labels and checkpoints window N, the single decoder can work on the windows after it. One speaker
 * call covers several windows, so one window ahead would leave the decoder idle. Each window rechecks the phone on
 * the decoder thread before the next one starts. Keep every callback on the caller. A failure ahead is only observed
 * after the checkpoints of the windows before it. Never interrupt a file read or close the native session mid-call.
 */
internal fun <T : Any> processCohereWindows(
    indices: IntRange,
    worker: CohereDecodeAhead?,
    checkActive: () -> Unit,
    prepare: (Int) -> T,
    publish: (Int, T) -> Unit,
) {
    if (worker == null) {
        for (index in indices) {
            checkActive()
            val current = prepare(index)
            checkActive()
            publish(index, current)
            checkActive()
        }
        return
    }

    val windows = WindowsAhead(worker, indices.last, prepare)
    try {
        for (index in indices) {
            checkActive()
            val current = windows.take(index)
            requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
            // A stop while we waited must not start another passage or publish this one.
            checkActive()
            if (current.ready) windows.fill(index)
            publish(index, checkNotNull(current.value))
            checkActive()
        }
    } finally {
        windows.drain()
    }
}

/** The decoder's queue. The caller owns [queue]; only the decoder thread uses [ready]. */
private class WindowsAhead<T : Any>(
    private val worker: CohereDecodeAhead,
    private val last: Int,
    private val prepare: (Int) -> T,
) {
    private val queue = ArrayDeque<Future<Decoded<T>>>()
    private var ready = false

    fun take(index: Int): Decoded<T> {
        val decoded = queue.removeFirstOrNull()?.awaitDecoder(worker.abandon)
        if (decoded?.value != null) return decoded
        // The windows after a skipped one were skipped too.
        queue.clear()
        return submit(index, speculative = false).awaitDecoder(worker.abandon)
    }

    fun fill(index: Int) {
        while (queue.size < COHERE_WINDOWS_AHEAD && index + queue.size < last) {
            queue.addLast(submit(index + queue.size + 1, speculative = true))
        }
    }

    /**
     * A pause or failed callback wins over a speculative decode. Drain the queue so its PCM and model are no longer in
     * use when the recognizer releases them.
     */
    fun drain() {
        if (queue.isEmpty()) return
        val busy = queue.any { !it.isDone }
        queue.forEach { it.cancel(false) }
        if (busy) worker.abandon()
        worker.executor.submit {}.awaitDecoder()
    }

    private fun submit(index: Int, speculative: Boolean): Future<Decoded<T>> = worker.executor.submit(
        Callable {
            if (speculative && !ready) {
                Decoded<T>(null, ready = false)
            } else {
                ready = false
                val value = prepare(index)
                ready = worker.takeReady()
                Decoded(value, ready)
            }
        },
    )
}

/** Preserve cancellation while waiting for JNI to finish. A coroutine cancellation also signals native abort. */
internal fun <T> Future<T>.awaitDecoder(abandon: () -> Unit = {}): T {
    var signal: (() -> Unit)? = abandon
    try {
        while (true) {
            try {
                return get()
            } catch (_: InterruptedException) {
                val first = signal
                signal = null
                first?.invoke()
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            }
        }
    } finally {
        if (signal == null) Thread.currentThread().interrupt()
    }
}

/** Keep the decoder on one thread. Cache hits need no native session and live capture stays on the caller. */
internal class CohereDecodeSession(
    openDecoder: () -> NativeWordDecoder,
    private val cancellationJob: Job?,
    private val mayDecodeAhead: (() -> Boolean)?,
) : AutoCloseable {
    private val decoder = lazy(openDecoder)
    private var ready = false

    @Volatile private var abandoned = false

    val worker = mayDecodeAhead?.let {
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "zirmeto-cohere") }
        // A cache hit must not reuse a signal from a previous segment.
        CohereDecodeAhead(executor, { ready.also { ready = false } }, ::abandon)
    }

    private fun abandon() {
        abandoned = true
        // The native cancellation flag stays set through the next run. Never interrupt a PCM read.
        if (decoder.isInitialized()) (decoder.value as? CohereDecoder)?.abort()
    }

    private fun checkActive() {
        requireUser(!abandoned && cancellationJob?.isCancelled != true, Failure.CANCELLED)
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
    }

    fun decode(pcm: FloatArray): CohereDecode<Word> {
        checkActive()
        val recognizer = decoder.value
        checkActive()
        val started = System.nanoTime()
        val timed = if (recognizer is CohereDecoder) {
            recognizer.decodeSpan(pcm)
        } else {
            CohereDecode(recognizer.decode(PcmAudio(pcm, CohereFinal.RATE), 0, pcm.size, 0, 0), complete = true)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        // The decoder thread asks for itself, and uses the answer before the next window.
        ready = mayDecodeAhead?.invoke() == true && timed.complete
        return CohereDecode(timed.words.map { it.word }, timed.complete, elapsedMs)
    }

    override fun close() {
        val executor = worker?.executor
        try {
            if (decoder.isInitialized()) {
                if (executor == null) decoder.value.close() else executor.submit { decoder.value.close() }.awaitDecoder()
            }
        } finally {
            executor?.shutdown()
        }
    }
}
