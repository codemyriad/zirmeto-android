package io.codemyriad.zirmeto.core.audio

/**
 * Where the decoded packets go in the recording, in frames of the source.
 *
 * The decoder can start again: a resume that landed too late seeks further back, and a file that does not decode in
 * batches is decoded again one packet at a time ([PacketBatches]). Audio that was passed on before a [restart] stays
 * passed on. The new decoder gives it again, and [skip] drops it like every other overlap.
 *
 * [resumeSample] is the 16 kHz sample that a resume needs first, or 0 when the decoder reads from the first packet.
 */
class ReadPosition(private val resumeSample: Long) {
    /** The end of the audio passed on. A resume counts what it seeks over. */
    var count = 0L
        private set

    /** The end of the last packet. Null before the first one and after a [restart]. */
    var next: Long? = null
        private set
    private var passedOn = false

    fun restart() {
        next = null
        if (!passedOn) count = 0L
    }

    /**
     * Call it with the first frame of each packet. False when a resume landed after the history that its resampler
     * needs and it can still seek [earlier].
     */
    fun begin(firstFrame: Long, sampleRate: Int, earlier: Boolean): Boolean {
        if (resumeSample == 0L || next != null || passedOn) return true
        val late = firstFrame > firstNeededFrame(sampleRate, resumeSample)
        // From the very start, a late first frame is a real leading gap, as in a full decode.
        if (!(late && earlier)) count = if (late) 0L else firstFrame
        return !(late && earlier)
    }

    /** The packet at [firstFrame] has [frames] frames. */
    fun read(firstFrame: Long, frames: Int) {
        next = firstFrame + frames
    }

    /** An overlap keeps the audio already passed on, because the resampler only moves forward. */
    fun skip(firstFrame: Long, frames: Int): Int = (count - firstFrame).coerceIn(0L, frames.toLong()).toInt()

    /** The audio up to [end] is passed on. */
    fun passed(end: Long) {
        count = end
        passedOn = true
    }
}
