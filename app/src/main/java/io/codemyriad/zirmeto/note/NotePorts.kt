package io.codemyriad.zirmeto.note

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.R
import io.codemyriad.zirmeto.adapters.InstalledEngines
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.export.MarkdownOptions
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.data.checkpoint.DraftNamesState
import io.codemyriad.zirmeto.data.checkpoint.DraftTranscript
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.notes.EditOutcome
import io.codemyriad.zirmeto.data.notes.ExportOutcome
import io.codemyriad.zirmeto.data.notes.ImportSource
import io.codemyriad.zirmeto.data.notes.RefreshOutcome
import io.codemyriad.zirmeto.data.notes.RenameOutcome
import io.codemyriad.zirmeto.data.notes.TranscriptExport
import io.codemyriad.zirmeto.data.voices.SavedVoices
import io.codemyriad.zirmeto.data.voices.UnenrolOutcome
import io.codemyriad.zirmeto.data.voices.UnenrolRollback
import io.codemyriad.zirmeto.data.voices.VoiceBinding
import io.codemyriad.zirmeto.data.voices.VoiceEdit
import io.codemyriad.zirmeto.engine.job.JobFailure
import io.codemyriad.zirmeto.inAppLanguage
import io.codemyriad.zirmeto.library.GraphLibraryPorts
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.playback.PlaybackState
import io.codemyriad.zirmeto.processing.DraftOutcome
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.recording.AfterFinish
import io.codemyriad.zirmeto.recording.RecordingLiveTranscript
import io.codemyriad.zirmeto.recording.RecordingOutcome
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.TitleSaveFailure
import io.codemyriad.zirmeto.stringRes
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.format.Counts
import io.codemyriad.zirmeto.ui.format.Dates
import io.codemyriad.zirmeto.ui.format.Durations
import io.codemyriad.zirmeto.ui.format.FormatSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId

/** The draft-name actions of one note (`ProcessingCoordinator.draft`): true when the change was applied. */
interface DraftNaming {
    suspend fun confirm(speakerId: String, voiceId: String, name: String, score: Float): Boolean

    suspend fun reject(speakerId: String, voiceId: String, voiceName: String?): Boolean

    suspend fun save(enqueuedAt: Long, generation: String, edits: List<NamingEffect.DraftName>): Boolean

    suspend fun merge(source: String, target: String, targetLabel: String?): Boolean
}

/**
 * The facts of Document info that only the document has (features.md section 6): the file size, the speech model,
 * where a resumed transcription started, and how many names came from saved voices.
 */
data class DocumentFacts(
    val fileBytes: Long,
    val model: String? = null,
    val resumedFromMs: Long? = null,
    val namesFromVoices: Int = 0,
    val style: TranscriptStyle? = null,
)

/**
 * What the Note ViewModel reads and changes (features.md sections 3, 4 and 6). [GraphNotePorts] binds it to
 * [AppGraph]; the ViewModel tests pass a fake. Nothing here reads the `.opus` file on open: the transcript comes from
 * the Room word cache ([words]), and [refreshIfStale] reads the document only when its signature changed.
 */
@Suppress("TooManyFunctions") // one function per Note screen action
interface NotePorts {
    // Reads.
    fun note(id: String): Flow<NoteDetails?>

    suspend fun refreshIfStale(id: String): RefreshOutcome

    suspend fun words(id: String, variantId: String, from: Int = 0, limit: Int = Int.MAX_VALUE): List<WordEntity>

    suspend fun prints(id: String, variantId: String): Map<String, SpeakerPrint>

    fun people(): Flow<SavedVoices>

    val voiceModelReady: Flow<Boolean>

    /** "Remember people I name" (D103): the default of "Remember this voice". */
    val rememberVoices: Flow<Boolean>

    /** The voices question (D103, L-60) was asked, answered or set in Settings; it is asked once. */
    val voicesQuestionAsked: Flow<Boolean>

    /** Records the voices question: true or false becomes the Remember default, null keeps it. */
    suspend fun answerVoicesQuestion(remember: Boolean?)

