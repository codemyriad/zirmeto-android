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

/**
 * While the caller labels and checkpoints window N, the single decoder can work on N + 1.
 * Keep every callback on the caller. A failure from the next decode is only observed after
 * the current checkpoint. Never interrupt a file read or close the native session mid-call.
 */
internal fun <T> processCohereWindows(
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

    val executor = worker.executor
    var pending: Future<T>? = null
    fun submit(index: Int) = executor.submit(Callable { prepare(index) })
    try {
        for (index in indices) {
            checkActive()
            val current = (pending ?: submit(index)).awaitDecoder(worker.abandon)
            pending = null
            requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
            // A stop while we waited must not start another passage or publish this one.
            checkActive()
            if (worker.takeReady() && index < indices.last) pending = submit(index + 1)
            publish(index, current)
            checkActive()
        }
    } finally {
        // A pause or failed callback wins over a speculative decode. Drain the queue so
        // its PCM and model are no longer in use when the recognizer releases them.
        if (pending != null) {
            if (!pending.isDone) worker.abandon()
            executor.submit {}.awaitDecoder()
        }
    }
}

/** Preserve cancellation while waiting for JNI to finish. A coroutine cancellation also signals native abort. */
private fun <T> Future<T>.awaitDecoder(abandon: () -> Unit = {}): T {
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
    private val accelerated: (() -> Boolean)?,
) : AutoCloseable {
    private val decoder = lazy(openDecoder)
    private var ready = false

    @Volatile private var abandoned = false

    val worker = accelerated?.let {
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
        // The decoder thread reads its own hardware status. Future.get publishes this to the caller.
        ready = accelerated?.invoke() == true && timed.complete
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
