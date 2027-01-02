package io.codemyriad.zirmeto.core.export

import io.codemyriad.zirmeto.core.format.Word
import java.util.PriorityQueue
import kotlin.math.abs

/** A viewer paragraph member. Indices always refer to the unchanged canonical word list. */
data class ReadingMember(
    val wordIndices: List<Int>,
    val interjectionSpeaker: String? = null,
    val crosstalk: Boolean = false,
)

/** One reading paragraph; a turn's paragraphs stay together even during competing speech. */
data class ReadingRow(
    val key: Int,
    val turnKey: Int,
    val speaker: String,
    val startMs: Long,
    val endMs: Long,
    val members: List<ReadingMember>,
    val over: List<String>,
    val continuation: Boolean,
    val crosstalk: Boolean,
)

/** A whole speaker run, including runs rendered as interjections (for statistics, never as extra rows). */
data class ReadingRun(
    val speaker: String,
    val startMs: Long,
    val endMs: Long,
    val audibleMs: Long,
    val wordIndices: List<Int>,
)

/** [words] can have shorter display spans. [canonicalWords] keeps the original times at the same indices. */
data class ReadingTranscript(
    val words: List<Word>,
    val rows: List<ReadingRow>,
    val runs: List<ReadingRun>,
    internal val canonicalWords: List<Word>,
)

/**
 * Kotlin port of gocassini 1111155: portable.ts readable grouping/merging, meetingExport timing repair,
 * overlap.ts buildTranscriptRows, and MeetingView's 60-second continuation rule. No Android dependencies.
 * Group in file order, repair display spans, then stable-sort BLOCKS, never the canonical words.
 */
@Suppress("TooManyFunctions") // Keep both projections on the same viewer algorithm.
object ReadingTurns {
    private const val HARD_GAP_MS = 4200L
    private const val SOFT_GAP_MS = 2200L
    private const val TARGET_WORDS = 96
    private const val TARGET_MS = 45_000L
    private const val MAX_WORDS = 140
    private const val MAX_MS = 90_000L
    private const val MIN_WORDS = 18
    private const val MIN_MS = 8000L
    private const val CONTINUATION_MS = 60_000L
    private const val MEDIAN_SAMPLE_WORDS = 8
    private const val FALLBACK_MEDIAN_MS = 250.0
    private const val FINAL_WORD_MS = 1000.0
    private const val MEDIAN_FACTOR = 4
    private const val SEAM_MS = 400L
    private const val SEAM_TOUCH_MS = 20L
    private const val INTERJECTION_MS = 2000L
    private const val SIDE_GAP_MS = 500L
    private const val OVERLAP_MS = 150L
    private const val MAX_ENCLOSED_HOST_FRAGMENTS = 1
    private const val MAX_HOST_STARTS_INSIDE = 2
    private const val KEY_DIGITS = 6

    private val sentenceEnd = Regex("[.!?][\"')\\]]*$")
    private val wordLike = Regex("[\\p{L}\\p{N}]")
    private val terminal = Regex("[.?!,;:…。．！？；：，、।॥؛؟][)\\]}\"'’”»›」』〉》]*$")