    val processing: Flow<ProcessingState>
    val recording: StateFlow<RecordingState>
    val recordingTitleSaveFailed: StateFlow<TitleSaveFailure?> get() = MutableStateFlow(null)
    val recordingFailedFinalizations: StateFlow<Map<String, RecordingOutcome.SaveFailed>>
        get() = MutableStateFlow(emptyMap())
    val recordingLevels: Flow<WaveformLevels> get() = flow { emit(WaveformLevels.Empty) }
    val liveTranscript: Flow<RecordingLiveTranscript?> get() = flow { emit(null) }
    val notices: Flow<NoticeFacts>

    fun setRecordingTitle(noteId: String, title: String): Boolean = false

    fun retryRecordingTitle(noteId: String) = Unit

    suspend fun retryRecordingFinalize(noteId: String): AfterFinish? = null

    fun dismissRecordingTitleFailed(noteId: String) = Unit

    fun pauseRecording() = Unit

    fun resumeRecording() = Unit

    fun finishRecording(title: String?) = Unit

    fun markRecordingMoment() = Unit

    fun dismissRecordingEnded() = Unit

    suspend fun modelsMissingForRecording(): Boolean = false

    /** Fresh repository read: whether [id] currently has a queued/running job or sealed document. */
    suspend fun hasTranscriptionHandoff(id: String): Boolean = note(id).first().let {
        it?.job != null || it?.note?.audioKind == AudioKind.DOCUMENT
    }

    fun draftNames(id: String): Flow<DraftNamesState>

    suspend fun loadDraft(id: String): DraftTranscript?

    suspend fun documentFacts(id: String, variantId: String?): DocumentFacts

    suspend fun documentBytes(id: String): Long? = null

    // The player.
    val playback: StateFlow<PlaybackState>

    suspend fun openPlayer(id: String, audioFile: String, positionMs: Long): Boolean

    suspend fun reloadPlayer(id: String, audioFile: String): Boolean

    fun togglePlay()

    fun play()

    fun seekTo(positionMs: Long)

    fun skip(deltaMs: Long)

    /** The playback speed for this note and the next ones (D53). */
    fun setSpeed(speed: Float)

    fun playRange(id: String, startMs: Long, endMs: Long): Boolean

    fun stopSample()

    /**
     * Leaves the player of note [id] when this screen still owns it (its last [openPlayer]): pause, save the final
     * position and the preview, release. An open of this screen that still prepares then ends without a player.
     */
    fun leavePlayer(id: String)

    // The queue.
    suspend fun transcribe(id: String, kind: JobKind, newVersionOf: NoteDetails? = null): TranscribeOutcome

    suspend fun startOver(id: String): TranscribeOutcome

    fun stop(id: String)

    suspend fun dequeue(id: String)

    /** Removes a FAILED job row (a dismissed final failure). */
    suspend fun clearFailed(id: String)

    suspend fun continueQueue()

    fun cancelDownload()

    /** Move to trash (the coordinator stops a running job first: `prepareTrash`, then `moveToTrash`). */
    suspend fun moveToTrash(id: String): Boolean

    /** Hands the trashed note to the Library, which shows the Undo snackbar. */
    fun offerUndo(note: TrashedNote)

    // Edits.
    suspend fun rename(id: String, title: String): RenameOutcome

    /** "Set date and time" (D112): [startedAt] is RFC 3339 with the person's offset. False when not stored. */
    suspend fun setStartedAt(id: String, startedAt: String): Boolean

    /** Stars or unstars the note on this device (L-34); never written into its Zirmeto file (D53.1). */
    suspend fun setStarred(id: String, starred: Boolean)

    /** D116 (D-1290): marks a moment at [atMs] (1 s dedupe, sorted ascending, persisted to `.opus`). */
    suspend fun markMoment(id: String, atMs: Long): Boolean = false

    /** D116 (D-1290): removes the marked moment with [momentId] (persisted to `.opus`). */
    suspend fun removeMoment(id: String, momentId: String): Boolean = false

