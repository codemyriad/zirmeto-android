package io.codemyriad.zirmeto.core.speakers

/**
 * The speaker turns of a streaming diarization on the recording clock, window after window. Only overlapping
 * windows share a seam. A speech segment after a pause needs its first second, even far into the recording.
 */
class TurnHistory(restored: List<SpeakerTurn> = emptyList()) {
    private val history = restored.toMutableList()

    // At a cut, every turn we kept from earlier windows starts before the cut and ends by it.
    // Keep two such prefixes so a phrase can straddle the latest cut. Turns within a window,
    // including restored turns, can be in any order.
    private class Prefix(val untilMs: Long, val size: Int)

    private val none = Prefix(Long.MIN_VALUE, 0)
    private var previous = none
    private var latest = none

    private fun before(timeMs: Long): Prefix = when {
        latest.untilMs <= timeMs -> latest
        previous.untilMs <= timeMs -> previous
        else -> none
    }

    val turns: List<SpeakerTurn> get() = history.toList()

    /** The turns so far between [startMs] and [endMs], each relative to [startMs]. */
    fun between(startMs: Long, endMs: Long): List<SpeakerTurn> {
        if (endMs <= startMs) return emptyList()
        return buildList {
            for (index in before(startMs).size until history.size) {
                val turn = history[index]
                val from = maxOf(turn.startMs, startMs)
                val to = minOf(turn.endMs, endMs)
                if (to > from) add(SpeakerTurn(from - startMs, to - startMs, turn.speaker))
            }
        }
    }

    /** Adds the turns [found] in the window that starts at [startMs], each relative to that start. */
    fun add(found: List<SpeakerTurn>, startMs: Long, overlapping: Boolean) {
        val cut = startMs + SpeakerBudget.sharedPrefixMs(startMs, overlapping)
        // A rewind invalidates later cuts. Only the prefix at or before this cut is safe to skip.
        previous = before(cut)
        for (index in history.lastIndex downTo previous.size) {
            val old = history[index]
            if (old.startMs >= cut) {
                history.removeAt(index)
            } else if (old.endMs > cut) history[index] = old.copy(endMs = cut)
        }
        latest = Prefix(cut, history.size)
        history.addAll(
            found.map {
                it.copy(startMs = maxOf(cut, startMs + it.startMs), endMs = startMs + it.endMs)
            }.filter { it.endMs > it.startMs }
        )
    }
}
