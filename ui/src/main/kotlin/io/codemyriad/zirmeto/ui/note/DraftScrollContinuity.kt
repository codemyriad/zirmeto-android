@file:Suppress("FunctionNaming", "MatchingDeclarationName") // Composable continuity effect.

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Where the user was reading in the draft before transcription finished. */
internal data class DraftScrollAnchor(val turnId: String, val startMs: Long, val offset: Int)

/** The latest timestamp (ms) covered by [turn], using the precomputed [TurnUi.endMs] when available. */
internal fun turnEndMs(turn: TurnUi): Long = turn.endMs
    ?: maxOf(turn.startMs, turn.words.maxOfOrNull { maxOf(it.startMs, it.endMs) } ?: turn.startMs)

/**
 * Start-sorted timestamp index over [TurnUi] rows retaining their original display indices, supporting O(log n)
 * lookup for marked moments even when turns overlap, contain zero-duration words, or appear out of chronological
 * start order (for example when `ReadingTurns` keeps a speaker's paragraphs together during competing speech).
 */
internal class TurnTimeIndex private constructor(
    private val starts: LongArray,
    private val ends: LongArray,
    private val prefixMaxEnds: LongArray,
    private val displayIndices: IntArray,
) {
    /**
     * The display index of the first turn (in start-sorted order) covering [atMs], or null when no turn covers [atMs]
     * (before the first spoken turn, inside a silence gap between turns, or past the latest transcribed word).
     */
    fun coveredTurnIndex(atMs: Long): Int? {
        val hi = lastIndexAtOrBefore(atMs)
        if (hi < 0 || prefixMaxEnds[hi] < atMs) return null
        val lo = firstIndexWithMaxEndAtLeast(atMs, hi)
        var result: Int? = null
        var i = lo
        while (i <= hi && result == null) {
            val start = starts[i]
            val end = ends[i]
            if (atMs in start..end && (end > atMs || start == atMs)) result = displayIndices[i]
            i++
        }
        return result
    }

    private fun lastIndexAtOrBefore(atMs: Long): Int {
        var lo = 0
        var hi = starts.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= atMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun firstIndexWithMaxEndAtLeast(atMs: Long, maxHi: Int): Int {
        var lo = 0
        var hi = maxHi
        var ans = maxHi
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (prefixMaxEnds[mid] >= atMs) {
                ans = mid
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return ans
    }

    companion object {
        fun build(turns: List<TurnUi>): TurnTimeIndex {
            val n = turns.size
            val order = turns.indices.sortedWith(compareBy<Int>({ turns[it].startMs }, { it }))
            val starts = LongArray(n)
            val ends = LongArray(n)
            val prefixMaxEnds = LongArray(n)
            val displayIndices = IntArray(n)
            var runningMax = Long.MIN_VALUE
            for (k in 0 until n) {
                val displayIndex = order[k]
                val turn = turns[displayIndex]
                val end = turnEndMs(turn)
                starts[k] = turn.startMs
                ends[k] = end
                displayIndices[k] = displayIndex
                if (end > runningMax) runningMax = end
                prefixMaxEnds[k] = runningMax
            }
            return TurnTimeIndex(starts, ends, prefixMaxEnds, displayIndices)
        }
    }
}

/**
 * The display index of the turn in [turns] covering [atMs], or null when no turn covers [atMs] (before the first
 * spoken turn, inside a silence gap between turns, or past the latest transcribed word).
 */
internal fun coveredTurnIndex(turns: List<TurnUi>, atMs: Long): Int? =
    TurnTimeIndex.build(turns).coveredTurnIndex(atMs)

/**
 * The sealed turn display index matching [anchor], or null while the sealed transcript is still empty or only on its
 * first page before [anchor]'s timestamp has loaded. Handles non-monotonic display order by selecting the turn with
 * the greatest `startMs <= anchor.startMs`.
 */
internal fun findRestoredTurnIndex(turns: List<TurnUi>, anchor: DraftScrollAnchor): Int? {
    if (turns.isEmpty()) return null
    val byId = turns.indexOfFirst { it.id == anchor.turnId }
    return when {
        byId >= 0 -> byId
        turns.maxOf(::turnEndMs) < anchor.startMs -> null
        else -> {
            var bestIndex = -1
            var bestStart = Long.MIN_VALUE
            for (i in turns.indices) {
                val start = turns[i].startMs
                if (start <= anchor.startMs && start >= bestStart) {
                    bestStart = start
                    bestIndex = i
                }
            }
            if (bestIndex >= 0) bestIndex else turns.indices.minByOrNull { turns[it].startMs } ?: 0
        }
    }
}

/**
 * Preserves the user's draft scroll anchor across transcription completion, even when the sealed transcript arrives
 * asynchronously as empty -> first page -> full transcript. Never fights manual user scrolling.
 */
@Composable
internal fun DraftScrollContinuity(state: NoteUiState, listState: LazyListState) {
    val holder = remember(state.noteId) {
        DraftAnchorHolder(state.showsDraftList(), state.mode is NoteMode.Recording)
    }
    val isDraft = state.showsDraftList()
    syncDraftTransition(holder, state, isDraft)
    TrackDraftScrollAnchor(listState, state, isDraft, holder)
    RestoreDraftScrollAnchor(listState, state, holder)
}

private fun syncDraftTransition(holder: DraftAnchorHolder, state: NoteUiState, isDraft: Boolean) {
    val isRecording = state.mode is NoteMode.Recording
    val canRestoreReading = state.mode == NoteMode.Reading && state.search == null && !state.noWords
    val canRestoreDraft = isDraft && !isRecording && state.search == null
    when {
        holder.wasRecording && !isRecording && (canRestoreDraft || canRestoreReading) -> {
            holder.pending = holder.lastDraft
        }
        holder.wasDraft && !isDraft -> {
            holder.pending = if (canRestoreReading) holder.lastDraft else null
            holder.lastDraft = null
        }
    }
    holder.wasRecording = isRecording
    holder.wasDraft = isDraft
    if (!canRestoreReading && !canRestoreDraft) {
        holder.pending = null
    }
}

@Composable
private fun TrackDraftScrollAnchor(
    listState: LazyListState,
    state: NoteUiState,
    isDraft: Boolean,
    holder: DraftAnchorHolder,
) {
    val currentDraft by rememberUpdatedState(isDraft)
    val currentSearching by rememberUpdatedState(state.search != null)
    val currentTurns by rememberUpdatedState(state.turns)
    LaunchedEffect(listState, state.noteId) {
        snapshotFlow {
            val headerItems = if (currentSearching) 0 else 1
            val turnIndex = listState.firstVisibleItemIndex - headerItems
            val offset = listState.firstVisibleItemScrollOffset
            if (!currentDraft || currentTurns.isEmpty()) {
                null to false
            } else {
                val anchor = currentTurns.getOrNull(turnIndex)?.let {
                    DraftScrollAnchor(it.id, it.startMs, offset)
                }
                anchor to true
            }
        }.collect { (anchor, valid) ->
            if (valid) holder.lastDraft = anchor
        }
    }
    LaunchedEffect(listState, state.noteId) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) holder.pending = null
        }
    }
}