    suspend fun selectVariant(id: String, variantId: String): Boolean

    suspend fun acknowledgeTrust(id: String)

    suspend fun relabel(id: String, labels: Map<String, String>): EditOutcome = relabel(id, labels, emptyMap())

    /** Renames speakers and switches background voices ([background] by speaker id, D112 / L-86) in one write. */
    suspend fun relabel(id: String, labels: Map<String, String>, background: Map<String, Boolean>): EditOutcome

    suspend fun mergeSpeakers(id: String, variantId: String, source: String, target: String): EditOutcome

    suspend fun copyPrints(id: String, fromVariant: String, toVariant: String, without: String?): Boolean

    suspend fun enrol(id: String, variantId: String, speakerId: String, voiceId: String?, name: String): Voice?

    /** The changes actually made, empty if the people were already forgotten, or null if the move failed. */
    suspend fun moveEnrolments(id: String, variantId: String, bindings: List<VoiceBinding>): List<VoiceBinding>?

    suspend fun unenrol(id: String, variantId: String, speakerId: String): UnenrolOutcome

    suspend fun unenrolWithRollback(
        id: String,
        variantId: String,
        speakerId: String,
    ): Pair<UnenrolOutcome, UnenrolRollback?> = unenrol(id, variantId, speakerId) to null

    suspend fun restoreUnenrol(rollback: UnenrolRollback): Boolean = false

    suspend fun setMatch(id: String, variantId: String, speakerId: String, match: Match?): Boolean

    suspend fun renameVoice(voiceId: String, name: String): VoiceEdit

    fun draft(id: String): DraftNaming

    // Exports. [dest] is the content Uri that the system picker returned.
    suspend fun exportCopy(
        id: String,
        dest: String,
        expectedAudioKind: AudioKind? = null,
        expectedAudioFile: String? = null,
    ): ExportOutcome

    suspend fun exportTranscript(id: String, request: TranscriptExport, dest: String): ExportOutcome

    /** The name the picker saved [dest] under, or null when the provider does not say. */
    suspend fun displayName(dest: String): String?

    /** A fresh share file named [name] (`ShareFiles`), or null when it cannot be made (a full cache). */
    suspend fun shareTarget(name: String): ShareTarget?

    // Text in the app language, for exports and the documents (the ViewModel has no Resources).
    fun placeholderLabel(number: Int): String

    /** The TXT subtitle line: "8 Oct 2026, 15:10 · 23:50 · 3 speakers" (the speakers part from 2 on). */
    fun exportSubtitle(
        recordedAt: io.codemyriad.zirmeto.core.format.MeetingTime?,
        durationMs: Long,
        speakers: Int,
    ): String

    /** The TXT body of a transcript without words. */
    fun exportEmptyText(placeholder: Boolean): String

    /** S-5 export copy and the D50.3 absolute date. */
    fun markdownOptions(recordedAt: io.codemyriad.zirmeto.core.format.MeetingTime?, durationMs: Long): MarkdownOptions

    /** The text of a failed job's stored failure code, or null for a code without its own text. */
    fun failureText(code: String): String?

    // Notices and permissions.
    suspend fun requiredFreeBytes(noteId: String): Long

    /** POST_NOTIFICATIONS should be asked now: API 33+, not granted, and never asked before. */
    suspend fun shouldAskNotifications(): Boolean

    suspend fun markNotificationsAsked()

    fun refreshNotices()

    fun dismissParakeetSuggestion()

    fun snackbarTimeoutMs(): Long
}

/** A share file: [file] is where the export writes (`file://`), [shared] the FileProvider Uri other apps read. */
data class ShareTarget(val file: String, val shared: String)

/** [NotePorts] over the app's graph. */
@Suppress("TooManyFunctions") // one binding per port function
class GraphNotePorts(private val graph: AppGraph, context: Context) : NotePorts {
    private val app = context.applicationContext
    private val library = GraphLibraryPorts(graph, app)

