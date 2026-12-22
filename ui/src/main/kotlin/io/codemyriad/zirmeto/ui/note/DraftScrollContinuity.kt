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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Where the user was reading in the draft before transcription finished. */
internal data class DraftScrollAnchor(val turnId: String, val startMs: Long, val offset: Int)

/** The latest timestamp (ms) covered by [turn]. */
internal fun turnEndMs(turn: TurnUi): Long =
    maxOf(turn.startMs, turn.words.maxOfOrNull { maxOf(it.startMs, it.endMs) } ?: turn.startMs)

/**
 * The index of the turn in [turns] covering [atMs], or null when [turns] have not reached [atMs] yet.
 */
internal fun coveredTurnIndex(turns: List<TurnUi>, atMs: Long): Int? {
    if (turns.isEmpty() || atMs > turns.maxOf(::turnEndMs)) return null
    val exact = turns.indexOfFirst { turn ->
        val end = turnEndMs(turn)
        atMs in turn.startMs..end && (end > atMs || turn.startMs == atMs)
    }
    return when {
        exact >= 0 -> exact
        else -> turns.indexOfLast { it.startMs <= atMs }.coerceAtLeast(0)
    }
}

/**
 * The sealed turn index matching [anchor], or null while the sealed transcript is still empty or only on its first
 * page before [anchor]'s timestamp has loaded.
 */
internal fun findRestoredTurnIndex(turns: List<TurnUi>, anchor: DraftScrollAnchor): Int? {
    if (turns.isEmpty()) return null
    val byId = turns.indexOfFirst { it.id == anchor.turnId }
    return when {
        byId >= 0 -> byId
        turns.maxOf(::turnEndMs) < anchor.startMs -> null
        else -> turns.indexOfLast { it.startMs <= anchor.startMs }.coerceAtLeast(0)
    }
}

/**
 * Preserves the user's draft scroll anchor across transcription completion, even when the sealed transcript arrives
 * asynchronously as empty -> first page -> full transcript. Never fights manual user scrolling.
 */
@Composable
internal fun DraftScrollContinuity(state: NoteUiState, listState: LazyListState) {
    val holder = remember(state.noteId) { DraftAnchorHolder(state.showsDraftList()) }
    val isDraft = state.showsDraftList()
    syncDraftTransition(holder, state, isDraft)
    TrackDraftScrollAnchor(listState, state, isDraft, holder)
    RestoreDraftScrollAnchor(listState, state, holder)
}

private fun syncDraftTransition(holder: DraftAnchorHolder, state: NoteUiState, isDraft: Boolean) {
    val canRestore = state.mode == NoteMode.Reading && state.search == null && !state.noWords
    if (holder.wasDraft && !isDraft) {
        holder.pending = if (canRestore) holder.lastDraft else null
        holder.lastDraft = null
    }
    holder.wasDraft = isDraft
    if (!canRestore) {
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
        if (pending == null || state.mode != NoteMode.Reading || state.search != null) return@LaunchedEffect
        val target = findRestoredTurnIndex(state.turns, pending) ?: return@LaunchedEffect
        try {
            // Reading mode with search == null always places MeetingHeader at index 0.
            listState.scrollToItem(target + 1, pending.offset)
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
        } finally {
            holder.pending = null
        }
    }
}

private class DraftAnchorHolder(var wasDraft: Boolean) {
    var lastDraft: DraftScrollAnchor? = null
    var pending: DraftScrollAnchor? by mutableStateOf(null)
}
