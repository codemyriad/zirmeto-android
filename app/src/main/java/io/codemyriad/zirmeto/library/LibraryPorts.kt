package io.codemyriad.zirmeto.library

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.core.net.toUri
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.BuildConfig
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.SearchFilters
import io.codemyriad.zirmeto.core.library.SearchQuery
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.data.db.LibraryRow
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.SearchRow
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.notes.RenameOutcome
import io.codemyriad.zirmeto.data.notes.recordingTime
import io.codemyriad.zirmeto.data.search.InferenceGuard
import io.codemyriad.zirmeto.data.search.PassageHit
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.TitleSaveFailure
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * What the Library ViewModel reads and changes (features.md section 1). [GraphLibraryPorts] binds it to [AppGraph];
 * the ViewModel tests pass a fake.
 */
@Suppress("TooManyFunctions") // one function per Library action
interface LibraryPorts {
    fun library(): Flow<List<LibraryRow>>

    fun search(query: String, filters: SearchFilters, zone: ZoneId, today: LocalDate): Flow<List<SearchRow>>

    fun namedSpeakers(): Flow<List<String>>

    /** Calendar/time-zone broadcasts; repeated zone values still refresh the local day. */
    val calendarZone: Flow<ZoneId>

    /** One note with its variants, speakers and job, for the Note actions sheet. */
    fun details(id: String): Flow<NoteDetails?>

    /** Size in bytes of the document's `.opus` file on disk, or null if unavailable or not a document. */
    suspend fun documentBytes(id: String): Long? = null

    val processing: Flow<ProcessingState>
    val recording: StateFlow<RecordingState>
    val recordingTitleSaveFailed: StateFlow<TitleSaveFailure?> get() = MutableStateFlow(null)
    val notices: Flow<NoticeFacts>

    /** The voiceprint model is installed: speaker names can carry over to a new version. */
    val voiceModelReady: Flow<Boolean>

    /** Only the explicit Transcribe again action supplies [newVersionOf]. A retry can have the same [kind]. */
    suspend fun transcribe(id: String, kind: JobKind, newVersionOf: NoteDetails? = null): TranscribeOutcome

    suspend fun startOver(id: String): TranscribeOutcome

    fun stop(id: String)

    suspend fun dequeue(id: String)

    suspend fun continueQueue()

    fun downloadModels()

    /** Move to trash, stopping a running job first (architecture 5.2 rule 9). */
    suspend fun moveToTrash(id: String): Boolean

    /** False when the note is no longer in Trash (restored already, or deleted for good). */
    suspend fun restore(id: String): Boolean

    /** The ids of the notes in Trash: the Library's Undo ends when its note leaves (D-1057). */
    fun trashedIds(): Flow<Set<String>>

    suspend fun rename(id: String, title: String): RenameOutcome

    /** Updates [noteId]'s title through [RecordingController] if still owned; returns false to fall back to Room. */
    fun setRecordingTitle(noteId: String, title: String): Boolean = false

    fun retryRecordingTitle(noteId: String) = Unit

    fun dismissRecordingTitleFailed(noteId: String) = Unit

    /** "Set date and time" (D112): [startedAt] is RFC 3339 with the person's offset. False when not stored. */
    suspend fun setStartedAt(id: String, startedAt: String): Boolean

    /** Stars or unstars a note on this device (L-34); never written into its Zirmeto file (D53.1). */
    suspend fun setStarred(id: String, starred: Boolean)

    /** The Library's `All` / `Starred` choice at rest (L-34): true for `Starred`. */
    val libraryStarredOnly: Flow<Boolean>

    suspend fun setLibraryStarredOnly(starredOnly: Boolean)

    /** Imports the picked [uris] as one background batch with a shared summary. */
    fun import(uris: List<String>)

    fun dismissNotice(kind: BannerKind)

    /** Dismiss on the card of the failed import [id] (L-25, W4.6). */
    fun dismissImport(id: Long)

    /** Reads the notification permission again (ON_RESUME). */
    fun refreshNotices()

    /** The snackbar time: 10 s, or longer when accessibility settings ask for it. */
    fun snackbarTimeoutMs(): Long

    /** A note that the Note screen moved to trash: the Library shows its Undo snackbar, then [takeTrashed]. */
    val trashed: StateFlow<TrashedNote?>

    fun takeTrashed(note: TrashedNote)

    /** Which automatic copies can leave the phone now (D97/D98 choices, the cloud build flag, the API level). */
    val backupReach: Flow<BackupReach>

    /** "Keep on this phone only" (D98): cloud backup and device-to-device transfer off, the card answered. */
    suspend fun keepOnPhoneOnly() { error("Backup choices are unavailable") }