    override fun note(id: String): Flow<NoteDetails?> = flow { emitAll(graph.awaitCatalogue().notes.note(id)) }

    override suspend fun refreshIfStale(id: String): RefreshOutcome = graph.awaitCatalogue().notes.refreshIfStale(id)

    override suspend fun words(id: String, variantId: String, from: Int, limit: Int): List<WordEntity> =
        graph.awaitCatalogue().notes.words(id, variantId, from, limit)

    override suspend fun prints(id: String, variantId: String): Map<String, SpeakerPrint> =
        graph.awaitCatalogue().voices.prints(id, variantId)

    override fun people(): Flow<SavedVoices> = flow { emitAll(graph.awaitCatalogue().voices.people()) }

    override val voiceModelReady: Flow<Boolean>
        get() = graph.models.status.map { it[ModelPart.VOICES] == ModelStatus.Ready }.distinctUntilChanged()
    override val rememberVoices: Flow<Boolean> get() = graph.settings.speakerChoices.map { it.remember }
    override val voicesQuestionAsked: Flow<Boolean>
        get() = graph.settings.voicesQuestionAsked.combine(voiceModelReady) { asked, ready ->
            asked || ready
        }.distinctUntilChanged()

    override suspend fun answerVoicesQuestion(remember: Boolean?) = graph.settings.answerVoicesQuestion(remember)

    override val processing: Flow<ProcessingState> get() = graph.processing.state
    override val recording: StateFlow<RecordingState> get() = graph.recording.state
    override val notices: Flow<NoticeFacts>
        get() = graph.notices.facts.combine(graph.settings.speakerChoices) { facts, choices ->
            facts.copy(speakerSeparationEnabled = choices.tellApart)
        }

    override fun draftNames(id: String): Flow<DraftNamesState> =
        flow { emitAll(graph.awaitCatalogue().checkpoints.names.observeDraft(id)) }

    override suspend fun loadDraft(id: String): DraftTranscript? = graph.awaitCatalogue().checkpoints.loadDraft(id)

    override suspend fun documentBytes(id: String): Long? {
        val row = graph.awaitCatalogue().database.notes().note(id)?.takeIf {
            it.audioKind == io.codemyriad.zirmeto.core.library.AudioKind.DOCUMENT
        } ?: return null
        val file = File(graph.paths.note(id), row.audioFile)
        return withContext(graph.dispatchers.io) { file.length().takeIf { it > 0 } }
    }

    override suspend fun documentFacts(id: String, variantId: String?): DocumentFacts {
        val catalogue = graph.awaitCatalogue()
        val row = catalogue.database.notes().note(id)
        val file = row?.let { File(graph.paths.note(id), it.audioFile) }
        val bytes = withContext(graph.dispatchers.io) { file?.length() ?: 0L }
        // A user action, not the open: the read comes from the document LRU when the file was read before.
        val document = catalogue.documents.read(id)
        val processing = variantId?.let { variant ->
            document?.manifest?.optJSONObject("provenance")?.optJSONObject("speechToText")?.optJSONObject(variant)
        }
        return DocumentFacts(
            fileBytes = bytes,
            style = document?.transcriptStyle(variantId ?: document.defaultId),
            model = processing?.optString("model")?.ifEmpty { null }?.let(NoteMapping::modelName),
            resumedFromMs = processing?.optLong(RESUMED_FROM, 0)?.takeIf { it > 0 },
            namesFromVoices = processing?.optJSONObject(IDENTIFICATION)?.optInt("autoApplied", 0) ?: 0,
        )
    }

    // The player. --------------------------------------------------------------------------------------------------

    override val playback: StateFlow<PlaybackState> get() = graph.playback.state

    // Each Note screen has its own ports object, so this object is the owner of the player it opens: a late leave
    // of a screen that is gone does not close the player of a newer screen of the same note.
    override suspend fun openPlayer(id: String, audioFile: String, positionMs: Long): Boolean =
        withContext(graph.dispatchers.main) {
            graph.playback.open(id, File(graph.paths.note(id), audioFile), positionMs, owner = this@GraphNotePorts)
        }

