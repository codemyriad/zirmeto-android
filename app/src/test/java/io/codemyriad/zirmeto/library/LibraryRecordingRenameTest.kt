package io.codemyriad.zirmeto.library

import androidx.lifecycle.SavedStateHandle
import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.TitleSaveFailure
import io.codemyriad.zirmeto.ui.components.SnackbarKind
import io.codemyriad.zirmeto.ui.library.LibraryDialog
import io.codemyriad.zirmeto.ui.library.LibraryEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies tablet split-pane Library renames of an active recording route through [LibraryPorts.setRecordingTitle]
 * so the Meeting screen and Stop hand-off see the updated title (D-1692 PR 2 R1 Major #2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryRecordingRenameTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun renamingActiveRecordingFromLibraryRoutesThroughRecordingController() = runTest(dispatcher) {
        val ports = FakeLibraryPorts()
        ports.recording.value = RecordingState.Active(
            noteId = "active-1",
            title = "Live title",
            defaultTitle = "Voice note",
            format = CaptureFormat.OPUS,
            sampleRateHz = 48_000,
            elapsedMs = 15_000L,
            pause = null,
            space = RecordingSpace(spaceMs = 3_600_000L),
            warning = null,
        )
        val viewModel = LibraryViewModel(SavedStateHandle(), ports, compute = dispatcher)
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()

        viewModel.onEvent(LibraryEvent.Rename("active-1"))
        advanceUntilIdle()
        assertEquals(LibraryDialog.Rename("active-1", "Live title"), viewModel.state.value.dialog)

        viewModel.onEvent(LibraryEvent.RenameConfirmed("active-1", "Renamed from sidebar"))
        advanceUntilIdle()

        assertTrue("recordingTitle Renamed from sidebar" in ports.actions)
        assertTrue(
            "Library must not race Room rename directly",
            ports.actions.none { it.startsWith("rename active-1 ") },
        )
    }

    @Test
    fun libraryRenameFallsBackToRoomWhenControllerDeclinesAfterEnding() = runTest(dispatcher) {
        val ports = FakeLibraryPorts().apply {
            acceptRecordingTitle = false
        }
        val viewModel = LibraryViewModel(SavedStateHandle(), ports, compute = dispatcher)
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()

        viewModel.onEvent(LibraryEvent.RenameConfirmed("active-1", "Renamed after finish"))
        advanceUntilIdle()

        assertTrue("rename active-1 Renamed after finish" in ports.actions)
        assertTrue(ports.actions.none { it.startsWith("recordingTitle ") })
    }

    @Test
    fun startingLiveCaptureCannotBeTrashedOrRenamedDirectlyInRoom() = runTest(dispatcher) {
        val pendingRow = libraryRow("starting-1", title = "Voice note", audioKind = AudioKind.LIVE_CAPTURE)
        val ports = FakeLibraryPorts().apply {
            rows.value = listOf(pendingRow)
            detailsById.value = mapOf("starting-1" to details(pendingRow))
            recording.value = RecordingState.Starting(title = "", noteId = "starting-1")
        }
        val viewModel = LibraryViewModel(SavedStateHandle(), ports, compute = dispatcher)
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()

        // Rename during Starting routes through controller, not directly to Room.
        viewModel.onEvent(LibraryEvent.RenameConfirmed("starting-1", "Renamed while starting"))
        advanceUntilIdle()
        assertTrue("recordingTitle Renamed while starting" in ports.actions)
        assertTrue(ports.actions.none { it.startsWith("rename starting-1 ") })

        // Even if controller hasn't published Starting.noteId yet, LIVE_CAPTURE cannot be trashed or Room-renamed.
        ports.actions.clear()
        ports.recording.value = RecordingState.Starting(title = "", noteId = null)
        viewModel.onEvent(LibraryEvent.Trash("starting-1"))
        viewModel.onEvent(LibraryEvent.RenameConfirmed("starting-1", "Should not write Room"))
        advanceUntilIdle()

        assertTrue(ports.actions.none { it.startsWith("trash ") })
        assertTrue(ports.actions.none { it.startsWith("rename starting-1 ") })
    }

    @Test
    fun failedRecordingTitleSurfacesSnackbarAndRetryActionInLibrary() = runTest(dispatcher) {
        val ports = FakeLibraryPorts().apply {
            recordingTitleSaveFailed.value = TitleSaveFailure("rec-1", "Final title", "Voice note")
        }
        val viewModel = LibraryViewModel(SavedStateHandle(), ports, compute = dispatcher)
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()

        assertEquals(SnackbarKind.RENAME_FAILED, viewModel.state.value.snackbar?.kind)

        viewModel.onEvent(LibraryEvent.Undo)
        runCurrent()

        assertTrue("retryRecordingTitle rec-1" in ports.actions)
    }

    @Test
    fun trashingNoteOverRenameFailureSnackbarRestoresTrashedNoteOnUndo() = runTest(dispatcher) {
        val row = libraryRow("note-1", title = "Design sync")
        val ports = FakeLibraryPorts().apply {
            rows.value = listOf(row)
            detailsById.value = mapOf("note-1" to details(row))
            recordingTitleSaveFailed.value = TitleSaveFailure("rec-1", "Final title", "Voice note")
        }
        val viewModel = LibraryViewModel(SavedStateHandle(), ports, compute = dispatcher)
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()
        assertEquals(SnackbarKind.RENAME_FAILED, viewModel.state.value.snackbar?.kind)

        // User trashes a meeting while rename-failure snackbar is showing, then taps Undo.
        viewModel.onEvent(LibraryEvent.Trash("note-1"))
        runCurrent()
        assertEquals(SnackbarKind.MOVED_TO_TRASH, viewModel.state.value.snackbar?.kind)

        viewModel.onEvent(LibraryEvent.Undo)
        runCurrent()

        assertTrue("restore note-1" in ports.actions)
        assertTrue(ports.actions.none { it.startsWith("retryRecordingTitle ") })
    }

    @Test
    fun renameFailureWhileOffscreenIsRetainedUntilVisibleScreenCollectsAndTimesOut() = runTest(dispatcher) {
        val ports = FakeLibraryPorts()
        val viewModel = LibraryViewModel(SavedStateHandle(), ports, compute = dispatcher)
        // No screen is collecting viewModel.state yet (app backgrounded).
        ports.recordingTitleSaveFailed.value = TitleSaveFailure("rec-1", "Final title", "Voice note")
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(
            "Offscreen failure must not be auto-dismissed before a screen displays it",
            TitleSaveFailure("rec-1", "Final title", "Voice note"),
            ports.recordingTitleSaveFailed.value,
        )
        assertTrue(ports.actions.none { it.startsWith("dismissRecordingTitleFailed ") })

        // Screen later mounts and collects state -> snackbar is still waiting.
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()
        val shown = viewModel.state.value.snackbar
        assertEquals(SnackbarKind.RENAME_FAILED, shown?.kind)

        // Only once the visible screen reports timeout does the shared failure clear.
        viewModel.onEvent(LibraryEvent.SnackbarTimeout(shown!!.id))
        runCurrent()
        assertTrue("dismissRecordingTitleFailed rec-1" in ports.actions)
    }
}