    // Viewer buildTranscriptRows, in reference order.
    @Suppress("CyclomaticComplexMethod", "ComplexCondition")
    fun of(
        words: List<Word>,
        endsBoundedByAudio: Boolean = false,
        lowConfidenceWords: Set<Int> = emptySet(),
    ): ReadingTranscript {
        val prepared = Prepared(words, endsBoundedByAudio)
        val effective = prepared.effective
        val ordered = prepared.ordered
        val spans = prepared.spans
        val runs = prepared.runs
        val nested = nest(runs, spans)
        val replies = nested.keys.groupBy { nested.getValue(it).before.key }
        val over = competing(runs, nested, spans)
        val positions = ordered.withIndex().associate { it.value.key to it.index }
        val rows = ArrayList<ReadingRow>()
        for (run in runs) {
            if (run in nested) continue
            val members = run.blocks.flatMap { block ->
                listOf(Part(listOf(block))) + replies[block.key].orEmpty()
                    .map { Part(it.blocks, it.speaker) }
            }
            val paragraphs = ArrayList<MutableList<Part>>()
            var current = ArrayList<Part>()
            var previous: Block? = null
            for (member in members) {
                if (member.speaker == null && previous != null && current.lastOrNull()?.speaker == null &&
                    positions.getValue(member.blocks.first().key) == positions.getValue(previous.key) + 1
                ) {
                    paragraphs += current
                    current = ArrayList()
                }
                current += member
                if (member.speaker == null) previous = member.blocks.single()
            }
            if (current.isNotEmpty()) paragraphs += current
            paragraphs.forEachIndexed { index, paragraph ->
                val blocks = paragraph.flatMap { it.blocks }
                val own = paragraph.filter { it.speaker == null }.flatMap { it.blocks }.flatMap { it.indices }
                val start = blocks.minOf { it.start }
                val prior = rows.lastOrNull()
                rows += ReadingRow(
                    key = if (index == 0) run.blocks.first().key else blocks.first().key,
                    turnKey = run.blocks.first().key,
                    speaker = run.speaker,
                    startMs = start,
                    endMs = blocks.maxOf { it.end },
                    members = paragraph.map { part ->
                        val indices = part.blocks.flatMap { it.indices }
                        ReadingMember(indices, part.speaker, part.speaker != null && indices.all { it in lowConfidenceWords })
                    },
                    over = if (index == 0) over[run].orEmpty() else emptyList(),
                    continuation = prior != null && prior.speaker == run.speaker && start - prior.endMs <= CONTINUATION_MS,
                    crosstalk = own.isNotEmpty() && own.all { it in lowConfidenceWords },
                )
            }
        }
        return ReadingTranscript(
            effective,
            rows,
            runs.map { it.project(spans) },
            canonicalWords = words,
        )
    }

    /** Whole runs, including interjection speakers, without computing unused reading rows or overlap labels. */
    fun wholeRuns(words: List<Word>, endsBoundedByAudio: Boolean = false): List<ReadingRun> {
        val prepared = Prepared(words, endsBoundedByAudio)
        return prepared.runs.map { it.project(prepared.spans) }
    }

    /** Both projections share the viewer's grouping, timing repair, audible spans and run assembly. */
    private class Prepared(words: List<Word>, endsBoundedByAudio: Boolean) {
        private val grouped = readableBlocks(words)
        val effective = if (endsBoundedByAudio) words else repair(words, grouped)
        val ordered = grouped.map { block ->
            if (effective === words || block.indices.none { effective[it] !== words[it] }) {
                block
            } else {
                block.copy(end = maxOf(block.start, minOf(block.end, block.indices.maxOf { effective[it].endMs })))
            }
        }.sortedBy { it.start }
        val spans = ordered.associateWith { block ->
            merge(
                block.indices.mapNotNull { index ->
                    effective[index].let { if (it.endMs > it.startMs) Span(it.startMs, it.endMs) else null }
                },
            ).ifEmpty { if (block.end > block.start) listOf(Span(block.start, block.end)) else emptyList() }
        }
        val runs = buildRuns(ordered, spans)
    }

    private data class Block(val speaker: String, val start: Long, val end: Long, val indices: List<Int>) {
        val key: Int get() = indices.first()
    }
    private data class Span(val start: Long, val end: Long)
    private data class Part(val blocks: List<Block>, val speaker: String? = null)
    private class Run(
        val speaker: String,
        val blocks: MutableList<Block>,
        val start: Long,
        var end: Long,
        val attested: Boolean,
        var lastPosition: Int,
    ) {
        fun spans(spans: Map<Block, List<Span>>): List<Span> = merge(blocks.flatMap { spans.getValue(it) })
        fun project(spans: Map<Block, List<Span>>): ReadingRun =
            ReadingRun(speaker, start, end, total(this.spans(spans)), blocks.flatMap { it.indices })
    }
    private data class Nest(val host: Run, val before: Block, val beforeEnd: Long) {
        fun preferredTo(other: Nest?): Boolean =
            other == null || beforeEnd > other.beforeEnd ||
                (beforeEnd == other.beforeEnd && host.end - host.start > other.host.end - other.host.start)
    }

