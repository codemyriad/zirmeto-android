package io.codemyriad.zirmeto.core.asr

/**
 * How fast this phone makes a whole transcript with one speech model: reading, words, speakers and saving. Kept as
 * audio seconds for each 1000 s of work, so "3.7 times faster than real time" is 3700.
 */
object JobSpeed {
    /** Shorter recordings say little: loading the models takes most of their time. */
    const val MIN_AUDIO_MS = 180_000L
    private const val SCALE = 1000L
    private const val OLD_WEIGHT = 3
    private const val WEIGHTS = 4

    /**
     * The speed of one finished job, or null when it cannot stand for the next one. Only [unbroken] jobs count: a
     * resumed job, or one that work during the recording gave a head start, does not show its real time.
     */
    fun measured(audioMs: Long, elapsedMs: Long, unbroken: Boolean): Long? =
        if (unbroken && audioMs >= MIN_AUDIO_MS && elapsedMs > 0) audioMs * SCALE / elapsedMs else null

    /** Folds a new measure into the [known] speed; one slow job on a hot phone moves it by a quarter. */
    fun folded(known: Long?, measured: Long): Long =
        if (known == null) measured else (known * OLD_WEIGHT + measured) / WEIGHTS

    /** The expected time for [audioMs] of audio at [speed]. */
    fun expectedMs(audioMs: Long, speed: Long): Long = audioMs * SCALE / speed.coerceAtLeast(1)
}