    /** "Keep backup on" or the card's close button: the choices stay, the card does not show again. */
    suspend fun dismissBackupCard() { error("Backup choices are unavailable") }
}

/**
 * The automatic channels that can copy the library off the phone: encrypted cloud Auto Backup ([cloud]) and
 * device-to-device transfer ([transfer]). The first-run hero and privacy line follow them (PARITY Wave 6 contract
 * sections 1-3, D98). [card] shows the once-only "Keep them on this phone only" card while cloud backup is on.
 */
data class BackupReach(val cloud: Boolean, val transfer: Boolean, val card: Boolean = false)

/** [LibraryPorts] over the app's graph. */
@Suppress("TooManyFunctions") // one binding per port function
class GraphLibraryPorts(private val graph: AppGraph, context: Context) : LibraryPorts {
    private val app = context.applicationContext

    override fun library(): Flow<List<LibraryRow>> = flow { emitAll(graph.awaitCatalogue().notes.library()) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun search(query: String, filters: SearchFilters, zone: ZoneId, today: LocalDate): Flow<List<SearchRow>> =
        flow {
            val catalogue = graph.awaitCatalogue()
            val lexical = catalogue.notes.search(query, filters, zone, today)
            val installed = graph.semantic.status.map { it.status == ModelStatusUi.Ready }.distinctUntilChanged()
            var merged = false
            emitAll(
                combine(lexical, installed, graph.passageUpdates) { rows, ready, _ -> rows to ready }
                    .transformLatest { (rows, ready) ->
                        val searchPassages = ready && query.isNotBlank()
                        if (!searchPassages) merged = false
                        if (!merged && (rows.isNotEmpty() || !searchPassages)) emit(rows)
                        if (searchPassages) {
                            val fused = withContext(graph.dispatchers.io) {
                                passageResults(rows, query, filters, zone, today)
                            }
                            emit(fused)
                            merged = true
                        }
                    },
            )
        }

    private suspend fun passageResults(
        lexical: List<SearchRow>,
        query: String,
        filters: SearchFilters,
        zone: ZoneId,
        today: LocalDate,
    ): List<SearchRow> {
        val catalogue = graph.awaitCatalogue()
        val dao = catalogue.database.notes()
        val speakers = filters.speaker?.let { name ->
            dao.liveSearchSpeakers().filter { !it.isPlaceholder && it.label.equals(name, ignoreCase = true) }
                .mapTo(HashSet()) { it.noteId to it.speakerId }
        }
        val hits = try {
            catalogue.passages.searchPassages(
                query,
                limit = Int.MAX_VALUE,
                libraryRelevance = true,
                guard = InferenceGuard(graph::mayEmbed),
                zone = zone,
            ) { row, speaker ->
                filters.includes(row.recordingTime()?.day(zone), row.origin, row.starred, today) &&
                    (speakers == null || row.id to speaker in speakers)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IllegalStateException) {
            Log.w("PassageSearch", "Passage search unavailable", error)
            // A speech job or a removal can claim the model between the guard and inference.
            emptyList()
        } catch (_: UserFacingException) {
            graph.semantic.refresh()
            emptyList()
        }
        if (hits.isEmpty() || graph.semantic.status.value.status != ModelStatusUi.Ready) return lexical
        return mergeResults(lexical, hits)
    }

    private fun mergeResults(lexical: List<SearchRow>, hits: List<PassageHit>): List<SearchRow> {
        val wordHits = hits.filter { it.snippet != null }
        val existing = lexical.associateBy { it.row.id }
        val ranked = wordHits.map { hit ->
            val row = hit.libraryRow
            val match = existing[row.id]
            val snippet = match?.snippet?.takeIf { SearchQuery.MATCH_START in it } ?: requireNotNull(hit.snippet)
            SearchRow(row, snippet, match?.titleSnippet ?: row.title).also { it.passage = true }
        }
        val shown = ranked.mapTo(HashSet()) { it.row.id }
        val otherWords = lexical.filter { shown.add(it.row.id) }
        val semantic = hits.filter { shown.add(it.recordingId) }
            .map { SearchRow(it.libraryRow, it.text, it.libraryRow.title).apply { passage = true } }
        return ranked + otherWords + semantic
    }

    override fun namedSpeakers(): Flow<List<String>> = flow { emitAll(graph.awaitCatalogue().notes.namedSpeakers()) }

    override val calendarZone: Flow<ZoneId> = searchCalendar(app, graph.config.zone)

    override fun details(id: String): Flow<NoteDetails?> = flow { emitAll(graph.awaitCatalogue().notes.note(id)) }

    override suspend fun documentBytes(id: String): Long? {
        val row = graph.awaitCatalogue().database.notes().note(id)?.takeIf {
            it.audioKind == AudioKind.DOCUMENT
        } ?: return null
        val file = File(graph.paths.note(id), row.audioFile)
        return withContext(graph.dispatchers.io) { file.length().takeIf { it > 0 } }
    }

    override val processing: Flow<ProcessingState> get() = graph.processing.state
    override val recording: StateFlow<RecordingState> get() = graph.recording.state
    override val recordingTitleSaveFailed: StateFlow<TitleSaveFailure?> get() = graph.recording.titleSaveFailed
    override val notices: Flow<NoticeFacts> get() = graph.notices.facts

    override val voiceModelReady: Flow<Boolean>
        get() = graph.models.status.map { it[ModelPart.VOICES] == ModelStatus.Ready }.distinctUntilChanged()

    override suspend fun transcribe(id: String, kind: JobKind, newVersionOf: NoteDetails?): TranscribeOutcome {
        if (newVersionOf?.job == null) return graph.processing.transcribe(id, kind)
        require(newVersionOf.note.id == id)
        return graph.processing.replaceStoppedVersion(newVersionOf, kind)
    }

    override suspend fun startOver(id: String): TranscribeOutcome = graph.processing.startOver(id)

    override fun stop(id: String) {
        graph.processing.stop(id)
    }

    override suspend fun dequeue(id: String) {
        graph.processing.dequeue(id)
    }

    override suspend fun continueQueue() = graph.processing.continueQueue()

    override fun downloadModels() {
        graph.processing.downloadModels()
    }

    override suspend fun moveToTrash(id: String): Boolean = graph.processing.moveToTrash(id)

    override suspend fun restore(id: String): Boolean = graph.processing.restore(id)

    override fun trashedIds(): Flow<Set<String>> =
        flow { emitAll(graph.awaitCatalogue().notes.trash()) }.map { rows -> rows.mapTo(HashSet()) { it.id } }

    override suspend fun rename(id: String, title: String): RenameOutcome =
        graph.awaitCatalogue().notes.rename(id, title)

    override fun setRecordingTitle(noteId: String, title: String): Boolean =
        graph.recording.setTitle(title, expectedNoteId = noteId)

    override fun retryRecordingTitle(noteId: String) = graph.recording.retryFailedTitle(noteId)

    override fun dismissRecordingTitleFailed(noteId: String) = graph.recording.dismissTitleSaveFailed(noteId)

    override suspend fun setStartedAt(id: String, startedAt: String): Boolean =
        graph.awaitCatalogue().notes.setStartedAt(id, startedAt)

    override suspend fun setStarred(id: String, starred: Boolean) =
        graph.awaitCatalogue().notes.setStarred(id, starred)

    override val libraryStarredOnly: Flow<Boolean> get() = graph.settings.libraryStarredOnly

    override suspend fun setLibraryStarredOnly(starredOnly: Boolean) = graph.settings.setLibraryStarredOnly(starredOnly)

    override fun import(uris: List<String>) {
        graph.transfers.import(uris.map { it.toUri() })
    }

    override fun dismissNotice(kind: BannerKind) = graph.notices.dismiss(kind)

    override fun dismissImport(id: Long) = graph.notices.imports.dismissCard(id)

    override fun refreshNotices() = graph.notices.refreshNotifications()

    override val trashed: StateFlow<TrashedNote?> get() = graph.trashUndo.pending

    override fun takeTrashed(note: TrashedNote) = graph.trashUndo.take(note)

    override val backupReach: Flow<BackupReach>
        get() = graph.backupChoices.choices.map { choices ->
            BackupReach(
                cloud = choices.cloudActive(Build.VERSION.SDK_INT, BuildConfig.CLOUD_BACKUP_ENABLED),
                transfer = choices.transferActive(Build.VERSION.SDK_INT),
                card = choices.showBackupCard(Build.VERSION.SDK_INT, BuildConfig.CLOUD_BACKUP_ENABLED),
            )
        }.distinctUntilChanged()

    override suspend fun keepOnPhoneOnly() = graph.backupChoices.keepOnPhoneOnly()

    override suspend fun dismissBackupCard() = graph.backupChoices.acknowledgeNotice()

    override fun snackbarTimeoutMs(): Long {
        val manager = app.getSystemService(AccessibilityManager::class.java)
        return if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            manager.getRecommendedTimeoutMillis(
                SNACKBAR_MS,
                AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
            ).toLong()
        } else {
            SNACKBAR_MS.toLong()
        }
    }

    private companion object {
        const val SNACKBAR_MS = 10_000
    }
}
