package io.codemyriad.zirmeto.engine.job

/**
 * A recognizer can need earlier samples to restore its scratch audio. Read them on the way to [endSample],
 * the encoder's saved position. Only the part from there on goes to the encoder and new recognition work.
 * One replay belongs to one open recognizer, including when a job retries without stale recording progress.
 */
class AudioReplay internal constructor(
    val startSample: Long,
    val endSample: Long,
    private val restore: (FloatArray, Int) -> Unit,
) {
    private var remaining = endSample - startSample

    init {
        require(startSample >= 0L && endSample > startSample)
    }

    internal fun startFor(position: Long): Long {
        if (position != endSample) throw RecognitionCheckpointMismatch("Saved reader and recognizer positions disagree")
        return startSample
    }

    /** At most one block straddles the boundary. All other blocks are borrowed in place, including stop checks. */
    internal fun accept(samples: FloatArray, count: Int, forward: (FloatArray, Int) -> Unit) {
        require(count in 0..samples.size)
        if (remaining == 0L) {
            forward(samples, count)
            return
        }
        val replay = minOf(count.toLong(), remaining).toInt()
        restore(samples, replay)
        remaining -= replay
        if (replay < count) forward(samples.copyOfRange(replay, count), count - replay)
    }

    internal fun requireComplete() {
        if (remaining != 0L) throw RecognitionCheckpointMismatch("Source ended before saved Cohere progress")
    }
}
