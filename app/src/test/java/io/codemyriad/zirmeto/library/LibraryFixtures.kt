package io.codemyriad.zirmeto.library

import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.SearchFilters
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.LibraryRow
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.NoteStarEntity
import io.codemyriad.zirmeto.data.db.SearchRow
import io.codemyriad.zirmeto.data.notes.RenameOutcome
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.TitleSaveFailure
import io.codemyriad.zirmeto.ui.banner.BannerKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** "Now" in the Library tests: Thursday 8 Oct 2026, 10:00 in Rome. */
internal val ROME: ZoneId = ZoneId.of("Europe/Rome")
internal val NOW: Instant = LocalDateTime.of(2026, 10, 8, 10, 0).atZone(ROME).toInstant()
internal val CLOCK: Clock = Clock.fixed(NOW, ROME)

/** Epoch ms of [day] days before today at [hour]:[minute] in Rome. */
internal fun daysAgo(day: Long, hour: Int = 9, minute: Int = 0): Long =
    LocalDateTime.of(2026, 10, 8, hour, minute).minusDays(day).atZone(ROME).toInstant().toEpochMilli()

@Suppress("LongParameterList") // a fixture: every column the tests vary
internal fun libraryRow(
    id: String,
    createdAt: Long = daysAgo(0),
    title: String = "Note $id",
    audioKind: AudioKind = AudioKind.PLAIN,
    documentState: DocumentState? = null,
    jobState: JobState? = null,
    doneMs: Long? = null,
    preview: String? = null,
    words: Int? = null,
    speakers: Int? = null,
    durationMs: Long = 61_000,
) = LibraryRow(
    id = id,
    title = title,
    createdAt = createdAt,
    recordedAt = Instant.ofEpochMilli(createdAt).toString(),
    durationMs = durationMs,
    audioKind = audioKind,
    documentState = documentState,
    preview = preview,
    jobState = jobState,
    jobKind = jobState?.let { JobKind.TRANSCRIBE },
    pauseReason = null,
    failure = null,
    doneMs = doneMs,
    totalMs = null,
    selectedVariant = words?.let { "v1" },
    wordCount = words,
    speakerCount = speakers,
)

/** A document row in [state]. */
internal fun docRow(id: String, state: DocumentState, words: Int? = null, speakers: Int? = null) =
    libraryRow(id, audioKind = AudioKind.DOCUMENT, documentState = state, words = words, speakers = speakers)

internal fun details(row: LibraryRow, job: JobEntity? = null) = NoteDetails(
    note = NoteEntity(
        id = row.id,
        title = row.title,
        createdAt = row.createdAt,
        recordedAt = row.recordedAt,
        addedAt = row.createdAt,
        origin = Origin.RECORDED,
        audioFile = if (row.audioKind == AudioKind.DOCUMENT) "document.opus" else "capture.m4a",
        audioKind = row.audioKind,
        durationMs = row.durationMs,
        documentState = row.documentState,
        updatedAt = row.createdAt,
    ),
    variants = emptyList(),
    speakers = emptyList(),
    job = job,
)

internal fun jobOf(id: String, state: JobState, kind: JobKind = JobKind.TRANSCRIBE) =
    JobEntity(noteId = id, seq = 1, kind = kind, state = state, enqueuedAt = 1, updatedAt = 1)

/** A [LibraryPorts] over flows the test sets; it records the actions. */
internal class FakeLibraryPorts : LibraryPorts {
    val rows = MutableStateFlow<List<LibraryRow>>(emptyList())
    val searchRows = MutableStateFlow<Map<String, List<SearchRow>>>(emptyMap())
    val detailsById = MutableStateFlow<Map<String, NoteDetails>>(emptyMap())
    override val processing = MutableStateFlow(ProcessingState(loading = false))
    override val recording: MutableStateFlow<RecordingState> = MutableStateFlow(RecordingState.Idle)
    override val recordingTitleSaveFailed = MutableStateFlow<TitleSaveFailure?>(null)
    override val notices = MutableStateFlow(NoticeFacts())
    override val voiceModelReady = MutableStateFlow(true)

    /** Cloud backup off, transfer on, so the older Library tests see no backup card. */
    override val backupReach = MutableStateFlow(BackupReach(cloud = false, transfer = true))

    override suspend fun keepOnPhoneOnly() {
        actions += "keepOnPhoneOnly"
        backupReach.value = BackupReach(cloud = false, transfer = false, card = false)
    }

    override suspend fun dismissBackupCard() {
        actions += "dismissBackupCard"
        backupReach.value = backupReach.value.copy(card = false)
    }
    var transcribeOutcome: TranscribeOutcome = TranscribeOutcome.Queued(changed = true)
    val actions = mutableListOf<String>()
    val searches = mutableListOf<String>()

    /** Set: the catalogue cannot be read, as when the database did not open. */
    var libraryError: Exception? = null

