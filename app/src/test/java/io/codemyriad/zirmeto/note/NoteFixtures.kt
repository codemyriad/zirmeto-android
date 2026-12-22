package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.MeetingTime
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.data.checkpoint.DraftNamesState
import io.codemyriad.zirmeto.data.checkpoint.DraftTranscript
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.data.notes.EditOutcome
import io.codemyriad.zirmeto.data.notes.ExportOutcome
import io.codemyriad.zirmeto.data.notes.RefreshOutcome
import io.codemyriad.zirmeto.data.notes.RenameOutcome
import io.codemyriad.zirmeto.data.notes.TranscriptExport
import io.codemyriad.zirmeto.data.voices.SavedVoice
import io.codemyriad.zirmeto.data.voices.SavedVoices
import io.codemyriad.zirmeto.data.voices.UnenrolOutcome
import io.codemyriad.zirmeto.data.voices.UnenrolRollback
import io.codemyriad.zirmeto.data.voices.VoiceBinding
import io.codemyriad.zirmeto.data.voices.VoiceEdit
import io.codemyriad.zirmeto.data.voices.resolveMoves
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.library.daysAgo
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.playback.PlaybackState
import io.codemyriad.zirmeto.processing.NoteJobState
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.recording.RecordingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

internal const val NOTE = "11111111-2222-4333-8444-555555555555"

/** A document note "Weekly sync" with one variant, three speakers (Speaker 2 a placeholder) and six words. */
internal fun documentNote(
    state: DocumentState = DocumentState.OK,
    job: JobEntity? = null,
    audioKind: AudioKind = AudioKind.DOCUMENT,
    variants: Int = 1,
) = NoteDetails(
    note = NoteEntity(
        id = NOTE,
        title = "Weekly sync",
        createdAt = daysAgo(0),
        recordedAt = java.time.Instant.ofEpochMilli(daysAgo(0)).toString(),
        addedAt = daysAgo(0),
        origin = Origin.RECORDED,
        audioFile = if (audioKind == AudioKind.DOCUMENT) "document.opus" else "capture.opus",
        audioKind = audioKind,
        durationMs = 4_000,
        documentState = if (audioKind == AudioKind.DOCUMENT) state else null,
        documentSignature = "1:2:abc",
        selectedVariant = if (audioKind == AudioKind.DOCUMENT) "v1" else null,
        positionMs = 0,
        updatedAt = 1,
    ),
    variants = if (audioKind == AudioKind.DOCUMENT) {
        (0 until variants).map { i ->
            VariantEntity(
                noteId = NOTE,
                variantId = "v${i + 1}",
                ordinal = i,
                isDefault = i == 0,
                createdAtUtc = "2026-10-08T07:00:00Z",
                wordCount = WORDS.size,
                speakerCount = 3,
                speakersToldApart = true,
                inferenceMs = 400,
            )
        }
    } else {
        emptyList()
    },
    speakers = if (audioKind == AudioKind.DOCUMENT) SPEAKERS else emptyList(),
    job = job,
)

internal val SPEAKERS = listOf(
    SpeakerEntity(NOTE, "v1", "a", 0, "Giulia", isPlaceholder = false, speakingMs = 1_000, wordCount = 3),
    SpeakerEntity(NOTE, "v1", "b", 1, "Speaker 2", isPlaceholder = true, placeholderNumber = 2, speakingMs = 400, wordCount = 1),
    SpeakerEntity(
        NOTE, "v1", "c", 2, "Paolo", isPlaceholder = false, speakingMs = 6_000, wordCount = 2,
        sampleStartMs = 2_000, sampleEndMs = 3_000,
    ),
)

internal val WORDS = listOf(
    WordEntity(NOTE, "v1", 0, 0, 400, "a", "Hello"),
    WordEntity(NOTE, "v1", 1, 500, 900, "a", "café"),
    WordEntity(NOTE, "v1", 2, 1_000, 1_400, "b", "Morning"),
    WordEntity(NOTE, "v1", 3, 2_000, 2_300, "c", "Here,"),
    WordEntity(NOTE, "v1", 4, 2_400, 2_900, "c", "cafe"),
    WordEntity(NOTE, "v1", 5, 3_000, 3_900, "a", "good."),
)

internal fun job(state: JobState, kind: JobKind = JobKind.TRANSCRIBE, doneMs: Long = 0, failure: String? = null) =
    JobEntity(
        NOTE,
        seq = 1,
        kind = kind,
        state = state,
        doneMs = doneMs,
        totalMs = 4_000,
        failure = failure,
        enqueuedAt = 1,
        updatedAt = 1,
    )

internal fun voice(id: String, name: String) = Voice(
    id = id,
    name = name,
    model = ModelCatalog.voiceprintModel.sha256,
    mean = FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[0] = 1f },
    count = 1,
    seconds = 30.0,
    createdAt = 0,
    updatedAt = 0,
)

