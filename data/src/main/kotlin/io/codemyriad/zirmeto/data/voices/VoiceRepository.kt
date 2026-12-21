package io.codemyriad.zirmeto.data.voices

import android.util.Log
import androidx.annotation.WorkerThread
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.NoteVoiceCodec
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.core.speakers.VoiceCodec
import io.codemyriad.zirmeto.core.speakers.VoiceStaleness
import io.codemyriad.zirmeto.core.speakers.Voiceprints
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.NoteIds
import io.codemyriad.zirmeto.data.Threads
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.checkpoint.NamesStore
import io.codemyriad.zirmeto.data.db.NoteVoiceLinkEntity
import io.codemyriad.zirmeto.data.db.VoiceNoteCount
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import io.codemyriad.zirmeto.data.notes.NoteFilesCleaner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Every voiceprint and voice match, all under `voices/` (docs/architecture.md, sections 3.2 and 4.5): `people.json`
 * (VoiceCodec version 1, the saved people), `generation` (bumped by "Forget everyone"), `notes/<noteId>.json` (the
 * sealed prints and matches of a note, NoteVoiceCodec version 2) and `pending/<noteId>.json` (the prints of a sealed
 * job awaiting adopt). Room's `note_voice_links` mirrors the per-note files without embeddings; every write of a
 * per-note file rewrites that note's links under the same lock.
 *
 * Each file has its own [ReentrantLock], shared by suspend callers (inside `withContext(io)`) and the inference
 * thread, never held across a suspension point. When one call holds several, it takes them in this order:
 * `generation`, `people.json`, `pending/<id>.json`, `notes/<id>.json`. Draft names are changed through [NamesStore]
 * only after every voice lock is released, so a voice lock is never held while a note lock is taken.
 *
 * A file whose `version` is newer than its codec stays in place and is never written ([VoiceProblem.NEWER]); a
 * file that does not parse is renamed `<name>.corrupt-<epoch ms>` and reads as empty ([VoiceProblem.DAMAGED]). The
 * saved people are read-only with any of these problems. A damaged `people.json` stays reported, also after a
 * restart, while its set-aside copy exists: only "Forget everyone" deletes that copy and makes the list editable.
 */