    override fun library(): Flow<List<LibraryRow>> = libraryError?.let { error -> flow { throw error } } ?: rows

    override fun namedSpeakers(): Flow<List<String>> = speakerNames

    val speakerNames = MutableStateFlow<List<String>>(emptyList())
    override val calendarZone = MutableStateFlow(ROME)
    val filterRequests = mutableListOf<SearchFilters>()

    override fun search(query: String, filters: SearchFilters, zone: ZoneId, today: LocalDate): Flow<List<SearchRow>> {
        filterRequests += filters
        searches += query
        return searchRows.map { it[query].orEmpty() }
    }

    var documentBytesValue: Long? = null
    var readDocumentBytes: (suspend (String) -> Long?)? = null

    override suspend fun documentBytes(id: String): Long? =
        readDocumentBytes?.invoke(id)
            ?: if (rows.value.firstOrNull { it.id == id }?.audioKind == AudioKind.DOCUMENT) documentBytesValue else null

    override fun details(id: String): Flow<NoteDetails?> = detailsById.map { it[id] }

    var newVersionOf: NoteDetails? = null

    override suspend fun transcribe(id: String, kind: JobKind, newVersionOf: NoteDetails?): TranscribeOutcome {
        this.newVersionOf = newVersionOf
        actions += "transcribe $id $kind"
        return transcribeOutcome
    }

    override suspend fun startOver(id: String): TranscribeOutcome {
        actions += "startOver $id"
        return transcribeOutcome
    }

    override fun stop(id: String) {
        actions += "stop $id"
    }

    override suspend fun dequeue(id: String) {
        actions += "dequeue $id"
    }

    override suspend fun continueQueue() {
        actions += "continue"
    }

    override fun downloadModels() {
        actions += "download"
    }

    /** The notes in Trash; [moveToTrash] and [restore] keep it, a test changes it for Restore and Delete now. */
    val trash = MutableStateFlow<Set<String>>(emptySet())

    override suspend fun moveToTrash(id: String): Boolean {
        actions += "trash $id"
        trash.value = trash.value + id
        return true
    }

    override suspend fun restore(id: String): Boolean {
        actions += "restore $id"
        val trashed = id in trash.value
        trash.value = trash.value - id
        return trashed
    }

    override fun trashedIds(): Flow<Set<String>> = trash

    override suspend fun rename(id: String, title: String): RenameOutcome {
        actions += "rename $id $title"
        return RenameOutcome.Renamed
    }

    var acceptRecordingTitle = true

    override fun setRecordingTitle(noteId: String, title: String): Boolean {
        val current = recording.value
        val owned = (current is RecordingState.Starting && current.noteId == noteId) ||
            (current is RecordingState.Active && current.noteId == noteId) ||
            (current is RecordingState.Finishing && current.noteId == noteId)
        if (!acceptRecordingTitle || !owned) return false
        actions += "recordingTitle $title"
        return true
    }

    override fun retryRecordingTitle(noteId: String) {
        actions += "retryRecordingTitle $noteId"
        recordingTitleSaveFailed.value = null
    }

    override fun dismissRecordingTitleFailed(noteId: String) {
        actions += "dismissRecordingTitleFailed $noteId"
        recordingTitleSaveFailed.value = null
    }

    override suspend fun setStartedAt(id: String, startedAt: String): Boolean {
        actions += "startedAt $id $startedAt"
        return true
    }

    override suspend fun setStarred(id: String, starred: Boolean) {
        actions += "starred $id $starred"
        rows.value = rows.value.map { if (it.id == id) it.copy(starred = starred) else it }
        detailsById.value = detailsById.value.mapValues { (key, details) ->
            if (key == id) details.copy(star = if (starred) NoteStarEntity(id, starredAt = 1) else null) else details
        }
    }

    override val libraryStarredOnly = MutableStateFlow(false)

    override suspend fun setLibraryStarredOnly(starredOnly: Boolean) {
        actions += "libraryStarredOnly $starredOnly"
        libraryStarredOnly.value = starredOnly
    }

    override fun import(uris: List<String>) {
        uris.forEach { actions += "import $it" }
    }

    override fun dismissNotice(kind: BannerKind) {
        actions += "dismiss $kind"
    }

    override fun dismissImport(id: Long) {
        actions += "dismiss import $id"
    }

    override fun refreshNotices() {
        actions += "refresh"
    }

    override fun snackbarTimeoutMs(): Long = 12_000

    override val trashed = MutableStateFlow<TrashedNote?>(null)

    override fun takeTrashed(note: TrashedNote) {
        trashed.compareAndSet(note, null)
    }

    /** Puts [row] in the library and its details in [detailsById]. */
    fun add(row: LibraryRow, job: JobEntity? = null) {
        rows.value = rows.value + row
        detailsById.value = detailsById.value + (row.id to details(row, job))
    }
}
