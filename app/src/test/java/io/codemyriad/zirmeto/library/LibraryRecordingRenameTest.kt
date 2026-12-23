package io.codemyriad.zirmeto.library

import androidx.lifecycle.SavedStateHandle
import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.ui.library.LibraryDialog
import io.codemyriad.zirmeto.ui.library.LibraryEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
}
