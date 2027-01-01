package io.codemyriad.zirmeto.core.library

import io.codemyriad.zirmeto.core.format.Word

/** Playback order, with equal starts in file order. Do not reorder the stored words. */
fun List<Word>.indicesByStart(): IntArray {
    var previous = Long.MIN_VALUE
    for (word in this) {
        if (word.startMs < previous) {
            // sortedBy is stable. Only a transcript with a backwards step needs the sort.
            return indices.sortedBy { this[it].startMs }.toIntArray()
        }
        previous = word.startMs
    }
    return IntArray(size) { it }
}

/** Moment previews skip silent words unless there is no audible evidence at all. */
internal fun List<Word>.audibleIndicesByStart(): IntArray {
    val order = indicesByStart()
    var count = 0
    for (index in order) {
        val word = this[index]
        if (word.endMs > word.startMs) order[count++] = index
    }
    // With no audible words the array still contains the original order.
    return if (count == 0 || count == size) order else order.copyOf(count)
}