/** A [NotePorts] over flows the test sets; it records every action. */
@Suppress("TooManyFunctions") // one fake per port function
internal open class FakeNotePorts : NotePorts {
    val details = MutableStateFlow<NoteDetails?>(documentNote())
    val wordRows = MutableStateFlow(WORDS)
    val printRows = MutableStateFlow<Map<String, SpeakerPrint>>(
        mapOf("b" to SpeakerPrint(FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[0] = 1f }, 8.0, null)),
    )
    val saved = MutableStateFlow(SavedVoices(listOf(SavedVoice(voice("anna", "Anna Ricci"), 1, false)), null))
    override val voiceModelReady = MutableStateFlow(true)
    override val rememberVoices = MutableStateFlow(true)

    /** Asked by default, so that the voices question stays out of the tests that are not about it. */
    override val voicesQuestionAsked = MutableStateFlow(true)

    var beforeVoicesAnswer: suspend () -> Unit = {}

    override suspend fun answerVoicesQuestion(remember: Boolean?) {
        calls += "answerVoicesQuestion:$remember"
        beforeVoicesAnswer()
        voicesQuestionAsked.value = true
        if (remember != null) rememberVoices.value = remember
    }

    override val processing = MutableStateFlow(ProcessingState(loading = false))
    override val recording: MutableStateFlow<RecordingState> = MutableStateFlow(RecordingState.Idle)
    override val notices = MutableStateFlow(NoticeFacts())
    override val playback = MutableStateFlow(PlaybackState())
    val names = MutableStateFlow(CheckpointNames(emptyMap(), emptyMap()))
    var draft: DraftTranscript? = null
    var beforeDraftSave: suspend () -> Boolean = { true }

    val calls = mutableListOf<String>()
    val voiceOps = mutableListOf<String>()
    val restoredRollbacks = mutableListOf<UnenrolRollback>()
    var nextUnenrolRollback: UnenrolRollback? = null

    /** When set, openPlayer waits for it (a long file that prepares). */
    var openGate: CompletableDeferred<Unit>? = null
    val relabels = mutableListOf<Map<String, String>>()
    val backgrounds = mutableListOf<Map<String, Boolean>>()
    val exports = mutableListOf<TranscriptExport>()
    val undo = mutableListOf<TrashedNote>()
    var transcribeOutcome: TranscribeOutcome = TranscribeOutcome.Queued(changed = true)
    var askNotifications = false

    /** Sets the job row of the note and its coordinator state. */
    fun setJob(job: JobEntity?, ahead: Int = 0, phase: JobPhase? = null) {
        details.value = details.value?.copy(job = job)
        processing.value = ProcessingState(
            loading = false,
            notes = if (job == null) emptyMap() else mapOf(NOTE to NoteJobState(job, ahead, phase)),
        )
    }

    var documentBytesValue: Long? = null
    var readDocumentBytes: (suspend (String) -> Long?)? = null

    override suspend fun documentBytes(id: String): Long? =
        readDocumentBytes?.invoke(id)
            ?: if (details.value?.note?.audioKind == AudioKind.DOCUMENT) documentBytesValue else null

    override fun note(id: String): Flow<NoteDetails?> = details

    var onRefresh: () -> Unit = {}

    override suspend fun refreshIfStale(id: String): RefreshOutcome {
        calls += "refreshIfStale"
        onRefresh()
        return RefreshOutcome.Fresh
    }

    override suspend fun words(id: String, variantId: String, from: Int, limit: Int): List<WordEntity> {
        calls += "words:$from"
        return wordRows.value.drop(from).take(limit)
    }

    override suspend fun prints(id: String, variantId: String): Map<String, SpeakerPrint> = printRows.value

    override fun people(): Flow<SavedVoices> = saved

    val workGeneration = MutableStateFlow("first")

    override fun draftNames(id: String): Flow<DraftNamesState> = combine(names, workGeneration, ::DraftNamesState)

    override suspend fun loadDraft(id: String): DraftTranscript? = draft

    override suspend fun documentFacts(id: String, variantId: String?): DocumentFacts {
        calls += "documentFacts"
        return DocumentFacts(fileBytes = 1_234, model = "Parakeet")
    }

    override suspend fun openPlayer(id: String, audioFile: String, positionMs: Long): Boolean {
        calls += "openPlayer:$audioFile"
        openGate?.await()
        playback.value = PlaybackState(noteId = id, durationMs = 4_000, positionMs = positionMs)
        return true
    }

    override suspend fun reloadPlayer(id: String, audioFile: String): Boolean {
        calls += "reloadPlayer"
        return true
    }

    override fun togglePlay() {
        calls += "toggle"
    }

    override fun play() {
        calls += "play"
    }

    override fun seekTo(positionMs: Long) {
        calls += "seek:$positionMs"
        playback.value = playback.value.copy(positionMs = positionMs)
    }

    override fun skip(deltaMs: Long) {
        calls += "skip:$deltaMs"
    }

    override fun setSpeed(speed: Float) {
        calls += "speed:$speed"
        playback.value = playback.value.copy(speed = speed)
    }

    override fun playRange(id: String, startMs: Long, endMs: Long): Boolean {
        calls += "playRange:$startMs-$endMs"
        playback.value = playback.value.copy(playing = true, sample = true)
        return true
    }

    override fun stopSample() {
        calls += "stopSample"
        if (playback.value.sample) {
            playback.value = playback.value.copy(playing = false, sample = false)
        }
    }

    override fun leavePlayer(id: String) {
        calls += "leavePlayer"
    }

    var newVersionOf: NoteDetails? = null

    override suspend fun transcribe(id: String, kind: JobKind, newVersionOf: NoteDetails?): TranscribeOutcome {
        this.newVersionOf = newVersionOf
        calls += "transcribe:$kind"
        return transcribeOutcome
    }

    override suspend fun startOver(id: String): TranscribeOutcome {
        calls += "startOver"
        return transcribeOutcome
    }

    override fun stop(id: String) {
        calls += "stop"
    }

    override suspend fun dequeue(id: String) {
        calls += "dequeue"
    }

    override suspend fun clearFailed(id: String) {
        calls += "clearFailed"
    }

    override suspend fun continueQueue() {
        calls += "continue"
    }

    override fun cancelDownload() {
        calls += "cancelDownload"
    }

    override suspend fun moveToTrash(id: String): Boolean {
        calls += "moveToTrash"
        details.value = details.value?.let { it.copy(note = it.note.copy(trashedAt = 5)) }
        return true
    }

    override fun offerUndo(note: TrashedNote) {
        undo += note
    }

    override suspend fun rename(id: String, title: String): RenameOutcome {
        calls += "rename:$title"
        return RenameOutcome.Renamed
    }

    override suspend fun setStarred(id: String, starred: Boolean) {
        calls += "starred:$starred"
    }

    override suspend fun setStartedAt(id: String, startedAt: String): Boolean {
        calls += "startedAt:$startedAt"
        return true
    }

    override suspend fun selectVariant(id: String, variantId: String): Boolean {
        calls += "select:$variantId"
        return true
    }

    override suspend fun acknowledgeTrust(id: String) {
        calls += "acknowledge"
    }

    override suspend fun relabel(id: String, labels: Map<String, String>, background: Map<String, Boolean>): EditOutcome {
        if (labels.isNotEmpty() || background.isEmpty()) relabels += labels
        if (background.isNotEmpty()) backgrounds += background
        return if (details.value?.job != null) EditOutcome.JobPending else EditOutcome.Done()
    }

    override suspend fun mergeSpeakers(id: String, variantId: String, source: String, target: String): EditOutcome {
        calls += "merge:$source>$target"
        return EditOutcome.Done("v2")
    }

    override suspend fun copyPrints(id: String, fromVariant: String, toVariant: String, without: String?): Boolean {
        calls += "copyPrints:$fromVariant>$toVariant-$without"
        return true
    }

    override suspend fun enrol(id: String, variantId: String, speakerId: String, voiceId: String?, name: String): Voice? {
        calls += "enrol:$speakerId:$voiceId:$name"
        voiceOps += "enrol:$variantId:$speakerId:$voiceId:$name"
        return voice(voiceId ?: "new", name)
    }

    override suspend fun unenrol(id: String, variantId: String, speakerId: String): UnenrolOutcome {
        calls += "unenrol:$speakerId"
        voiceOps += "unenrol:$variantId:$speakerId"
        return UnenrolOutcome.Unenrolled
    }

    override suspend fun unenrolWithRollback(
        id: String,
        variantId: String,
        speakerId: String,
    ): Pair<UnenrolOutcome, UnenrolRollback?> {
        calls += "unenrol:$speakerId"
        voiceOps += "unenrolWithRollback:$variantId:$speakerId"
        val rollback = nextUnenrolRollback
        return (if (rollback?.forgotten == true) UnenrolOutcome.Forgotten else UnenrolOutcome.Unenrolled) to rollback
    }

    override suspend fun restoreUnenrol(rollback: UnenrolRollback): Boolean {
        voiceOps += "restoreUnenrol:${rollback.variantId}:${rollback.speakerId}:${rollback.voice?.id}"
        restoredRollbacks += rollback
        return true
    }

    override suspend fun moveEnrolments(id: String, variantId: String, bindings: List<VoiceBinding>): List<VoiceBinding>? {
        voiceOps += "moveEnrolments:$variantId"
        val people = saved.value
        val moved = if (people.readOnly) {
            null
        } else {
            bindings.resolveMoves(printRows.value, people.voices.map { it.voice }, now = 1L)
        }
        if (moved == null) return null
        printRows.value = moved.prints
        saved.value = people.copy(voices = people.voices.zip(moved.voices) { old, voice -> old.copy(voice = voice) })
        return moved.bindings
    }

    override suspend fun setMatch(id: String, variantId: String, speakerId: String, match: Match?): Boolean {
        calls += "setMatch:$speakerId:${match?.state}"
        voiceOps += "setMatch:$variantId:$speakerId:${match?.state}"
        return true
    }

    override suspend fun renameVoice(voiceId: String, name: String): VoiceEdit {
        calls += "renameVoice:$voiceId:$name"
        return VoiceEdit.Done
    }

    override fun draft(id: String): DraftNaming = object : DraftNaming {
        override suspend fun confirm(speakerId: String, voiceId: String, name: String, score: Float): Boolean {
            calls += "draft.confirm:$speakerId:$voiceId"
            return true
        }

        override suspend fun reject(speakerId: String, voiceId: String, voiceName: String?): Boolean {
            calls += "draft.reject:$speakerId:$voiceId"
            return true
        }

        override suspend fun save(enqueuedAt: Long, generation: String, edits: List<NamingEffect.DraftName>): Boolean {
            calls += "draft.save:$enqueuedAt"
            if (!beforeDraftSave() || generation != workGeneration.value) return false
            names.value = edits.fold(names.value) { current, edit -> edit.applyTo(current, 1) }
            return true
        }

        override suspend fun merge(source: String, target: String, targetLabel: String?): Boolean {
            calls += "draft.merge:$source>$target"
            return true
        }
    }

    var beforeExportCopy: (() -> Unit)? = null

    override suspend fun exportCopy(
        id: String,
        dest: String,
        expectedAudioKind: AudioKind?,
        expectedAudioFile: String?,
    ): ExportOutcome {
        beforeExportCopy?.invoke()
        val current = details.value?.note
        val kindMismatch = current != null && expectedAudioKind != null && current.audioKind != expectedAudioKind
        val fileMismatch = current != null && expectedAudioFile != null && current.audioFile != expectedAudioFile
        if (kindMismatch || fileMismatch) {
            calls += "exportCopy:changed:$dest"
            return ExportOutcome.VersionChanged
        }
        calls += "exportCopy:$dest"
        return ExportOutcome.Saved(10)
    }

    override suspend fun exportTranscript(id: String, request: TranscriptExport, dest: String): ExportOutcome {
        exports += request
        return ExportOutcome.Saved(10)
    }

    override suspend fun displayName(dest: String): String? = "Weekly sync (1).txt"

    /** The next share file; null makes it fail. Each one is `file:///share/<n>/<name>`. */
    var shareRoot: String? = "file:///share"

    override suspend fun shareTarget(name: String): ShareTarget? = shareRoot?.let { root ->
        val n = calls.count { it.startsWith("shareTarget") }
        calls += "shareTarget:$name"
        ShareTarget("$root/$n/$name", "content://io.codemyriad.zirmeto.share/share/$n/$name")
    }

    override fun placeholderLabel(number: Int): String = "Speaker $number"

    override fun exportSubtitle(recordedAt: MeetingTime?, durationMs: Long, speakers: Int): String = "8 Oct 2026 · $speakers"

    override fun exportEmptyText(placeholder: Boolean): String = if (placeholder) "No transcript yet" else "No words"

    var markdownTime: MeetingTime? = null

    override fun markdownOptions(recordedAt: MeetingTime?, durationMs: Long): io.codemyriad.zirmeto.core.export.MarkdownOptions {
        markdownTime = recordedAt
        return io.codemyriad.zirmeto.core.export.MarkdownOptions(
            "Thursday 8 October 2026, 15:10",
            io.codemyriad.zirmeto.core.export.MarkdownCopy(
                "Speakers: {names}",
                "Transcript",
                "Notes",
                "(over {names})",
            ) {
                it.joinToString(" and ")
            },
        )
    }

    override fun failureText(code: String): String? = "failed: $code"

    override suspend fun requiredFreeBytes(noteId: String): Long = 900

    override suspend fun shouldAskNotifications(): Boolean = askNotifications

    override suspend fun markNotificationsAsked() {
        askNotifications = false
        calls += "markAsked"
    }

    override fun refreshNotices() {
        calls += "refreshNotices"
    }

    override fun dismissParakeetSuggestion() {
        calls += "dismissParakeetSuggestion"
    }

    override fun snackbarTimeoutMs(): Long = 12_000
}
