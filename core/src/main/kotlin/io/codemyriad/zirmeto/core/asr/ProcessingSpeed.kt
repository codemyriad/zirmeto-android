package io.codemyriad.zirmeto.core.asr

object ProcessingSpeed {
    /** Plausible whole-job realtime speed range (0.05x to 200x realtime), rejecting corrupt or extreme readings. */
    const val MIN_REALTIME: Double = 0.05
    const val MAX_REALTIME: Double = 200.0
    private const val OLD_WEIGHT: Double = 0.75
    private const val NEW_WEIGHT: Double = 0.25

    /** Larger is faster: 60 s of audio processed in 30 s is 2x realtime. */
    fun realtime(audioMs: Long, elapsedMs: Long): Double? =
        if (audioMs > 0 && elapsedMs > 0) audioMs.toDouble() / elapsedMs else null

    /**
     * Folds a measured realtime speed into the persisted EMA (`old * 0.75 + new * 0.25`, matching `finalizationMs`).
     * Invalid or out-of-range measurements leave [previous] unchanged.
     */
    fun update(previous: Double?, measured: Double): Double? {
        if (!isValid(measured)) return previous
        return if (previous != null && isValid(previous)) {
            previous * OLD_WEIGHT + measured * NEW_WEIGHT
        } else {
            measured
        }
    }

    /**
     * Converts a realtime speed multiplier (`audioMs / elapsedMs`) into wall-time-per-audio-time (`1 / speed`),
     * returning null for invalid or out-of-range values.
     */
    fun rate(fromRealtime: Double?): Double? =
        if (fromRealtime != null && isValid(fromRealtime)) 1.0 / fromRealtime else null

    private fun isValid(speed: Double): Boolean = speed.isFinite() && speed in MIN_REALTIME..MAX_REALTIME
}