    override suspend fun reloadPlayer(id: String, audioFile: String): Boolean = withContext(graph.dispatchers.main) {
        graph.playback.state.value.noteId == id &&
            graph.playback.reload(File(graph.paths.note(id), audioFile), owner = this@GraphNotePorts)
    }

    override fun togglePlay() = graph.playback.toggle()

    override fun play() = graph.playback.play()

    override fun seekTo(positionMs: Long) = graph.playback.seekTo(positionMs)

    override fun skip(deltaMs: Long) = graph.playback.skip(deltaMs)

    override fun setSpeed(speed: Float) = graph.playback.setSpeed(speed)

    override fun playRange(id: String, startMs: Long, endMs: Long): Boolean =
        graph.playback.playRange(id, startMs, endMs)

    override fun stopSample() = graph.playback.stopSample()

    override fun leavePlayer(id: String) {
        graph.appScope.launch(graph.dispatchers.main) { graph.playback.leave(owner = this@GraphNotePorts) }
    }

    // The queue. ---------------------------------------------------------------------------------------------------

    override suspend fun transcribe(id: String, kind: JobKind, newVersionOf: NoteDetails?): TranscribeOutcome =
        library.transcribe(id, kind, newVersionOf)

    override suspend fun startOver(id: String): TranscribeOutcome = library.startOver(id)

    override fun stop(id: String) = library.stop(id)

    override suspend fun dequeue(id: String) = library.dequeue(id)

    override suspend fun clearFailed(id: String) = graph.processing.clearFailed(id)

    override suspend fun continueQueue() = library.continueQueue()

    override fun cancelDownload() = graph.processing.cancelDownload()

    override suspend fun moveToTrash(id: String): Boolean = graph.processing.moveToTrash(id)

    override fun offerUndo(note: TrashedNote) = graph.trashUndo.offer(note)

    // Edits. -------------------------------------------------------------------------------------------------------

    override suspend fun rename(id: String, title: String): RenameOutcome = library.rename(id, title)

    override suspend fun setStartedAt(id: String, startedAt: String): Boolean = library.setStartedAt(id, startedAt)

    override suspend fun setStarred(id: String, starred: Boolean) = library.setStarred(id, starred)

    override suspend fun markMoment(id: String, atMs: Long): Boolean =
        graph.awaitCatalogue().notes.markMoment(id, atMs)

    override suspend fun removeMoment(id: String, momentId: String): Boolean =
        graph.awaitCatalogue().notes.removeMoment(id, momentId)

    override suspend fun selectVariant(id: String, variantId: String): Boolean =
        graph.awaitCatalogue().notes.selectVariant(id, variantId)

    override suspend fun acknowledgeTrust(id: String) {
        graph.awaitCatalogue().notes.acknowledgeTrust(id)
    }

    override suspend fun relabel(id: String, labels: Map<String, String>, background: Map<String, Boolean>): EditOutcome =
        graph.awaitCatalogue().documents.relabel(id, labels, background)

    override suspend fun mergeSpeakers(id: String, variantId: String, source: String, target: String): EditOutcome =
        graph.awaitCatalogue().documents.mergeSpeakers(id, variantId, source, target)

    override suspend fun copyPrints(id: String, fromVariant: String, toVariant: String, without: String?): Boolean =
        graph.awaitCatalogue().voices.copyPrints(id, fromVariant, toVariant, without)

    override suspend fun enrol(id: String, variantId: String, speakerId: String, voiceId: String?, name: String) =
        graph.awaitCatalogue().voices.enrol(id, variantId, speakerId, voiceId, name)

    override suspend fun moveEnrolments(id: String, variantId: String, bindings: List<VoiceBinding>) =
        graph.awaitCatalogue().voices.moveEnrolments(id, variantId, bindings)

    override suspend fun unenrol(id: String, variantId: String, speakerId: String): UnenrolOutcome =
        graph.awaitCatalogue().voices.unenrol(id, variantId, speakerId)