// One store with one API, as architecture 4.5 lists it; each entry point is a few lines over the locked helpers.
@Suppress("TooManyFunctions")
class VoiceRepository(
    database: ZirmetoDatabase,
    private val paths: AppPaths,
    private val dispatchers: ZirmetoDispatchers,
    private val names: NamesStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : NoteFilesCleaner {
    private val links = database.voiceLinks()
    private val notes = database.notes()
    private val files = VoiceFiles(clock)
    private val fileLocks = ConcurrentHashMap<String, ReentrantLock>()

    /** `people.json` as last read or written; null until the first use. */
    private val book = MutableStateFlow<Book?>(null)

    private data class Book(val voices: List<Voice>, val problem: VoiceProblem?, val nextColourIndex: Long = 0) {
        /** Every problem makes the people read-only; only "Forget everyone" clears a damaged list. */
        val readOnly: Boolean get() = problem != null
    }

    // Saved people.

    /** The Saved voices list with note counts and the stale flag, updated after every change. */
    fun people(): Flow<SavedVoices> = flow {
        locked(paths.people) { peopleLocked() }
        emitAll(combine(book.filterNotNull(), notes.voiceNoteCounts(), ::savedVoices))
    }.flowOn(dispatchers.io)

    /** The saved people, for the job's live matching. Empty when `people.json` cannot be used. */
    @WorkerThread
    fun peopleBlocking(): List<Voice> {
        Threads.assertOffMain("VoiceRepository.peopleBlocking")
        return locked(paths.people) { peopleLocked().voices }
    }

    /** The current voice generation, for the job: its pending prints carry it to adopt. */
    @WorkerThread
    fun generationBlocking(): Long {
        Threads.assertOffMain("VoiceRepository.generationBlocking")
        return locked(paths.generation) { files.readGeneration(paths.generation) }
    }

    suspend fun generation(): Long = withContext(dispatchers.io) { generationBlocking() }

    /** Renames a saved person. Names already written into notes stay as they are. */
    suspend fun rename(voiceId: String, name: String): VoiceEdit {
        val clean = name.trim().takeIf { it.isNotEmpty() && it.length <= MAX_NAME_LENGTH } ?: return VoiceEdit.Invalid
        return writing(VoiceEdit.Failed(Failure.SAVE)) {
            locked(paths.people) {
                val current = peopleLocked()
                when {
                    current.readOnly -> VoiceEdit.ReadOnly
                    current.voices.none { it.id == voiceId } -> VoiceEdit.NotFound
                    else -> {
                        savePeopleLocked(current.voices.map { if (it.id == voiceId) it.copy(name = clean) else it })
                        VoiceEdit.Done
                    }
                }
            }
        }
    }

    /**
     * Forgets one person: removes them from `people.json`, removes their matches from every sealed and pending
     * per-note file (and so from the links), and from the live matches, Remember choices and automatic names of every
     * draft. Names already in notes stay. The matches go before the person, so a failed write leaves the person
     * saved and Forget can run again.
     */
    suspend fun forget(voiceId: String): VoiceEdit {
        val edit = writing(VoiceEdit.Failed(Failure.SAVE)) {
            locked(paths.people) {
                val current = peopleLocked()
                when {
                    current.readOnly -> VoiceEdit.ReadOnly
                    current.voices.none { it.id == voiceId } -> VoiceEdit.NotFound
                    else -> {
                        scrubLocked(voiceId)
                        savePeopleLocked(current.voices.filter { it.id != voiceId })
                        VoiceEdit.Done
                    }
                }
            }
        }
        if (edit == VoiceEdit.Done) names.mutateAll { forgetInDraft(it, voiceId) }
        return edit
    }

    /**
     * "Forget everyone": writes `generation` = old + 1 first, then deletes everything else under `voices/` (people,
     * sealed and pending prints, set-aside copies), clears every link, and clears the live matches, Remember choices
     * and automatic names of every draft. A running job's pending prints carry the old generation, so its adopt
     * keeps no print and no match. It is refused while `people.json` is newer or cannot be read, but it runs on a
     * damaged list: that is how the user starts again.
     */
    suspend fun forgetEveryone(): VoiceEdit {
        var next: Long? = null
        val edit = writing<VoiceEdit>(VoiceEdit.Failed(Failure.SAVE)) {
            next = locked(paths.generation) { locked(paths.people) { forgetEveryoneLocked() } }
            if (next == null) VoiceEdit.ReadOnly else VoiceEdit.Done
        }
        next?.let { generation ->
            names.mutateAll { draft ->
                draft.copy(
                    remembered = emptyMap(),
                    automatic = emptyMap(),
                    live = emptyMap(),
                    rejected = emptyMap(),
                    generation = generation,
                )
            }
        }
        return edit
    }

    // The job and adopt.

    /**
     * Writes the final prints of a sealed job to `voices/pending/<noteId>.json`, before the job writes its sealed
     * marker. [prints] are keyed `<variantId>/<speakerId>` for the sealed document's variant; [generation] is the
     * one the job matched against ([generationBlocking]). The draft's Remember choices for these speakers are stored
     * with them, so adopt can enrol them even after `work/` is gone. Returns false when the file could not be written
     * (voiceprints are best effort: the transcript does not depend on them).
     */
    @WorkerThread
    fun savePendingBlocking(noteId: String, prints: Map<String, SpeakerPrint>, generation: Long): Boolean {
        Threads.assertOffMain("VoiceRepository.savePendingBlocking")
        val file = pendingFile(noteId)
        val draft = names.currentBlocking(noteId)
        val choices = if (draft.generation == generation) confirmations(draft, prints.keys) else emptyMap()
        return try {
            locked(file) { files.writePending(file, PendingPrints(MODEL, prints, generation, choices)) }
            true
        } catch (error: IOException) {
            Log.w(TAG, "Cannot write the pending prints of $noteId", error)
            false
        }
    }

    /**
     * Finishes the voice part of an adopt, after `adoptSealed`. When the pending file's generation is the current
     * one, its prints replace that variant's prints in `voices/notes/<noteId>.json` (matches to voices that no longer
     * exist are dropped), the draft's Remember choices whose voice still exists (or that make a new person) are
     * enrolled, and the links are rewritten. When the generation changed, nothing is kept. Then the pending file is
     * deleted. Running it again does nothing.
     */
    suspend fun adoptPending(noteId: String): PendingOutcome {
        val pending = pendingFile(noteId)
        val sealed = notesFile(noteId)
        return withContext(dispatchers.io) {
            locked(paths.generation) {
                locked(paths.people) { locked(pending) { locked(sealed) { adoptLocked(noteId) } } }
            }
        }
    }

    /**
     * Rebuilds `note_voice_links` from every `voices/notes/<noteId>.json` at start (architecture 4.8 item 4), and deletes the
     * sealed and pending voice files of notes that have no row and no `notes/<id>/` directory. A directory without a
     * row waits for the catalogue rebuild, so its voice files stay. A newer or unreadable file stays and gives no
     * links; a damaged one is renamed.
     */
    suspend fun syncLinks(): LinkSync {
        val rows = notes.ids().toHashSet()
        val (found, sync) = withContext(dispatchers.io) { readAllLocked(rows) }
        links.replaceAll(found)
        return sync
    }

    /** Deletes both voice files of a note and its links (step 2 of the purge, architecture 4.10). */
    override suspend fun deleteForNote(noteId: String): Boolean {
        val pending = pendingFile(noteId)
        val sealed = notesFile(noteId)
        val deleted = withContext(dispatchers.io) {
            locked(pending) {
                locked(sealed) {
                    val ok = (leftovers(pending) + leftovers(sealed)).all { !it.exists() || it.delete() }
                    links.deleteForNoteBlocking(noteId)
                    ok
                }
            }
        }
        // After the voice locks are released; it takes the note's lock on the IO dispatcher.
        names.release(noteId)
        return deleted
    }

    /** Forgets the in-memory draft names of [noteId] after an adopt deleted `work/` (`SealedAdopter.of`). */
    internal suspend fun releaseDraftNames(noteId: String) = names.release(noteId)

    /**
     * Deletes only `voices/pending/<noteId>.json` and its leftovers: "Start over" and the end of a cancelled job
     * (architecture 5.2 rule 8). The sealed prints of the note and its links stay. Returns false when a file could
     * not be deleted.
     */
    suspend fun discardPending(noteId: String): Boolean =
        withContext(dispatchers.io) { discardPendingBlocking(noteId) }

    /** [discardPending] for the inference thread: a seal without prints deletes an older pending file. */
    @WorkerThread
    fun discardPendingBlocking(noteId: String): Boolean {
        Threads.assertOffMain("VoiceRepository.discardPendingBlocking")
        val pending = pendingFile(noteId)
        return locked(pending) { leftovers(pending).all { !it.exists() || it.delete() } }
    }

    /** [prints] for the inference thread (Transcribe again carries the sealed names over). */
    @WorkerThread
    fun printsBlocking(noteId: String, variantId: String): Map<String, SpeakerPrint> {
        Threads.assertOffMain("VoiceRepository.printsBlocking")
        val file = notesFile(noteId)
        val prefix = NoteVoiceCodec.prefix(variantId)
        return locked(file) { (files.readNote(file) as? FileRead.Loaded)?.value?.prints.orEmpty() }
            .filterKeys { it.startsWith(prefix) }
            .mapKeys { it.key.removePrefix(prefix) }
    }

    // A sealed note's prints, for the Note screen.

    /** The prints of [variantId] of [noteId] by speaker id; empty without a readable file. */
    suspend fun prints(noteId: String, variantId: String): Map<String, SpeakerPrint> =
        withContext(dispatchers.io) { printsBlocking(noteId, variantId) }

    /** Sets (or with null clears) the match of one speaker print. False when there is no such print to change. */
    suspend fun setMatch(noteId: String, variantId: String, speakerId: String, match: Match?): Boolean {
        val key = NoteVoiceCodec.prefix(variantId) + speakerId
        return editNote(noteId) { prints ->
            prints[key]?.let { prints + (key to it.copy(match = match)) }
        }
    }

    /**
     * Copies the prints of [fromVariant] to [toVariant] after a speaker merge, leaving out [without] (the merged-away
     * speaker). A CONFIRMED match is copied as AUTO: one enrolment belongs to one variant, so taking the copy back
     * never unenrols twice. False when there was nothing to copy.
     */
    suspend fun copyPrints(noteId: String, fromVariant: String, toVariant: String, without: String?): Boolean {
        val from = NoteVoiceCodec.prefix(fromVariant)
        val to = NoteVoiceCodec.prefix(toVariant)
        return editNote(noteId) { prints ->
            val copies = prints.filterKeys { it.startsWith(from) && it.removePrefix(from) != without }
                .map { (key, print) -> to + key.removePrefix(from) to print.copy(match = print.match?.asAuto()) }
            if (copies.isEmpty()) null else prints.filterKeys { !it.startsWith(to) } + copies
        }
    }

    /**
     * "Remember this voice" on a sealed note enrols the print of [speakerId] into [voiceId] and marks it CONFIRMED.
     * Only a null [voiceId] asks to create a person called [name]. Returns null if the person or print is gone,
     * `people.json` is read-only or a file could not be written.
     */
    suspend fun enrol(noteId: String, variantId: String, speakerId: String, voiceId: String?, name: String): Voice? {
        val file = notesFile(noteId)
        val key = NoteVoiceCodec.prefix(variantId) + speakerId
        return writing(null) {
            locked(paths.people) { locked(file) { enrolLocked(noteId, key, voiceId, name.trim()) } }
        }
    }

    /**
     * Move one confirmed print per person to another speaker of the same variant. Read every source before
     * changing any match, including when two speakers exchange people. Returns the changes for Undo, an empty
     * list if all moves were already scrubbed, or null if the request was stale or could not be saved.
     */
    suspend fun moveEnrolments(noteId: String, variantId: String, bindings: List<VoiceBinding>): List<VoiceBinding>? {
        val file = notesFile(noteId)
        val prefix = NoteVoiceCodec.prefix(variantId)
        return writing(null) {
            locked(paths.people) { locked(file) { moveEnrolmentsLocked(noteId, prefix, bindings) } }
        }
    }

    /**
     * Takes back the enrolment of a CONFIRMED print ("Not this person" on a confirmed name) and clears its match. A
     * person with only this print is forgotten everywhere, as [forget] does.
     */
    suspend fun unenrol(noteId: String, variantId: String, speakerId: String): UnenrolOutcome =
        unenrolWithRollback(noteId, variantId, speakerId).first

    /**
     * Like [unenrol], also returning an [UnenrolRollback] snapshot when an enrolment was taken back so Undo can
     * restore the original voice (same id, colour, mean and timestamps) and every scrubbed match.
     */
    suspend fun unenrolWithRollback(
        noteId: String,
        variantId: String,
        speakerId: String,
    ): Pair<UnenrolOutcome, UnenrolRollback?> {
        val file = notesFile(noteId)
        val key = NoteVoiceCodec.prefix(variantId) + speakerId
        val (outcome, partial) = writing(UnenrolOutcome.Failed(Failure.SAVE) to null) {
            locked(paths.people) {
                // The scrub takes pending locks, so it runs after the note's file lock is released.
                val step = locked(file) { unenrolLocked(noteId, variantId, speakerId, key) }
                val rollback = step.rollback?.let { base ->
                    if (!base.forgotten) {
                        base
                    } else {
                        val (pending, notes) = scrubLocked(base.match.voiceId)
                        base.copy(scrubbedPending = pending, scrubbedNotes = notes)
                    }
                }
                step.outcome to rollback
            }
        }
        val complete = if (partial != null && partial.forgotten) {
            val voiceId = partial.match.voiceId
            val drafts = names.mutateAllCapturing { forgetInDraft(it, voiceId) }
                .mapValues { (_, before) -> draftScrub(before, voiceId) }
            partial.copy(scrubbedDrafts = drafts)
        } else {
            partial
        }
        return outcome to complete
    }

    /**
     * Restores a voice enrolment taken back by [unenrolWithRollback]: puts the original [Voice] back into
     * `people.json` (preserving its id, colour and mean) or re-enrols into it if it is still saved, and restores the
     * primary match and every scrubbed match across sealed notes, pending prints and drafts.
     */
    suspend fun restoreUnenrol(rollback: UnenrolRollback): Boolean {
        val restored = writing(false) {
            locked(paths.people) { restoreUnenrolLocked(rollback) }
        }
        if (restored) {
            for ((draftNoteId, scrub) in rollback.scrubbedDrafts) {
                names.mutate(draftNoteId) { restoreInDraft(it, rollback.match.voiceId, scrub) }
            }
        }
        return restored
    }

    // Locked helpers. Each runs with the locks its caller took, in the documented order.

    /** Runs [block] on IO; an I/O error while it writes a voice file gives [failed] (architecture 4, shared rules). */
    private suspend fun <T> writing(failed: T, block: () -> T): T = withContext(dispatchers.io) {
        try {
            block()
        } catch (error: IOException) {
            Log.w(TAG, "Cannot write a voice file", error)
            failed
        }
    }

    /** `people.json` as cached; a file that could not be read is read again, as the error may have passed. */
    private fun peopleLocked(): Book =
        book.value?.takeIf { it.problem != VoiceProblem.UNREADABLE } ?: readPeopleLocked().also { book.value = it }

    private fun readPeopleLocked(): Book = when (val read = files.readPeople(paths.people)) {
        // A set-aside copy without a new list: the list was damaged, and only "Forget everyone" starts it again.
        FileRead.Missing -> Book(emptyList(), if (setAside(paths.people)) VoiceProblem.DAMAGED else null)
        is FileRead.Loaded -> Book(read.value.voices, null, read.value.nextColourIndex)
        is FileRead.Kept -> Book(emptyList(), read.problem)
        is FileRead.Damaged -> Book(emptyList(), VoiceProblem.DAMAGED)
    }

    private fun savePeopleLocked(voices: List<Voice>, nextColourIndex: Long = peopleLocked().nextColourIndex) {
        val next = maxOf(nextColourIndex, VoiceCodec.nextColourIndex(voices))
        files.writePeople(paths.people, voices, next)
        book.value = Book(voices, null, next)
    }

    private fun forgetEveryoneLocked(): Long? {
        if (peopleLocked().problem.let { it == VoiceProblem.NEWER || it == VoiceProblem.UNREADABLE }) return null
        val next = files.readGeneration(paths.generation) + 1
        files.writeGeneration(paths.generation, next)
        for (entry in paths.voices.listFiles().orEmpty()) {
            when {
                entry.name.startsWith(paths.generation.name) -> Unit
                entry.isDirectory -> {
                    entry.listFiles().orEmpty().forEach { file -> locked(baseOf(file)) { file.deleteRecursively() } }
                    entry.deleteRecursively()
                }
                else -> entry.delete()
            }
        }
        links.clearBlocking()
        book.value = Book(emptyList(), null)
        return next
    }

    /** Removes the matches to [voiceId] from every pending and sealed per-note file, returning what was removed. */
    private fun scrubLocked(
        voiceId: String,
    ): Pair<Map<String, UnenrolRollback.PendingScrub>, Map<String, Map<String, Match>>> {
        val scrubbedPending = LinkedHashMap<String, UnenrolRollback.PendingScrub>()
        for (file in jsonFiles(File(paths.voices, PENDING))) {
            locked(file) {
                val read = files.readPending(file) as? FileRead.Loaded ?: return@locked
                val pending = read.value
                val removedMatches = matchingVoice(pending.prints, voiceId)
                val removedChoices = pending.confirmations.filterValues { !it.isNew && it.voiceId == voiceId }
                if (removedMatches.isNotEmpty() || removedChoices.isNotEmpty()) {
                    val prints = withoutVoice(pending.prints, voiceId)
                    val choices = pending.confirmations.filterValues { it.isNew || it.voiceId != voiceId }
                    files.writePending(file, pending.copy(prints = prints, confirmations = choices))
                    scrubbedPending[file.name.removeSuffix(JSON)] =
                        UnenrolRollback.PendingScrub(removedMatches, removedChoices)
                }
            }
        }
        val scrubbedNotes = LinkedHashMap<String, Map<String, Match>>()
        for (file in jsonFiles(File(paths.voices, NOTES))) {
            locked(file) {
                val read = files.readNote(file) as? FileRead.Loaded ?: return@locked
                val removedMatches = matchingVoice(read.value.prints, voiceId)
                if (removedMatches.isNotEmpty()) {
                    val noteId = file.name.removeSuffix(JSON)
                    val prints = withoutVoice(read.value.prints, voiceId)
                    writeNoteLocked(noteId, read.value.model, prints)
                    scrubbedNotes[noteId] = removedMatches
                }
            }
        }
        return scrubbedPending to scrubbedNotes
    }

    private fun adoptLocked(noteId: String): PendingOutcome {
        val file = pendingFile(noteId)
        return when (val read = files.readPending(file)) {
            FileRead.Missing -> PendingOutcome.NothingPending
            is FileRead.Kept -> PendingOutcome.Kept(read.problem)
            // A damaged pending file was set aside; there is nothing left to merge.
            is FileRead.Damaged -> PendingOutcome.NothingPending
            is FileRead.Loaded -> {
                // A generation file that cannot be read now says nothing about "Forget everyone": keep the file.
                val generation = files.readGenerationOrNull(paths.generation)
                val outcome = when {
                    !links.hasNoteBlocking(noteId) -> PendingOutcome.NoNote
                    generation == null -> PendingOutcome.Kept(VoiceProblem.UNREADABLE)
                    read.value.generation != generation -> PendingOutcome.Discarded
                    // The draft's Remember choices need people.json. When it cannot be read now, keep them for a
                    // retry; a newer or damaged list stays read-only, so they cannot be enrolled later either.
                    read.value.confirmations.isNotEmpty() && peopleLocked().problem == VoiceProblem.UNREADABLE ->
                        PendingOutcome.Kept(VoiceProblem.UNREADABLE)
                    else -> mergeLocked(noteId, read.value)
                }
                if (outcome !is PendingOutcome.Kept) files.delete(file)
                outcome
            }
        }
    }

    private fun mergeLocked(noteId: String, pending: PendingPrints): PendingOutcome {
        val existing = when (val read = files.readNote(notesFile(noteId))) {
            is FileRead.Kept -> return PendingOutcome.Kept(read.problem)
            is FileRead.Loaded -> read.value
            FileRead.Missing, is FileRead.Damaged -> null
        }
        val people = peopleLocked()
        val known = people.voices.mapTo(HashSet()) { it.id }
        // Without a usable people.json nothing can be checked, so the matches stay as the job made them.
        val cleaned = pending.prints.mapValues { (_, print) ->
            val gone = !people.readOnly && print.match != null && print.match?.voiceId !in known
            if (gone) print.copy(match = null) else print
        }
        val dropped = cleaned.count { (key, print) ->
            print.match == null && pending.prints.getValue(key).match != null
        }
        val variants = cleaned.keys.mapTo(HashSet()) { it.substringBefore('/') + "/" }
        // A file made with another voiceprint model is replaced (0.1.0 rule); other variants' prints stay.
        val previous = existing?.takeIf { it.model == pending.model }?.prints.orEmpty()
        val kept = previous.filterKeys { key -> variants.none { key.startsWith(it) } }
        val enrolment = enrolChoices(people, cleaned, previous, pending.confirmations)
        if (enrolment.enrolled.isNotEmpty()) savePeopleLocked(enrolment.voices, enrolment.nextColourIndex)
        val merged = kept + cleaned + enrolment.prints
        if (merged.isNotEmpty() || existing != null) writeNoteLocked(noteId, pending.model, merged)
        return PendingOutcome.Merged(cleaned.size, dropped, enrolment.enrolled)
    }

    private class Enrolment(
        val voices: List<Voice>,
        val enrolled: List<String>,
        val prints: Map<String, SpeakerPrint>,
        val nextColourIndex: Long,
    )

    /**
     * Enrols the draft's Remember [choices] for the pending [prints] whose voice still exists, or that make a new
     * person. A choice whose print already has that CONFIRMED match in the [previous] file was enrolled by an earlier
     * run of this adopt (a crash before the pending file was deleted): it keeps that match and is not enrolled twice.
     * A crash between the `people.json` write and the note file write can still count one print twice; it never
     * makes a second person, because a new person's id is reserved when the pending file is written.
     */
    private fun enrolChoices(
        people: Book,
        prints: Map<String, SpeakerPrint>,
        previous: Map<String, SpeakerPrint>,
        choices: Map<String, Confirmation>,
    ): Enrolment {
        if (people.readOnly) return Enrolment(people.voices, emptyList(), emptyMap(), people.nextColourIndex)
        var voices = people.voices
        var nextColourIndex = people.nextColourIndex
        val enrolled = mutableListOf<String>()
        val confirmed = LinkedHashMap<String, SpeakerPrint>()
        for ((speaker, choice) in choices) {
            val key = prints.keys.firstOrNull { it.substringAfter('/') == speaker }
            val print = key?.let(prints::get)
            val earlier = key?.let(previous::get)?.match
                ?.takeIf { it.state == Match.State.CONFIRMED && it.voiceId == choice.voiceId }
            val exists = voices.any { it.id == choice.voiceId }
            val result = when {
                key == null || print == null -> null
                earlier != null -> {
                    if (exists) confirmed[key] = print.copy(match = earlier)
                    null
                }
                !exists && !choice.isNew -> null
                else -> enrolOne(voices, choice.voiceId, choice.name, print, nextColourIndex)
            }
            if (result != null && key != null && print != null) {
                voices = result.first
                nextColourIndex = VoiceCodec.advanceColourIndex(nextColourIndex, !exists)
                enrolled += result.second.voiceId
                confirmed[key] = print.copy(match = result.second)
            }
        }
        return Enrolment(voices, enrolled, confirmed, nextColourIndex)
    }

    /**
     * [voices] with [print] enrolled into [voiceId] (a new person with that id when it is not saved), and the
     * CONFIRMED match for the print; null for a print that cannot be enrolled (a zero vector).
     */
    private fun enrolOne(
        voices: List<Voice>,
        voiceId: String,
        name: String,
        print: SpeakerPrint,
        nextColourIndex: Long,
    ): Pair<List<Voice>, Match>? {
        val unit = Voiceprints.normalised(print.embedding)
        if (unit == null || name.isEmpty()) return null
        val previous = voices.firstOrNull { it.id == voiceId }
        val score = previous?.takeIf { it.mean.size == unit.size }?.let { Voiceprints.cosine(unit, it.mean) } ?: 1f
        val (enrolled, voice) =
            VoiceCodec.enrol(
                voices,
                previous?.id,
                // Another form or Settings may have renamed the person since this label was chosen.
                previous?.name ?: name,
                MODEL,
                print.embedding,
                print.seconds,
                clock(),
                nextColourIndex,
            )
        // VoiceCodec names a new person at random; keep the id that was reserved for them.
        val next = if (previous != null) {
            enrolled
        } else {
            enrolled.map { if (it.id == voice.id) it.copy(id = voiceId) else it }
        }
        return next to Match(voiceId, score, Match.State.CONFIRMED)
    }

    private fun moveEnrolmentsLocked(noteId: String, prefix: String, bindings: List<VoiceBinding>): List<VoiceBinding>? {
        val people = peopleLocked()
        val read = (files.readNote(notesFile(noteId)) as? FileRead.Loaded)?.value
        if (people.readOnly || read == null || read.model != MODEL) return null
        val moved = bindings.resolveMoves(read.prints, people.voices, clock(), prefix)
        if (moved != null && moved.bindings.isNotEmpty()) {
            saveBindingsLocked(noteId, read, moved.prints, moved.voices, people.nextColourIndex)
        }
        return moved?.bindings
    }

    private fun enrolLocked(noteId: String, key: String, voiceId: String?, name: String): Voice? {
        val people = peopleLocked()
        // Forget can win the lock before the open name sheet observes the change.
        if (voiceId != null && people.voices.none { it.id == voiceId }) return null
        val read = (files.readNote(notesFile(noteId)) as? FileRead.Loaded)?.value?.takeUnless { people.readOnly }
        val print = read?.prints?.get(key)
        val target = voiceId ?: newVoiceId()
        val result = if (read != null && print != null) {
            enrolOne(people.voices, target, name, print, people.nextColourIndex)
        } else {
            null
        }
        if (result != null && read != null && print != null) {
            val next = VoiceCodec.advanceColourIndex(people.nextColourIndex, people.voices.none { it.id == target })
            val prints = read.prints + (key to print.copy(match = result.second))
            saveBindingsLocked(noteId, read, prints, result.first, next)
        }
        return result?.first?.firstOrNull { it.id == target }
    }

    /** Restore the old matches and links if people.json could not count the new prints. */
    private fun saveBindingsLocked(
        noteId: String,
        read: NotePrints,
        prints: Map<String, SpeakerPrint>,
        voices: List<Voice>,
        nextColourIndex: Long,
    ) {
        writeNoteLocked(noteId, read.model, prints)
        try {
            savePeopleLocked(voices, nextColourIndex)
        } catch (error: IOException) {
            writeNoteLocked(noteId, read.model, read.prints)
            throw error
        }
    }

    private class UnenrolStep(val outcome: UnenrolOutcome, val rollback: UnenrolRollback?)

    /** The outcome, and the rollback snapshot when a confirmed enrolment was taken back. */
    private fun unenrolLocked(noteId: String, variantId: String, speakerId: String, key: String): UnenrolStep {
        val people = peopleLocked()
        val read = files.readNote(notesFile(noteId)) as? FileRead.Loaded
        val print = read?.value?.prints?.get(key)
        val match = print?.match?.takeIf { it.state == Match.State.CONFIRMED }
        val voice = people.voices.firstOrNull { it.id == match?.voiceId }
        return when {
            people.readOnly -> UnenrolStep(UnenrolOutcome.ReadOnly, null)
            read == null || print == null || match == null -> UnenrolStep(UnenrolOutcome.NothingToUndo, null)
            // The person first, the match last: when the note write fails, the match stays and a retry finds no
            // person, so it only clears the match. The scrub runs again for the match's voice id; it is idempotent.
            voice == null || voice.count <= 1 -> {
                if (voice != null) savePeopleLocked(people.voices.filter { it.id != voice.id })
                writeNoteLocked(noteId, read.value.model, read.value.prints + (key to print.copy(match = null)))
                val base = UnenrolRollback(noteId, variantId, speakerId, voice, forgotten = true, match = match)
                UnenrolStep(UnenrolOutcome.Forgotten, base)
            }
            else -> {
                val undone = VoiceCodec.unenrol(voice, print.embedding) ?: voice
                savePeopleLocked(people.voices.map { if (it.id == voice.id) undone else it })
                try {
                    writeNoteLocked(noteId, read.value.model, read.value.prints + (key to print.copy(match = null)))
                } catch (error: IOException) {
                    // The match stays CONFIRMED, so put the enrolment back: a retry then takes it back once only.
                    savePeopleLocked(people.voices)
                    throw error
                }
                val base = UnenrolRollback(noteId, variantId, speakerId, voice, forgotten = false, match = match)
                UnenrolStep(UnenrolOutcome.Unenrolled, base)
            }
        }
    }

    /** Restores a voice and its scrubbed pending/sealed matches; caller holds `people.json` lock. */
    private fun restoreUnenrolLocked(rollback: UnenrolRollback): Boolean {
        val people = peopleLocked()
        if (people.readOnly) return false
        val voice = rollback.voice
        val existedBefore = voice != null && people.voices.any { it.id == voice.id }
        if (voice != null && !existedBefore) {
            savePeopleLocked(people.voices + voice, people.nextColourIndex)
        }
        restorePendingLocked(rollback.scrubbedPending)
        restoreNotesLocked(rollback, existedBefore)
        return true
    }

    private fun restorePendingLocked(scrubbedPending: Map<String, UnenrolRollback.PendingScrub>) {
        for ((pendingNoteId, scrub) in scrubbedPending) {
            val file = pendingFile(pendingNoteId)
            locked(file) {
                val read = files.readPending(file) as? FileRead.Loaded ?: return@locked
                val pending = read.value
                val prints = restoreMatches(pending.prints, scrub.matches, forceKey = null)
                val choices = pending.confirmations + scrub.confirmations.filterKeys { it !in pending.confirmations }
                if (prints != pending.prints || choices != pending.confirmations) {
                    files.writePending(file, pending.copy(prints = prints, confirmations = choices))
                }
            }
        }
    }

    private fun restoreNotesLocked(rollback: UnenrolRollback, voiceExistedBefore: Boolean) {
        val primaryKey = NoteVoiceCodec.prefix(rollback.variantId) + rollback.speakerId
        val perNote = LinkedHashMap<String, Map<String, Match>>(rollback.scrubbedNotes)
        perNote[rollback.noteId] = perNote[rollback.noteId].orEmpty() + (primaryKey to rollback.match)
        for ((targetNoteId, matches) in perNote) {
            val file = notesFile(targetNoteId)
            locked(file) {
                val read = files.readNote(file) as? FileRead.Loaded ?: return@locked
                val isPrimary = targetNoteId == rollback.noteId
                if (isPrimary && voiceExistedBefore && rollback.voice != null) {
                    val print = read.value.prints[primaryKey]
                    val current = peopleLocked()
                    val existing = current.voices.firstOrNull { it.id == rollback.voice.id }
                    if (print != null && existing != null) {
                        enrolOne(current.voices, existing.id, existing.name, print, current.nextColourIndex)
                            ?.let { (voices, _) -> savePeopleLocked(voices, current.nextColourIndex) }
                    }
                }
                val forceKey = if (isPrimary) primaryKey else null
                val updated = restoreMatches(read.value.prints, matches, forceKey)
                if (updated != read.value.prints) writeNoteLocked(targetNoteId, read.value.model, updated)
            }
        }
    }

    /** Applies [change] to the sealed prints of [noteId]; a null result means nothing to write. */
    private suspend fun editNote(
        noteId: String,
        change: (Map<String, SpeakerPrint>) -> Map<String, SpeakerPrint>?,
    ): Boolean {
        val file = notesFile(noteId)
        return withContext(dispatchers.io) {
            locked(file) {
                val read = files.readNote(file) as? FileRead.Loaded
                val next = read?.let { change(it.value.prints) }
                if (read != null && next != null) writeNoteLocked(noteId, read.value.model, next)
                next != null
            }
        }
    }

    /** Writes `voices/notes/<noteId>.json` and rewrites the note's links; the caller holds the file's lock. */
    private fun writeNoteLocked(noteId: String, model: String, prints: Map<String, SpeakerPrint>) {
        files.writeNote(notesFile(noteId), NotePrints(model, prints))
        links.replaceForNoteBlocking(noteId, VoiceLinks.of(noteId, prints))
    }

    private fun readAllLocked(rows: Set<String>): Pair<List<NoteVoiceLinkEntity>, LinkSync> {
        val found = mutableListOf<NoteVoiceLinkEntity>()
        val deleted = mutableListOf<String>()
        val problems = mutableMapOf<String, VoiceProblem>()
        for (file in jsonFiles(File(paths.voices, NOTES))) {
            val noteId = file.name.removeSuffix(JSON)
            locked(file) {
                if (noteId !in rows) {
                    val gone = !paths.note(noteId).exists() && leftovers(file).all { !it.exists() || it.delete() }
                    if (gone) deleted += noteId
                    return@locked
                }
                when (val read = files.readNote(file)) {
                    is FileRead.Loaded -> found += VoiceLinks.of(noteId, read.value.prints)
                    is FileRead.Kept -> problems[noteId] = read.problem
                    is FileRead.Damaged -> problems[noteId] = VoiceProblem.DAMAGED
                    FileRead.Missing -> Unit
                }
            }
        }
        for (file in jsonFiles(File(paths.voices, PENDING))) {
            val noteId = file.name.removeSuffix(JSON)
            if (noteId !in rows && !paths.note(noteId).exists()) {
                locked(file) { leftovers(file).forEach { it.delete() } }
            }
        }
        return found to LinkSync(found.size, deleted, problems)
    }

    private fun savedVoices(book: Book, counts: List<VoiceNoteCount>): SavedVoices {
        val byVoice = counts.associate { it.voiceId to it.notes }
        val rows = book.voices.map { SavedVoice(it, byVoice[it.id] ?: 0, VoiceStaleness.isStale(it)) }
            .sortedWith(SAVED_ORDER)
        return SavedVoices(rows, book.problem)
    }

    // Files and locks.

    private fun notesFile(noteId: String): File = File(File(paths.voices, NOTES), fileName(noteId))

    private fun pendingFile(noteId: String): File = File(File(paths.voices, PENDING), fileName(noteId))

    /** The note-id path guard: a canonical UUID, and NoteVoiceCodec's own file-name check. */
    private fun fileName(noteId: String): String {
        require(NoteIds.isValid(noteId)) { "Not a note id: $noteId" }
        return NoteVoiceCodec.fileName(noteId)
    }

    /** The per-note files in [dir] named by a valid note id. */
    private fun jsonFiles(dir: File): List<File> = dir.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(JSON) && NoteIds.isValid(it.name.removeSuffix(JSON)) }
        .sortedBy { it.name }

    /** Whether a `<name>.corrupt-<epoch ms>` copy of [file] exists beside it. */
    private fun setAside(file: File): Boolean =
        file.parentFile?.list().orEmpty().any { it.startsWith(file.name + VoiceFiles.CORRUPT) }

    /** [file] and every file beside it that starts with its name (`.bak`, `.new`, `.corrupt-…`). */
    private fun leftovers(file: File): List<File> =
        (file.parentFile?.listFiles().orEmpty().filter { it.name.startsWith(file.name) } + file).distinct()

    /** The file whose lock covers [file]: `x.json.bak` and `x.json.corrupt-1` belong to `x.json`. */
    private fun baseOf(file: File): File =
        if (JSON in file.name) File(file.parentFile, file.name.substringBefore(JSON) + JSON) else file

    private fun <T> locked(file: File, block: () -> T): T =
        fileLocks.computeIfAbsent(file.absolutePath) { ReentrantLock() }.withLock(block)

    /** What [syncLinks] did. */
    data class LinkSync(
        val links: Int,
        /** Note ids whose voice files were deleted because the note has no row. */
        val deleted: List<String>,
        /** Note ids whose sealed voice file could not be used. */
        val problems: Map<String, VoiceProblem>,
    )

    companion object {
        /** The longest name of a saved person (features.md section 10, Rename). */
        const val MAX_NAME_LENGTH = 80
        private val MODEL = ModelCatalog.voiceprintModel.sha256
        private val SAVED_ORDER = compareByDescending<SavedVoice> { it.notes }
            .thenByDescending { it.confirmedSeconds }
            .thenBy { it.name }
        private const val NOTES = "notes"
        private const val PENDING = "pending"
        private const val JSON = ".json"
        private const val TAG = "VoiceRepository"

        private fun newVoiceId() = "voice_${UUID.randomUUID()}"

        private fun Match.asAuto(): Match = if (state == Match.State.CONFIRMED) copy(state = Match.State.AUTO) else this

        private fun matchingVoice(prints: Map<String, SpeakerPrint>, voiceId: String): Map<String, Match> =
            prints.mapNotNull { (key, print) ->
                print.match?.takeIf { it.voiceId == voiceId }?.let { key to it }
            }.toMap()

        private fun withoutVoice(prints: Map<String, SpeakerPrint>, voiceId: String) = prints.mapValues { (_, print) ->
            if (print.match?.voiceId == voiceId) print.copy(match = null) else print
        }

        private fun restoreMatches(
            prints: Map<String, SpeakerPrint>,
            matches: Map<String, Match>,
            forceKey: String?,
        ): Map<String, SpeakerPrint> = prints.mapValues { (key, print) ->
            val match = matches[key]
            if (match != null && (key == forceKey || print.match == null)) print.copy(match = match) else print
        }

        /** The draft's Remember choices for the speakers of [keys] that have a name; new people get an id now. */
        private fun confirmations(draft: CheckpointNames, keys: Set<String>): Map<String, Confirmation> {
            val speakers = keys.mapTo(HashSet()) { it.substringAfter('/') }
            return draft.remembered.filterKeys { it in speakers }.mapNotNull { (speaker, voiceId) ->
                draft.labels[speaker]?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
                    val isNew = voiceId.isEmpty()
                    speaker to Confirmation(if (isNew) newVoiceId() else voiceId, name, isNew)
                }
            }.toMap()
        }

        /** [draft] without anything that names [voiceId]: live matches, automatic names, Remember choices. */
        private fun forgetInDraft(draft: CheckpointNames, voiceId: String): CheckpointNames {
            val speakers = draft.live.filterValues { it.voiceId == voiceId }.keys
            return draft.copy(
                live = draft.live - speakers,
                automatic = draft.automatic - speakers,
                remembered = draft.remembered.filterValues { it != voiceId },
                rejected = draft.rejected.mapValues { it.value - voiceId }.filterValues { it.isNotEmpty() },
            )
        }

        private fun draftScrub(before: CheckpointNames, voiceId: String): UnenrolRollback.DraftScrub {
            val live = before.live.filterValues { it.voiceId == voiceId }
            val automatic = before.automatic.filterKeys { it in live }
            val remembered = before.remembered.filterValues { it == voiceId }
            val rejected = before.rejected.filterValues { voiceId in it }.keys.toSet()
            return UnenrolRollback.DraftScrub(live, automatic, remembered, rejected)
        }

        private fun restoreInDraft(
            draft: CheckpointNames,
            voiceId: String,
            scrub: UnenrolRollback.DraftScrub,
        ): CheckpointNames {
            val liveToAdd = scrub.live.filterKeys { it !in draft.live }
            val autoToAdd = scrub.automatic.filterKeys { it in liveToAdd && it !in draft.automatic }
            val rememberedToAdd = scrub.remembered.filterKeys { it !in draft.remembered }
            val rejected = draft.rejected.toMutableMap()
            for (speaker in scrub.rejected) {
                rejected[speaker] = rejected[speaker].orEmpty() + voiceId
            }
            return draft.copy(
                live = draft.live + liveToAdd,
                automatic = draft.automatic + autoToAdd,
                remembered = draft.remembered + rememberedToAdd,
                rejected = rejected,
            )
        }
    }
}
