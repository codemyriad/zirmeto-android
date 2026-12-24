package io.codemyriad.zirmeto.core.speakers

import io.codemyriad.zirmeto.core.audio.Limits

/** The speaker limits that several components must agree on, in one place. */
object SpeakerBudget {
    /** Speakers the Sortformer model tells apart (slots 0..7), and speakers the voice-clip cache keeps. */
    const val MAX_SPEAKERS = 8

    /** Seconds of clean clips kept per speaker for its voiceprint. */
    const val SECONDS_PER_SPEAKER = 45

    /** Turns of an earlier window are kept up to this far into the next window, which overlaps it. */
    const val TURN_OVERLAP_MS = 1000L

    /** Both the turn history and the voice clips leave this prefix to the preceding window. */
    fun sharedPrefixMs(startMs: Long, overlapping: Boolean): Long =
        if (overlapping && startMs > 0) TURN_OVERLAP_MS else 0L

    /**
     * The most 16 kHz samples that fit in one call of the Sortformer model: 27.19 s. The model takes 340 frames of
     * 80 ms, and the native code adds a frame to the whole ones. A longer window costs a second call for the few frames
     * left over. That call reads all the saved speaker context again and can mix speakers up.
     */
    const val ONE_CALL_SAMPLES = 340 * 1280 - 160

    /**
     * How many samples at the start of a window of [size] samples the diarizer skips, so that the rest fits in one
     * call. Only audio that the preceding window already labelled is skipped, never more than [sharedPrefixMs].
     */
    fun repeatToSkip(size: Int, startMs: Long, overlapping: Boolean): Int {
        val shared = (sharedPrefixMs(startMs, overlapping) * Limits.ASR_RATE / MS_PER_SECOND).toInt()
        return (size - ONE_CALL_SAMPLES).coerceIn(0, shared)
    }

    /**
     * Floats a saved Sortformer streaming state may hold. The JNI side of `restoreStreamingState`
     * (scripts/streaming-diarization.patch) enforces the same bound as a literal: the patch is pinned by hash with
     * the AAR, so it does not name this constant, and SpeakerBudgetTest fails when the two differ.
     */
    const val DIARIZER_STATE_FLOATS = 200_000

    private const val MS_PER_SECOND = 1000L
}