    // Exact portable.ts grouping and small-block merge predicates.
    @Suppress("CyclomaticComplexMethod", "ComplexCondition")
    private fun readableBlocks(words: List<Word>): List<Block> {
        val grouped = ArrayList<Block>()
        var from = 0
        while (from < words.size) {
            var to = from + 1
            while (to < words.size) {
                val first = words[from]
                val previous = words[to - 1]
                val next = words[to]
                val gap = maxOf(0, next.startMs - previous.endMs)
                val target = to - from >= TARGET_WORDS || previous.endMs - first.startMs >= TARGET_MS
                if (next.speaker != first.speaker || gap > HARD_GAP_MS || next.endMs - first.startMs > MAX_MS ||
                    to - from + 1 > MAX_WORDS || (target && (sentenceEnd.containsMatchIn(previous.text) || gap >= SOFT_GAP_MS))
                ) {
                    break
                }
                to++
            }
            grouped += Block(words[from].speaker, words[from].startMs, words[to - 1].endMs, (from until to).toList())
            from = to
        }
        val merged = ArrayList<Block>()
        for (block in grouped) {
            val prior = merged.lastOrNull()
            val small = prior != null && (
                prior.indices.size < MIN_WORDS || block.indices.size < MIN_WORDS ||
                    prior.end - prior.start < MIN_MS || block.end - block.start < MIN_MS
                )
            if (prior != null && prior.speaker == block.speaker && block.start - prior.end <= HARD_GAP_MS &&
                prior.indices.size + block.indices.size <= MAX_WORDS && block.end - prior.start <= MAX_MS && small
            ) {
                merged[merged.lastIndex] = prior.copy(end = block.end, indices = prior.indices + block.indices)
            } else {
                merged += block
            }
        }
        return merged
    }

    // A word atom includes every following punctuation token up to the next word in the block.
    private fun terminalAtoms(words: List<Word>, blocks: List<Block>, startsWord: BooleanArray): List<List<Int>> {
        val candidates = ArrayList<List<Int>>()
        for (block in blocks) {
            val indices = block.indices
            var index = 0
            while (index < indices.size) {
                val first = indices[index]
                if (!startsWord[first]) {
                    index++
                    continue
                }
                var end = index + 1
                while (end < indices.size && !startsWord[indices[end]]) end++
                val text = if (end == index + 1) {
                    words[first].text
                } else {
                    indices.subList(index, end).joinToString("") { words[it].text }
                }
                if (text.lastOrNull()?.isLetterOrDigit() != true && terminal.containsMatchIn(text)) {
                    candidates += indices.subList(index, end)
                }
                index = end
            }
        }
        return candidates
    }

    // candidateRuns and budgetsBySpeaker over canonical one-word atoms.
    private fun repair(words: List<Word>, blocks: List<Block>): List<Word> {
        val startsWord = BooleanArray(words.size) {
            val text = words[it].text
            // The regex also covers supplementary characters and numbers such as fractions.
            text.any(Char::isLetterOrDigit) || wordLike.containsMatchIn(text)
        }
        val candidates = terminalAtoms(words, blocks, startsWord)
        val effective = words.toMutableList()
        // Every speaker gets at least this much time. Check the full span, even for out-of-order words.
        val needsBudget = candidates.any { atom ->
            atom.maxOf { words[it].endMs } - atom.minOf { words[it].startMs } > FINAL_WORD_MS.toLong()
        }
        if (!needsBudget) return effective

        // Short terminal words still stay out of the samples when a longer word needs repair.
        val excluded = candidates.mapTo(HashSet()) { it.first() }
        val durations = words.indices.filter {
            startsWord[it] && it !in excluded && words[it].endMs > words[it].startMs
        }.groupBy { words[it].speaker }
            .mapValues { (_, indices) -> indices.map { words[it].endMs - words[it].startMs } }
        fun median(values: List<Long>): Double {
            val sorted = values.sorted()
            return (sorted[(sorted.size - 1) / 2].toDouble() + sorted[sorted.size / 2]) / 2
        }
        val all = durations.values.flatten()
        val meeting = if (all.size >= MEDIAN_SAMPLE_WORDS) median(all) else FALLBACK_MEDIAN_MS
        val budgets = durations.mapValues { (_, own) ->
            val reference = if (own.size >= MEDIAN_SAMPLE_WORDS) median(own) else meeting
            maxOf(FINAL_WORD_MS, MEDIAN_FACTOR * reference).toLong()
        }
        val fallback = maxOf(FINAL_WORD_MS, MEDIAN_FACTOR * meeting).toLong()
        for (candidate in candidates) {
            val first = candidate.first()
            val budget = budgets[words[first].speaker] ?: fallback
            val start = candidate.minOf { words[it].startMs }
            if (candidate.maxOf { words[it].endMs } - start <= budget) continue
            for (index in candidate) {
                val word = words[index]
                effective[index] = word.copy(endMs = maxOf(word.startMs, minOf(word.endMs, start + budget)))
            }
        }
        return effective
    }

