package io.codemyriad.zirmeto.core.library

import io.codemyriad.zirmeto.core.export.ReadingTranscript
import io.codemyriad.zirmeto.core.export.ReadingTurns
import io.codemyriad.zirmeto.core.format.Word
import java.util.BitSet

/** One-line speaker + words preview around a marked moment's `atMs` (D116, D84). */
data class MomentPreview(
    val speakerId: String,
    val speakerLabel: String,
    val text: String,
)

/**
 * Precomputed index for resolving marked-moment previews in O(log N) per moment after one O(N log N) build
 * (BUG-CLASSES #1 long inputs, #4 start-sorted lookup, #6 zero-duration words, #10 chip closing & speaker labels).
 */
class MomentPreviewIndex private constructor(
    private val display: Display,
    private val sortedIndices: IntArray,
    private val maxEndUpTo: LongArray,
    private val labels: Map<String, String>,
) {
    /**
     * Resolves the 1-line speaker/words preview at [atMs], or null when the transcript has no words (or when
     * [fallbackToLast] is false and [atMs] is at or past the latest transcribed word).
     *
     * Uses the earliest start-sorted audible word with `endMs > atMs` (falling back to the last word when [atMs]
     * is past the end of speech and [fallbackToLast] is true). Any inline reply chip cut by the character budget
     * closes its `)`.
     */
    fun at(atMs: Long, fallbackToLast: Boolean = true): MomentPreview? {
        val first = if (display.words.isEmpty()) null else startPosition(atMs, fallbackToLast)
        if (first == null) return null
        val speakerId = display.words[first].speaker
        val speakerLabel = labels[speakerId] ?: speakerId
        val text = StringBuilder(display.text(first, start = true))
        var next = first + 1
        while (next < display.words.size && !display.paragraphStarts[next]) {
            val part = display.text(next, start = false)
            if (text.length + 1 + part.length + display.closingIfCut(next).length > LIMIT) break
            text.append(' ').append(part)
            next++
        }
        text.append(display.closingIfCut(next - 1))
        return MomentPreview(
            speakerId = speakerId,
            speakerLabel = speakerLabel,
            text = text.toString(),
        )
    }

    private fun startPosition(atMs: Long, fallbackToLast: Boolean): Int? {
        if (atMs <= 0L || sortedIndices.isEmpty()) return 0
        var low = 0
        var high = maxEndUpTo.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (maxEndUpTo[mid] <= atMs) low = mid + 1 else high = mid
        }
        val canonical = when {
            low < sortedIndices.size -> sortedIndices[low]
            fallbackToLast -> sortedIndices.last()
            else -> null
        }
        return canonical?.let { display.byCanonical[it].takeIf { idx -> idx >= 0 } ?: 0 }
    }

    /** Snapshot word references in reading order. Only an inline reply needs a label and word bounds. */
    private class Display(reading: ReadingTranscript, labels: Map<String, String>) {
        val words = ArrayList<Word>(reading.words.size)
        val replies = ArrayList<Reply?>(reading.words.size)
        val paragraphStarts = BitSet(reading.words.size)
        val byCanonical = IntArray(reading.canonicalWords.size) { -1 }

        init {
            var previousRow = 0
            for (row in reading.rows) {
                for (member in row.members) {
                    val indices = member.wordIndices
                    if (indices.isEmpty()) continue
                    if (words.isEmpty() || row.key != previousRow) paragraphStarts.set(words.size)
                    previousRow = row.key
                    val reply = member.interjectionSpeaker?.let {
                        Reply(words.size, words.size + indices.lastIndex, labels[it] ?: it)
                    }
                    for (i in indices.indices) {
                        val canonical = indices[i]
                        byCanonical[canonical] = words.size
                        words += reading.words[canonical]
                        replies += reply
                    }
                }
            }
        }

        fun text(position: Int, start: Boolean): String {
            val word = words[position].text
            val reply = replies[position] ?: return word
            val prefix = if (start || position == reply.first) "(${reply.label}: " else ""
            return prefix + word + if (position == reply.last) ")" else ""
        }

        fun closingIfCut(position: Int): String {
            val reply = replies[position] ?: return ""
            return if (position < reply.last) ")" else ""
        }
    }

    private class Reply(val first: Int, val last: Int, val label: String)

    companion object {
        /** Approximate 1-line preview budget in UTF-16 units; matches [PreviewText.LIMIT] style. */
        const val LIMIT = 120

        fun build(
            words: List<Word>,
            labels: Map<String, String>,
            endsBoundedByAudio: Boolean = false,
        ): MomentPreviewIndex = build(ReadingTurns.of(words, endsBoundedByAudio), labels)

        /** Reuse the displayed paragraphs, but look up marked times on the original audio spans. */
        fun build(reading: ReadingTranscript, labels: Map<String, String>): MomentPreviewIndex {
            val words = reading.canonicalWords
            val display = Display(reading, labels)
            // BUG-CLASSES #6: zero-duration words are not audible evidence; fall back to all words if none have duration.
            val sorted = words.audibleIndicesByStart()
            val maxEnd = LongArray(sorted.size)
            var runningMax = Long.MIN_VALUE
            for (i in sorted.indices) {
                val end = words[sorted[i]].endMs
                if (end > runningMax) runningMax = end
                maxEnd[i] = runningMax
            }
            return MomentPreviewIndex(display, sorted, maxEnd, labels)
        }
    }
}