    override suspend fun unenrolWithRollback(
        id: String,
        variantId: String,
        speakerId: String,
    ): Pair<UnenrolOutcome, UnenrolRollback?> =
        graph.awaitCatalogue().voices.unenrolWithRollback(id, variantId, speakerId)

    override suspend fun restoreUnenrol(rollback: UnenrolRollback): Boolean =
        graph.awaitCatalogue().voices.restoreUnenrol(rollback)

    override suspend fun setMatch(id: String, variantId: String, speakerId: String, match: Match?): Boolean =
        graph.awaitCatalogue().voices.setMatch(id, variantId, speakerId, match)

    override suspend fun renameVoice(voiceId: String, name: String): VoiceEdit =
        graph.awaitCatalogue().voices.rename(voiceId, name)

    override fun draft(id: String): DraftNaming = object : DraftNaming {
        private val actions = graph.processing.draft(id)

        override suspend fun confirm(speakerId: String, voiceId: String, name: String, score: Float) =
            actions.confirm(speakerId, voiceId, name, score) is DraftOutcome.Changed

        override suspend fun reject(speakerId: String, voiceId: String, voiceName: String?) =
            actions.reject(speakerId, voiceId, voiceName) is DraftOutcome.Changed

        override suspend fun save(enqueuedAt: Long, generation: String, edits: List<NamingEffect.DraftName>) =
            actions.save(enqueuedAt, generation) { names, voicesGeneration ->
                edits.fold(names) { current, edit -> edit.applyTo(current, voicesGeneration) }
            } is DraftOutcome.Changed

        override suspend fun merge(source: String, target: String, targetLabel: String?) =
            actions.merge(source, target, targetLabel) is DraftOutcome.Changed
    }

    // Exports. -----------------------------------------------------------------------------------------------------

    override suspend fun exportCopy(
        id: String,
        dest: String,
        expectedAudioKind: AudioKind?,
        expectedAudioFile: String?,
    ): ExportOutcome = graph.awaitCatalogue().documents.exportCopy(
        id,
        dest.toUri(),
        expectedAudioKind,
        expectedAudioFile,
    )

    override suspend fun exportTranscript(id: String, request: TranscriptExport, dest: String): ExportOutcome =
        graph.awaitCatalogue().documents.exportTranscript(id, request, dest.toUri())

    override suspend fun displayName(dest: String): String? = withContext(graph.dispatchers.io) {
        runCatching { ImportSource.of(app.contentResolver).describe(dest.toUri()).displayName }.getOrNull()
    }

    override suspend fun shareTarget(name: String): ShareTarget? = withContext(graph.dispatchers.io) {
        try {
            val file = ShareFiles(File(app.cacheDir, ShareFiles.FOLDER)).target(name)
            val shared = FileProvider.getUriForFile(app, "${app.packageName}.share", file)
            ShareTarget(Uri.fromFile(file).toString(), shared.toString())
        } catch (error: IllegalStateException) {
            Log.w("ZirmetoNote", "No share file for $name", error)
            null
        }
    }

    // Text. --------------------------------------------------------------------------------------------------------

    private fun localized(): Context = app.inAppLanguage()

    private fun format(context: Context): FormatSettings = FormatSettings(
        locale = context.resources.configuration.locales[0],
        is24Hour = android.text.format.DateFormat.is24HourFormat(app),
        zone = ZoneId.systemDefault(),
    )

    override fun placeholderLabel(number: Int): String = InstalledEngines.speakerLabel(app, number)

    override fun exportSubtitle(
        recordedAt: io.codemyriad.zirmeto.core.format.MeetingTime?,
        durationMs: Long,
        speakers: Int,
    ): String {
        val context = localized()
        val res = context.resources
        val format = format(context)
        val at = recordedAt?.instant?.atZone(format.zone)
        val parts = listOfNotNull(
            recordedAt?.label ?: at?.let { Dates.longDateTime(res, it.toLocalDate(), it.toLocalTime(), format) },
            Durations.clock(durationMs),
            Counts.speakers(res, speakers, format).takeIf { speakers >= 2 },
        )
        return parts.joinToString(SEPARATOR)
    }