    // All four gates in viewer buildTurnRuns must hold.
    @Suppress("ComplexCondition")
    private fun buildRuns(ordered: List<Block>, spans: Map<Block, List<Span>>): List<Run> {
        val runs = ArrayList<Run>()
        val open = HashMap<String, Run>()
        for ((position, block) in ordered.withIndex()) {
            val audible = spans.getValue(block)
            val run = open[block.speaker]
            if (run != null && audible.isNotEmpty() && run.attested && abs(audible.first().start - run.end) <= SEAM_MS &&
                continuity(run, position, ordered, spans)
            ) {
                run.blocks += block
                run.end = maxOf(run.end, audible.last().end)
                run.lastPosition = position
            } else {
                val fresh = Run(
                    block.speaker,
                    arrayListOf(block),
                    audible.firstOrNull()?.start ?: block.start,
                    audible.lastOrNull()?.end ?: block.end,
                    audible.isNotEmpty(),
                    position,
                )
                runs += fresh
                open[block.speaker] = fresh
            }
        }
        return runs
    }

    // Skip same-speaker or unattested intervening blocks as in the reference.
    @Suppress("LoopWithTooManyJumpStatements", "ReturnCount")
    private fun continuity(run: Run, position: Int, ordered: List<Block>, spans: Map<Block, List<Span>>): Boolean {
        if (position == run.lastPosition + 1) return true
        var attested = false
        val before = spans.getValue(run.blocks.last())
        val after = spans.getValue(ordered[position])
        for (index in run.lastPosition + 1 until position) {
            val between = ordered[index]
            if (between.speaker == run.speaker) continue
            val speech = spans.getValue(between)
            if (speech.isEmpty()) continue
            attested = true
            val touching = speech.any { a ->
                (before + after).any { b -> maxOf(a.start, b.start) - minOf(a.end, b.end) <= SEAM_TOUCH_MS }
            }
            if (touching) return true
        }
        return !attested
    }

    // The viewer's bestHostFor tie goes to the first host in run order.
    private fun nest(runs: List<Run>, spans: Map<Block, List<Span>>): Map<Run, Nest> {
        if (runs.none { it.blocks.size > 1 }) return emptyMap()
        val replies = runs.filter { it.attested && total(it.spans(spans)) <= INTERJECTION_MS }.sortedBy { it.start }
        val candidates = HashMap<Run, Nest>()
        if (replies.isNotEmpty()) {
            for (host in runs) {
                if (host.blocks.size > 1) placeReplies(host, spans, replies, candidates)
            }
        }
        // Exclude parents that are themselves candidates. Keep run order for replies starting together.
        val accepted = LinkedHashMap<Run, Nest>()
        for (reply in replies) {
            val place = candidates[reply] ?: continue
            if (place.host !in candidates) accepted[reply] = place
        }
        return accepted
    }

    @Suppress("LoopWithTooManyJumpStatements")
    private fun placeReplies(
        host: Run,
        spans: Map<Block, List<Span>>,
        replies: List<Run>,
        candidates: MutableMap<Run, Nest>,
    ) {
        // buildRuns joins blocks only when both sides have audible speech.
        val bounds = host.blocks.map { block ->
            val audible = spans.getValue(block)
            Span(audible.first().start, audible.last().end)
        }
        val ordered = bounds.sortedBy { it.start }
        // The last block starting strictly before a reply must have every later start at or
        // after that reply. A silent leading word can put audible starts out of block order.
        var through = bounds.last().start
        for (i in bounds.lastIndex - 1 downTo 0) {
            val before = bounds[i]
            if (before.start >= through) continue
            for (j in replies.firstAfter(before.start) { it.start } until replies.size) {
                val reply = replies[j]
                if (reply.start > through || reply.start - before.end > SIDE_GAP_MS) break
                if (!host.canHold(reply, bounds[i + 1].start, ordered)) continue
                val place = Nest(host, host.blocks[i], before.end)
                if (place.preferredTo(candidates[reply])) candidates[reply] = place
            }
            through = before.start
        }
    }

    private fun Run.canHold(reply: Run, afterStart: Long, ordered: List<Span>): Boolean {
        if (speaker == reply.speaker || reply.end > end) return false
        return afterStart - reply.end <= SIDE_GAP_MS && fitsHostFragments(ordered, reply)
    }

