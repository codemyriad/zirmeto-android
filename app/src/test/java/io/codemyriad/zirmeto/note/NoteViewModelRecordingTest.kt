package io.codemyriad.zirmeto.note

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.NoteMomentEntity
import io.codemyriad.zirmeto.engine.job.BatteryLine
import io.codemyriad.zirmeto.engine.job.DraftState
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.engine.job.RunningProgress
import io.codemyriad.zirmeto.engine.job.Step
import io.codemyriad.zirmeto.engine.job.TimeLeft
import io.codemyriad.zirmeto.nav.ModelDownloadKey
import io.codemyriad.zirmeto.nav.NoteKey
import io.codemyriad.zirmeto.recording.AfterFinish
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingLiveTranscript
import io.codemyriad.zirmeto.recording.RecordingOutcome
import io.codemyriad.zirmeto.recording.RecordingPause
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.TitleSaveFailure
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.components.SnackbarKind
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.note.NoteAction
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import io.codemyriad.zirmeto.engine.job.ProgressHeadline as EngineHeadline

/**
 * Unit tests for [NoteViewModel] in [NoteMode.Recording] (D-1692 PR 2 / D130).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NoteViewModelRecordingTest {
    private val dispatcher = StandardTestDispatcher()
    private val fixedClock = Clock.fixed(Instant.parse("2026-10-08T08:14:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.open(ports: RecordingNotePorts): NoteViewModel {
        val viewModel = NoteViewModel(
            saved = SavedStateHandle(),
            key = NoteKey(NOTE),
            ports = ports,
            clock = fixedClock,
            compute = dispatcher,
        )
        backgroundScope.launch { viewModel.state.collect {} }
        runCurrent()
        return viewModel
    }

    private fun liveNote(title: String = "Voice note", moments: List<NoteMomentEntity> = emptyList()): NoteDetails =
        documentNote(audioKind = AudioKind.LIVE_CAPTURE).let { base ->
            base.copy(
                note = base.note.copy(title = title, audioKind = AudioKind.LIVE_CAPTURE),
                variants = emptyList(),
                speakers = emptyList(),
                moments = moments,
            )
        }

    private fun activeRecording(
        title: String = "Weekly sync",
        pause: RecordingPause? = null,
    ) = RecordingState.Active(
        noteId = NOTE,
        title = title,
        defaultTitle = "Voice note 8 Oct, 08:14",
        format = CaptureFormat.OPUS,
        sampleRateHz = 48_000,
        elapsedMs = 30_000L,
        pause = pause,
        space = RecordingSpace(spaceMs = 3_600_000L),
        warning = null,
    )

    @Test
    fun activeRecordingShowsLiveTurnsReadOnlySpeakersAndCoveredVsUncoveredMoments() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote(
                moments = listOf(
                    NoteMomentEntity(noteId = NOTE, id = "m1", atMs = 500L, label = null),
                    NoteMomentEntity(noteId = NOTE, id = "m2", atMs = 25_000L, label = "Decision"),
                    NoteMomentEntity(noteId = NOTE, id = "m3", atMs = 28_000L, label = null),
                ),
            )
            recording.value = activeRecording()
            liveTranscript.value = RecordingLiveTranscript(
                noteId = NOTE,
                words = listOf(
                    Word("S1", 0L, 1_000L, "Hello"),
                    Word("S1", 1_100L, 2_000L, "team"),
                ),
                doneMs = 4_000L,
            )
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        val state = viewModel.state.value
        val mode = state.mode as NoteMode.Recording
        assertEquals(RecordingPhase.Recording, mode.recording.phase)
        assertNull(state.playback)
        assertEquals(1, state.turns.size)
        assertFalse("Speakers remain read-only during active recording", state.turns.single().renamable)

        // Covered moment gets preview; uncovered moment with label preserves label; uncovered without label has no fallback.
        val byId = state.moments.associateBy { it.id }
        assertTrue(byId.getValue("m1").previewText?.contains("Hello") == true)
        assertEquals("Decision", byId.getValue("m2").label)
        assertNull(byId.getValue("m2").previewText)
        assertNull(byId.getValue("m3").label)
        assertNull(byId.getValue("m3").previewText)

        // Controls route to recording ports.
        viewModel.onEvent(NoteEvent.RecordingPauseResume)
        viewModel.onEvent(NoteEvent.RecordingMarkMoment)
        assertEquals(listOf("pauseRecording", "markRecordingMoment"), ports.recordingCalls)
    }

    @Test
    fun renameDuringActiveAndFinishingUpdatesRecordingTitleAndTransitionsToTranscribing() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote(title = "Voice note 8 Oct, 08:14")
            recording.value = activeRecording(title = "Voice note 8 Oct, 08:14")
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        // Rename while active routes solely through RecordingController (no competing Room write).
        viewModel.onEvent(NoteEvent.RenameConfirmed("Sprint planning"))
        advanceUntilIdle()
        assertTrue("setRecordingTitle:Sprint planning" in ports.recordingCalls)
        assertTrue(ports.calls.none { it.startsWith("rename:") })

        // Tap Stop -> Finishing, then rename again during Finishing.
        viewModel.onEvent(NoteEvent.RecordingFinish)
        ports.recording.value = RecordingState.Finishing(NOTE, "Sprint planning", 30_000L, titleFinal = true)
        advanceUntilIdle()
        assertEquals(RecordingPhase.Stopping, (viewModel.state.value.mode as NoteMode.Recording).recording.phase)

        viewModel.onEvent(NoteEvent.RenameConfirmed("Sprint planning final"))
        advanceUntilIdle()
        assertTrue("setRecordingTitle:Sprint planning final" in ports.recordingCalls)
        assertTrue(ports.calls.none { it.startsWith("rename:") })

        // Recording ends -> seamless transition to Processing on the same ViewModel.
        ports.details.value = ports.details.value?.copy(
            note = ports.details.value!!.note.copy(
                title = "Sprint planning final",
                audioKind = AudioKind.PLAIN,
            ),
        )
        ports.setJob(
            JobEntity(
                noteId = NOTE,
                seq = 1L,
                kind = JobKind.TRANSCRIBE,
                state = JobState.RUNNING,
                doneMs = 0L,
                totalMs = 30_000L,
                enqueuedAt = 0L,
                updatedAt = 0L,
            ),
            phase = JobPhase.Starting,
        )
        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()

        assertTrue(viewModel.state.value.mode is NoteMode.Processing)
        assertEquals("Sprint planning final", viewModel.state.value.title)
        assertTrue("dismissRecordingEnded" in ports.recordingCalls)
    }

    @Test
    fun askConsentWithMissingModelsOpensModelDownloadOnSameScreen() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
            missingModels = true
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        viewModel.effects.test {
            ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.ASK_CONSENT))
            assertEquals(NoteEffect.OpenModelDownload(ModelDownloadKey(NOTE)), awaitItem())
        }
    }

    @Test
    fun stopRetainsLiveTranscriptUntilProcessingDraftArrives() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
            liveTranscript.value = RecordingLiveTranscript(
                noteId = NOTE,
                words = listOf(Word("S1", 0L, 1_000L, "Retained")),
                doneMs = 2_000L,
            )
        }
        val viewModel = open(ports)
        advanceUntilIdle()
        assertEquals(1, viewModel.state.value.turns.size)

        // Stop transitions into Processing without a checkpoint draft yet (e.g. Cohere Nano): turns stay populated.
        ports.details.value = ports.details.value?.copy(
            note = ports.details.value!!.note.copy(audioKind = AudioKind.PLAIN),
        )
        ports.setJob(
            JobEntity(
                noteId = NOTE,
                seq = 1L,
                kind = JobKind.TRANSCRIBE,
                state = JobState.RUNNING,
                doneMs = 0L,
                totalMs = 30_000L,
                enqueuedAt = 0L,
                updatedAt = 0L,
            ),
            phase = JobPhase.Starting,
        )
        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()

        assertTrue(viewModel.state.value.mode is NoteMode.Processing)
        assertEquals("Live turns remain visible until replacement draft arrives", 1, viewModel.state.value.turns.size)
        assertEquals("Retained", viewModel.state.value.turns.single().words.single().text)
    }

    @Test
    fun endedBeforeRoomPublishesJobPreservesLiveTranscriptAndNeverFlashesAudioOnly() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
            liveTranscript.value = RecordingLiveTranscript(
                noteId = NOTE,
                words = listOf(Word("S1", 0L, 1_000L, "Retained")),
                doneMs = 2_000L,
            )
        }
        val viewModel = open(ports)
        advanceUntilIdle()
        assertEquals(1, viewModel.state.value.turns.size)

        // Reverse order: Ended(Saved(TRANSCRIBE)) arrives BEFORE Room publishes the queued/processing job.
        ports.transcriptionHandoffPending = true
        ports.details.value = ports.details.value?.copy(
            note = ports.details.value!!.note.copy(audioKind = AudioKind.PLAIN),
        )
        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()

        val handoffMode = viewModel.state.value.mode
        assertTrue(
            "Must not flash AudioOnly before Room publishes job, got $handoffMode",
            handoffMode is NoteMode.Recording,
        )
        assertEquals(RecordingPhase.Stopping, (handoffMode as NoteMode.Recording).recording.phase)
        assertEquals(1, viewModel.state.value.turns.size)
        assertEquals("Retained", viewModel.state.value.turns.single().words.single().text)

        // Now Room publishes the queued/processing job -> transitions seamlessly to Processing keeping turns.
        ports.setJob(
            JobEntity(
                noteId = NOTE,
                seq = 1L,
                kind = JobKind.TRANSCRIBE,
                state = JobState.RUNNING,
                doneMs = 0L,
                totalMs = 30_000L,
                enqueuedAt = 0L,
                updatedAt = 0L,
            ),
            phase = JobPhase.Starting,
        )
        advanceUntilIdle()

        assertTrue(viewModel.state.value.mode is NoteMode.Processing)
        assertEquals(1, viewModel.state.value.turns.size)
        assertEquals("Retained", viewModel.state.value.turns.single().words.single().text)
    }

    @Test
    fun emptyCaptureMicrophoneFailureSurfacesErrorInsteadOfClosingSilently() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote(title = "Quick memo")
            recording.value = activeRecording(title = "Quick memo")
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        viewModel.effects.test {
            // Separate events: first Finishing + Room deletes empty row, THEN Ended arrives.
            ports.recording.value = RecordingState.Finishing(NOTE, "Quick memo", elapsedMs = 0L, titleFinal = true)
            ports.details.value = null
            advanceUntilIdle()
            expectNoEvents()

            ports.recording.value = RecordingState.Ended(
                noteId = null,
                outcome = RecordingOutcome.MicrophoneFailed,
                failedNoteId = NOTE,
            )
            advanceUntilIdle()

            expectNoEvents()
            val failedMode = viewModel.state.value.mode as NoteMode.Recording
            assertEquals(RecordingPhase.Failed, failedMode.recording.phase)
            val banner = viewModel.state.value.banners.single()
            assertEquals(BannerKind.REC_MIC_FAILED, banner.kind)
            assertTrue(banner.args.noAudioSaved)
            assertEquals(listOf(BannerAction.BACK_TO_LIBRARY), banner.actions)

            viewModel.onEvent(NoteEvent.BannerAction(banner.id, BannerAction.BACK_TO_LIBRARY))
            assertEquals(NoteEffect.Close, awaitItem())
        }
    }

    @Test
    fun renameConfirmedFallsBackToRepositoryWhenControllerDeclines() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote(title = "Before")
            recording.value = activeRecording(title = "Before")
            acceptRecordingTitle = false
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        viewModel.onEvent(NoteEvent.RenameConfirmed("After race"))
        advanceUntilIdle()

        assertTrue("rename:After race" in ports.calls)
        assertTrue(ports.recordingCalls.none { it.startsWith("setRecordingTitle:") })
    }

    @Test
    fun queuedBeforeEndedThenDequeuedReturnsToAudioOnlyInsteadOfSaving() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        // Room publishes QUEUED before Ended(TRANSCRIBE) arrives.
        ports.details.value = ports.details.value?.copy(
            note = ports.details.value!!.note.copy(audioKind = AudioKind.PLAIN),
        )
        ports.setJob(
            JobEntity(
                noteId = NOTE,
                seq = 1L,
                kind = JobKind.TRANSCRIBE,
                state = JobState.QUEUED,
                doneMs = 0L,
                totalMs = 30_000L,
                enqueuedAt = 0L,
                updatedAt = 0L,
            ),
            phase = null,
        )
        advanceUntilIdle()

        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()
        assertTrue(viewModel.state.value.mode is NoteMode.Queued)

        // User removes queued job -> must return to AudioOnly, never stale Saving.
        ports.setJob(null, phase = null)
        advanceUntilIdle()

        assertEquals(NoteMode.AudioOnly, viewModel.state.value.mode)
    }

    @Test
    fun openingNoteAfterEndedAndDequeuedInLibraryShowsAudioOnlyNotSaving() = runTest(dispatcher) {
        // User finished from notification, removed queued job in Library, then opened the meeting while Ended is pending.
        val ports = RecordingNotePorts().apply {
            details.value = liveNote().let { it.copy(note = it.note.copy(audioKind = AudioKind.PLAIN)) }
            recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        assertEquals(NoteMode.AudioOnly, viewModel.state.value.mode)
        assertTrue("dismissRecordingEnded" in ports.recordingCalls)
    }

    @Test
    fun finishingQueuedDequeuedThenEndedReturnsToAudioOnlyNotSaving() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        // Finishing -> Room publishes QUEUED -> tablet sidebar removes queue row -> Ended(TRANSCRIBE) arrives late.
        ports.recording.value = RecordingState.Finishing(NOTE, "Weekly sync", elapsedMs = 30_000L, titleFinal = true)
        ports.details.value = ports.details.value?.copy(
            note = ports.details.value!!.note.copy(audioKind = AudioKind.PLAIN),
        )
        ports.setJob(
            JobEntity(
                noteId = NOTE,
                seq = 1L,
                kind = JobKind.TRANSCRIBE,
                state = JobState.QUEUED,
                doneMs = 0L,
                totalMs = 30_000L,
                enqueuedAt = 0L,
                updatedAt = 0L,
            ),
            phase = null,
        )
        advanceUntilIdle()

        ports.setJob(null, phase = null)
        advanceUntilIdle()

        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()

        assertEquals(NoteMode.AudioOnly, viewModel.state.value.mode)
    }

    @Test
    fun openingNoteAfterEmptyCaptureEndedStillSurfacesFailureBanner() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = null
            recording.value = RecordingState.Ended(
                noteId = null,
                outcome = RecordingOutcome.MicrophoneFailed,
                failedNoteId = NOTE,
            )
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        val failedMode = viewModel.state.value.mode as NoteMode.Recording
        assertEquals(RecordingPhase.Failed, failedMode.recording.phase)
        assertEquals(listOf(BannerKind.REC_MIC_FAILED), viewModel.state.value.banners.map { it.kind })
        assertTrue("dismissRecordingEnded" in ports.recordingCalls)
    }

    @Test
    fun openingNoteAfterAskConsentEndedStillPromptsModelDownload() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.ASK_CONSENT))
            missingModels = true
        }
        val viewModel = open(ports)

        viewModel.effects.test {
            advanceUntilIdle()
            assertEquals(NoteEffect.OpenModelDownload(ModelDownloadKey(NOTE)), awaitItem())
        }
        assertTrue("dismissRecordingEnded" in ports.recordingCalls)
    }

    @Test
    fun openingNoteDuringStartingShowsStartingModeAndBlocksDestructiveActions() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote(title = "Voice note")
            recording.value = RecordingState.Starting(title = "Starting title", noteId = NOTE)
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        val mode = viewModel.state.value.mode as NoteMode.Recording
        assertEquals(RecordingPhase.Starting, mode.recording.phase)
        assertEquals("Starting title", viewModel.state.value.title)

        // Destructive actions must be ignored on a LIVE_CAPTURE row during startup.
        viewModel.onEvent(NoteEvent.SheetAction(NoteAction.MOVE_TO_TRASH))
        viewModel.onEvent(NoteEvent.SheetAction(NoteAction.TRANSCRIBE))
        advanceUntilIdle()
        assertTrue(ports.calls.none { it.startsWith("trash") || it.startsWith("transcribe") })
    }

    @Test
    fun reopeningDuringFinishingAfterDequeueThenEndedShowsAudioOnlyNotSaving() = runTest(dispatcher) {
        // Job was already dequeued from sidebar while controller is still Finishing; user reopens Meeting screen.
        val ports = RecordingNotePorts().apply {
            details.value = liveNote().let { it.copy(note = it.note.copy(audioKind = AudioKind.PLAIN)) }
            recording.value = RecordingState.Finishing(NOTE, "Weekly sync", elapsedMs = 20_000L, titleFinal = true)
        }
        val viewModel = open(ports)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.mode is NoteMode.Recording)

        // Ended(TRANSCRIBE) arrives; fresh repository check sees no job -> clears awaitingTranscription -> AudioOnly.
        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()

        assertEquals(NoteMode.AudioOnly, viewModel.state.value.mode)
    }

    @Test
    fun startOverAfterProcessingDraftDoesNotResurrectProvisionalRecordingTranscript() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
            liveTranscript.value = RecordingLiveTranscript(
                noteId = NOTE,
                words = listOf(Word("S1", 0L, 1_000L, "Provisional")),
                doneMs = 2_000L,
            )
        }
        val viewModel = open(ports)
        advanceUntilIdle()
        assertEquals("Provisional", viewModel.state.value.turns.single().words.single().text)

        // Recording ends and processing draft replaces provisional turns.
        ports.details.value = ports.details.value?.copy(
            note = ports.details.value!!.note.copy(audioKind = AudioKind.PLAIN),
        )
        val runningJob = JobEntity(
            noteId = NOTE,
            seq = 1L,
            kind = JobKind.TRANSCRIBE,
            state = JobState.RUNNING,
            doneMs = 5_000L,
            totalMs = 30_000L,
            enqueuedAt = 0L,
            updatedAt = 0L,
        )
        val processedDraft = DraftState(
            words = listOf(Word("S1", 0L, 1_000L, "Processed")),
            labels = emptyMap(),
            automatic = emptySet(),
            suggestions = emptyList(),
            tentativeFromMs = 0L,
            namingOpen = true,
        )
        ports.setJob(runningJob, phase = JobPhase.Transcribing(progress(), processedDraft))
        ports.recording.value = RecordingState.Ended(NOTE, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE))
        advanceUntilIdle()
        assertEquals("Processed", viewModel.state.value.turns.single().words.single().text)

        // Start over resets the processing draft to empty: retired provisional text must NOT reappear.
        val emptyDraft = DraftState(
            words = emptyList(),
            labels = emptyMap(),
            automatic = emptySet(),
            suggestions = emptyList(),
            tentativeFromMs = 0L,
            namingOpen = true,
        )
        ports.setJob(runningJob, phase = JobPhase.Transcribing(progress(), emptyDraft))
        advanceUntilIdle()
        assertTrue(viewModel.state.value.turns.isEmpty())
    }

    @Test
    fun recordingOpenLibraryEmitsCloseToLibrary() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        viewModel.effects.test {
            viewModel.onEvent(NoteEvent.RecordingOpenLibrary)
            assertEquals(NoteEffect.CloseToLibrary, awaitItem())
        }
    }

    @Test
    fun visibleLiveCaptureNeverOpensPlayerAndLevelsOnlyCollectWhileActiveForThisNote() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = RecordingState.Starting(title = "Starting", noteId = NOTE)
        }
        val viewModel = open(ports)
        viewModel.onVisible(true)
        advanceUntilIdle()

        assertTrue("No player may open on LIVE_CAPTURE", ports.calls.none { it.startsWith("openPlayer") })
        assertEquals("Levels do not collect during Starting", 0, ports.levelSubscribers)

        ports.recording.value = activeRecording()
        advanceUntilIdle()
        assertEquals("Levels collect while Active for this note", 1, ports.levelSubscribers)
        assertTrue("No player may open while Active", ports.calls.none { it.startsWith("openPlayer") })

        ports.recording.value = RecordingState.Finishing(NOTE, "Weekly sync", elapsedMs = 30_000L, titleFinal = true)
        advanceUntilIdle()
        assertEquals("Levels stop on Finishing", 0, ports.levelSubscribers)

        ports.recording.value = activeRecording().copy(noteId = "other-note")
        advanceUntilIdle()
        assertEquals("Levels stay off for another note's Active recording", 0, ports.levelSubscribers)
    }

    @Test
    fun failedRecordingTitleSurfacesSnackbarAndRetryActionRecovers() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote().let { it.copy(note = it.note.copy(audioKind = AudioKind.PLAIN)) }
            recordingTitleSaveFailed.value = TitleSaveFailure(NOTE, "Final title", "Voice note")
        }
        val viewModel = open(ports)
        advanceUntilIdle()

        val snackbar = viewModel.state.value.snackbar
        assertEquals(SnackbarKind.RENAME_FAILED, snackbar?.kind)
        assertTrue(snackbar?.undo == true)

        viewModel.onEvent(NoteEvent.SnackbarUndo)
        advanceUntilIdle()

        assertTrue("retryRecordingTitle:$NOTE" in ports.recordingCalls)
    }

    @Test
    fun saveFailedShowsRetryFinalizeAndRecoversPlayableMeeting() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            recording.value = activeRecording()
        }
        val viewModel = open(ports)
        viewModel.onVisible(true)
        advanceUntilIdle()

        ports.recordingFailedFinalizations.value = mapOf(
            NOTE to RecordingOutcome.SaveFailed(elapsedMs = 30_000L, transcribe = false),
        )
        ports.recording.value = RecordingState.Ended(
            noteId = null,
            outcome = RecordingOutcome.SaveFailed(elapsedMs = 30_000L, transcribe = false),
            failedNoteId = NOTE,
        )
        advanceUntilIdle()

        val failedState = viewModel.state.value
        assertTrue(failedState.mode is NoteMode.Recording)
        assertEquals(RecordingPhase.Failed, (failedState.mode as NoteMode.Recording).recording.phase)
        val banner = failedState.banners.single()
        assertEquals(BannerKind.REC_MIC_FAILED, banner.kind)
        assertTrue(banner.args.saveFailed)
        assertEquals(listOf(BannerAction.RETRY_FINALIZE), banner.actions)
        assertNull("LIVE_CAPTURE must not expose a player while SaveFailed", failedState.playback)
        assertTrue(ports.calls.none { it.startsWith("openPlayer") })

        ports.onRetryFinalize = {
            ports.recordingFailedFinalizations.value = emptyMap()
            ports.details.value = liveNote().let { it.copy(note = it.note.copy(audioKind = AudioKind.PLAIN)) }
            AfterFinish.AUDIO_ONLY
        }
        viewModel.onEvent(NoteEvent.BannerAction(banner.id, BannerAction.RETRY_FINALIZE))
        advanceUntilIdle()
        assertTrue("retryRecordingFinalize:$NOTE" in ports.recordingCalls)

        val recovered = viewModel.state.value
        assertEquals(NoteMode.AudioOnly, recovered.mode)
        assertTrue(recovered.banners.none { it.kind == BannerKind.REC_MIC_FAILED })
        assertTrue(ports.calls.any { it.startsWith("openPlayer") })
    }

    @Test
    fun reopeningMeetingAfterLeavingToLibraryPreservesSaveFailedAndRetryRecovers() = runTest(dispatcher) {
        val ports = RecordingNotePorts().apply {
            details.value = liveNote()
            // Another capture is now active, and Ended for NOTE was already consumed earlier.
            recording.value = activeRecording().copy(noteId = "other-note")
            recordingFailedFinalizations.value = mapOf(
                NOTE to RecordingOutcome.SaveFailed(elapsedMs = 45_000L, transcribe = false),
            )
        }
        val viewModel = open(ports)
        viewModel.onVisible(true)
        advanceUntilIdle()

        val reopened = viewModel.state.value
        assertTrue(reopened.mode is NoteMode.Recording)
        assertEquals(RecordingPhase.Failed, (reopened.mode as NoteMode.Recording).recording.phase)
        val banner = reopened.banners.single()
        assertEquals(BannerKind.REC_MIC_FAILED, banner.kind)
        assertTrue(banner.args.saveFailed)
        assertEquals(listOf(BannerAction.RETRY_FINALIZE), banner.actions)
        assertNull(reopened.playback)
        assertTrue(ports.calls.none { it.startsWith("openPlayer") })

        ports.onRetryFinalize = {
            ports.recordingFailedFinalizations.value = emptyMap()
            ports.details.value = liveNote().let { it.copy(note = it.note.copy(audioKind = AudioKind.PLAIN)) }
            AfterFinish.AUDIO_ONLY
        }
        viewModel.onEvent(NoteEvent.BannerAction(banner.id, BannerAction.RETRY_FINALIZE))
        advanceUntilIdle()

        val recovered = viewModel.state.value
        assertEquals(NoteMode.AudioOnly, recovered.mode)
        assertTrue(recovered.banners.none { it.kind == BannerKind.REC_MIC_FAILED })
        assertTrue(ports.calls.any { it.startsWith("openPlayer") })
    }

    private fun progress() = RunningProgress(
        headline = EngineHeadline.FINDING_WORDS,
        rangeStartMs = 0,
        rangeEndMs = 1_000,
        percent = 40,
        step = Step.WORDS_AND_VOICES,
        matchingSkipped = false,
        timeLeft = TimeLeft.Calculating,
        doneMs = 1_600,
        totalMs = 4_000,
        battery = BatteryLine.Unavailable,
        words = 2,
        lowMemory = false,
    )

    private class RecordingNotePorts : FakeNotePorts() {
        override val liveTranscript = MutableStateFlow<RecordingLiveTranscript?>(null)
        override val recordingTitleSaveFailed = MutableStateFlow<TitleSaveFailure?>(null)
        override val recordingFailedFinalizations =
            MutableStateFlow<Map<String, RecordingOutcome.SaveFailed>>(emptyMap())
        var onRetryFinalize: suspend (String) -> AfterFinish? = { null }
        val levelFlow = MutableStateFlow(WaveformLevels.Empty)
        var levelSubscribers = 0
        override val recordingLevels: Flow<WaveformLevels> = levelFlow
            .onStart { levelSubscribers++ }
            .onCompletion { levelSubscribers-- }
        val recordingCalls = mutableListOf<String>()
        var missingModels = false
        var acceptRecordingTitle = true
        var transcriptionHandoffPending: Boolean? = null

        override fun setRecordingTitle(noteId: String, title: String): Boolean {
            val current = recording.value
            val owned = (current is RecordingState.Starting && current.noteId == noteId) ||
                (current is RecordingState.Active && current.noteId == noteId) ||
                (current is RecordingState.Finishing && current.noteId == noteId)
            if (!acceptRecordingTitle || !owned) return false
            recordingCalls += "setRecordingTitle:$title"
            return true
        }

        override suspend fun hasTranscriptionHandoff(id: String): Boolean =
            transcriptionHandoffPending ?: super.hasTranscriptionHandoff(id)

        override fun pauseRecording() {
            recordingCalls += "pauseRecording"
        }

        override fun resumeRecording() {
            recordingCalls += "resumeRecording"
        }

        override fun finishRecording(title: String?) {
            recordingCalls += "finishRecording:$title"
        }

        override fun markRecordingMoment() {
            recordingCalls += "markRecordingMoment"
        }

        override fun dismissRecordingEnded() {
            recordingCalls += "dismissRecordingEnded"
        }

        override fun retryRecordingTitle(noteId: String) {
            recordingCalls += "retryRecordingTitle:$noteId"
            recordingTitleSaveFailed.value = null
        }

        override suspend fun retryRecordingFinalize(noteId: String): AfterFinish? {
            recordingCalls += "retryRecordingFinalize:$noteId"
            return onRetryFinalize(noteId)
        }

        override fun dismissRecordingTitleFailed(noteId: String) {
            recordingCalls += "dismissRecordingTitleFailed:$noteId"
            recordingTitleSaveFailed.value = null
        }

        override suspend fun modelsMissingForRecording(): Boolean = missingModels
    }
}
