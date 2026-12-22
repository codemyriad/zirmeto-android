package io.codemyriad.zirmeto.library

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.data.db.SearchRow
import io.codemyriad.zirmeto.data.settings.QueueHold
import io.codemyriad.zirmeto.nav.ModelDownloadKey
import io.codemyriad.zirmeto.nav.NoteKey
import io.codemyriad.zirmeto.nav.NoteStart
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.notices.RecoveredNotice
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.processing.QueuedNote
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.components.NoteStatusUi
import io.codemyriad.zirmeto.ui.components.SnackbarKind
import io.codemyriad.zirmeto.ui.components.SnackbarSpec
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.library.FirstRunHeroUi
import io.codemyriad.zirmeto.ui.library.LibraryDialog
import io.codemyriad.zirmeto.ui.library.LibraryEvent
import io.codemyriad.zirmeto.ui.library.LibrarySheet
import io.codemyriad.zirmeto.ui.library.LibraryUiState
import io.codemyriad.zirmeto.ui.library.RecordingPillUi
import io.codemyriad.zirmeto.ui.note.NoteAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Library ViewModel over fake ports (features.md section 1; ui.md section 7). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Suppress("LargeClass") // one test per Library screen behaviour
class LibraryViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val ports = FakeLibraryPorts()
    private val saved = SavedStateHandle()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.viewModel(): LibraryViewModel = unwatchedViewModel().also { watch(it) }

    private fun TestScope.unwatchedViewModel(): LibraryViewModel = LibraryViewModel(saved, ports, CLOCK, dispatcher)

    /** The Library on screen: `collectAsStateWithLifecycle`. Cancel the job when the screen leaves. */
    private fun TestScope.watch(
        viewModel: LibraryViewModel,
        seen: MutableList<SnackbarSpec?> = mutableListOf(),
    ): Job {
        val job = backgroundScope.launch { viewModel.state.collect { seen += it.snackbar } }
        runCurrent()
        return job
    }

    /** The Library leaves the screen for longer than the ViewModel keeps its flows: the upstream stops. */
    private fun TestScope.leaveTheScreen(screen: Job) {
        screen.cancel()
        advanceTimeBy(LibraryViewModel.STOP_TIMEOUT_MS + 1)
        runCurrent()
    }

    /**
     * The Library comes back: the first frame reads `state.value` before any collection, then every value the
     * screen collects until the upstream (and a restarted search debounce) has settled must hold no snackbar.
     */
    private fun TestScope.assertTheScreenComesBackWithoutASnackbar(viewModel: LibraryViewModel) {
        assertNull("first frame", viewModel.now().snackbar)
        val seen = mutableListOf<SnackbarSpec?>()
        watch(viewModel, seen)
        advanceTimeBy(LibraryViewModel.SEARCH_DEBOUNCE_MS + 1)
        runCurrent()
        assertTrue(seen.isNotEmpty())
        assertTrue("collected $seen", seen.all { it == null })
        assertNull(viewModel.now().snackbar)
    }

    private fun LibraryViewModel.now(): LibraryUiState = state.value

    @Test
    fun groupsTheLibraryByDayAndShowsTheFirstRunHeroInsteadOfTheEmptyBanner() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertTrue(viewModel.now().banners.isEmpty())
        assertEquals(FirstRunHeroUi, viewModel.now().hero)
        ports.add(libraryRow("a", createdAt = daysAgo(0)))
        ports.add(libraryRow("b", createdAt = daysAgo(1)))
        advanceUntilIdle()
        val state = viewModel.now()
        assertEquals(false, state.loading)
        assertEquals(listOf(DayLabel.Today, DayLabel.Yesterday), state.sections.map { it.label })
        assertTrue(state.banners.isEmpty())
        assertNull(state.hero)
        assertNull(state.results)
    }

    @Test
    fun theFirstRunHeroIsShownInEveryBackupState() = runTest(dispatcher) {
        val viewModel = viewModel()
        val reaches = listOf(
            BackupReach(cloud = true, transfer = true),
            BackupReach(cloud = true, transfer = false),
            BackupReach(cloud = false, transfer = true),
            BackupReach(cloud = false, transfer = false),
        )
        for (reach in reaches) {
            ports.backupReach.value = reach
            advanceUntilIdle()
            assertEquals(reach.toString(), FirstRunHeroUi, viewModel.now().hero)
        }
    }

    @Test
    fun keepOnPhoneOnlyHidesTheCardAndKeepsTheFirstRunHero() = runTest(dispatcher) {
        ports.backupReach.value = BackupReach(cloud = true, transfer = true, card = true)
        val viewModel = viewModel()
        advanceUntilIdle()
        assertFalse(viewModel.now().backupCard)
        assertEquals(FirstRunHeroUi, viewModel.now().hero)
        ports.rows.value = listOf(libraryRow("first"))
        advanceUntilIdle()
        assertTrue(viewModel.now().backupCard)
        viewModel.onEvent(LibraryEvent.KeepOnPhoneOnly)
        advanceUntilIdle()
        assertTrue("keepOnPhoneOnly" in ports.actions)
        assertFalse(viewModel.now().backupCard)
        ports.rows.value = emptyList()
        advanceUntilIdle()
        assertEquals(FirstRunHeroUi, viewModel.now().hero)
    }

    @Test
    fun keepBackupOnHidesTheCardAndKeepsTheHero() = runTest(dispatcher) {
        ports.backupReach.value = BackupReach(cloud = true, transfer = true, card = true)
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.onEvent(LibraryEvent.DismissBackupCard)
        advanceUntilIdle()
        assertTrue("dismissBackupCard" in ports.actions)
        assertFalse(viewModel.now().backupCard)
        assertEquals(FirstRunHeroUi, viewModel.now().hero)
    }

    @Test
    fun backupNoticeWaitsForASavedMeetingAndStaysAcknowledged() = runTest(dispatcher) {
        ports.backupReach.value = BackupReach(cloud = true, transfer = true, card = true)
        val vm = viewModel()
        assertFalse(vm.now().backupCard)
        ports.rows.value = listOf(libraryRow("first").copy(audioKind = AudioKind.LIVE_CAPTURE))
        advanceUntilIdle()
        assertFalse(vm.now().backupCard)
        ports.rows.value = listOf(libraryRow("first"))
        advanceUntilIdle()
        assertTrue(vm.now().backupCard)
        vm.onEvent(LibraryEvent.DismissBackupCard)
        advanceUntilIdle()
        assertFalse(vm.now().backupCard)
        ports.rows.value = listOf(libraryRow("first"), libraryRow("second"))
        advanceUntilIdle()
        assertFalse(vm.now().backupCard)
        assertFalse(viewModel().now().backupCard)
    }

    @Test
    fun theBackupCardIsNotShownWhileSearching() = runTest(dispatcher) {
        ports.rows.value = listOf(libraryRow("first"))
        ports.backupReach.value = BackupReach(cloud = true, transfer = true, card = true)
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Query("budget"))
        advanceUntilIdle()
        assertFalse(viewModel.now().backupCard)
    }

    @Test
    fun firstRunHeroRendersBeforeTheBackupChoicesAreRead() = runTest(dispatcher) {
        val unread = object : LibraryPorts by ports {
            override val backupReach: Flow<BackupReach> = emptyFlow()
        }
        val viewModel = LibraryViewModel(saved, unread, CLOCK, dispatcher)
        backgroundScope.launch { viewModel.state.collect {} }
        advanceUntilIdle()
        assertEquals(FirstRunHeroUi, viewModel.now().hero)
        assertFalse(viewModel.now().backupCard)
        assertTrue(viewModel.now().banners.none { it.kind == BannerKind.LIB_EMPTY })
    }

    @Test
    fun searchingAnEmptyLibraryShowsNoHero() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Query("budget"))
        advanceUntilIdle()
        assertNull(viewModel.now().hero)
    }

    @Test
    fun openingAnOverlayKeepsTheMappedRows() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        val viewModel = viewModel()
        advanceUntilIdle()
        val sections = viewModel.now().sections
        viewModel.onEvent(LibraryEvent.Rename("a"))
        advanceUntilIdle()
        assertTrue(viewModel.now().dialog is LibraryDialog.Rename)
        assertSame(sections, viewModel.now().sections)
    }

    @Test
    fun aCatalogueThatCannotBeReadIsNotAnEmptyLibrary() = runTest(dispatcher) {
        ports.libraryError = java.io.IOException("disk full")
        val viewModel = viewModel()
        advanceUntilIdle()
        val state = viewModel.now()
        assertEquals(listOf(BannerKind.LIB_UNAVAILABLE), state.banners.map { it.kind })
        assertTrue(state.sections.isEmpty())
    }

    @Test
    fun searchesAfterTheDebounceAndKeepsTheQuery() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        val row = libraryRow("hit", title = "Invoice")
        ports.searchRows.value = mapOf("invo" to listOf(SearchRow(row, "", "\u0002Invoice\u0003")))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Query("invo"))
        runCurrent()
        assertEquals("invo", viewModel.now().query)
        assertEquals("invo", saved.get<String>("query"))
        assertTrue("nothing searched before the debounce", ports.searches.isEmpty())
        advanceTimeBy(LibraryViewModel.SEARCH_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(listOf("invo"), ports.searches)
        val results = viewModel.now().results!!
        assertEquals(listOf("hit"), results.map { it.id })
        assertEquals(listOf(0..6), results[0].titleRanges)
        assertTrue(viewModel.now().sections.isEmpty())

        viewModel.onEvent(LibraryEvent.Query("zzz"))
        advanceUntilIdle()
        assertEquals(BannerKind.LIB_NO_MATCH, viewModel.now().banners.single().kind)
        assertEquals("zzz", viewModel.now().banners.single().args.text)

        viewModel.onEvent(LibraryEvent.ClearQuery)
        advanceUntilIdle()
        assertNull(viewModel.now().results)
        assertEquals(1, viewModel.now().sections.single().rows.size)
    }

    @Test
    fun filtersNarrowTheCurrentQueryAndResetOnClearAndProcessDeath() = runTest(dispatcher) {
        val viewModel = viewModel()
        ports.speakerNames.value = listOf("Ada", "Ben")
        viewModel.onEvent(LibraryEvent.Query("delivery"))
        advanceUntilIdle()
        viewModel.onEvent(LibraryEvent.FilterSpeaker("Ada"))
        viewModel.onEvent(LibraryEvent.FilterDate(io.codemyriad.zirmeto.ui.library.SearchDateUi.WEEK))
        viewModel.onEvent(LibraryEvent.ToggleRecordedByMe)
        advanceUntilIdle()
        val expected = io.codemyriad.zirmeto.core.library.SearchFilters(
            "Ada",
            io.codemyriad.zirmeto.core.library.SearchDate.WEEK,
            true,
        )
        assertEquals(expected, ports.filterRequests.last())
        assertEquals(listOf("Ada", "Ben"), viewModel.now().searchFilters.speakers)
        // Only the text is in SavedStateHandle; a new ViewModel gets empty transient filters.
        val restored = viewModel()
        advanceUntilIdle()
        assertEquals("delivery", restored.now().query)
        assertEquals(null, restored.now().searchFilters.speaker)
        assertEquals(false, restored.now().searchFilters.recordedByMe)
        viewModel.onEvent(LibraryEvent.ClearQuery)
        advanceUntilIdle()
        assertNull(viewModel.now().results)
        assertEquals(null, viewModel.now().searchFilters.speaker)
        viewModel.onEvent(LibraryEvent.Query("delivery"))
        advanceUntilIdle()
        assertEquals(io.codemyriad.zirmeto.core.library.SearchFilters(), ports.filterRequests.last())
    }

    @Test
    fun opensNotesWithTheQueryAndRecording() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.effects.test {
            viewModel.onEvent(LibraryEvent.OpenNote("a"))
            assertEquals(LibraryEffect.OpenNote(NoteKey("a")), awaitItem())
            viewModel.onEvent(LibraryEvent.Query(" caf "))
            viewModel.onEvent(LibraryEvent.OpenNote("b"))
            assertEquals(LibraryEffect.OpenNote(NoteKey("b", "caf")), awaitItem())
            viewModel.onEvent(LibraryEvent.Record)
            assertEquals(LibraryEffect.OpenRecording, awaitItem())
            viewModel.onEvent(LibraryEvent.ReturnToRecording)
            assertEquals(LibraryEffect.ReturnToRecording, awaitItem())
            viewModel.onEvent(LibraryEvent.Import)
            assertEquals(LibraryEffect.PickAudio, awaitItem())
        }
        viewModel.onPicked(listOf("content://picked/1", "content://picked/2"))
        viewModel.onPicked(emptyList())
        assertEquals(listOf("import content://picked/1", "import content://picked/2"), ports.actions)
    }

    @Test
    fun tappingTheActiveRecordingRowReturnsToRecordingInsteadOfOpeningAudioOnlyNote() = runTest(dispatcher) {
        ports.add(libraryRow("rec", title = "Standup", audioKind = AudioKind.LIVE_CAPTURE))
        ports.add(libraryRow("other", title = "Earlier call"))
        ports.recording.value = RecordingState.Active(
            noteId = "rec",
            title = "Standup",
            defaultTitle = "Voice note",
            format = CaptureFormat.OPUS,
            sampleRateHz = 48_000,
            elapsedMs = 45_000,
            pause = null,
            space = RecordingSpace(1),
            warning = null,
        )
        val viewModel = viewModel()
        viewModel.effects.test {
            viewModel.onEvent(LibraryEvent.OpenNote("rec"))
            assertEquals(LibraryEffect.ReturnToRecording, awaitItem())
            viewModel.onEvent(LibraryEvent.Query("standup"))
            viewModel.onEvent(LibraryEvent.OpenNote("rec"))
            assertEquals(LibraryEffect.ReturnToRecording, awaitItem())
            viewModel.onEvent(LibraryEvent.OpenNote("other"))
            assertEquals(LibraryEffect.OpenNote(NoteKey("other", "standup")), awaitItem())
            ports.recording.value = RecordingState.Finishing(noteId = "rec", title = "Standup", elapsedMs = 45_000)
            viewModel.onEvent(LibraryEvent.OpenNote("rec"))
            assertEquals(LibraryEffect.ReturnToRecording, awaitItem())
        }
    }

    @Test
    fun statusAndRunningRowFollowTheCoordinatorAndTheRecorder() = runTest(dispatcher) {
        ports.add(libraryRow("run", jobState = JobState.RUNNING))
        ports.add(libraryRow("rec", audioKind = AudioKind.LIVE_CAPTURE))
        ports.add(docRow("doc", DocumentState.OK, words = 9, speakers = 3))
        ports.recording.value = RecordingState.Active(
            noteId = "rec",
            title = "Standup",
            defaultTitle = "Voice note",
            format = CaptureFormat.OPUS,
            sampleRateHz = 48_000,
            elapsedMs = 1_447_000,
            pause = null,
            space = RecordingSpace(1),
            warning = null,
        )
        ports.processing.value = ProcessingState(loading = false, queue = listOf(QueuedNote("q", "Q")))
        val viewModel = viewModel()
        advanceUntilIdle()
        val rows = viewModel.now().sections.single().rows.associateBy { it.id }
        assertEquals(NoteStatusUi.Transcribing, rows.getValue("run").status)
        assertTrue(rows.getValue("run").highlighted)
        assertEquals(NoteStatusUi.Recording, rows.getValue("rec").status)
        assertEquals(1_447_000L, rows.getValue("rec").durationMs)
        assertEquals(NoteStatusUi.Transcribed(3, 9), rows.getValue("doc").status)
        assertEquals(RecordingPillUi("Standup", 1_447_000, false), viewModel.now().recording)
    }

    @Test
    fun queueHeldBannerContinues() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        ports.notices.value = NoticeFacts(hold = true, queued = 2)
        ports.processing.value = ProcessingState(loading = false, hold = QueueHold.USER)
        val viewModel = viewModel()
        advanceUntilIdle()
        val banner = viewModel.now().banners.single()
        assertEquals(BannerKind.TX_QUEUE_HELD, banner.kind)
        assertEquals(2, banner.args.count)
        viewModel.onEvent(LibraryEvent.BannerAction(banner.id, BannerAction.CONTINUE))
        advanceUntilIdle()
        assertEquals(listOf("continue"), ports.actions)
    }

    @Test
    fun recoveredBannerOpensTheLatestNoteAndDismisses() = runTest(dispatcher) {
        ports.notices.value = NoticeFacts(recovered = RecoveredNotice(1, "r1", 312_000, 5))
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.effects.test {
            viewModel.onEvent(LibraryEvent.BannerAction(BannerKind.RECOVERED.name, BannerAction.OPEN))
            advanceUntilIdle()
            assertEquals(LibraryEffect.OpenNote(NoteKey("r1")), awaitItem())
        }
        assertEquals(listOf("dismiss RECOVERED"), ports.actions)
        viewModel.onEvent(LibraryEvent.DismissBanner(BannerKind.NO_ENCODER.name))
        assertEquals("dismiss NO_ENCODER", ports.actions.last())
    }

    @Test
    fun resumeWithoutConsentOpensModelDownload() = runTest(dispatcher) {
        val paused = libraryRow("p", jobState = JobState.PAUSED, doneMs = 5)
        ports.add(paused, jobOf("p", JobState.PAUSED, JobKind.TRANSCRIBE_AGAIN))
        ports.transcribeOutcome = TranscribeOutcome.NeedsConsent
        val viewModel = viewModel()
        viewModel.effects.test {
            viewModel.onEvent(LibraryEvent.Resume("p"))
            advanceUntilIdle()
            assertEquals(LibraryEffect.OpenModelDownload(ModelDownloadKey("p")), awaitItem())
        }
        assertEquals(listOf("transcribe p TRANSCRIBE_AGAIN"), ports.actions)
    }

    @Test
    fun trashShowsTheSnackbarAndUndoRestores() = runTest(dispatcher) {
        ports.add(libraryRow("a", title = "Call with supplier"))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Trash("a"))
        // runCurrent, not advanceUntilIdle: virtual time must stay before the snackbar deadline.
        runCurrent()
        val snackbar = viewModel.now().snackbar!!
        assertEquals(SnackbarKind.MOVED_TO_TRASH, snackbar.kind)
        assertEquals("Call with supplier", snackbar.text)
        assertTrue(snackbar.undo)
        assertEquals(12_000L, snackbar.durationMs)
        viewModel.onEvent(LibraryEvent.Undo)
        advanceUntilIdle()
        assertNull(viewModel.now().snackbar)
        assertEquals(listOf("trash a", "restore a"), ports.actions)
    }

    @Test
    fun deleteNowInTrashEndsTheUndoSnackbarAndUndoNeverRestores() = runTest(dispatcher) {
        ports.add(libraryRow("a", title = "Call with supplier"))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Trash("a"))
        // runCurrent, not advanceUntilIdle: virtual time must stay before the snackbar deadline.
        runCurrent()
        assertEquals(SnackbarKind.MOVED_TO_TRASH, viewModel.now().snackbar?.kind)
        // Trash › Delete now while the snackbar shows (D-1057).
        ports.trash.value = emptySet()
        runCurrent()
        assertNull(viewModel.now().snackbar)
        viewModel.onEvent(LibraryEvent.Undo)
        advanceUntilIdle()
        assertEquals(listOf("trash a"), ports.actions)
    }

    @Test
    fun restoreOrEmptyInTrashEndsTheUndoSnackbarOfThatNoteOnly() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        ports.add(libraryRow("b"))
        ports.trash.value = setOf("old")
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Trash("a"))
        // runCurrent, not advanceUntilIdle: virtual time must stay before the snackbar deadline.
        runCurrent()
        // Another note leaving Trash keeps the snackbar of "a".
        ports.trash.value = ports.trash.value - "old"
        runCurrent()
        assertTrue(viewModel.now().snackbar?.undo == true)
        // Trash › Restore of "a".
        ports.trash.value = ports.trash.value - "a"
        runCurrent()
        assertNull(viewModel.now().snackbar)

        viewModel.onEvent(LibraryEvent.Trash("b"))
        runCurrent()
        assertTrue(viewModel.now().snackbar?.undo == true)
        // Trash › Empty.
        ports.trash.value = emptySet()
        runCurrent()
        assertNull(viewModel.now().snackbar)
    }

    @Test
    fun aNoteTrashedOnTheNoteScreenEndsItsSnackbarWhenItLeavesTrash() = runTest(dispatcher) {
        val viewModel = viewModel()
        ports.trashed.value = TrashedNote("n", "From the note")
        runCurrent()
        // The Trash list has not caught up yet: the snackbar stays.
        assertTrue(viewModel.now().snackbar?.undo == true)
        ports.trash.value = setOf("n")
        runCurrent()
        assertTrue(viewModel.now().snackbar?.undo == true)
        ports.trash.value = emptySet()
        runCurrent()
        assertNull(viewModel.now().snackbar)
    }

    @Test
    fun theSnackbarEndsAtItsDeadlineWhetherOrNotTheScreenShowsIt() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        val viewModel = unwatchedViewModel()
        val screen = watch(viewModel)
        viewModel.onEvent(LibraryEvent.Trash("a"))
        runCurrent()
        val shown = viewModel.now().snackbar!!
        val sections = viewModel.now().sections
        // The user opens Trash: the Library stops collecting, and after STOP_TIMEOUT_MS its upstream stops too.
        leaveTheScreen(screen)
        ports.add(libraryRow("b"))
        runCurrent()
        assertEquals("the upstream is stopped", sections, viewModel.now().sections)
        assertSame(shown, viewModel.now().snackbar)
        // No snackbar host runs (the Library is under Trash): the ViewModel keeps the time, with nobody collecting.
        advanceTimeBy(shown.durationMs - 1 - (LibraryViewModel.STOP_TIMEOUT_MS + 1))
        runCurrent()
        assertSame(shown, viewModel.now().snackbar)
        advanceTimeBy(2)
        runCurrent()
        assertNull(viewModel.now().snackbar)
        assertTheScreenComesBackWithoutASnackbar(viewModel)
        assertTrue("the upstream runs again", viewModel.now().sections.flatMap { it.rows }.any { it.id == "b" })
        viewModel.onEvent(LibraryEvent.Undo)
        advanceUntilIdle()
        assertEquals(listOf("trash a"), ports.actions)
    }

    @Test
    fun deleteNowInTrashWhileSearchingEndsTheSnackbarThatTheLibraryNeverShowsAgain() = runTest(dispatcher) {
        ports.add(libraryRow("a", title = "Call with supplier"))
        ports.add(libraryRow("b", title = "Call with bank"))
        val viewModel = unwatchedViewModel()
        val screen = watch(viewModel)
        viewModel.onEvent(LibraryEvent.Query("call"))
        advanceTimeBy(LibraryViewModel.SEARCH_DEBOUNCE_MS + 1)
        runCurrent()
        viewModel.onEvent(LibraryEvent.Trash("a"))
        runCurrent()
        assertTrue(viewModel.now().snackbar?.undo == true)
        // The user opens Trash and stays there past STOP_TIMEOUT_MS, then taps Delete now (D-1057).
        leaveTheScreen(screen)
        assertTrue(viewModel.now().snackbar?.undo == true)
        ports.trash.value = emptySet()
        runCurrent()
        assertNull(viewModel.now().snackbar)
        // Back to the Library: the search restarts cold behind its debounce, and no snackbar shows meanwhile.
        assertTheScreenComesBackWithoutASnackbar(viewModel)
        assertEquals("call", viewModel.now().query)
        viewModel.onEvent(LibraryEvent.Undo)
        advanceUntilIdle()
        assertEquals(listOf("trash a"), ports.actions)
    }

    @Test
    fun theHostTimeoutOfAReplacedSnackbarKeepsTheNewOne() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        ports.add(libraryRow("b"))
        ports.add(libraryRow("c"))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Trash("a"))
        runCurrent()
        val first = viewModel.now().snackbar!!
        viewModel.onEvent(LibraryEvent.Trash("b"))
        runCurrent()
        val second = viewModel.now().snackbar!!
        // The host's timer for "a" fires before the screen has recomposed with "b".
        viewModel.onEvent(LibraryEvent.SnackbarTimeout(first.id))
        runCurrent()
        assertSame(second, viewModel.now().snackbar)
        viewModel.onEvent(LibraryEvent.Undo)
        advanceUntilIdle()
        assertEquals(listOf("trash a", "trash b", "restore b"), ports.actions)

        viewModel.onEvent(LibraryEvent.Trash("c"))
        runCurrent()
        val third = viewModel.now().snackbar!!
        viewModel.onEvent(LibraryEvent.SnackbarTimeout(third.id))
        runCurrent()
        assertNull(viewModel.now().snackbar)
    }

    @Test
    fun aSecondTrashRestartsTheDeadlineForTheNewSnackbarOnly() = runTest(dispatcher) {
        ports.add(libraryRow("a"))
        ports.add(libraryRow("b"))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Trash("a"))
        runCurrent()
        val duration = viewModel.now().snackbar!!.durationMs
        advanceTimeBy(duration / 2)
        viewModel.onEvent(LibraryEvent.Trash("b"))
        runCurrent()
        val second = viewModel.now().snackbar!!
        advanceTimeBy(duration - 1)
        runCurrent()
        assertSame(second, viewModel.now().snackbar)
        advanceTimeBy(2)
        runCurrent()
        assertNull(viewModel.now().snackbar)
    }

    @Test
    fun undoOfANoteDeletedMeanwhileRestoresNothing() = runTest(dispatcher) {
        val viewModel = viewModel()
        // The note never reached the Trash list here, then was deleted for good: restore refuses it.
        ports.trashed.value = TrashedNote("gone", "Gone")
        runCurrent()
        viewModel.onEvent(LibraryEvent.Undo)
        advanceUntilIdle()
        assertNull(viewModel.now().snackbar)
        assertEquals(listOf("restore gone"), ports.actions)
        assertTrue(ports.rows.value.none { it.id == "gone" })
    }

    @Test
    fun trashOfARunningNoteAsksFirst() = runTest(dispatcher) {
        ports.add(libraryRow("r", jobState = JobState.RUNNING), jobOf("r", JobState.RUNNING))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.Trash("r"))
        advanceUntilIdle()
        assertEquals(LibraryDialog.StopAndTrash("r"), viewModel.now().dialog)
        assertTrue(ports.actions.isEmpty())
        viewModel.onEvent(LibraryEvent.ConfirmDialog)
        advanceUntilIdle()
        assertNull(viewModel.now().dialog)
        assertEquals(listOf("trash r"), ports.actions)
    }

    @Test
    fun longPressOpensTheActionsSheetAndItsRows() = runTest(dispatcher) {
        ports.add(libraryRow("q", title = "Queued one", jobState = JobState.QUEUED), jobOf("q", JobState.QUEUED))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.LongPress("q"))
        advanceUntilIdle()
        val sheet = viewModel.now().sheet as LibrarySheet.Actions
        assertEquals("Queued one", sheet.ui.title)
        assertEquals("q", saved.get<String>("sheet"))

        viewModel.onEvent(LibraryEvent.SheetAction(NoteAction.REMOVE_FROM_QUEUE))
        advanceUntilIdle()
        assertNull(viewModel.now().sheet)
        assertEquals(listOf("dequeue q"), ports.actions)

        viewModel.onEvent(LibraryEvent.LongPress("q"))
        advanceUntilIdle()
        viewModel.onEvent(LibraryEvent.SheetAction(NoteAction.RENAME))
        advanceUntilIdle()
        assertEquals(LibraryDialog.Rename("q", "Queued one"), viewModel.now().dialog)
        viewModel.onEvent(LibraryEvent.RenameConfirmed("q", "Renamed"))
        advanceUntilIdle()
        assertNull(viewModel.now().dialog)
        assertEquals("rename q Renamed", ports.actions.last())

        viewModel.onEvent(LibraryEvent.LongPress("q"))
        advanceUntilIdle()
        viewModel.onEvent(LibraryEvent.SheetAction(NoteAction.START_OVER))
        advanceUntilIdle()
        assertEquals(LibraryDialog.StartOver("q"), viewModel.now().dialog)
        viewModel.onEvent(LibraryEvent.ConfirmDialog)
        advanceUntilIdle()
        assertEquals("startOver q", ports.actions.last())
    }

    @Test
    fun actionsSheetLoadsDocumentBytesOnlyForDocumentNotes() = runTest(dispatcher) {
        ports.documentBytesValue = 24L * 1024 * 1024
        ports.add(docRow("d", DocumentState.OK, words = 3))
        ports.add(libraryRow("p", audioKind = AudioKind.PLAIN))
        val viewModel = viewModel()

        viewModel.onEvent(LibraryEvent.LongPress("d"))
        advanceUntilIdle()
        assertEquals(24L * 1024 * 1024, (viewModel.now().sheet as LibrarySheet.Actions).ui.documentBytes)

        viewModel.onEvent(LibraryEvent.DismissSheet)
        advanceUntilIdle()

        viewModel.onEvent(LibraryEvent.LongPress("p"))
        advanceUntilIdle()
        assertNull((viewModel.now().sheet as LibrarySheet.Actions).ui.documentBytes)
    }

    @Test
    fun actionsSheetOpensImmediatelyWhileDocumentBytesReadIsPending() = runTest(dispatcher) {
        val gate = CompletableDeferred<Long?>()
        ports.readDocumentBytes = { gate.await() }
        ports.add(docRow("d", DocumentState.OK, words = 3))
        val viewModel = viewModel()

        viewModel.onEvent(LibraryEvent.LongPress("d"))
        runCurrent()
        val open = viewModel.now().sheet as LibrarySheet.Actions
        assertNull(open.ui.documentBytes)

        gate.complete(24L * 1024 * 1024)
        advanceUntilIdle()
        assertEquals(24L * 1024 * 1024, (viewModel.now().sheet as LibrarySheet.Actions).ui.documentBytes)
    }

    @Test
    fun exportRowsOpenTheNoteScreenWithTheRowToStart() = runTest(dispatcher) {
        ports.add(docRow("d", DocumentState.OK, words = 3))
        val viewModel = viewModel()
        viewModel.effects.test {
            viewModel.onEvent(LibraryEvent.LongPress("d"))
            advanceUntilIdle()
            viewModel.onEvent(LibraryEvent.SheetAction(NoteAction.SAVE_TEXT))
            assertEquals(LibraryEffect.OpenNote(NoteKey("d", start = NoteStart.SAVE_TEXT)), awaitItem())
            val markdown = listOf(
                NoteAction.SAVE_MARKDOWN to NoteStart.SAVE_MARKDOWN,
                NoteAction.SHARE_MARKDOWN to NoteStart.SHARE_MARKDOWN,
                NoteAction.SAVE_SRT to NoteStart.SAVE_SRT,
                NoteAction.SAVE_VTT to NoteStart.SAVE_VTT,
                NoteAction.SHARE_SRT to NoteStart.SHARE_SRT,
                NoteAction.SHARE_VTT to NoteStart.SHARE_VTT,
                NoteAction.SHARE_TEXT to NoteStart.SHARE_TEXT,
            )
            for ((action, start) in markdown) {
                viewModel.onEvent(LibraryEvent.LongPress("d"))
                advanceUntilIdle()
                viewModel.onEvent(LibraryEvent.SheetAction(action))
                assertEquals(LibraryEffect.OpenNote(NoteKey("d", start = start)), awaitItem())
            }

            viewModel.onEvent(LibraryEvent.LongPress("d"))
            advanceUntilIdle()
            viewModel.onEvent(LibraryEvent.SheetAction(NoteAction.DOCUMENT_INFO))
            assertEquals(LibraryEffect.OpenNote(NoteKey("d", start = NoteStart.DOCUMENT_INFO)), awaitItem())
        }
        advanceUntilIdle()
        assertNull(viewModel.now().sheet)
    }

    @Test
    fun explicitTranscribeAndRetryAreSeparateOnAFailedPlainRecording() = runTest(dispatcher) {
        val failed = jobOf("p", JobState.FAILED).copy(failure = "SPACE")
        ports.add(libraryRow("p"), failed)
        val vm = viewModel()
        vm.onEvent(LibraryEvent.LongPress("p"))
        advanceUntilIdle()
        vm.onEvent(LibraryEvent.SheetAction(NoteAction.TRANSCRIBE))
        advanceUntilIdle()
        assertEquals(failed, ports.newVersionOf?.job)
        vm.onEvent(LibraryEvent.TryAgain("p"))
        advanceUntilIdle()
        assertEquals(List(2) { "transcribe p TRANSCRIBE" }, ports.actions)
        assertNull(ports.newVersionOf)
    }

    @Test
    fun aFailedVersionOffersSeparateTranscribeAgainAndTryAgainActions() = runTest(dispatcher) {
        val failed = jobOf("d", JobState.FAILED, JobKind.TRANSCRIBE_AGAIN).copy(failure = "SPACE")
        ports.add(docRow("d", DocumentState.OK, words = 3), failed)
        val vm = viewModel()
        vm.onEvent(LibraryEvent.LongPress("d"))
        advanceUntilIdle()
        vm.onEvent(LibraryEvent.SheetAction(NoteAction.TRANSCRIBE_AGAIN))
        advanceUntilIdle()
        assertEquals(failed, ports.newVersionOf?.job)
        vm.onEvent(LibraryEvent.TryAgain("d"))
        advanceUntilIdle()
        assertEquals(List(2) { "transcribe d TRANSCRIBE_AGAIN" }, ports.actions)
        assertNull(ports.newVersionOf)
    }

    @Test
    fun transcribeAgainOnAChangedDocumentConfirmsAFreshOne() = runTest(dispatcher) {
        ports.add(docRow("s", DocumentState.STALE_AUDIO, words = 3))
        val viewModel = viewModel()
        viewModel.onEvent(LibraryEvent.LongPress("s"))
        advanceUntilIdle()
        viewModel.onEvent(LibraryEvent.SheetAction(NoteAction.TRANSCRIBE_AGAIN))
        advanceUntilIdle()
        assertEquals(LibraryDialog.TranscribeFresh("s"), viewModel.now().dialog)
        viewModel.onEvent(LibraryEvent.ConfirmDialog)
        advanceUntilIdle()
        assertEquals(listOf("transcribe s TRANSCRIBE_AGAIN"), ports.actions)
    }

    @Test
    fun theProgressBannerOpensTheRunningNoteOrSettings() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.effects.test {
            viewModel.onEvent(LibraryEvent.OpenProgress)
            advanceUntilIdle()
            assertEquals(LibraryEffect.OpenSettings, awaitItem())
        }
        assertEquals(ProcessingState(loading = false), ports.processing.first())
    }
}
