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
    /** True once after a complete decode. */
    internal val takeReady: () -> Boolean,
    internal val abandon: () -> Unit,
    /** Whether the phone allows a window ahead of the caller now. Asked on the decoder thread as each window starts. */
    internal val mayStart: () -> Boolean,
)

/** Windows decoded ahead: enough for the longest speaker call, and a bounded amount of audio (15 s each). */
internal const val COHERE_WINDOWS_AHEAD = 4

/** [value] is null when a window was not decoded ahead. [ready] tells if the next one can be, when the phone agrees. */
private class Decoded<T>(val value: T?, val ready: Boolean)

/**
 * While the caller labels and checkpoints window N, the single decoder can work on the windows after it. One speaker
 * call covers several windows, so one window ahead would leave the decoder idle. Each window checks the phone on the
 * decoder thread as it starts. Keep every callback on the caller. A failure ahead is only observed after the
 * checkpoints of the windows before it. Never interrupt a file read or close the native session mid-call.
 */
@Suppress("LongParameterList") // The windows of a track that was already started while it was read.
internal fun <T : Any> processCohereWindows(
    indices: IntRange,
    worker: CohereDecodeAhead?,
    checkActive: () -> Unit,
    prepare: (Int) -> T,
    windows: CohereWindowsAhead<T>? = worker?.let { CohereWindowsAhead(it, prepare) },
    publish: (Int, T) -> Unit,
) {
    if (windows == null) {
        for (index in indices) {
            checkActive()
            val current = prepare(index)
            checkActive()
            publish(index, current)
            checkActive()
        }
        return
    }

    try {
        for (index in indices) windows.publish(index, indices.last, checkActive, publish)
    } finally {
        windows.drain()
    }
}

/** The decoder's queue. The caller owns [queue]; only the decoder thread uses [ready]. */
internal class CohereWindowsAhead<T : Any>(
    private val worker: CohereDecodeAhead,
    private val prepare: (Int) -> T,
) {
    private val queue = ArrayDeque<Future<Decoded<T>>>()

    /** False after a window that was skipped or not complete. Before the first window only the phone decides. */
    private var ready = true

    /**
     * True when the decoder is done with the first queued window: it decoded it, or the phone did not allow that
     * beside the caller. Then [publish] decodes it while the caller waits.
     */
    val isSettled: Boolean get() = queue.firstOrNull()?.isDone == true

    /** Waits for window [index] and publishes it. Meanwhile the decoder can go on with the windows up to [last]. */
    fun publish(index: Int, last: Int, checkActive: () -> Unit, deliver: (Int, T) -> Unit) {
        checkActive()
        val current = take(index)
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        // A stop while we waited must not start another passage or publish this one.
        checkActive()
        if (current.ready) fill(index + 1, last)
        deliver(index, checkNotNull(current.value))
        checkActive()
    }

    private fun take(index: Int): Decoded<T> {
        val decoded = queue.removeFirstOrNull()?.awaitDecoder(worker.abandon)
        if (decoded?.value != null) return decoded
        // The windows after a skipped one were skipped too.
        queue.clear()
        return submit(index, speculative = false).awaitDecoder(worker.abandon)
    }

    /** Queues the windows from [next], the first one that is not published, up to [last]. */
    fun fill(next: Int, last: Int) {
        while (queue.size < COHERE_WINDOWS_AHEAD && next + queue.size <= last) {
            queue.addLast(submit(next + queue.size, speculative = true))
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
            // Ask now: a caller that still reads the track can queue this window long after the last one ended. Ask for
            // every window, also when the answer is not used: an accelerator reports each result only once.
            val mayGoAhead = worker.mayStart() && ready
            // After a skipped window all are skipped, until the caller waits for one.
            ready = false
            if (speculative && !mayGoAhead) {
                Decoded<T>(null, ready = false)
            } else {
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
    mayDecodeAhead: (() -> Boolean)?,
) : AutoCloseable {
    private val decoder = lazy(openDecoder)

    /** The caller may use the speaker model beside a decode, never on the strength of a cache hit or model load. */
    @Volatile var decoding = false
        private set

    private var ready = false

    @Volatile private var abandoned = false

    val worker = mayDecodeAhead?.let { mayStart ->
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "zirmeto-cohere") }
        // A cache hit must not reuse a signal from a previous segment.
        CohereDecodeAhead(executor, { ready.also { ready = false } }, ::abandon, mayStart)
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
        decoding = true
        val timed = try {
            if (recognizer is CohereDecoder) {
                recognizer.decodeSpan(pcm)
            } else {
                CohereDecode(recognizer.decode(PcmAudio(pcm, CohereFinal.RATE), 0, pcm.size, 0, 0), complete = true)
            }
        } finally {
            decoding = false
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        ready = timed.complete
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
