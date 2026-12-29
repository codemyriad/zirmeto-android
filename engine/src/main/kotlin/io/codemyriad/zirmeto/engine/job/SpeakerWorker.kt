package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.engine.cohere.awaitDecoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Finds the speakers of a window while the inference thread recognizes its words. Both need only the audio, so the
 * diarizer gets the same windows in the same order as without it. The inference thread takes each result before it
 * labels the words, so the diarizer rests whenever a checkpoint is written.
 */
internal class SpeakerWorker : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "zirmeto-speakers") }
    private var pending: Future<List<SpeakerTurn>>? = null

    fun start(find: () -> List<SpeakerTurn>) {
        check(pending == null) { "The speakers of the window before were not taken" }
        pending = executor.submit(Callable { find() })
    }

    /** The turns of the started window, or null when none was started. Rethrows the failure of the diarizer. */
    fun take(): List<SpeakerTurn>? {
        val turns = pending ?: return null
        pending = null
        return turns.awaitDecoder()
    }

    /**
     * Stops work that has not reached the model, waits for a native call that still runs, and drops its result: the
     * caller closes the diarizer next. It submits nothing, because that could fail after the words ran out of memory.
     */
    override fun close() {
        pending?.cancel(true)
        pending = null
        executor.shutdown()
        var interrupted = false
        while (true) {
            try {
                if (executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
