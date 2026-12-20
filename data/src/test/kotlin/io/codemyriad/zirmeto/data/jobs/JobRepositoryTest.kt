package io.codemyriad.zirmeto.data.jobs

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.PauseReason
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.checkpoint.CheckpointRepository
import io.codemyriad.zirmeto.data.checkpoint.noteId
import io.codemyriad.zirmeto.data.db.Converters
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.TrashedJob
import io.codemyriad.zirmeto.data.notes.NoteRepository
import io.codemyriad.zirmeto.data.notes.NotesHarness
import io.codemyriad.zirmeto.data.notes.SealedAdopter
import io.codemyriad.zirmeto.data.voices.VoiceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections

/** The queue rules of JobRepository (architecture 4.7 and 5.2): enqueue, FIFO, one RUNNING job, transitions. */
@RunWith(RobolectricTestRunner::class)
class JobRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var h: NotesHarness
    private lateinit var jobs: JobRepository
    private var choice = SpeechModel.PARAKEET
    private val cancelled: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before fun setUp() {
        h = NotesHarness(folder)
        val checkpoints = CheckpointRepository(h.db, h.paths, h.dispatchers, h.locks)
        jobs = JobRepository(
            h.db,
            h.paths,
            h.dispatchers,
            h.locks,
            checkpoints,
            SealedAdopter.of(h.documents, VoiceRepository(h.db, h.paths, h.dispatchers, checkpoints.names)),
            RunningJobCanceller { cancelled += it },
            speechChoice = { choice },
        ) { h.now }
    }

    @After fun tearDown() = h.close()

    private suspend fun job(id: String): JobEntity = requireNotNull(jobs.job(id)) { "no job $id" }

    private suspend fun notes(count: Int): List<String> = (1..count).map { noteId(it).also { id -> h.plainNote(id) } }

    @Test fun settingsOnlyChangesTheIdentityOfNewJobs() = runTest {
        val (a, b) = notes(2)
        choice = SpeechModel.INCLUDED
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        choice = SpeechModel.PARAKEET
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        jobs.enqueue(b, JobKind.TRANSCRIBE)
        assertEquals(SpeechModel.INCLUDED.identity, job(a).speechIdentity)
        assertEquals(choice.identity, job(b).speechIdentity)
        assertEquals(job(a).speechIdentity, h.db.jobs().job(a)?.speechIdentity)
    }

    @Test fun restoreKeepsSupportedPinsAndRequiresConsentForRetiredWhistle() = runTest {
        val repository = NoteRepository(
            h.db,
            h.paths,
            h.dispatchers,
            h.locks,
            h.documents,
            h.background,
            jobs,
            h.ports,
        ) { h.now }
        val ids = notes(SpeechModel.entries.size)
        for ((index, original) in SpeechModel.entries.withIndex()) {
            val id = ids[index]
            choice = original
            jobs.enqueue(id, JobKind.TRANSCRIBE)
            assertTrue(repository.moveToTrash(id))
            assertNull(jobs.job(id))
            val pin = if (original == SpeechModel.COHERE_NANO) TranscriptStyle.CLEAN.jobIdentity else original.identity
            assertEquals(pin, h.row(id).trashedJob?.speechIdentity)
            choice = SpeechModel.entries.first { it != original }
            assertTrue(repository.restore(id))
            val restored = job(id)
            if (original == SpeechModel.INCLUDED) {
                assertEquals(choice.identity, restored.speechIdentity)
                assertEquals(JobState.NEEDS_CONSENT, restored.state)
            } else {
                assertEquals(pin, restored.speechIdentity)
                assertEquals(original.identity, SpeechModel.current(pin))
                assertEquals(JobState.QUEUED, restored.state)
            }
        }
    }

    @Test fun trashCodecKeepsUnknownPinsAndReadsLegacyParakeetWithoutUsingSettings() {
        val converters = Converters()
        val snapshot = TrashedJob(JobState.QUEUED, JobKind.TRANSCRIBE, "unknown/pin")
        assertEquals(snapshot, converters.toTrashedJob(converters.fromTrashedJob(snapshot)))
        assertEquals(
            SpeechModel.PARAKEET.identity,
            converters.toTrashedJob("QUEUED/TRANSCRIBE").speechIdentity,
        )
    }

    @Test fun enqueueAddsAtTheBack() = runTest {
        val (a, b) = notes(2)
        assertEquals(1L, (jobs.enqueue(a, JobKind.TRANSCRIBE) as EnqueueOutcome.Queued).job.seq)
        assertEquals(2L, (jobs.enqueue(b, JobKind.TRANSCRIBE) as EnqueueOutcome.Queued).job.seq)
        assertEquals(JobState.QUEUED, job(a).state)
        assertEquals(0, job(a).attempts)
    }

    @Test fun enqueueLeavesQueuedAndRunningJobs() = runTest {
        val (a, b) = notes(2)
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        jobs.enqueue(b, JobKind.TRANSCRIBE)
        assertEquals(EnqueueOutcome.Unchanged(job(a)), jobs.enqueue(a, JobKind.TRANSCRIBE))
        jobs.claimNext()
        assertEquals(EnqueueOutcome.Unchanged(job(a)), jobs.enqueue(a, JobKind.TRANSCRIBE_AGAIN))
        assertEquals(JobState.RUNNING, job(a).state)
        assertEquals(1L, job(a).seq)
    }

    @Test fun enqueueRequeuesStoppedJobsWithAFreshStart() = runTest {
        val ids = notes(4)
        ids.forEach { jobs.enqueue(it, JobKind.TRANSCRIBE) }
        val (paused, failed, consent) = ids
        val other = ids[3]
        h.db.jobs().update(job(paused).copy(state = JobState.PAUSED, pauseReason = PauseReason.MEMORY, attempts = 3))
        h.db.jobs().update(job(failed).copy(state = JobState.FAILED, failure = "DOWNLOAD", attempts = 1))
        h.db.jobs().update(job(consent).copy(state = JobState.NEEDS_CONSENT))

        val seqs = listOf(paused, failed, consent).map { id ->
            val queued = (jobs.enqueue(id, JobKind.TRANSCRIBE_AGAIN) as EnqueueOutcome.Queued).job
            assertEquals(queued, job(id))
            assertEquals(JobState.QUEUED, queued.state)
            assertNull(queued.pauseReason)
            assertNull(queued.failure)
            assertEquals(0, queued.attempts)
            assertEquals(JobKind.TRANSCRIBE_AGAIN, queued.kind)
            queued.seq
        }
        assertEquals(listOf(5L, 6L, 7L), seqs)
        assertEquals(4L, job(other).seq)
    }

    @Test fun enqueueRefusesNotesThatCannotBeTranscribed() = runTest {
        val (trashed, recording, unknown) = notes(3)
        h.notes.moveToTrash(trashed)
        h.db.notes().update(h.row(recording).copy(audioKind = AudioKind.LIVE_CAPTURE))
        h.db.notes().update(
            h.row(unknown).copy(audioKind = AudioKind.DOCUMENT, documentState = DocumentState.UNKNOWN_FORMAT),
        )

        assertEquals(EnqueueOutcome.Refused(EnqueueRefusal.TRASHED), jobs.enqueue(trashed, JobKind.TRANSCRIBE))
        assertEquals(EnqueueOutcome.Refused(EnqueueRefusal.RECORDING), jobs.enqueue(recording, JobKind.TRANSCRIBE))
        assertEquals(
            EnqueueOutcome.Refused(EnqueueRefusal.UNKNOWN_FORMAT),
            jobs.enqueue(unknown, JobKind.TRANSCRIBE_AGAIN),
        )
        assertEquals(EnqueueOutcome.Refused(EnqueueRefusal.NO_NOTE), jobs.enqueue(noteId(9), JobKind.TRANSCRIBE))
        assertTrue(h.db.jobs().all().isEmpty())
    }

    @Test fun claimNextIsFifoWithOneRunningJob() = runTest {
        val ids = notes(3)
        ids.reversed().forEach { jobs.enqueue(it, JobKind.TRANSCRIBE) }

        assertEquals(ids[2], (jobs.claimNext() as ClaimOutcome.Claimed).job.noteId)
        assertEquals(ClaimOutcome.Busy(ids[2]), jobs.claimNext())

        jobs.remove(ids[2])
        assertEquals(ids[1], (jobs.claimNext() as ClaimOutcome.Claimed).job.noteId)
        jobs.markPaused(ids[1], PauseReason.USER, 28_000, 60_000, 40)
        assertEquals(ids[0], (jobs.claimNext() as ClaimOutcome.Claimed).job.noteId)
        jobs.markFailed(ids[0], Failure.MODEL)
        assertEquals(ClaimOutcome.Empty, jobs.claimNext())

        // Resume puts the paused note at the back, and it is the next to run.
        jobs.enqueue(ids[1], JobKind.TRANSCRIBE)
        assertEquals(ids[1], (jobs.claimNext() as ClaimOutcome.Claimed).job.noteId)
    }

    @Test fun claimNextSkipsTrashedNotes() = runTest {
        val (a, b) = notes(2)
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        jobs.enqueue(b, JobKind.TRANSCRIBE)
        h.notes.moveToTrash(a)
        assertEquals(b, (jobs.claimNext() as ClaimOutcome.Claimed).job.noteId)
    }

    @Test fun concurrentClaimsRunOneJob() = runTest {
        val ids = notes(8)
        ids.forEach { jobs.enqueue(it, JobKind.TRANSCRIBE) }

        val results = withContext(Dispatchers.IO) { (1..16).map { async { jobs.claimNext() } }.awaitAll() }

        val claimed = results.filterIsInstance<ClaimOutcome.Claimed>()
        assertEquals(1, claimed.size)
        assertEquals(ids[0], claimed.single().job.noteId)
        assertEquals(1, h.db.jobs().all().count { it.state == JobState.RUNNING })
    }

    @Test fun transitionsKeepTheirNumbers() = runTest {
        val (a) = notes(1)
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        jobs.claimNext()

        assertTrue(jobs.markPaused(a, PauseReason.SYSTEM, 56_000, 90_000, 70))
        job(a).let {
            assertEquals(JobState.PAUSED, it.state)
            assertEquals(PauseReason.SYSTEM, it.pauseReason)
            assertEquals(56_000L, it.doneMs)
            assertEquals(70, it.words)
        }
        assertTrue(jobs.markFailed(a, JobRepository.CHECKPOINT_MISMATCH))
        assertEquals(JobRepository.CHECKPOINT_MISMATCH, job(a).failure)
        assertNull(job(a).pauseReason)
        assertTrue(jobs.markNeedsConsent(a))
        assertEquals(JobState.NEEDS_CONSENT, job(a).state)
        assertNull(job(a).failure)
        // The service never bumps attempts.
        assertEquals(0, job(a).attempts)

        jobs.remove(a)
        assertNull(jobs.job(a))
        assertFalse(jobs.markPaused(a, PauseReason.USER, 0, 0, 0))
    }

    @Test fun trashPortsRequeueAndCancel() = runTest {
        val (a, b, c) = notes(3)
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        jobs.enqueue(b, JobKind.TRANSCRIBE)

        // A QUEUED row that still exists goes to the back.
        jobs.requeueAtBack(a, JobKind.TRANSCRIBE)
        assertEquals(3L, job(a).seq)
        // Restore of a note whose row is missing creates it.
        jobs.requeueAtBack(c, JobKind.TRANSCRIBE_AGAIN)
        assertEquals(JobKind.TRANSCRIBE_AGAIN to 4L, job(c).kind to job(c).seq)

        jobs.cancelAndRemove(a)
        assertTrue(cancelled.isEmpty())
        assertEquals(b, (jobs.claimNext() as ClaimOutcome.Claimed).job.noteId)
        jobs.cancelAndRemove(b)
        assertEquals(listOf(b), cancelled.toList())
        assertNull(jobs.job(b))
    }

    @Test fun restoreThroughNoteRepositoryRequeuesAtTheBack() = runTest {
        val (a, b) = notes(2)
        val notes = NoteRepository(
            h.db,
            h.paths,
            h.dispatchers,
            h.locks,
            h.documents,
            h.background,
            jobs,
            h.ports,
        ) { h.now }
        jobs.enqueue(a, JobKind.TRANSCRIBE)
        jobs.enqueue(b, JobKind.TRANSCRIBE)
        notes.moveToTrash(a)
        notes.restore(a)
        assertEquals(JobState.QUEUED to 3L, job(a).state to job(a).seq)
    }
}
