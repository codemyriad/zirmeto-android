package io.codemyriad.zirmeto.recording

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RecordingTitleTimingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun eachEditRestartsTheDebounceAndOnlyTheLastTitleIsWritten() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(notes)
        val debounceMs = RecordingController.Timing().titleDebounceMs
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        assertTrue(controller.state.value is RecordingState.Active)

        controller.setTitle("First")
        runCurrent()
        advanceTimeBy(debounceMs / 2)
        controller.setTitle("Second")
        runCurrent()
        advanceTimeBy(debounceMs / 2)
        runCurrent()
        assertTrue("the first edit's deadline cannot write a cancelled title", notes.written.isEmpty())

        controller.setTitle("Final title ")
        runCurrent()
        advanceTimeBy(debounceMs - 1)
        runCurrent()
        assertTrue("the latest edit still waits its whole debounce", notes.written.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("Final title"), notes.written)
        assertEquals("Final title ", (controller.state.value as RecordingState.Active).title)

        advanceTimeBy(debounceMs * 2)
        runCurrent()
        assertEquals("no superseded title task writes later", listOf("Final title"), notes.written)
    }

    @Test fun finishAcknowledgesSavingBeforeQueuedRecorderWorkCanRun() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        val active = controller.state.value as RecordingState.Active

        controller.finish("Final title")
        assertEquals(
            "Saving is synchronous even while the recorder dispatcher has not run",
            RecordingState.Finishing(active.noteId, "Final title", active.elapsedMs, titleFinal = true),
            controller.state.value,
        )
        controller.finish("Duplicate tap")
        controller.pause()
        controller.resume()
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals("only the first Finish saves", listOf("Final title"), notes.written)
        assertEquals(1, notes.finishes)
    }

    @Test fun finishDuringStartupStillSavesAfterTheMicrophoneStarts() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        controller.finish("Final title")
        runCurrent()
        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(listOf("Final title"), notes.written)
        assertEquals(1, notes.finishes)
    }

    @Test fun renameDuringFinishingIsPreservedWhenSaveCompletes() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        val active = controller.state.value as RecordingState.Active

        controller.finish("Initial title")
        controller.setTitle("Renamed during saving")
        assertEquals(
            RecordingState.Finishing(active.noteId, "Renamed during saving", active.elapsedMs, titleFinal = true),
            controller.state.value,
        )
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(listOf("Renamed during saving"), notes.written)
        assertEquals(1, notes.finishes)
    }

    @Test fun renameWhileFinalSaveWriteIsSuspendedWins() = runTest {
        val firstWriteEntered = CompletableDeferred<Unit>()
        val releaseFirstWrite = CompletableDeferred<Unit>()
        val notes = TitleNotes(
            root = folder.newFolder(),
            onRename = { _, title ->
                if (title == "Initial title") {
                    firstWriteEntered.complete(Unit)
                    releaseFirstWrite.await()
                }
            },
        )
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        runCurrent()

        controller.finish("Initial title")
        runCurrent()
        firstWriteEntered.await()

        // Rename arrives while the first final DB write is suspended; controller must persist the newer title last.
        controller.setTitle("Renamed while saving")
        releaseFirstWrite.complete(Unit)
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(listOf("Initial title", "Renamed while saving"), notes.written)
        assertEquals(1, notes.finishes)
    }

    @Test fun renameDuringTranscriptionHandoffIsPersistedBeforeEnding() = runTest {
        val handoffEntered = CompletableDeferred<Unit>()
        val releaseHandoff = CompletableDeferred<Unit>()
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(
            notes = notes,
            handoff = TranscriptionHandoff {
                handoffEntered.complete(Unit)
                releaseHandoff.await()
                true
            },
        )
        assertTrue(controller.start("Weekly sync"))
        runCurrent()

        controller.finish("Initial title")
        runCurrent()
        handoffEntered.await()

        // Rename arrives while next() is suspended waiting for transcription handoff.
        controller.setTitle("Renamed during handoff")
        releaseHandoff.complete(Unit)
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(listOf("Initial title", "Renamed during handoff"), notes.written)
        assertEquals(1, notes.finishes)
    }

    @Test fun setTitleAdmissionIsAtomicPerNoteIdAndDeclinesAfterEnded() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        val active = controller.state.value as RecordingState.Active

        assertFalse(controller.setTitle("Wrong note", expectedNoteId = "other-note"))
        assertTrue(controller.setTitle("Right note", expectedNoteId = active.noteId))

        controller.finish("Right note")
        controller.finish("Duplicate finish")
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertFalse(controller.setTitle("Too late", expectedNoteId = active.noteId))
        assertEquals(listOf("Right note"), notes.written)
        assertEquals(1, notes.finishes)
    }

    @Test fun dismissingEndedImmediatelyDoesNotGetOverwrittenByPreviousCleanup() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val controller = recorder(notes)
        val dismissed = CompletableDeferred<Unit>()
        val collector = backgroundScope.launch {
            controller.state.collect { state ->
                if (state is RecordingState.Ended && !dismissed.isCompleted) {
                    controller.dismissEnded()
                    dismissed.complete(Unit)
                }
            }
        }
        assertTrue(controller.start("First meeting"))
        runCurrent()

        controller.finish("First meeting")
        runCurrent()
        dismissed.await()
        runCurrent()

        assertEquals(RecordingState.Idle, controller.state.value)
        collector.cancel()
    }

    @Test fun renameDuringStorageCheckIsPreservedOnTransitionToActive() = runTest {
        val notes = TitleNotes(folder.newFolder())
        val platform = FakePlatform()
        val controller = RecordingController(
            RecordingController.Parts(
                scope = backgroundScope,
                dispatcher = StandardTestDispatcher(testScheduler),
                ready = {},
                notes = { notes },
                capture = FakeCaptureSource(),
                platform = platform,
                handoff = TranscriptionHandoff { true },
                consent = FakeConsent(),
                defaultTitle = { "Voice note" },
                clock = { 0L },
            ),
        )
        platform.controller = { controller }
        var acceptedDuringStorageCheck = false
        platform.onUsableBytes = {
            platform.onUsableBytes = null
            val starting = controller.state.value as RecordingState.Starting
            acceptedDuringStorageCheck = controller.setTitle(
                "Renamed during storage check",
                expectedNoteId = starting.noteId,
            )
        }

        assertTrue(controller.start("Weekly sync"))
        runCurrent()

        assertTrue(acceptedDuringStorageCheck)
        val active = controller.state.value as RecordingState.Active
        assertEquals("Renamed during storage check", active.title)

        advanceTimeBy(RecordingController.Timing().titleDebounceMs)
        runCurrent()
        assertEquals(listOf("Renamed during storage check"), notes.written)
    }

    @Test fun failedFinalRenameAfterHandoffIsRetriedAndPersisted() = runTest {
        val handoffEntered = CompletableDeferred<Unit>()
        val releaseHandoff = CompletableDeferred<Unit>()
        var attempts = 0
        val notes = TitleNotes(
            root = folder.newFolder(),
            onRename = { _, title ->
                if (title == "Renamed during handoff") {
                    attempts++
                    if (attempts == 1) throw IOException("db busy")
                }
            },
        )
        val controller = recorder(
            notes = notes,
            handoff = TranscriptionHandoff {
                handoffEntered.complete(Unit)
                releaseHandoff.await()
                true
            },
        )
        assertTrue(controller.start("Weekly sync"))
        runCurrent()

        controller.finish("Initial title")
        runCurrent()
        handoffEntered.await()

        controller.setTitle("Renamed during handoff")
        releaseHandoff.complete(Unit)
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(2, attempts)
        assertEquals(listOf("Initial title", "Renamed during handoff"), notes.written)
    }

    @Test fun failedRenameDuringFinishIsRetriedBeforeEnding() = runTest {
        val finishEntered = CompletableDeferred<Unit>()
        val releaseFinish = CompletableDeferred<Unit>()
        var attempts = 0
        val notes = TitleNotes(
            root = folder.newFolder(),
            onRename = { _, title ->
                if (title == "Renamed during finish") {
                    attempts++
                    if (attempts == 1) throw IOException("db busy")
                }
            },
            onFinish = {
                finishEntered.complete(Unit)
                releaseFinish.await()
            },
        )
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        runCurrent()

        controller.finish("Initial title")
        runCurrent()
        finishEntered.await()

        controller.setTitle("Renamed during finish")
        releaseFinish.complete(Unit)
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(2, attempts)
        assertEquals(listOf("Initial title", "Renamed during finish"), notes.written)
    }

    @Test fun delayedRetryDoesNotOverwriteNewerPostEndedRename() = runTest {
        val handoffEntered = CompletableDeferred<Unit>()
        val releaseHandoff = CompletableDeferred<Unit>()
        var attempts = 0
        val notes = TitleNotes(
            root = folder.newFolder(),
            onRename = { _, title ->
                if (title == "Stale handoff rename") {
                    attempts++
                    if (attempts <= 2) throw IOException("db busy")
                }
            },
        )
        val controller = recorder(
            notes = notes,
            handoff = TranscriptionHandoff {
                handoffEntered.complete(Unit)
                releaseHandoff.await()
                true
            },
        )
        assertTrue(controller.start("Weekly sync"))
        runCurrent()

        controller.finish("Initial title")
        runCurrent()
        handoffEntered.await()

        controller.setTitle("Stale handoff rename")
        releaseHandoff.complete(Unit)
        runCurrent()

        assertTrue(controller.state.value is RecordingState.Ended)
        assertEquals(2, attempts)

        // Newer rename arrives from Library/Meeting before the delayed retry fires.
        notes.currentDbTitle = "Newer Library rename"
        advanceTimeBy(RecordingController.Timing().titleDebounceMs)
        runCurrent()

        assertEquals(2, attempts)
        assertEquals("Newer Library rename", notes.currentDbTitle)
        assertEquals(listOf("Initial title"), notes.written)
        assertNull(controller.titleSaveFailed.value)
    }

    @Test fun delayedRetryAfterInitialWriteFailureStillGuardedAgainstNewerRename() = runTest {
        var failWrites = true
        val notes = TitleNotes(
            root = folder.newFolder(),
            onRename = { _, _ ->
                if (failWrites) throw IOException("db locked")
            },
        )
        val controller = recorder(notes)
        assertTrue(controller.start(""))
        runCurrent()

        controller.finish("Initial failed title")
        runCurrent()
        assertTrue(controller.state.value is RecordingState.Ended)
        assertTrue(notes.written.isEmpty())

        // Newer rename arrives from Library/Meeting while DB recovers; atomic guard must preserve it.
        failWrites = false
        notes.currentDbTitle = "Newer Library rename"
        advanceTimeBy(RecordingController.Timing().titleDebounceMs)
        runCurrent()

        assertEquals("Newer Library rename", notes.currentDbTitle)
        assertTrue(notes.written.isEmpty())
        assertNull(controller.titleSaveFailed.value)
    }

    @Test fun exhaustedDelayedRetrySurfacesTitleSaveFailureAndManualRetryRecovers() = runTest {
        val handoffEntered = CompletableDeferred<Unit>()
        val releaseHandoff = CompletableDeferred<Unit>()
        var failTarget = true
        val notes = TitleNotes(
            root = folder.newFolder(),
            onRename = { _, title ->
                if (title == "Always fails" && failTarget) throw IOException("disk full")
            },
        )
        val controller = recorder(
            notes = notes,
            handoff = TranscriptionHandoff {
                handoffEntered.complete(Unit)
                releaseHandoff.await()
                true
            },
        )
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        val active = controller.state.value as RecordingState.Active

        controller.finish("Initial title")
        runCurrent()
        handoffEntered.await()

        controller.setTitle("Always fails")
        releaseHandoff.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value is RecordingState.Ended)

        advanceTimeBy(RecordingController.Timing().titleDebounceMs)
        runCurrent()

        assertEquals(
            TitleSaveFailure(active.noteId, "Always fails", "Initial title"),
            controller.titleSaveFailed.value,
        )

        // Manual retry after DB recovers persists the pending title and clears the failure state.
        failTarget = false
        controller.retryFailedTitle(active.noteId)
        runCurrent()

        assertNull(controller.titleSaveFailed.value)
        assertEquals(listOf("Initial title", "Always fails"), notes.written)
    }

    @Test fun throwingNotesFinishSurfacesSaveFailedAndRetryFinalizeRecovers() = runTest {
        var handoffCalled = false
        var failFinish = true
        val notes = TitleNotes(
            root = folder.newFolder(),
            onFinish = { if (failFinish) throw IOException("db finish failed") },
        )
        val controller = recorder(
            notes = notes,
            handoff = TranscriptionHandoff {
                handoffCalled = true
                true
            },
        )
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        val active = controller.state.value as RecordingState.Active

        controller.finish("Weekly sync")
        runCurrent()

        val failed = controller.state.value as RecordingState.Ended
        assertEquals(null, failed.noteId)
        assertEquals(active.noteId, failed.failedNoteId)
        assertEquals(RecordingOutcome.SaveFailed(elapsedMs = 0L, transcribe = true), failed.outcome)
        assertEquals(
            RecordingOutcome.SaveFailed(elapsedMs = 0L, transcribe = true),
            controller.failedFinalizations.value[active.noteId],
        )
        assertEquals(false, handoffCalled)
        assertEquals(0, notes.finishes)

        // Retrying finalisation after the DB recovers finishes the row and queues transcription.
        failFinish = false
        val after = controller.retryFinalize(active.noteId)
        runCurrent()

        assertEquals(AfterFinish.TRANSCRIBE, after)
        assertNull(controller.failedFinalizations.value[active.noteId])
        assertEquals(true, handoffCalled)
        assertEquals(1, notes.finishes)
    }

    @Test fun retryFinalizePreservesNewerRenameMadeOnFailedMeetingScreen() = runTest {
        val finishEntered = CompletableDeferred<Unit>()
        val releaseFinish = CompletableDeferred<Unit>()
        var failFinish = true
        val notes = TitleNotes(
            root = folder.newFolder(),
            onFinish = {
                if (failFinish) {
                    finishEntered.complete(Unit)
                    releaseFinish.await()
                    throw IOException("db finish failed")
                }
            },
        )
        val controller = recorder(notes)
        assertTrue(controller.start("Weekly sync"))
        runCurrent()
        val active = controller.state.value as RecordingState.Active

        controller.finish("Weekly sync")
        runCurrent()
        finishEntered.await()

        // Rename arrives while finish() is suspended; finish() then fails.
        controller.setTitle("Rename during finish")
        releaseFinish.complete(Unit)
        runCurrent()
        assertTrue(active.noteId in controller.failedFinalizations.value)

        // User renames the meeting on the failed meeting screen directly in the repository.
        notes.currentDbTitle = "Newer failed-screen rename"
        failFinish = false
        val after = controller.retryFinalize(active.noteId)
        runCurrent()

        assertEquals(AfterFinish.TRANSCRIBE, after)
        assertEquals("Newer failed-screen rename", notes.currentDbTitle)
        assertEquals(1, notes.finishes)
        assertNull(controller.failedFinalizations.value[active.noteId])
    }

    @Test fun retryFinalizeSuspendedDoesNotOverwriteConcurrentNewRecording() = runTest {
        var failFinish = true
        val retryEntered = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        var gateRetry = false
        val notes = TitleNotes(
            root = folder.newFolder(),
            onFinish = {
                if (failFinish) throw IOException("db finish failed")
                if (gateRetry) {
                    gateRetry = false
                    retryEntered.complete(Unit)
                    releaseRetry.await()
                }
            },
        )
        val controller = recorder(notes)
        assertTrue(controller.start("First meeting"))
        runCurrent()
        val firstNoteId = (controller.state.value as RecordingState.Active).noteId

        controller.finish("First meeting")
        runCurrent()
        assertTrue(firstNoteId in controller.failedFinalizations.value)
        controller.dismissEnded()

        failFinish = false
        gateRetry = true
        val retryDeferred = async { controller.retryFinalize(firstNoteId) }
        runCurrent()
        retryEntered.await()

        // Start a brand-new recording while retryFinalize(firstNoteId) is still suspended.
        assertTrue(controller.start("Second meeting"))
        runCurrent()
        val secondActive = controller.state.value as RecordingState.Active
        assertEquals("Second meeting", secondActive.title)
        assertEquals("note-2", secondActive.noteId)

        // Release retryFinalize(firstNoteId): it must finish noteA without touching noteB's Active state.
        releaseRetry.complete(Unit)
        val after = retryDeferred.await()
        runCurrent()

        assertEquals(AfterFinish.TRANSCRIBE, after)
        assertNull(controller.failedFinalizations.value[firstNoteId])
        assertTrue(firstNoteId in notes.finishedIds)
        val stateAfter = controller.state.value as RecordingState.Active
        assertEquals(secondActive.noteId, stateAfter.noteId)
        assertEquals("Second meeting", stateAfter.title)
    }

    private fun TestScope.recorder(
        notes: TitleNotes,
        handoff: TranscriptionHandoff = TranscriptionHandoff { true },
    ): RecordingController {
        val platform = FakePlatform()
        val controller = RecordingController(
            RecordingController.Parts(
                scope = backgroundScope,
                dispatcher = StandardTestDispatcher(testScheduler),
                ready = {},
                notes = { notes },
                capture = FakeCaptureSource(),
                platform = platform,
                handoff = handoff,
                consent = FakeConsent(),
                defaultTitle = { "Voice note" },
                clock = { 0L },
            ),
        )
        platform.controller = { controller }
        return controller
    }

    private class TitleNotes(
        private val root: File,
        private val onRename: suspend (String, String) -> Unit = { _, _ -> },
        private val onFinish: suspend () -> Unit = {},
    ) : RecordingNotes {
        val written = mutableListOf<String>()
        val finishedIds = mutableListOf<String>()
        var currentDbTitle: String? = null
        var finishes = 0
        private var created = 0

        override suspend fun create(title: String, createdAt: Long, format: CaptureFormat): String {
            val id = if (created++ == 0) "note" else "note-$created"
            currentDbTitle = title
            return id
        }

        override fun directory(noteId: String): File = root

        override suspend fun rename(noteId: String, title: String) {
            onRename(noteId, title)
            currentDbTitle = title
            written += title
        }

        override suspend fun renameIfUnchanged(noteId: String, expectedTitle: String, title: String): Boolean {
            if (currentDbTitle != expectedTitle) return false
            rename(noteId, title)
            return true
        }

        override suspend fun finish(noteId: String, durationMs: Long) {
            onFinish()
            finishes++
            finishedIds += noteId
        }

        override suspend fun discard(noteId: String) = Unit
    }
}
