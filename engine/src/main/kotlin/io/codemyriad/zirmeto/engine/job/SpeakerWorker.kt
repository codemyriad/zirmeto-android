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
 * labels the words, so the diarizer rests whenever a checkpoint is written. For a growing Cohere track this worker
 * can instead open the model once. The inference thread still owns the track and makes every speaker call.
 */
internal class SpeakerWorker : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "zirmeto-speakers") }
    private var pending: Future<List<SpeakerTurn>?>? = null

    // A cancelled Future can discard its result even when the native model finished opening.
    @Volatile private var loaded: StreamingDiarizer? = null

    fun start(find: () -> List<SpeakerTurn>) = submit(find)

    fun load(open: () -> StreamingDiarizer?) = submit {
        loaded = open()
        null
    }

    private fun submit(work: () -> List<SpeakerTurn>?) {
        check(pending == null && loaded == null) { "The previous speaker result was not taken" }
        pending = executor.submit(Callable { work() })
    }

    /** After [take], hand ownership of a loaded model to the inference thread. */
    fun takeLoaded(): StreamingDiarizer? {
        check(pending == null)
        return loaded.also { loaded = null }
    }

    /** Waits for either kind of work and propagates failures. Only a speaker window returns turns. */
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
        try {
            takeLoaded()?.close()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
