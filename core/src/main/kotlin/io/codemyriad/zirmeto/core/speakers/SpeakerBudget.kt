package io.codemyriad.zirmeto.core.speakers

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
     * Floats a saved Sortformer streaming state may hold. The JNI side of `restoreStreamingState`
     * (scripts/streaming-diarization.patch) enforces the same bound as a literal: the patch is pinned by hash with
     * the AAR, so it does not name this constant, and SpeakerBudgetTest fails when the two differ.
     */
    const val DIARIZER_STATE_FLOATS = 200_000

    private const val FRAME_SAMPLES = 1280 // One 80 ms encoder frame.
    private const val LOOK_AHEAD_FRAMES = 40

    /** The audio of one call on a whole track that is kept: 24 s, the cache update period of the model. */
    const val TRACK_KEEP_SAMPLES = 300 * FRAME_SAMPLES

    /**
     * That audio and its look-ahead. One 10 ms feature frame below 340 encoder frames, because the native code adds an
     * encoder frame to whole ones and would then split the audio over two model calls.
     */
    const val TRACK_CALL_SAMPLES = (300 + LOOK_AHEAD_FRAMES) * FRAME_SAMPLES - 160

    /**
     * A saved streaming state (`SaveState` in scripts/streaming-diarization.patch) without its queue. After a full call
     * the queue holds exactly the look-ahead: the older frames have moved to the speaker cache.
     */
    fun forgetLookAhead(state: FloatArray): FloatArray {
        val queued = state[STATE_QUEUE].toInt()
        check(queued == LOOK_AHEAD_FRAMES) { "Unexpected speaker queue of $queued frames" }
        return state.copyOf(state.size - queued * state[STATE_WIDTH].toInt()).also { it[STATE_QUEUE] = 0f }
    }

    private const val STATE_WIDTH = 1
    private const val STATE_QUEUE = 4
}
