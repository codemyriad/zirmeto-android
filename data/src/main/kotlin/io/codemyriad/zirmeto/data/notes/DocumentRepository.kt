package io.codemyriad.zirmeto.data.notes

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.WorkerThread
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.export.ExportTranscript
import io.codemyriad.zirmeto.core.export.MarkdownExport
import io.codemyriad.zirmeto.core.export.MarkdownNote
import io.codemyriad.zirmeto.core.export.MarkdownOptions
import io.codemyriad.zirmeto.core.export.SrtWriter
import io.codemyriad.zirmeto.core.export.TextExport
import io.codemyriad.zirmeto.core.export.VttWriter
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.MarkedMoment
import io.codemyriad.zirmeto.core.format.MarkedMoments
import io.codemyriad.zirmeto.core.format.MeetingTime
import io.codemyriad.zirmeto.core.format.SpeakerMerges
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.backgroundSpeakers
import io.codemyriad.zirmeto.core.format.hasUnfinishedDefault
import io.codemyriad.zirmeto.core.format.markedMoments
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.llm.RecurringTitle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.DocumentSignature
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.Threads
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.NoteMomentEntity
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.Callable

/** The transcript export formats of features.md section 6. */
enum class TranscriptFormat(val extension: String) { TXT("txt"), MARKDOWN("md"), SRT("srt"), VTT("vtt") }

/**
 * One transcript export. [labels] are the display labels per speaker id, chosen by the caller (named labels verbatim,
 * placeholders localized); [subtitle] and [emptyText] are the localized lines of a TXT export. [variantId] null means
 * the selected variant.
 */
data class TranscriptExport(
    val format: TranscriptFormat,
    val labels: Map<String, String>,
    val subtitle: String = "",
    val emptyText: String = "",
    val variantId: String? = null,
    val markdown: MarkdownOptions? = null,
)

/**
 * The sealed document of each note, `notes/<id>/document.opus` (docs/architecture.md, sections 3.1, 3.2 and 4.3), and
 * the cache rows derived from it.
 *
 * Every write under a note directory holds the note's lock from [NoteLocks]; Room work done under it uses the blocking
 * DAO calls, so nothing suspends while a lock is held. The document is authoritative for the transcript; the cache
 * rows (variants, speakers, words, searchable text, verification result) carry the `DocumentSignature` of the file they
 * came from, so a note whose file did not change opens without reading it (the FAST NOTE OPENING rule).
 */