    private inline fun <T> List<T>.firstAfter(time: Long, start: (T) -> Long): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (start(this[mid]) <= time) low = mid + 1 else high = mid
        }
        return low
    }

    /**
     * Allow a brief multi-word acknowledgement to span at most one enclosed host fragment plus the resuming host tail,
     * while rejecting a speaker who weaves through the host across multiple restarts.
     */
    private fun fitsHostFragments(ordered: List<Span>, reply: Run): Boolean {
        var enclosed = 0
        val first = ordered.firstAfter(reply.start) { it.start }
        for (index in first until ordered.size) {
            val fragment = ordered[index]
            if (fragment.start > reply.end) break
            if (index - first >= MAX_HOST_STARTS_INSIDE) return false
            if (fragment.end <= reply.end) enclosed++
        }
        return enclosed <= MAX_ENCLOSED_HOST_FRAGMENTS
    }

    private fun competing(runs: List<Run>, nested: Map<Run, Nest>, spans: Map<Block, List<Span>>): Map<Run, List<String>> {
        data class Envelope(val index: Int, val run: Run, val start: Long, val end: Long)
        data class Collision(val left: Run, val right: Run, val ms: Long, val leftIndex: Int, val rightIndex: Int)
        val collisions = ArrayList<Collision>()
        val audible = runs.associateWith { it.spans(spans) }
        val ordered = runs.withIndex().mapNotNull { (index, run) ->
            val pool = audible.getValue(run)
            if (pool.isEmpty()) null else Envelope(index, run, pool.first().start, pool.last().end)
        }.sortedWith(compareBy<Envelope> { it.start }.thenBy { it.index })
        val active = LinkedHashMap<Int, Envelope>()
        val ending = PriorityQueue(compareBy<Envelope> { it.end }.thenBy { it.index })
        for (current in ordered) {
            // Half-open envelopes that ended cannot contribute any audible intersection.
            while (ending.isNotEmpty() && ending.peek().end <= current.start) {
                active.remove(ending.remove().index)
            }
            for (previous in active.values) {
                val left = if (previous.index < current.index) previous else current
                val right = if (left === previous) current else previous
                if (left.run.speaker == right.run.speaker || nested[left.run]?.host === right.run ||
                    nested[right.run]?.host === left.run
                ) {
                    continue
                }
                val ms = intersectionMs(audible.getValue(left.run), audible.getValue(right.run))
                if (ms >= OVERLAP_MS) collisions += Collision(left.run, right.run, ms, left.index, right.index)
            }
            active[current.index] = current
            ending += current
        }
        val over = HashMap<Run, MutableList<String>>()
        val largestFirst = collisions.sortedWith(
            compareByDescending<Collision> { it.ms }.thenBy {
                it.left.blocks.first().key.toString().padStart(KEY_DIGITS, '0')
            }.thenBy { it.leftIndex }.thenBy { it.rightIndex },
        )
        for (collision in largestFirst) {
            over.getOrPut(collision.left) { arrayListOf() }.add(collision.right.speaker)
            over.getOrPut(collision.right) { arrayListOf() }.add(collision.left.speaker)
        }
        return over.mapValues { it.value.distinct() }
    }

    /** Merged, ordered interval pools: reject disjoint envelopes, then intersect in one linear pass. */
    private fun intersectionMs(left: List<Span>, right: List<Span>): Long {
        val empty = left.isEmpty() || right.isEmpty()
        val disjoint = empty || left.last().end <= right.first().start || right.last().end <= left.first().start
        if (disjoint) return 0
        var a = 0
        var b = 0
        var total = 0L
        while (a < left.size && b < right.size) {
            total += maxOf(0, minOf(left[a].end, right[b].end) - maxOf(left[a].start, right[b].start))
            if (left[a].end <= right[b].end) a++ else b++
        }
        return total
    }

    private fun merge(intervals: List<Span>): List<Span> {
        val merged = ArrayList<Span>()
        for (span in intervals.sortedBy { it.start }) {
            val prior = merged.lastOrNull()
            if (prior != null && span.start <= prior.end) {
                merged[merged.lastIndex] = Span(prior.start, maxOf(prior.end, span.end))
            } else {
                merged += span
            }
        }
        return merged
    }

    private fun total(spans: List<Span>): Long = spans.sumOf { it.end - it.start }
}
