package io.codemyriad.zirmeto.data.jobs

import androidx.room.withTransaction
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.PauseReason
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.NoteIds
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.checkpoint.CheckpointLoad
import io.codemyriad.zirmeto.data.checkpoint.CheckpointRepository
import io.codemyriad.zirmeto.data.checkpoint.WorkFiles
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.QueueRow
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import io.codemyriad.zirmeto.data.notes.AdoptOutcome
import io.codemyriad.zirmeto.data.notes.JobQueueWriter
import io.codemyriad.zirmeto.data.notes.SealedAdopter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The durable transcription queue in Room `jobs` (docs/architecture.md, sections 4.7, 5.2 and 5.3). Only
 * `ProcessingCoordinator` drives it; NoteRepository uses it as the [JobQueueWriter] of Trash.
 *
 * One job at a time, FIFO by `seq`. Every transition is one Room transaction. `attempts` counts automatic restarts
 * since the last user action: [reconcileOnStart] is the only place that raises it, and a user's [enqueue] resets it.
 */
// Manual DI: the repositories take their collaborators explicitly; one method per queue transition.
@Suppress("LongParameterList", "TooManyFunctions")
class JobRepository(
    private val database: ZirmetoDatabase,
    private val paths: AppPaths,
    private val dispatchers: ZirmetoDispatchers,
    private val locks: NoteLocks,
    private val checkpoints: CheckpointRepository,
    /** Finishes an interrupted adopt: the app passes [SealedAdopter.of]. */
    private val adopter: SealedAdopter,
    /** Stops a RUNNING job before its files go (purge step 1); the app passes the coordinator's cancel. */
    private val canceller: RunningJobCanceller,
    private val styleChoice: suspend () -> TranscriptStyle = { TranscriptStyle.CLEAN },
    private val speechChoice: suspend () -> SpeechModel = { SpeechModel.PARAKEET },
    private val clock: () -> Long = System::currentTimeMillis,
) : JobQueueWriter {
    private val jobs = database.jobs()
    private val notes = database.notes()

    /** Jobs of live notes in queue order. */
    fun queue(): Flow<List<QueueRow>> = jobs.queueFlow()

    suspend fun job(noteId: String): JobEntity? = jobs.job(noteId)

    /**
     * Puts the note's job in the queue (architecture 5.2): a QUEUED or RUNNING job is left as it is; a PAUSED, FAILED
     * or NEEDS_CONSENT job, or a note without a job, goes to the back of the queue with the failure and pause reason
     * cleared and attempts 0. A recording note, a trashed note and an UNKNOWN_FORMAT document are refused.
     *
     * A `work/sealed` marker without a job row is an adopt that did not finish (an I/O error in its voice step). It
     * is finished first, so a new job never starts over the old output, its checkpoint and its marker. When it
     * still cannot finish, the enqueue is refused with [EnqueueRefusal.ADOPT_PENDING].
     */
    suspend fun enqueue(noteId: String, kind: JobKind, recordingStyle: TranscriptStyle? = null): EnqueueOutcome {
        if (NoteIds.isValid(noteId) && jobs.job(noteId) == null && checkpoints.sealedMarker(noteId)) {
            adopter.adopt(noteId)
            if (checkpoints.sealedMarker(noteId)) return EnqueueOutcome.Refused(EnqueueRefusal.ADOPT_PENDING)
        }
        return enqueueRow(noteId, kind, recordingStyle)
    }

    /**
     * Explicit Transcribe or Transcribe again after a failed or consent-blocked attempt. The coordinator holds its
     * queue lock. Keep the old row non-runnable until the previous work is gone and the new pin can be published.
     * Resume and Try again go through [enqueue] and keep the original pin and work.
     */
    suspend fun replaceStoppedVersion(
        observed: NoteDetails,
        kind: JobKind,
        consented: suspend (String) -> Boolean,
        discardPending: suspend () -> Boolean,
    ): JobEntity? {
        val id = observed.note.id
        val pin = newSpeechIdentity()
        val allowed = consented(pin)
        if (!canReplace(observed, kind) || !clearPreviousWork(id, discardPending)) return null
        return database.withTransaction {
            if (!canReplace(observed, kind)) return@withTransaction null
            val now = clock()
            val replacement = JobEntity(
                noteId = id,
                seq = (jobs.maxSeq() ?: 0) + 1,
                kind = kind,
                state = if (allowed) JobState.QUEUED else JobState.NEEDS_CONSENT,
                speechIdentity = pin,
                enqueuedAt = now,
                updatedAt = now,
            )
            jobs.update(replacement)
            replacement
        }
    }

    private suspend fun clearPreviousWork(id: String, discardPending: suspend () -> Boolean): Boolean {
        if (checkpoints.sealedMarker(id) || !discardPending()) return false
        checkpoints.discard(id)
        return withContext(dispatchers.io) { !paths.work(id).exists() }
    }

    private suspend fun canReplace(observed: NoteDetails, kind: JobKind): Boolean {
        val note = notes.note(observed.note.id) ?: return false
        val eligible = when (kind) {
            JobKind.TRANSCRIBE -> note.audioKind == AudioKind.PLAIN
            JobKind.TRANSCRIBE_AGAIN ->
                note.audioKind == AudioKind.DOCUMENT && note.documentState != DocumentState.UNKNOWN_FORMAT &&
                    note.documentState != DocumentState.UNVERIFIED
        }
        val stopped = observed.job?.state == JobState.FAILED || observed.job?.state == JobState.NEEDS_CONSENT
        return eligible && stopped && note.matchesSource(observed.note) && jobs.job(note.id) == observed.job
    }

    private fun NoteEntity.matchesSource(source: NoteEntity): Boolean =
        trashedAt == null && audioKind == source.audioKind && audioFile == source.audioFile &&
            documentSignature == source.documentSignature && documentState == source.documentState &&
            selectedVariant == source.selectedVariant

    private suspend fun enqueueRow(
        noteId: String,
        kind: JobKind,
        recordingStyle: TranscriptStyle?,
    ): EnqueueOutcome {
        if (isRetiredIncluded(jobs.job(noteId)?.speechIdentity)) checkpoints.discard(noteId)
        return database.withTransaction {
            val note = notes.note(noteId)
            val existing = jobs.job(noteId)
            when {
                note == null -> EnqueueOutcome.Refused(EnqueueRefusal.NO_NOTE)
                note.trashedAt != null -> EnqueueOutcome.Refused(EnqueueRefusal.TRASHED)
                note.audioKind == AudioKind.LIVE_CAPTURE -> EnqueueOutcome.Refused(EnqueueRefusal.RECORDING)
                note.documentState == DocumentState.UNKNOWN_FORMAT ->
                    EnqueueOutcome.Refused(EnqueueRefusal.UNKNOWN_FORMAT)
                existing != null && (existing.state == JobState.QUEUED || existing.state == JobState.RUNNING) ->
                    EnqueueOutcome.Unchanged(existing)
                else -> EnqueueOutcome.Queued(putAtBack(noteId, kind, existing, recordingStyle = recordingStyle))
            }
        }
    }

    /**
     * Restore of a note that was QUEUED when it was trashed: back to the queue at the back, creating the row when it
     * is missing. A new row takes the numbers of a valid checkpoint, which stayed in `work/` while the note was in
     * Trash. A retired Whistle (`INCLUDED`) job discards its stale checkpoint and moves to [JobState.NEEDS_CONSENT]
     * under the active engine. A RUNNING job is left alone.
     */
    override suspend fun requeueAtBack(noteId: String, kind: JobKind, speechIdentity: String?) {
        val retired = isRetiredIncluded(speechIdentity) || isRetiredIncluded(jobs.job(noteId)?.speechIdentity)
        if (retired) checkpoints.discard(noteId)
        val load = if (retired) CheckpointLoad.Missing else checkpoints.load(noteId)
        database.withTransaction {
            val existing = jobs.job(noteId)
            if (existing?.state != JobState.RUNNING && notes.note(noteId) != null) {
                val job = putAtBack(noteId, kind, existing, speechIdentity)
                when {
                    retired -> jobs.update(job.copy(state = JobState.NEEDS_CONSENT))
                    existing == null && load is CheckpointLoad.Valid -> jobs.update(job.withCheckpoint(load))
                }
            }
        }
    }

    /** Step 1 of the purge (architecture 4.10): stops the job if it runs, then removes its row. */
    override suspend fun cancelAndRemove(noteId: String) {
        if (jobs.job(noteId)?.state == JobState.RUNNING) canceller.cancelAndJoin(noteId)
        jobs.delete(noteId)
    }

    /**
     * Marks the first QUEUED job of a live note RUNNING, in one transaction. Fails ([ClaimOutcome.Busy]) when a
     * RUNNING row exists, so at most one job runs.
     */
    suspend fun claimNext(): ClaimOutcome = database.withTransaction {
        val running = jobs.all().firstOrNull { it.state == JobState.RUNNING }
        val claimed = if (running == null) jobs.claimNext(clock()) else null
        when {
            running != null -> ClaimOutcome.Busy(running.noteId)
            claimed != null -> ClaimOutcome.Claimed(claimed)
            else -> ClaimOutcome.Empty
        }
    }

    /** The job stopped with its checkpoint saved at [doneMs] of [totalMs] with [words] words. */
    suspend fun markPaused(noteId: String, reason: PauseReason, doneMs: Long, totalMs: Long, words: Int): Boolean =
        change(noteId) {
            it.copy(
                state = JobState.PAUSED,
                pauseReason = reason,
                failure = null,
                doneMs = doneMs,
                totalMs = totalMs,
                words = words,
            )
        }

    /** The job failed with [failure]: a core [Failure] name, a download error name or `CHECKPOINT_MISMATCH`. */
    suspend fun markFailed(noteId: String, failure: String): Boolean =
        change(noteId) { it.copy(state = JobState.FAILED, failure = failure, pauseReason = null) }

    suspend fun markFailed(noteId: String, failure: Failure): Boolean = markFailed(noteId, failure.name)

    /** The job needs the model download consent first ("Ready to transcribe"). */
    suspend fun markNeedsConsent(noteId: String): Boolean =
        change(noteId) { it.copy(state = JobState.NEEDS_CONSENT, pauseReason = null, failure = null) }

    /** Removes the job of [noteId] (it ended, or the user removed it from the queue). */
    suspend fun remove(noteId: String) = jobs.delete(noteId)

    /**
     * Repairs the queue after a process start (architecture 5.3), before anything else uses it. [activeNoteId] is the
     * note being recorded now, if any; it is left alone.
     *
     * - A `work/sealed` marker: the adopt is finished through [adopter] and the job removed. If the sealed output is
     *   unreadable (the adopter deleted it with its marker), the next rules apply.
     * - RUNNING without a checkpoint: QUEUED with its `seq`, attempts + 1.
     * - RUNNING with a valid checkpoint: QUEUED with its `seq`, attempts + 1; above [MAX_AUTOMATIC_ATTEMPTS] it is
     *   PAUSED(INTERRUPTED) instead. The same limit applies without a checkpoint, so a crash before the first
     *   checkpoint (model load, first window) cannot restart forever ("at most 2 automatic attempts", section 5.3).
     * - PAUSED without a checkpoint: stays PAUSED with `done_ms` 0.
     * - RUNNING or PAUSED whose checkpoint fails validation: FAILED(CHECKPOINT_MISMATCH).
     * - A `work/` directory without a job row and without a marker: deleted, unless the note is in Trash or has no
     *   row. Trash deletes the row of a QUEUED job, and its checkpoint must stay for Restore; a note without a row
     *   waits for the catalogue rebuild.
     */
    suspend fun reconcileOnStart(activeNoteId: String?): ReconcileReport {
        val rows = jobs.all().associateBy { it.noteId }
        val workDirs = withContext(dispatchers.io) {
            paths.notes.listFiles().orEmpty()
                .filter { NoteIds.isValid(it.name) && paths.work(it.name).isDirectory }
                .map { it.name }
        }
        val report = Report()
        (rows.keys + workDirs).toSortedSet().filter { it != activeNoteId }.forEach { reconcile(it, rows[it], report) }
        return report.build()
    }

    private suspend fun reconcile(noteId: String, row: JobEntity?, report: Report) {
        if (checkpoints.sealedMarker(noteId) && adoptSealed(noteId, report)) return
        val job = row?.let { jobs.job(noteId) }
        when {
            job == null -> deleteOrphanWork(noteId, report)
            // D-1664: Whistle is retired. Discard stale Whistle checkpoints and move unfinished jobs to NEEDS_CONSENT.
            isRetiredIncluded(job.speechIdentity) -> migrateRetiredIncluded(job)
            job.state == JobState.RUNNING -> reconcileRunning(job, checkpoints.load(noteId), report)
            job.state == JobState.PAUSED -> reconcilePaused(job, checkpoints.load(noteId), report)
            else -> Unit
        }
    }

    private suspend fun adoptSealed(noteId: String, report: Report): Boolean = when (adopter.adopt(noteId)) {
        is AdoptOutcome.Adopted -> {
            // Adopt removed the job row already; this covers an adopter that does not.
            jobs.delete(noteId)
            checkpoints.release(noteId)
            report.adopted += noteId
            true
        }
        // Unreadable: the output and its marker are gone; NothingToAdopt: a race with a finished adopt.
        AdoptOutcome.Unreadable, AdoptOutcome.NothingToAdopt, AdoptOutcome.NoNote -> false
    }

    private suspend fun migrateRetiredIncluded(job: JobEntity) {
        checkpoints.discard(job.noteId)
        jobs.update(
            job.copy(
                state = JobState.NEEDS_CONSENT,
                speechIdentity = newSpeechIdentity(),
                pauseReason = null,
                failure = null,
                doneMs = 0,
                words = 0,
                attempts = 0,
                updatedAt = clock(),
            ),
        )
    }

    private suspend fun reconcileRunning(job: JobEntity, load: CheckpointLoad, report: Report) {
        val attempts = job.attempts + 1
        val now = clock()
        when {
            load is CheckpointLoad.Mismatch -> {
                jobs.update(mismatch(job, now))
                report.mismatched += job.noteId
            }
            attempts > MAX_AUTOMATIC_ATTEMPTS -> {
                jobs.update(
                    job.copy(
                        state = JobState.PAUSED,
                        pauseReason = PauseReason.INTERRUPTED,
                        attempts = attempts,
                        updatedAt = now,
                    ).withCheckpoint(load),
                )
                report.interrupted += job.noteId
            }
            else -> {
                val queued = job.copy(state = JobState.QUEUED, attempts = attempts, updatedAt = now)
                jobs.update(queued.withCheckpoint(load))
                report.requeued += job.noteId
            }
        }
    }

    private suspend fun reconcilePaused(job: JobEntity, load: CheckpointLoad, report: Report) {
        when (load) {
            is CheckpointLoad.Mismatch -> {
                jobs.update(mismatch(job, clock()))
                report.mismatched += job.noteId
            }
            CheckpointLoad.Missing -> if (job.doneMs != 0L || job.words != 0) {
                jobs.update(job.copy(doneMs = 0, words = 0, updatedAt = clock()))
                report.restarted += job.noteId
            }
            is CheckpointLoad.Valid -> Unit
        }
    }

    private suspend fun deleteOrphanWork(noteId: String, report: Report) {
        val deleted = locks.withNoteLock(noteId, dispatchers.io) {
            val work = paths.work(noteId)
            // A note without a row waits for the catalogue rebuild, which turns its marker or checkpoint into an adopt
            // or a PAUSED job. A trashed note keeps the checkpoint of its QUEUED job (Trash deleted the row) for
            // Restore.
            val row = notes.noteBlocking(noteId)
            val orphan = work.isDirectory && row != null && row.trashedAt == null && jobs.jobBlocking(noteId) == null &&
                !File(work, WorkFiles.SEALED_MARKER).isFile
            orphan && work.deleteRecursively()
        }
        if (deleted) {
            checkpoints.release(noteId)
            report.deletedWork += noteId
        }
    }

    private fun mismatch(job: JobEntity, now: Long) = job.copy(
        state = JobState.FAILED,
        failure = CHECKPOINT_MISMATCH,
        pauseReason = null,
        updatedAt = now,
    )

    private fun JobEntity.withCheckpoint(load: CheckpointLoad): JobEntity = when (load) {
        is CheckpointLoad.Valid -> copy(
            doneMs = load.state.doneMs,
            totalMs = load.state.durationMs,
            words = load.state.recognition.chunks.words.size,
        )
        else -> copy(doneMs = 0, words = 0)
    }

    /** Back of the queue: QUEUED, `seq = max + 1`, failure and pause cleared, attempts 0. In a transaction. */
    private suspend fun putAtBack(
        noteId: String,
        kind: JobKind,
        existing: JobEntity?,
        speechIdentity: String? = null,
        recordingStyle: TranscriptStyle? = null,
    ): JobEntity {
        val now = clock()
        val seq = (jobs.maxSeq() ?: 0) + 1
        val retiredExisting = isRetiredIncluded(existing?.speechIdentity)
        val retiredSupplied = isRetiredIncluded(speechIdentity)
        val effectiveIdentity = when {
            retiredSupplied -> newSpeechIdentity(recordingStyle)
            speechIdentity != null -> speechIdentity
            existing != null && !retiredExisting -> existing.speechIdentity
            else -> newSpeechIdentity(recordingStyle)
        }
        val job = existing?.copy(
            seq = seq,
            kind = kind,
            state = JobState.QUEUED,
            speechIdentity = effectiveIdentity,
            doneMs = if (retiredExisting || retiredSupplied) 0 else existing.doneMs,
            words = if (retiredExisting || retiredSupplied) 0 else existing.words,
            pauseReason = null,
            failure = null,
            attempts = 0,
            updatedAt = now,
        ) ?: JobEntity(
            noteId = noteId,
            seq = seq,
            kind = kind,
            state = JobState.QUEUED,
            speechIdentity = effectiveIdentity,
            enqueuedAt = now,
            updatedAt = now,
        )
        if (existing == null) jobs.insert(job) else jobs.update(job)
        return job
    }

    private fun isRetiredIncluded(identity: String?): Boolean =
        identity != null && SpeechModel.identityOrNull(identity) == SpeechModel.INCLUDED

    private suspend fun newSpeechIdentity(recordingStyle: TranscriptStyle? = null): String = when (val model = speechChoice()) {
        SpeechModel.COHERE_NANO -> (recordingStyle ?: styleChoice()).jobIdentity
        else -> model.identity
    }

    private suspend fun change(noteId: String, update: (JobEntity) -> JobEntity): Boolean = database.withTransaction {
        val job = jobs.job(noteId)
        job?.let { jobs.update(update(it).copy(updatedAt = clock())) }
        job != null
    }

    private class Report {
        val adopted = mutableListOf<String>()
        val requeued = mutableListOf<String>()
        val interrupted = mutableListOf<String>()
        val restarted = mutableListOf<String>()
        val mismatched = mutableListOf<String>()
        val deletedWork = mutableListOf<String>()

        fun build() = ReconcileReport(adopted, requeued, interrupted, restarted, mismatched, deletedWork)
    }

    companion object {
        /** The failure of a job whose checkpoint no longer validates: "Saved progress no longer matches". */
        const val CHECKPOINT_MISMATCH = "CHECKPOINT_MISMATCH"

        /** Automatic restarts after process death before a job waits for Resume (architecture 5.3). */
        const val MAX_AUTOMATIC_ATTEMPTS = 2
    }
}