    override fun exportEmptyText(placeholder: Boolean): String = localized().getString(
        if (placeholder) io.codemyriad.zirmeto.ui.R.string.ui_banner_plain_audio_body else R.string.export_no_words,
    )

    override fun markdownOptions(recordedAt: io.codemyriad.zirmeto.core.format.MeetingTime?, durationMs: Long): MarkdownOptions {
        val numericLocale = android.content.res.Resources.getSystem().configuration.locales[0]
        val clockPreference = android.provider.Settings.System.getString(
            app.contentResolver,
            android.provider.Settings.System.TIME_12_24,
        )
        val settings = FormatSettings(
            numericLocale,
            NoteMarkdown.is24Hour(numericLocale, clockPreference),
            ZoneId.systemDefault(),
        )
        return NoteMarkdown.options(localized().resources, settings, recordedAt, durationMs)
    }

    override fun failureText(code: String): String? {
        val res = Failure.entries.firstOrNull { it.name == code }?.stringRes ?: when (code) {
            JobFailure.DocumentRefused(DocumentState.UNVERIFIED).code -> R.string.error_document_unverified
            JobFailure.DocumentRefused(DocumentState.UNKNOWN_FORMAT).code -> R.string.error_document_unknown_format
            else -> return null
        }
        return localized().getString(res)
    }

    // Notices. -----------------------------------------------------------------------------------------------------

    override suspend fun requiredFreeBytes(noteId: String): Long {
        val identity = graph.awaitCatalogue().jobs.job(noteId)?.speechIdentity
        val model = identity?.let(SpeechModel::identity) ?: graph.speech.selected()
        return graph.downloadPlan(model).requiredFreeBytes
    }

    override suspend fun shouldAskNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val granted = ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        return !granted && !graph.settings.notificationsAsked.first()
    }

    override suspend fun markNotificationsAsked() = graph.settings.markNotificationsAsked()

    override fun refreshNotices() = graph.notices.refreshNotifications()

    override fun dismissParakeetSuggestion() = graph.notices.dismiss(BannerKind.PARAKEET_RECOMMENDED)

    override fun snackbarTimeoutMs(): Long = library.snackbarTimeoutMs()

    // Active recording controls on the unified Meeting screen (D130). ---------------------------------------------

    override val recordingLevels: Flow<WaveformLevels> = flow { emitAll(graph.recording.levels) }
    override val liveTranscript: Flow<RecordingLiveTranscript?> get() = graph.recordingLiveBoard.state
    override val recordingTitleSaveFailed: StateFlow<TitleSaveFailure?> get() = graph.recording.titleSaveFailed
    override val recordingFailedFinalizations: StateFlow<Map<String, RecordingOutcome.SaveFailed>>
        get() = graph.recording.failedFinalizations

    override fun setRecordingTitle(noteId: String, title: String): Boolean =
        graph.recording.setTitle(title, expectedNoteId = noteId)

    override fun retryRecordingTitle(noteId: String) = graph.recording.retryFailedTitle(noteId)

    override suspend fun retryRecordingFinalize(noteId: String): AfterFinish? = graph.recording.retryFinalize(noteId)

    override fun dismissRecordingTitleFailed(noteId: String) = graph.recording.dismissTitleSaveFailed(noteId)

    override fun pauseRecording() = graph.recording.pause()

    override fun resumeRecording() = graph.recording.resume()

    override fun finishRecording(title: String?) = graph.recording.finish(title)

    override fun markRecordingMoment() = graph.recording.markMoment()

    override fun dismissRecordingEnded() = graph.recording.dismissEnded()

    override suspend fun modelsMissingForRecording(): Boolean = withContext(graph.dispatchers.io) {
        !graph.transcriptionConsented()
    }

    private companion object {
        const val SEPARATOR = " · "

        const val RESUMED_FROM = "x-resumedFromMs"
        const val IDENTIFICATION = "x-speakerIdentification"
    }
}
