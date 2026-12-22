// Composables are nouns in PascalCase; D130 folds Recording into the unified Meeting screen.
@file:Suppress("FunctionNaming")

package io.codemyriad.zirmeto.ui.recording

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.note.NoteAction
import io.codemyriad.zirmeto.ui.note.NoteDialog
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteScreen
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.note.RecordingBarUi
import kotlinx.collections.immutable.persistentListOf

/**
 * The Recording screen (board 01, D130): delegates directly to the unified [NoteScreen] in [NoteMode.Recording] so
 * Recording, Transcribing, and Completed share the exact same light/dark theme, `meetingSurface` canvas,
 * `MeetingTopBar`, scrolling `MeetingHeader` with tap-to-rename, live `MarkedMomentsCard`, and bottom dock.
 */
@Composable
fun RecordingScreen(
    state: RecordingUiState,
    onEvent: (RecordingEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    var renameOpen by remember { mutableStateOf(false) }
    val noteState = remember(state, renameOpen) {
        NoteUiState(
            noteId = "",
            title = state.title,
            mode = NoteMode.Recording(
                RecordingBarUi(
                    phase = state.phase,
                    elapsedMs = state.elapsedMs,
                    levels = state.levels,
                    hint = state.hint,
                ),
            ),
            banners = state.banner?.let { persistentListOf(it) } ?: persistentListOf(),
            turns = state.liveTurns,
            moments = state.moments,
            dialog = if (renameOpen) NoteDialog.Rename(state.title) else null,
        )
    }
    NoteScreen(
        state = noteState,
        onEvent = { event ->
            handleRecordingNoteEvent(
                event = event,
                onOpenRename = { renameOpen = true },
                onCloseRename = { renameOpen = false },
                onEvent = onEvent,
            )
        },
        modifier = modifier,
    )
}

private fun handleRecordingNoteEvent(
    event: NoteEvent,
    onOpenRename: () -> Unit,
    onCloseRename: () -> Unit,
    onEvent: (RecordingEvent) -> Unit,
) {
    when (event) {
        NoteEvent.Back -> onEvent(RecordingEvent.Minimise)
        NoteEvent.RecordingOpenLibrary -> onEvent(RecordingEvent.OpenLibrary)
        NoteEvent.RecordingPauseResume -> onEvent(RecordingEvent.PauseResume)
        NoteEvent.RecordingFinish -> onEvent(RecordingEvent.Finish)
        NoteEvent.RecordingMarkMoment -> onEvent(RecordingEvent.MarkMoment)
        NoteEvent.RecordingOpenSettings -> onEvent(RecordingEvent.OpenSettings)
        is NoteEvent.BannerAction -> {
            val mapped = if (event.action == BannerAction.OPEN_SETTINGS) {
                RecordingEvent.OpenSettings
            } else {
                RecordingEvent.BannerAction(event.id, event.action)
            }
            onEvent(mapped)
        }
        is NoteEvent.SheetAction -> if (event.action == NoteAction.RENAME) onOpenRename()
        is NoteEvent.RenameConfirmed -> {
            onCloseRename()
            onEvent(RecordingEvent.Title(event.title))
        }
        NoteEvent.DismissDialog -> onCloseRename()
        else -> Unit
    }
}