@Composable
private fun RestoreDraftScrollAnchor(
    listState: LazyListState,
    state: NoteUiState,
    holder: DraftAnchorHolder,
) {
    val pending = holder.pending
    LaunchedEffect(pending, state.turns, state.mode, state.search) {
        if (pending == null || state.search != null) return@LaunchedEffect
        val readyReading = state.mode == NoteMode.Reading
        val replacedTurns = state.turns.isNotEmpty() && state.turns.none { it.id == pending.turnId }
        val readyReplacement = state.mode is NoteMode.Processing && replacedTurns
        if (!readyReading && !readyReplacement) return@LaunchedEffect
        val target = findRestoredTurnIndex(state.turns, pending) ?: return@LaunchedEffect
        try {
            // Reading and Processing with search == null always place MeetingHeader at index 0.
            listState.scrollToItem(target + 1, pending.offset)
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
        } finally {
            holder.pending = null
        }
    }
}

private class DraftAnchorHolder(var wasDraft: Boolean, var wasRecording: Boolean = false) {
    var lastDraft: DraftScrollAnchor? = null
    var pending: DraftScrollAnchor? by mutableStateOf(null)
}

internal fun draftMomentAction(
    withoutPlayback: Boolean,
    timeIndex: TurnTimeIndex,
    headerItems: Int,
    onScrollToTurn: (Int) -> Unit,
): ((MarkedMomentUi) -> (() -> Unit)?)? = if (withoutPlayback) {
    { moment ->
        timeIndex.coveredTurnIndex(moment.atMs)?.let { turnIndex ->
            {
                onScrollToTurn(turnIndex + headerItems)
            }
        }
    }
} else {
    null
}

internal fun NoteUiState.hasPinnedStatusStrip(): Boolean =
    mode is NoteMode.Processing || mode is NoteMode.Recording

internal fun NoteUiState.showsListeningPlaceholder(): Boolean {
    val phase = (mode as? NoteMode.Recording)?.recording?.phase
    return turns.isEmpty() && search == null &&
        (phase == RecordingPhase.Recording || phase == RecordingPhase.Paused)
}
