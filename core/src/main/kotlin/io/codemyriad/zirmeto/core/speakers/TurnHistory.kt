package io.codemyriad.zirmeto.core.speakers

/**
 * The speaker turns of a streaming diarization on the recording clock, window after window. Only overlapping
 * windows share a seam. A speech segment after a pause needs its first second, even far into the recording.
 */
class TurnHistory(restored: List<SpeakerTurn> = emptyList()) {
    private val history = restored.toMutableList()

    val turns: List<SpeakerTurn> get() = history.toList()

    /** The turns so far between [startMs] and [endMs], each relative to [startMs]. */
    fun between(startMs: Long, endMs: Long): List<SpeakerTurn> =
        history.filter { it.startMs < endMs && it.endMs > startMs }.map {
            it.copy(startMs = maxOf(it.startMs, startMs) - startMs, endMs = minOf(it.endMs, endMs) - startMs)
        }

    /** Adds the turns [found] in the window that starts at [startMs], each relative to that start. */
    fun add(found: List<SpeakerTurn>, startMs: Long, overlapping: Boolean) {
        val cut = startMs + SpeakerBudget.sharedPrefixMs(startMs, overlapping)
        for (index in history.indices.reversed()) {
            val old = history[index]
            if (old.startMs >= cut) {
                history.removeAt(index)
            } else if (old.endMs > cut) history[index] = old.copy(endMs = cut)
        }
        history.addAll(
            found.map {
                it.copy(startMs = maxOf(cut, startMs + it.startMs), endMs = startMs + it.endMs)
            }.filter { it.endMs > it.startMs }
        )
    }
}
