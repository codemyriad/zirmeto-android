package io.codemyriad.zirmeto.core.library

import io.codemyriad.zirmeto.core.export.ReadingTranscript
import io.codemyriad.zirmeto.core.export.ReadingTurns
import io.codemyriad.zirmeto.core.format.Word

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
    private val atoms: List<Atom>,
    private val atomByCanonical: IntArray,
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
        val first = if (atoms.isEmpty()) null else startAtom(atMs, fallbackToLast)
        if (first == null) return null
        val firstWord = atoms[first].word
        val speakerId = firstWord.speaker
        val speakerLabel = labels[speakerId] ?: speakerId
        val text = StringBuilder()
        var next = first
        while (next < atoms.size) {
            val atom = atoms[next]
            val prefix = if (next == first && atom.chipLabel != null) "(${atom.chipLabel}: " else atom.prefix
            val part = prefix + atom.word.text + atom.suffix
            val budgetReached = next > first && text.length + 1 + part.length + atom.closingIfCut.length > LIMIT
            if (budgetReached || (next > first && atom.row != atoms[next - 1].row)) break
            if (next > first) text.append(' ')
            text.append(part)
            next++
        }
        text.append(atoms[next - 1].closingIfCut)
        return MomentPreview(
            speakerId = speakerId,
            speakerLabel = speakerLabel,
            text = text.toString(),
        )
    }

    private fun startAtom(atMs: Long, fallbackToLast: Boolean): Int? {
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
        return canonical?.let { atomByCanonical[it].takeIf { idx -> idx >= 0 } ?: 0 }
    }

    private data class Atom(
        val canonical: Int,
        val row: Int,
        val word: Word,
        val prefix: String,
        val suffix: String,
        val chipLabel: String?,
    ) {
        val closingIfCut: String get() = if (chipLabel != null && suffix.isEmpty()) ")" else ""
    }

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
            val atoms = buildAtoms(reading, labels)
            val atomByCanonical = IntArray(words.size) { -1 }
            for (i in atoms.indices) {
                atomByCanonical[atoms[i].canonical] = i
            }
            // BUG-CLASSES #6: zero-duration words are not audible evidence; fall back to all words if none have duration.
            val audible = words.indices.filter { words[it].endMs > words[it].startMs }
            val candidates = audible.ifEmpty { words.indices.toList() }
            val sorted = candidates.sortedBy { words[it].startMs }.toIntArray()
            val maxEnd = LongArray(sorted.size)
            var runningMax = Long.MIN_VALUE
            for (i in sorted.indices) {
                val end = words[sorted[i]].endMs
                if (end > runningMax) runningMax = end
                maxEnd[i] = runningMax
            }
            return MomentPreviewIndex(atoms, atomByCanonical, sorted, maxEnd, labels)
        }

        private fun buildAtoms(reading: ReadingTranscript, labels: Map<String, String>): List<Atom> {
            val out = ArrayList<Atom>(reading.words.size)
            for (row in reading.rows) {
                for (member in row.members) {
                    val label = member.interjectionSpeaker?.let { labels[it] ?: it }
                    val indices = member.wordIndices
                    for (index in indices.indices) {
                        val canonical = indices[index]
                        out += Atom(
                            canonical = canonical,
                            row = row.key,
                            word = reading.words[canonical],
                            prefix = if (label != null && index == 0) "($label: " else "",
                            suffix = if (label != null && index == indices.lastIndex) ")" else "",
                            chipLabel = label,
                        )
                    }
                }
            }
            return out
        }
    }
}