// One repository per storage area keeps the note-directory rules in one place.
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList")
class DocumentRepository(
    private val database: ZirmetoDatabase,
    private val paths: AppPaths,
    private val dispatchers: ZirmetoDispatchers,
    private val locks: NoteLocks,
    private val resolver: ContentResolver,
    private val reader: DocumentReader = DocumentReader.Verified,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lru = DocumentLru()
    private val notes = database.notes()
    private val cache = database.cache()
    private val jobs = database.jobs()

    private fun documentFile(noteId: String) = File(paths.note(noteId), NoteFiles.DOCUMENT)

    /**
     * The note's document, read and verified (`readChecked` with the digest), or null without a document file. The
     * last [DocumentLru.CAPACITY] documents are kept by signature, so repeated reads of one file version are free.
     */
    suspend fun read(noteId: String): ZirmetoDocument? = locks.withNoteLock(noteId, dispatchers.io) {
        val file = documentFile(noteId)
        DocumentSignature.of(file)?.let { readLocked(file, it) }
    }

    /**
     * [read] for a worker thread (the job's `JobStorage.existingDocumentBlocking`): the document in any state, or null
     * when the note has no `document.opus`. Reentrant: the job calls it while it holds the note's lock for the seal.
     */
    @WorkerThread
    fun readBlocking(noteId: String): ZirmetoDocument? {
        Threads.assertOffMain("DocumentRepository.readBlocking")
        return locks.withNoteLockBlocking(noteId) {
            val file = documentFile(noteId)
            DocumentSignature.of(file)?.let { readLocked(file, it) }
        }
    }

    /**
     * Marks the job output `work/sealed.opus`, which the job wrote and verified itself, as complete: writes the
     * `work/sealed` marker, fsynced with the directory. [document] is the verified read that `ZirmetoDocument.create`
     * returned for that file; it is remembered by signature, so the adopt that follows does not read and hash the
     * file again. Fails when `sealed.opus` is missing. For the inference thread.
     */
    @WorkerThread
    fun markSealedBlocking(noteId: String, document: ZirmetoDocument) {
        Threads.assertOffMain("DocumentRepository.markSealedBlocking")
        locks.withNoteLockBlocking(noteId) {
            val work = paths.work(noteId)
            val sealed = File(work, NoteFiles.SEALED)
            val signature = DocumentSignature.of(sealed) ?: throw IOException("${sealed.name} is missing")
            lru.put(signature, document)
            val marker = File(work, NoteFiles.SEALED_MARKER)
            marker.createNewFile()
            NoteFiles.syncFile(marker)
            NoteFiles.syncDirectory(work)
        }
    }

    /**
     * Brings the cache rows of a note in step with its document. When the file's signature equals
     * `notes.document_signature` and every readable variant has its words cached, nothing is read ([RefreshOutcome.Fresh]).
     * Otherwise the document is read once and every cache row is written in one transaction with the new signature.
     * `notes.title` is never overwritten; `title_dirty` is set when the document title differs.
     *
     * A `document.opus` is always the note's audio, so a row that still names a capture (a crash between the adopt
     * rename and the row update) becomes a DOCUMENT row here.
     */
    suspend fun refreshIfStale(noteId: String): RefreshOutcome =
        locks.withNoteLock(noteId, dispatchers.io) { refreshLocked(noteId) }

    /** Refresh the finite invalidated set on IO; unchanged files are not re-scanned on subsequent starts. */
    suspend fun refreshInvalidatedMetadata(): List<String> = withContext(dispatchers.io) {
        notes.invalidatedDocuments().also { ids ->
            ids.forEach { id -> locks.withNoteLock(id, dispatchers.io) { refreshLocked(id, invalidated = true) } }
        }
    }

    /**
     * Adds the note [row] for the `document.opus` already in its directory (import and catalogue rebuild): the
     * document is read and verified once, and the row and every cache row are written in one transaction with its
     * signature, so the first open reads nothing. The title, the recording time and the meeting id come from the
     * manifest when it has them; otherwise [row]'s values stay, and a document without a manifest gets its duration
     * from its Ogg pages. [duplicateOf] runs inside that transaction first: when it returns a note id, nothing is
     * written and that id is returned. Returns null when the note was written. A [job] (the catalogue rebuild's
     * PAUSED job of a checkpoint) goes into the same transaction at the back of the queue, so the row never exists
     * without it.
     */
    internal suspend fun catalogueDocument(
        row: NoteEntity,
        job: JobEntity? = null,
        named: Boolean = false,
        duplicateOf: () -> String? = { null },
    ): String? = locks.withNoteLock(row.id, dispatchers.io) {
        val file = documentFile(row.id)
        val signature = DocumentSignature.of(file)
        val document = if (signature == null) missing(file) else readLocked(file, signature)
        val described = describedBy(row, document, file)
        database.runInTransaction(
            Callable<String?> {
                duplicateOf() ?: run {
                    cache.replaceCacheBlocking(DocumentDerivation.derive(described, document, signature, clock()))
                    if (named || !document.title.isNullOrBlank()) database.summaries().protectImportedTitle(row.id)
                    job?.let(jobs::insertAtBackBlocking)
                    null
                }
            },
        )
    }

    /**
     * The title of a marked sealed job output that reads back OK (`work/sealed.opus`), or null. The catalogue rebuild names a
     * note after it before adopt; the read is remembered by signature, so adopt does not read the file again.
     */
    internal suspend fun sealedTitle(noteId: String): String? = locks.withNoteLock(noteId, dispatchers.io) {
        val sealed = File(paths.work(noteId), NoteFiles.SEALED)
        val marked = File(paths.work(noteId), NoteFiles.SEALED_MARKER).isFile
        DocumentSignature.of(sealed)?.takeIf { marked }?.let { readLocked(sealed, it) }
            ?.takeIf { it.documentState == DocumentState.OK }
            ?.let { NoteTitles.fit(it.title) }
    }

    /**
     * Seals [transcript] over [audio] into `work/sealed.opus` with `ZirmetoDocument.create` (which re-reads and verifies
     * the written file), fsyncs it, then writes the `work/sealed` marker. It never touches `document.opus`; adopt
     * installs the output. The verified document is remembered by signature, so the adopt that follows does not read
     * it again. Runs on the inference thread.
     */
    @WorkerThread
    fun sealBlocking(
        noteId: String,
        audio: File,
        transcript: Transcript,
        title: String,
        processing: JSONObject,
        existing: ZirmetoDocument?,
        labels: Map<String, String>,
    ): ZirmetoDocument {
        Threads.assertOffMain("sealBlocking")
        return locks.withNoteLockBlocking(noteId) {
            val work = paths.work(noteId).apply { mkdirs() }
            val marker = File(work, NoteFiles.SEALED_MARKER)
            val sealed = File(work, NoteFiles.SEALED)
            marker.delete()
            var done = false
            try {
                val row = notes.noteBlocking(noteId)
                val start = row?.takeIf { it.audioKind != AudioKind.DOCUMENT || existing != null }
                    ?.knownCaptureStart()
                val storedMoments = notes.momentsBlocking(noteId).map { it.toMarkedMoment() }
                val document = ZirmetoDocument.create(
                    audio,
                    transcript,
                    title,
                    processing,
                    existing,
                    labels,
                    sealed,
                    recordedAtUtc = start,
                    createdAtUtc = Instant.ofEpochMilli(clock()),
                    moments = storedMoments.takeIf { it.isNotEmpty() || existing?.markedMoments?.isNotEmpty() == true },
                )
                NoteFiles.syncFile(sealed)
                marker.createNewFile()
                NoteFiles.syncFile(marker)
                NoteFiles.syncDirectory(work)
                DocumentSignature.of(sealed)?.let { lru.put(it, document) }
                done = true
                document
            } finally {
                if (!done) sealed.delete()
            }
        }
    }

    /**
     * Installs `work/sealed.opus` (architecture 3.2): renames it over `document.opus`, fsyncs the directory, rebuilds
     * the row and every cache row and deletes the job row in one transaction, writes a dirty title into the document
     * and deletes the previous `capture.*`/`source.*` file. `work/` and its marker stay: the caller runs
     * `VoiceRepository.adoptPending` and then [deleteAdoptedWork] (architecture 3.5: the row first, then the
     * directory). Safe to run again after a crash at any point: a marker without `sealed.opus` means the rename
     * happened, and the remaining steps run. [selectNewDefault] selects the document's default variant (the new one);
     * otherwise the selection is kept. [SealedAdopter.of] runs the whole sequence.
     */
    suspend fun adoptSealed(noteId: String, selectNewDefault: Boolean = true): AdoptOutcome =
        locks.withNoteLock(noteId, dispatchers.io) { adoptLocked(noteId, selectNewDefault) }

    /**
     * The last step of an adopt: deletes `work/` with the `sealed` marker last, so a crash before the end leaves a
     * marker and the next start runs the adopt again. Does nothing without a marker: the directory then belongs to a
     * newer job.
     */
    suspend fun deleteAdoptedWork(noteId: String) {
        locks.withNoteLock(noteId, dispatchers.io) {
            val work = paths.work(noteId)
            val marker = File(work, NoteFiles.SEALED_MARKER)
            if (marker.isFile) {
                work.listFiles().orEmpty().filter { it != marker }.forEach { it.deleteRecursively() }
                marker.delete()
                work.delete()
            }
        }
    }

    /**
     * Renames speakers in the document ([labels] by speaker id) and switches background voices on or off
     * ([background] by speaker id; zirmeto-ux D112 / L-86), in one write. Refused while a job row exists or unless OK.
     */
    suspend fun relabel(
        noteId: String,
        labels: Map<String, String>,
        background: Map<String, Boolean> = emptyMap(),
    ): EditOutcome = edit(noteId) { _, document ->
        val known = document.manifest?.optJSONArray("speakers")?.let { list ->
            (0 until list.length()).map { list.getJSONObject(it).optString("id") }.toSet()
        }.orEmpty()
        when {
            labels.isEmpty() && background.isEmpty() -> EditOutcome.Done()
            !known.containsAll(labels.keys + background.keys) -> EditOutcome.Invalid("unknown speaker")
            labels.values.any { it.isBlank() } -> EditOutcome.Invalid("blank label")
            else -> {
                rewrite(noteId) { source, target ->
                    ZirmetoDocument.relabel(source, document, labels, target, background)
                }
                EditOutcome.Done()
            }
        }
    }

    /**
     * Makes [variantId] the document's default version (`ZirmetoDocument.setDefault`) and selects it, so the file
     * opens on it in every Zirmeto app and its byte-for-byte copy shares it (coordination D53, D53.3). Refused while a
     * job row exists, unless OK, or if the default identifies unfinished work in an all-empty document.
     * Returns `Done` without a write when the requested version is already the default.
     */
    suspend fun selectDefault(noteId: String, variantId: String): EditOutcome = edit(noteId) { _, document ->
        when {
            document.variants.none { it.id == variantId && it.transcript != null } ->
                EditOutcome.Invalid("unknown or unreadable variant")
            document.defaultId == variantId -> EditOutcome.Done(variantId)
            document.hasUnfinishedDefault -> EditOutcome.NotEditable(document.documentState)
            else -> {
                rewrite(noteId, selectDefault = true) { source, target ->
                    ZirmetoDocument.setDefault(source, document, variantId, target)
                }
                EditOutcome.Done(variantId)
            }
        }
    }

    /**
     * Writes `notes.title` into the document (`meeting.title` and the `TITLE` tag) and clears `title_dirty`. The title
     * is read from the row under the note's lock, so the latest rename wins. Refused while a job row exists (adopt
     * writes the title then) and for a document that is not OK, which keeps the new title in Room only.
     */
    suspend fun retitle(noteId: String): EditOutcome = edit(noteId) { row, document ->
        retitleDocument(noteId, row, document)
    }

    /**
     * D112 (L-87): writes `notes.started_at`, the start the person set, into the document
     * (`ZirmetoDocument.withStartedAt`). Read from the row under the note's lock, so the latest choice wins. Refused
     * while a job row exists (adopt writes it then) and for a document that is not OK, which keeps the start in Room
     * only, like a title. `Done` without a write when the file already states that start.
     */
    suspend fun writeStart(noteId: String): EditOutcome = edit(noteId) { row, document ->
        writeStartDocument(noteId, row, document)
    }

    /** D116: writes the note's marked moments from Room into `x["codemyriad.io"].meeting.moments`. */
    suspend fun writeMoments(noteId: String): EditOutcome = edit(noteId) { _, document ->
        writeMomentsDocument(noteId, document)
    }

    /**
     * Writes the start of every OK document note whose file does not carry the start the person set (D112), after a
     * job, a failed write or process death. A startup step beside [retitleDirty]. Returns the notes written.
     */
    suspend fun writeDirtyStarts(): List<String> =
        notes.withUserStarts().filter { it.startNotInDocument() }
            .map { it.id }.filter { writeStart(it) == EditOutcome.Done() }

    /**
     * Writes pending marked moment edits (D116) for every OK document note whose `moments_dirty` flag is set, after a
     * job, a failed write or process death. A startup step beside [retitleDirty] and [writeDirtyStarts].
     */
    suspend fun writeDirtyMoments(): List<String> =
        notes.withDirtyMoments().filter(::needsMomentsWrite)
            .map { it.id }.filter { writeMoments(it) == EditOutcome.Done() }

    /**
     * Merges speaker [source] into [target] in variant [variantId]: a new variant from `SpeakerMerges.apply` with the
     * `SpeakerMerges.processing` provenance, which becomes the default and the selected variant (version N+1). The
     * earlier variants stay. Refused while a job row exists or unless OK. Voiceprints are copied by the caller.
     */
    suspend fun mergeSpeakers(noteId: String, variantId: String, source: String, target: String): EditOutcome =
        edit(noteId) { row, document ->
            val transcript = document.variants.firstOrNull { it.id == variantId }?.transcript
            val speakers = transcript?.words?.mapTo(HashSet()) { it.speaker }.orEmpty()
            when {
                transcript == null -> EditOutcome.Invalid("unknown or unreadable variant")
                source == target || source !in speakers || target !in speakers -> EditOutcome.Invalid("speakers")
                else -> {
                    val aliases = mapOf(source to target)
                    val merged = SpeakerMerges.apply(transcript, aliases)
                    val previous = DocumentDerivation.processingOf(document, variantId)
                    val processing = SpeakerMerges.processing(previous, aliases, variantId)
                    // With an existing document, create keeps its manifest (and title) and adds the variant as default.
                    val written = rewrite(noteId, selectDefault = true) { audio, out ->
                        ZirmetoDocument.create(
                            audio, merged, row.title, processing, document, emptyMap(), out,
                            recordedAtUtc = row.captureProvenance(document).start?.let(Instant::ofEpochMilli),
                            createdAtUtc = Instant.ofEpochMilli(clock()),
                        )
                    }
                    EditOutcome.Done(written.defaultId)
                }
            }
        }

    /**
     * Writes the title of every OK document note that has `title_dirty` set and no job row into its document: the
     * background write after a rename did not run or failed (process death, a full disk). A startup step
     * (architecture 4.8). Returns the notes whose document was written.
     */
    suspend fun retitleDirty(): List<String> {
        // retitle refuses a note with a job row: adopt writes the title then.
        return notes.withDirtyTitles().filter(::needsRetitle)
            .map { it.id }.filter { retitle(it) == EditOutcome.Done() }
    }

    /**
     * "Save a copy": the note's audio file byte for byte (the document, or the plain capture or import). A dirty
     * title is written into an OK document first, so the copy carries the note's title.
     */
    suspend fun exportCopy(
        noteId: String,
        dest: Uri,
        expectedAudioKind: AudioKind? = null,
        expectedAudioFile: String? = null,
    ): ExportOutcome {
        notes.note(noteId)?.takeIf(::needsRetitle)?.let { retitle(noteId) }
        // D112: the copy carries the start the person set.
        notes.note(noteId)?.takeIf { it.startNotInDocument() }?.let { writeStart(noteId) }
        // D116: the copy carries any marked moments stored in Room.
        notes.note(noteId)?.takeIf { it.audioKind == AudioKind.DOCUMENT && it.documentState == DocumentState.OK }
            ?.let { writeMoments(noteId) }
        return copyAudio(noteId, dest, expectedAudioKind, expectedAudioFile)
    }

    private fun needsRetitle(row: NoteEntity): Boolean =
        row.titleDirty && row.audioKind == AudioKind.DOCUMENT && row.documentState == DocumentState.OK

    private fun needsMomentsWrite(row: NoteEntity): Boolean =
        row.momentsDirty && row.audioKind == AudioKind.DOCUMENT && row.documentState == DocumentState.OK

    private suspend fun copyAudio(
        noteId: String,
        dest: Uri,
        expectedAudioKind: AudioKind? = null,
        expectedAudioFile: String? = null,
    ): ExportOutcome = locks.withNoteLock(
        noteId,
        dispatchers.io,
    ) {
        val row = notes.noteBlocking(noteId)
        val file = row?.let { File(paths.note(noteId), it.audioFile) }
        when {
            row == null || file == null -> ExportOutcome.NoNote
            (expectedAudioKind != null && row.audioKind != expectedAudioKind) ||
                (expectedAudioFile != null && row.audioFile != expectedAudioFile) -> ExportOutcome.VersionChanged
            row.audioKind == AudioKind.LIVE_CAPTURE || !file.isFile -> ExportOutcome.NotAvailable
            else -> copyAvailableAudio(row, file, dest)
        }
    }

    private fun copyAvailableAudio(row: NoteEntity, file: File, dest: Uri): ExportOutcome {
        val ok = readOkDocument(row, file)
        val transforms = ok?.let { stagedTransforms(row, it) }.orEmpty()
        return if (ok != null && transforms.isNotEmpty()) {
            exportStaged(dest, file, ok, transforms)
        } else {
            writeTo(dest) { out -> file.inputStream().use { it.copyTo(out) } }
        }
    }

    private fun stagedTransforms(
        row: NoteEntity,
        doc: ZirmetoDocument,
    ): List<(File, ZirmetoDocument, File) -> ZirmetoDocument> = buildList {
        val pendingTitle = row.title.takeIf { row.titleDirty && (doc.title != it || titleTag(doc) != it) }
        val pendingStart = row.userStart()?.takeIf { doc.meetingTime != it }
        val captureStart = doc.takeIf { pendingStart == null && it.meetingTime?.source !in STATED_STARTS }
            ?.let { row.captureProvenance(it).start?.let(Instant::ofEpochMilli) }
        val storedMoments = notes.momentsBlocking(row.id).map { it.toMarkedMoment() }
        val pendingMoments = storedMoments.takeIf { it != doc.markedMoments || hasPassthroughMoments(doc) }
        if (doc.hasStalePlaceholderStyle) {
            add { src, current, out -> ZirmetoDocument.withoutPlaceholderStyle(src, current, out) }
        }
        if (pendingTitle != null) {
            add { src, current, out -> ZirmetoDocument.retitle(src, current, pendingTitle, out) }
        }
        if (pendingStart != null) {
            add { src, current, out -> ZirmetoDocument.withStartedAt(src, current, pendingStart.value, out) }
        } else if (captureStart != null) {
            add { src, current, out -> ZirmetoDocument.withRecordedAtUtc(src, current, captureStart, out) }
        }
        if (pendingMoments != null) {
            add { src, current, out -> ZirmetoDocument.withMoments(src, current, pendingMoments, out) }
        }
    }

    private fun readOkDocument(row: NoteEntity, file: File): ZirmetoDocument? =
        if (row.audioKind == AudioKind.DOCUMENT) {
            DocumentSignature.of(file)?.let { readLocked(file, it) }?.takeIf { it.documentState == DocumentState.OK }
        } else {
            null
        }

    /** Stage the annotated copy; never change a running job's canonical file or checkpoint signature. */
    private fun exportStaged(
        dest: Uri,
        source: File,
        initial: ZirmetoDocument,
        transforms: List<(File, ZirmetoDocument, File) -> ZirmetoDocument>,
    ): ExportOutcome {
        val stagedFiles = mutableListOf<File>()
        return try {
            java.nio.file.Files.createDirectories(paths.exports.toPath())
            var currentFile = source
            var currentDoc = initial
            for (transform in transforms) {
                val output = File.createTempFile("recorded-", ".opus", paths.exports).also { stagedFiles += it }
                currentDoc = transform(currentFile, currentDoc, output)
                currentFile = output
            }
            writeTo(dest) { out -> currentFile.inputStream().use { it.copyTo(out) } }
        } catch (error: IOException) {
            ExportOutcome.Failed(Failure.SAVE, error.message)
        } catch (error: IllegalArgumentException) {
            ExportOutcome.Failed(Failure.SAVE, error.message)
        } finally {
            stagedFiles.forEach { it.delete() }
            paths.exports.delete() // Only when empty; another export may be staging.
        }
    }

    /**
     * A TXT, Markdown, SRT or VTT export of one variant with the :core writers. The words come from the word cache (refreshed
     * first), without the background voices; the title and duration from the row. The text is staged under
     * `cacheDir/exports/`, which is cleaned
     * after the write. Not available for plain notes and for UNREADABLE or UNKNOWN_FORMAT documents.
     */
    suspend fun exportTranscript(noteId: String, request: TranscriptExport, dest: Uri): ExportOutcome {
        if (refreshIfStale(noteId) == RefreshOutcome.NoNote) return ExportOutcome.NoNote
        return locks.withNoteLock(noteId, dispatchers.io) {
            val row = notes.noteBlocking(noteId)
            val variants = cache.variantsBlocking(noteId).filter { it.readable }
            val variantId = request.variantId
                ?: row?.selectedVariant?.takeIf { id -> variants.any { it.variantId == id } }
                ?: variants.firstOrNull { it.isDefault }?.variantId ?: variants.firstOrNull()?.variantId
            when {
                row == null -> ExportOutcome.NoNote
                row.audioKind != AudioKind.DOCUMENT || row.documentState in NOT_EXPORTABLE -> ExportOutcome.NotAvailable
                request.format == TranscriptFormat.MARKDOWN && request.markdown == null -> ExportOutcome.NotAvailable
                variantId == null || variants.none { it.variantId == variantId } -> ExportOutcome.NotAvailable
                else -> {
                    // Background voices (D112 / L-86) are left out of the text exports; the .opus copy keeps them.
                    val background = cache.backgroundSpeakersBlocking(noteId, variantId).toSet()
                    val words = cache.wordsBlocking(noteId, variantId)
                        .filter { it.speaker !in background }
                        .map { Word(it.speaker, it.startMs, it.endMs, it.text) }
                    val transcript = ExportTranscript(
                        row.title,
                        row.durationMs,
                        words,
                        request.labels,
                        variants.first { it.variantId == variantId }.wordEndsBoundedByAudio,
                    )
                    // Internal staging is independent of the user title and the provider's suggested name.
                    val name = "transcript.${request.format.extension}"
                    stageAndWrite(name, render(transcript, request, noteId), dest)
                }
            }
        }
    }

    /** Deletes `notes/<id>/` recursively (step 3 of the purge, architecture 4.10). True when nothing is left. */
    suspend fun deleteFiles(noteId: String): Boolean = locks.withNoteLock(noteId, dispatchers.io) {
        val dir = paths.note(noteId)
        !dir.exists() || dir.deleteRecursively()
    }

    /**
     * The startup sweep (architecture 4.8, item 6): deletes `cacheDir/exports/`, `*.tmp` files older than an hour
     * directly inside a note directory, and a note directory without a row that holds nothing but such files and is
     * older than an hour. It never deletes audio and never looks inside `work/`.
     */
    suspend fun sweep(): SweepReport = withContext(dispatchers.io) {
        val deleted = mutableListOf<String>()
        if (paths.exports.exists() && paths.exports.deleteRecursively()) deleted += paths.exports.path
        val rows = notes.ids().toHashSet()
        val cutoff = clock() - STALE_TMP_MS
        for (dir in paths.notes.listFiles().orEmpty().filter { it.isDirectory }) {
            deleted += locks.withNoteLock(dir.name, dispatchers.io) { sweepNote(dir, dir.name in rows, cutoff) }
        }
        SweepReport(deleted)
    }

    private fun sweepNote(dir: File, hasRow: Boolean, cutoff: Long): List<String> {
        val entries = dir.listFiles().orEmpty().toList()
        val staleTmp = entries.filter {
            it.name.endsWith(NoteFiles.TMP_SUFFIX) && it.isFile && it.lastModified() < cutoff
        }
        return if (!hasRow && staleTmp.size == entries.size && dir.lastModified() < cutoff) {
            if (dir.deleteRecursively()) listOf(dir.path) else emptyList()
        } else {
            staleTmp.filter { it.delete() }.map { it.path }
        }
    }

    // Under the note's lock from here on.

    private fun readLocked(file: File, signature: String): ZirmetoDocument =
        lru.get(signature) ?: reader.read(file).also { lru.put(signature, it) }

    private fun refreshLocked(noteId: String, invalidated: Boolean = false): RefreshOutcome {
        val row = notes.noteBlocking(noteId)
        val file = documentFile(noteId)
        val signature = DocumentSignature.of(file)
        return when {
            row == null -> RefreshOutcome.NoNote
            row.audioKind != AudioKind.DOCUMENT && signature == null -> RefreshOutcome.NotDocument
            row.audioKind == AudioKind.DOCUMENT && signature != null && signature == row.documentSignature &&
                !invalidated && cacheComplete(noteId, row) -> RefreshOutcome.Fresh
            else -> {
                val document = if (signature == null) missing(file) else readLocked(file, signature)
                writeCache(noteId, document, signature)
                    ?.let { RefreshOutcome.Refreshed(document.documentState) } ?: RefreshOutcome.NoNote
            }
        }
    }

    /** Whether every readable variant has its words cached (a deleted cache is derived again). */
    private fun cacheComplete(noteId: String, row: NoteEntity): Boolean =
        cache.incompleteVariantsBlocking(noteId) == 0 &&
            (row.documentState !in WITH_MANIFEST || cache.variantCountBlocking(noteId) > 0)

    /**
     * Derives the cache of [document] (the file with [signature]) from the current row and writes it, in one
     * transaction, so a rename that commits meanwhile is never lost. Null when the row is gone.
     */
    @Suppress("LongParameterList") // file identity and options for adoption, external changes and local edits
    private fun writeCache(
        noteId: String,
        document: ZirmetoDocument,
        signature: String?,
        select: String? = null,
        removeJob: Boolean = false,
        clearMomentsDirty: Boolean = false,
        sourceSignature: String? = signature,
    ): NoteCache? {
        // Only a newly adopted transcription. Count outside Room while the note lock pins the sealed file.
        val transcript = if (removeJob && select != null && document.documentState == DocumentState.OK) {
            document.variants.firstOrNull { it.id == select }?.transcript
        } else {
            null
        }
        val topics = transcript?.let { RecurringTitle.topics(it.words, it.language, document.backgroundSpeakers) }
        return database.runInTransaction(
            Callable {
                notes.noteBlocking(noteId)?.let { row ->
                    if (removeJob) jobs.deleteBlocking(noteId)
                    val derived = DocumentDerivation.derive(
                        row,
                        document,
                        signature,
                        clock(),
                        select,
                        clearMomentsDirty,
                        localResults(row, document, sourceSignature, removeJob),
                    )
                    val result = if (transcript == null || row.trashedAt != null) {
                        derived
                    } else {
                        draft(derived, document, topics)
                    }
                    result.also(cache::replaceCacheBlocking)
                }
            },
        )
    }

    private fun draft(derived: NoteCache, document: ZirmetoDocument, topics: String?): NoteCache {
        val row = derived.note
        val room = document.manifest?.optJSONObject("meeting")?.opt("roomName") as? String
        val title = topics ?: RecurringTitle.fallback(room, row.recordingTime()?.day(ZoneOffset.UTC))
        val clean = title?.let(NoteTitles::clean)
        if (clean == null || !database.summaries().claimDraft(row.id)) return derived
        return derived.copy(note = row.copy(title = clean, titleDirty = clean != document.title))
    }

    private fun adoptLocked(noteId: String, selectNewDefault: Boolean): AdoptOutcome {
        val dir = paths.note(noteId)
        val work = paths.work(noteId)
        val marker = File(work, NoteFiles.SEALED_MARKER)
        val document = File(dir, NoteFiles.DOCUMENT)
        val blocked = when {
            !marker.isFile -> AdoptOutcome.NothingToAdopt
            notes.noteBlocking(noteId) == null -> AdoptOutcome.NoNote
            File(work, NoteFiles.SEALED).isFile -> if (installSealed(dir, work)) null else AdoptOutcome.Unreadable
            // The marker outlived its output: the rename happened before a crash, unless nothing was ever installed.
            !document.isFile -> AdoptOutcome.Unreadable.also { marker.delete() }
            else -> null
        }
        return blocked ?: finishAdopt(noteId, dir, selectNewDefault)
    }

    /** Moves a sealed output that reads back OK over `document.opus`; drops it with its marker otherwise. */
    private fun installSealed(dir: File, work: File): Boolean {
        val sealed = File(work, NoteFiles.SEALED)
        val signature = DocumentSignature.of(sealed)
        val ok = signature != null && readLocked(sealed, signature).documentState == DocumentState.OK
        if (ok) {
            NoteFiles.replace(sealed, File(dir, NoteFiles.DOCUMENT))
            NoteFiles.syncDirectory(dir)
        } else {
            // The marker first: a marker that outlives its output means "the rename happened".
            File(work, NoteFiles.SEALED_MARKER).delete()
            sealed.delete()
        }
        return ok
    }

    /** A local worker can confirm silence even on an engine without styles. Never transfer it to a replaced file. */
    private fun localResults(
        row: NoteEntity,
        document: ZirmetoDocument,
        sourceSignature: String?,
        adopting: Boolean,
    ): Set<String> = buildSet {
        if (row.origin == Origin.IMPORTED_DOCUMENT && document.allTranscriptsEmpty) {
            if (adopting || (sourceSignature != null && sourceSignature == row.documentSignature)) {
                cache.variantsBlocking(row.id).filter { it.kind == VariantKind.NO_SPEECH }.mapTo(this) { it.variantId }
            }
            if (adopting) document.defaultId?.let(::add)
        }
    }

    private fun finishAdopt(noteId: String, dir: File, selectNewDefault: Boolean): AdoptOutcome {
        val file = File(dir, NoteFiles.DOCUMENT)
        val signature = DocumentSignature.of(file)
        val document = if (signature == null) missing(file) else readLocked(file, signature)
        // The job row goes with the row update, before anything in work/: a crash later leaves a marker and no job,
        // and the next start finishes this adopt instead of queueing the finished note again.
        val written = writeCache(
            noteId,
            document,
            signature,
            if (selectNewDefault) document.defaultId else null,
            removeJob = true,
        ) ?: return AdoptOutcome.NoNote
        adoptPendingMetadata(noteId, file, written, document)
        dir.listFiles().orEmpty().filter { it.isFile && NoteFiles.isPreviousAudio(it.name) }.forEach { it.delete() }
        return AdoptOutcome.Adopted(document.documentState)
    }

    private fun adoptPendingMetadata(noteId: String, file: File, written: NoteCache, document: ZirmetoDocument) {
        // A rename made while the job ran set title_dirty; adopt writes that title into the document. The first seal of
        // a plain Ogg Opus file keeps the file's own TITLE tag, so adopt also aligns a tag that differs.
        val tagDiffers = titleTag(document) != written.note.title
        if ((written.note.titleDirty || tagDiffers) && document.documentState == DocumentState.OK) {
            guarded { retitleDocument(noteId, written.note, document) }
        }
        // A start set before or while the job ran (D112) goes into the new document too, over the retitled file.
        if (written.note.startNotInDocument()) {
            val current = readOkFile(file)
            val row = notes.noteBlocking(noteId)
            if (current != null && row != null) guarded { writeStartDocument(noteId, row, current) }
        }
        // Marked moments edited before or between seal and adopt (D116) go into the new document too.
        if (notes.noteBlocking(noteId)?.momentsDirty == true) {
            readOkFile(file)?.let { current -> guarded { writeMomentsDocument(noteId, current) } }
        }
    }

    private fun readOkFile(file: File): ZirmetoDocument? =
        DocumentSignature.of(file)?.let { readLocked(file, it) }?.takeIf { it.documentState == DocumentState.OK }

    /**
     * Writes [row]'s title into [document] when its `meeting.title` or its first `TITLE` tag differs; otherwise only
     * clears a stale `title_dirty`.
     */
    private fun retitleDocument(noteId: String, row: NoteEntity, document: ZirmetoDocument): EditOutcome {
        if (document.title != row.title || titleTag(document) != row.title) {
            rewrite(noteId) { source, target -> ZirmetoDocument.retitle(source, document, row.title, target) }
        } else if (row.titleDirty) {
            writeCache(noteId, document, DocumentSignature.of(documentFile(noteId)))
        }
        return EditOutcome.Done()
    }

    /**
     * Writes [row]'s start into [document] when the file states another one (or none); otherwise only refreshes a
     * stale `recorded_at` cache.
     */
    private fun writeStartDocument(noteId: String, row: NoteEntity, document: ZirmetoDocument): EditOutcome {
        val start = row.userStart() ?: return EditOutcome.Done()
        if (document.meetingTime != start) {
            rewrite(noteId) { source, target -> ZirmetoDocument.withStartedAt(source, document, start.value, target) }
        } else if (row.startNotInDocument()) {
            writeCache(noteId, document, DocumentSignature.of(documentFile(noteId)))
        }
        return EditOutcome.Done()
    }

    private fun writeMomentsDocument(noteId: String, document: ZirmetoDocument): EditOutcome {
        val stored = notes.momentsBlocking(noteId).map { it.toMarkedMoment() }
        if (document.markedMoments != stored || hasPassthroughMoments(document)) {
            rewrite(noteId, clearMomentsDirty = true) { source, target ->
                ZirmetoDocument.withMoments(source, document, stored, target)
            }
        } else if (notes.noteBlocking(noteId)?.momentsDirty == true) {
            notes.setMomentsDirtyBlocking(noteId, false, clock())
        }
        return EditOutcome.Done()
    }

    private fun hasPassthroughMoments(document: ZirmetoDocument): Boolean =
        document.manifest?.optJSONObject("x")?.optJSONObject(MeetingTime.UX_NAMESPACE)
            ?.optJSONObject("passthrough")?.has(MarkedMoments.KEY) == true

    private fun NoteMomentEntity.toMarkedMoment(): MarkedMoment =
        MarkedMoment(id = id, atMs = atMs, label = label, extraJson = extraJson)

    /** The value of the first `TITLE` tag of [document], or null without one. */
    private fun titleTag(document: ZirmetoDocument): String? = document.comments
        .firstOrNull { it.substringBefore('=').equals(TITLE_TAG, ignoreCase = true) }
        ?.substringAfter('=')

    /**
     * Runs an edit of an OK document under the note's lock. Refused while a job row exists: the document is then the
     * job's audio source and its signature is in the checkpoint (architecture 3.1).
     */
    private suspend fun edit(noteId: String, block: (NoteEntity, ZirmetoDocument) -> EditOutcome): EditOutcome =
        locks.withNoteLock(noteId, dispatchers.io) {
            val row = notes.noteBlocking(noteId)
            val file = documentFile(noteId)
            val signature = DocumentSignature.of(file)
            when {
                row == null -> EditOutcome.NoNote
                jobs.jobBlocking(noteId) != null -> EditOutcome.JobPending
                row.audioKind != AudioKind.DOCUMENT || signature == null -> EditOutcome.NotEditable(row.documentState)
                else -> {
                    val document = readLocked(file, signature)
                    if (document.documentState != DocumentState.OK) {
                        EditOutcome.NotEditable(document.documentState)
                    } else {
                        guarded { block(row, document) }
                    }
                }
            }
        }

    /**
     * Replaces `document.opus` with what [write] produces from it: `document.opus.tmp`, fsync, rename, directory fsync,
     * then every cache row in one transaction. [selectDefault] selects the written document's default variant.
     */
    private fun rewrite(
        noteId: String,
        selectDefault: Boolean = false,
        clearMomentsDirty: Boolean = false,
        write: (File, File) -> ZirmetoDocument,
    ): ZirmetoDocument {
        val dir = paths.note(noteId)
        val file = File(dir, NoteFiles.DOCUMENT)
        val tmp = File(dir, NoteFiles.DOCUMENT_TMP)
        tmp.delete()
        var moved = false
        try {
            val document = write(file, tmp)
            val sourceSignature = if (document.allTranscriptsEmpty) DocumentSignature.of(file) else null
            NoteFiles.syncFile(tmp)
            NoteFiles.replace(tmp, file)
            moved = true
            NoteFiles.syncDirectory(dir)
            val signature = DocumentSignature.of(file)
            signature?.let { lru.put(it, document) }
            writeCache(
                noteId,
                document,
                signature,
                if (selectDefault) document.defaultId else null,
                clearMomentsDirty = clearMomentsDirty,
                sourceSignature = sourceSignature,
            )
            return document
        } finally {
            if (!moved) tmp.delete()
        }
    }

    private fun render(transcript: ExportTranscript, request: TranscriptExport, noteId: String): String = when (request.format) {
        TranscriptFormat.TXT -> TextExport.write(transcript, request.subtitle, request.emptyText)
        TranscriptFormat.MARKDOWN -> requireNotNull(request.markdown).let {
            MarkdownExport.write(transcript, it.dateLine, it.copy, markdownNotes(noteId))
        }
        TranscriptFormat.SRT -> SrtWriter.write(transcript)
        TranscriptFormat.VTT -> VttWriter.write(transcript)
    }

    /** D13: notes live only in their owner's namespace; exporting never rewrites private data. */
    private fun markdownNotes(noteId: String): List<MarkdownNote> {
        val notes = ZirmetoDocument.readMetadata(documentFile(noteId)).manifest?.optJSONObject("x")?.optJSONObject("gocassini.com")
            ?.optJSONArray("notes") ?: return emptyList()
        return (0 until notes.length()).mapNotNull { index ->
            val note = notes.optJSONObject(index)
            val atMs = (note?.opt("atMs") as? Number)?.let { time ->
                time.toLong().takeIf { it >= 0 && time.toDouble() == it.toDouble() }
            }
            val text = note?.opt("text") as? String
            if (atMs != null && text != null) {
                MarkdownNote(atMs, text)
            } else {
                null
            }
        }
    }

    private fun stageAndWrite(name: String, text: String, dest: Uri): ExportOutcome {
        val staging = File(paths.exports, UUID.randomUUID().toString())
        return try {
            staging.mkdirs()
            val staged = File(staging, name).apply { writeText(text, Charsets.UTF_8) }
            writeTo(dest) { out -> staged.inputStream().use { it.copyTo(out) } }
        } catch (error: IOException) {
            ExportOutcome.Failed(Failure.SAVE, error.message)
        } finally {
            staging.deleteRecursively()
            paths.exports.delete() // Only when empty: another export may be staging.
        }
    }

    private fun writeTo(dest: Uri, copy: (OutputStream) -> Long): ExportOutcome = try {
        val out = resolver.openOutputStream(dest, "wt")
        if (out == null) ExportOutcome.Failed(Failure.OPEN, null) else ExportOutcome.Saved(out.use(copy))
    } catch (error: IOException) {
        ExportOutcome.Failed(Failure.SAVE, error.message)
    } catch (error: SecurityException) {
        ExportOutcome.Failed(Failure.SAVE, error.message)
    }

    /** [row] as [document] describes it: its title, recording time and audio file; a duration when it has no manifest. */
    private fun describedBy(row: NoteEntity, document: ZirmetoDocument, file: File): NoteEntity {
        val meeting = document.manifest?.optJSONObject("meeting")
        val time = row.recordingTime(document)
        // Packaging time can order an unknown meeting, but never becomes its displayed time.
        val createdAt = (row.userStart() ?: time)?.instant?.toEpochMilli() ?: meeting?.optString("createdAtUtc")?.let { text ->
            try {
                Instant.parse(text).toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }
        val duration = if (meeting == null && row.durationMs == 0L) AudioFiles.opusDurationMs(file) else null
        return row.copy(
            title = NoteTitles.fit(document.title) ?: row.title,
            createdAt = createdAt ?: row.createdAt,
            recordedAt = time?.cacheValue,
            durationMs = duration ?: row.durationMs,
            audioFile = NoteFiles.DOCUMENT,
            audioKind = AudioKind.DOCUMENT,
        )
    }

    private fun missing(file: File) =
        ZirmetoDocument(DocumentState.UNREADABLE.code, warnings = listOf("${file.name} is missing"))

    /** Runs a document write; a failure leaves the old document in place and becomes [EditOutcome.Failed]. */
    private fun guarded(block: () -> EditOutcome): EditOutcome = try {
        block()
    } catch (error: UserFacingException) {
        EditOutcome.Failed(error.failure, error.message)
    } catch (error: IOException) {
        EditOutcome.Failed(Failure.SAVE, error.message)
    } catch (error: IllegalArgumentException) {
        EditOutcome.Failed(Failure.SAVE, error.message)
    } catch (error: IllegalStateException) {
        EditOutcome.Failed(Failure.SAVE, error.message)
    } catch (error: JSONException) {
        EditOutcome.Failed(Failure.SAVE, error.message)
    }

    private companion object {
        /** A `*.tmp` file this old belongs to no running write. */
        const val STALE_TMP_MS = 60 * 60 * 1000L

        /** Document states that carry a manifest and therefore at least one variant. */
        val WITH_MANIFEST = setOf(DocumentState.OK, DocumentState.UNVERIFIED, DocumentState.STALE_AUDIO)

        /** Document states whose transcript cannot be exported (features.md section 6). */
        val NOT_EXPORTABLE = setOf(DocumentState.UNREADABLE, DocumentState.UNKNOWN_FORMAT)

        /** A start the file states itself; export never adds the capture clock over it. */
        val STATED_STARTS = setOf(MeetingTime.UTC, MeetingTime.STARTED)

        /** The Vorbis comment that names the recording; players show it. */
        const val TITLE_TAG = "TITLE"
    }
}
