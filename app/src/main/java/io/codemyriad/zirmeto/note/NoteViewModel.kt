package io.codemyriad.zirmeto.note

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SampleWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.SpeakerStats
import io.codemyriad.zirmeto.data.checkpoint.DraftNamesState
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.data.notes.EditOutcome
import io.codemyriad.zirmeto.data.notes.ExportOutcome
import io.codemyriad.zirmeto.data.notes.recordingTime
import io.codemyriad.zirmeto.data.voices.SavedVoices
import io.codemyriad.zirmeto.data.voices.VoiceEdit
import io.codemyriad.zirmeto.engine.job.DraftState
import io.codemyriad.zirmeto.engine.job.JobFailure
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.library.LibraryMapping
import io.codemyriad.zirmeto.nav.ModelDownloadKey
import io.codemyriad.zirmeto.nav.NoteKey
import io.codemyriad.zirmeto.nav.NoteStart
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.notices.Notices
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.playback.PlaybackSpeeds
import io.codemyriad.zirmeto.playback.PlaybackState
import io.codemyriad.zirmeto.processing.NoteJobState
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.recording.AfterFinish
import io.codemyriad.zirmeto.recording.RecordingLiveTranscript
import io.codemyriad.zirmeto.recording.RecordingOutcome
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerArgs
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.SnackbarKind
import io.codemyriad.zirmeto.ui.components.SnackbarSpec
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.SuggestionUi
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.note.DocumentKindUi
import io.codemyriad.zirmeto.ui.note.ExportKind
import io.codemyriad.zirmeto.ui.note.InfoUi
import io.codemyriad.zirmeto.ui.note.MarkedMomentUi
import io.codemyriad.zirmeto.ui.note.MergeEvent
import io.codemyriad.zirmeto.ui.note.MergeTargetUi
import io.codemyriad.zirmeto.ui.note.MergeVersionsUi
import io.codemyriad.zirmeto.ui.note.NameSheetEvent
import io.codemyriad.zirmeto.ui.note.NoteAction
import io.codemyriad.zirmeto.ui.note.NoteDialog
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteSheet
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.note.PlaybackAnchor
import io.codemyriad.zirmeto.ui.note.PlaybackUi
import io.codemyriad.zirmeto.ui.note.ReadOnlyReason
import io.codemyriad.zirmeto.ui.note.RecordingBarUi
import io.codemyriad.zirmeto.ui.note.TranscriptMatch
import io.codemyriad.zirmeto.ui.note.TranscriptSearchUi
import io.codemyriad.zirmeto.ui.note.TrustUi
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Instant

/** What the Note route does for the ViewModel: navigation, the system pickers and the permission request. */
sealed interface NoteEffect {
    /** Back: pop the Note screen. */
    data object Close : NoteEffect

    /** After Move to trash: back to the Library, which shows the Undo snackbar. */
    data object CloseToLibrary : NoteEffect

    data class OpenModelDownload(val key: ModelDownloadKey) : NoteEffect

    /** Settings, from the Name sheet's "Turn it on in Settings" link. */
    data object OpenSettings : NoteEffect

    /** "Save a copy": `ACTION_CREATE_DOCUMENT` with [mime] and the suggested [name]; the Uri goes to `onExportTarget`. */
    data class CreateFile(val mime: String, val name: String) : NoteEffect

    /**
     * Share: `ACTION_SEND` of the written [uri] (a `content://` Uri of the app's FileProvider, readable by the receiver)
     * with its [mime] type, file [name] and the note's [title] as the subject, through the system chooser.
     */
    data class Share(val uri: String, val mime: String, val name: String, val title: String) : NoteEffect

    /** POST_NOTIFICATIONS, once, before the first Transcribe (API 33+). A denial blocks nothing. */
    data object RequestNotifications : NoteEffect

    data object OpenNotificationSettings : NoteEffect
}

/**
 * The Note screen (boards 02 and 03, features.md sections 3, 4 and 6; ui.md section 7). One [state] built from the
 * catalogue row of the note (`NoteRepository.note`), the Room word cache of the selected variant, the voice files,
 * the coordinator (mode, progress card, draft) and the player.
 *
 * FAST NOTE OPENING: the screen renders from the cache rows (title, chips, speakers, words); `refreshIfStale` runs in
 * the background when the screen opens and re-derives the rows only when the document's signature changed. The first
 * page of words loads before the rest, and turns, search and the word index are built on [compute], never on the main
 * thread. The position ticks of the player only search the word index.
 *
 * While a job row exists for a document note, relabel, merge and Versions are refused with
 * [NoteDialog.ReadOnly] (architecture 3.1); draft naming goes to `coordinator.draft` while naming is open.
 */
@OptIn(ExperimentalCoroutinesApi::class)
// One handler per Note event of ui.md section 7; the handlers start with guard clauses for a row that is gone.
@Suppress("TooManyFunctions", "LargeClass", "ReturnCount")
class NoteViewModel(
    private val saved: SavedStateHandle,
    key: NoteKey,
    private val ports: NotePorts,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    /** The process's last full word lists: a later open of a note skips the word cache (`AppGraph.recentWords`). */
    private val recentWords: RecentWords = RecentWords(),
) : ViewModel() {
    val noteId: String = key.noteId

    private val effectChannel = Channel<NoteEffect>(Channel.BUFFERED)

    /** One-shot navigation, picker and permission requests; the route collects them. */
    val effects: Flow<NoteEffect> = effectChannel.receiveAsFlow()

    private val local = MutableStateFlow(
        Local(search = searchAtOpen(key.query), sheet = savedSheet(), dialog = savedDialog()),
    )
    private val printsVersion = MutableStateFlow(0)
    private val firstTurnsShown = CompletableDeferred<Unit>()
    private val visible = MutableStateFlow(false)
    private var snackbarCount = 0L

    /** What Undo on the speakers' snackbar puts back (D112 / L-86); null once that snackbar is gone. */
    private var pendingUndo: SpeakerUndo? = null
    private var closing = false

    @Volatile private var lastLoadedWords: LoadedWords? = null

    // Sources. -------------------------------------------------------------------------------------------------------

    /** null until the first row arrives; then the row ([Loaded.details] null when the note is gone). */
    private val details: StateFlow<Loaded?> = ports.note(noteId)
        .map { Loaded(it) }
        .catch { error ->
            Log.e(TAG, "The note cannot be read", error)
            emit(Loaded(null))
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val job: Flow<NoteJobState?> = ports.processing.map { it.notes[noteId] }.distinctUntilChanged()

    private val people: StateFlow<SavedVoices> = ports.people()
        .catch { error ->
            Log.w(TAG, "Saved voices cannot be read", error)
            emit(SavedVoices(emptyList(), null))
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), SavedVoices(emptyList(), null))

    /** The sealed transcript of the selected variant, from the word cache: the first page first, then all. */
    private val sealedWords: Flow<LoadedWords?> = details
        .map { loaded -> loaded?.details?.let(::wordsKey) }
        .distinctUntilChanged()
        .flatMapLatest { key ->
            if (key == null) {
                flowOf(null)
            } else {
                flow {
                    val recent = RecentWords.Key(noteId, key.variantId, key.signature, key.words)
                    val known = recentWords.get(recent)
                    val keepFull = lastLoadedWords?.let {
                        it.key.variantId == key.variantId && it.key.words == key.words && it.words.size > FIRST_PAGE
                    } == true
                    if (keepFull) {
                        val all = known ?: ports.words(noteId, key.variantId).map(::word)
                        LoadedWords(key, all).also {
                            lastLoadedWords = it
                            emit(it)
                        }
                        recentWords.put(recent, all)
                    } else {
                        val first = known?.take(FIRST_PAGE)
                            ?: ports.words(noteId, key.variantId, 0, FIRST_PAGE).map(::word)
                        LoadedWords(key, first).also {
                            lastLoadedWords = it
                            emit(it)
                        }
                        if (first.size == FIRST_PAGE) {
                            // The first screen of turns is built from the first page only, so its time does not grow
                            // with the length of the note; the rest follows once it is on the screen.
                            awaitFirstTurns()
                            val all = known ?: ports.words(noteId, key.variantId).map(::word)
                            LoadedWords(key, all).also {
                                lastLoadedWords = it
                                emit(it)
                            }
                            recentWords.put(recent, all)
                        } else {
                            recentWords.put(recent, first)
                        }
                    }
                }.catch { error ->
                    Log.w(TAG, "The transcript cannot be read", error)
                    emit(LoadedWords(key, emptyList()))
                }
            }
        }

    /** The voiceprints and matches of the selected variant; again after every voice edit. */
    private val prints: Flow<LoadedPrints> = combine(
        details.map { loaded -> loaded?.details?.let { NoteMapping.selected(it)?.variantId } }.distinctUntilChanged(),
        printsVersion,
    ) { variant, _ -> variant }
        .mapLatest { variant -> LoadedPrints(variant, readPrints(variant)) }
        .onStart { emit(LoadedPrints(null, emptyMap())) }

    private suspend fun readPrints(variant: String?): Map<String, SpeakerPrint> = try {
        if (variant == null) emptyMap() else ports.prints(noteId, variant)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
        Log.w(TAG, "Voiceprints cannot be read", error)
        emptyMap()
    }

    private val sealedTranscript: Flow<SealedShown?> = combine(
        sealedWords,
        details.map { loaded ->
            val detail = loaded?.details
            detail?.speakers.orEmpty() to (detail?.let(NoteMapping::selected)?.wordEndsBoundedByAudio == true)
        }.distinctUntilChanged(),
        prints,
        people,
    ) { words, speakersAndTiming, loadedPrints, people ->
        val (speakers, bounded) = speakersAndTiming
        words?.let { loaded ->
            val shown = speakers.filter { it.variantId == loaded.key.variantId }
            val matchingPrints = if (loadedPrints.variantId == loaded.key.variantId) loadedPrints.prints else emptyMap()
            val transcript = NoteTranscripts.sealed(
                loaded.words,
                shown,
                matchingPrints,
                people.voices.map { it.voice },
                ports::placeholderLabel,
                bounded,
            )
            SealedShown(loaded.key, transcript, matchingPrints)
        }
    }.flowOn(compute)

    /** The draft of a running job (its tracker) or of a paused or failed one (the checkpoint and `names.json`). */
    private val draftTranscript: Flow<DraftShown?> = job
        .map { draftSource(it) }
        .distinctUntilChanged()
        .flatMapLatest { source ->
            when (source) {
                DraftSource.None -> flowOf(null)
                DraftSource.Running -> runningDraft()
                is DraftSource.Saved -> savedDraft()
            }
        }
        .flowOn(compute)

    private val ownRecording: Flow<Boolean> = ports.recording
        .map { activeNoteId(it) == noteId }
        .distinctUntilChanged()

    private val recordingLive: Flow<NoteTranscript?> = combine(
        ports.recording.map(::recordingLiveTarget).distinctUntilChanged(),
        ports.liveTranscript,
    ) { target, live -> target to live }
        .scan(RecordingLiveFrame()) { frame, (target, live) -> nextRecordingLive(frame, target, live) }
        .map { it.transcript }
        .distinctUntilChanged()
        .flowOn(compute)

    private val recordingLevels: Flow<WaveformLevels> = ports.recording
        .map { it is RecordingState.Active && it.noteId == noteId }
        .distinctUntilChanged()
        .flatMapLatest { active -> if (active) ports.recordingLevels else flowOf(WaveformLevels.Empty) }
        .onStart { emit(WaveformLevels.Empty) }

    private val draftsAndRecording: Flow<Pair<DraftShown?, RecordingCore>> = combine(
        draftTranscript,
        ownRecording,
        recordingLive,
        details,
        local.map { it.awaitingTranscription }.distinctUntilChanged(),
    ) { draft, recording, liveTranscript, loaded, awaiting ->
        ProvisionalInput(draft, recording, liveTranscript, loaded?.details, awaiting)
    }
        .scan(ProvisionalState()) { prev, input -> nextProvisional(prev, input) }
        .map { it.draft to RecordingCore(it.ownRecording, it.provisional) }

    private val core: StateFlow<Core?> =
        combine(details, job, sealedTranscript, draftsAndRecording, people) {
                loaded, job, sealed, (draft, recording), people ->
            Core(loaded, job, sealed, draft, people, recording)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    private val matches: Flow<ImmutableList<TranscriptMatch>> = combine(
        core.map { it?.shown()?.turns.orEmpty() }.distinctUntilChanged(),
        local.map { it.search }.distinctUntilChanged(),
    ) { turns, query -> turns to query }
        .mapLatest { (turns, query) ->
            if (query.isNullOrBlank()) persistentListOf() else TranscriptSearch.matches(turns, query)
        }
        .flowOn(compute)
        .onStart { emit(persistentListOf()) }

    private val live: Flow<Live> = combine(
        ports.playback,
        ports.notices,
        ports.recording,
        ports.voiceModelReady.onStart { emit(false) },
        recordingLevels,
    ) { playback, facts, recording, voices, levels -> Live(playback, facts, recording, voices, levels) }

    private val requiredFreeBytes: Flow<Long> = details
        .map { loaded -> loaded?.details?.job?.failure?.takeIf { JobFailure.downloadError(it) != null } }
        .distinctUntilChanged()
        .mapLatest { failure ->
            if (failure == null) 0L else runCatching { ports.requiredFreeBytes(noteId) }.getOrDefault(0L)
        }
        .onStart { emit(0L) }

    val state: StateFlow<NoteUiState> = combine(core, matches, live, local, requiredFreeBytes, ::build)
        .flowOn(compute)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), loading())

    init {
        launch { ports.refreshIfStale(noteId) }
        launch { closeWhenGone() }
        launch { followRecordingEnded() }
        launch { followRecordingTitleFailure() }
        launch { followRecordingFailedFinalization() }
        launch {
            combine(
                details,
                local.map { it.awaitingTranscription }.distinctUntilChanged(),
            ) { loaded, awaiting ->
                val detail = loaded?.details
                val ready = detail?.job != null || detail?.note?.audioKind == AudioKind.DOCUMENT
                ready to awaiting
            }.collect { (ready, awaiting) ->
                if (!ready) return@collect
                val owned = activeNoteId(ports.recording.value) == noteId
                if (awaiting || (owned && !local.value.observedHandoff)) {
                    local.update {
                        it.copy(
                            awaitingTranscription = false,
                            observedHandoff = owned || it.observedHandoff,
                        )
                    }
                }
            }
        }
        launch { followPlayer() }
        launch { announcePlayerFailures() }
        saved.get<String>(KEY_NAME_SHEET)?.let { speaker -> launch { openNaming(speaker, restoring = true) } }
        launch { loadDocumentInfo() }
        launch { saveOverlays() }
        launch { loadActionsBytes() }
        launch { askVoicesQuestion() }
        launch { followNamingModel() }
        launch { followNamingVoices() }
        key.start?.takeIf { saved.get<Boolean>(KEY_STARTED) != true }?.let { row ->
            saved[KEY_STARTED] = true
            launch { startRow(row) }
        }
    }

    // State. ---------------------------------------------------------------------------------------------------------

    /** What only this screen keeps: overlays, search, follow mode and the trust banner toggle. */
    private data class Local(
        val search: String? = null,
        val current: Int = 0,
        val following: Boolean = true,
        val trustToggled: Boolean = false,
        val dismissed: Set<String> = emptySet(),
        val sheet: SheetKind? = null,
        val naming: NamingSession? = null,
        val info: LoadedInfo? = null,
        val actionsBytes: Long? = null,
        val dialog: NoteDialog? = null,
        val snackbar: SnackbarSpec? = null,
        val busyRow: NoteAction? = null,
        val seekingMs: Long? = null,
        val voicesSaving: Boolean = false,
        val voicesError: Boolean = false,
        val recordingEnded: RecordingOutcome? = null,
        val failedFinalization: RecordingOutcome.SaveFailed? = null,
        val lastTitle: String = "",
        val awaitingTranscription: Boolean = false,
        val observedHandoff: Boolean = false,
        val lastElapsedMs: Long = 0L,
    )

    private data class RecordingCore(val ownRecording: Boolean, val transcript: NoteTranscript?)

    private data class ProvisionalInput(
        val draft: DraftShown?,
        val ownRecording: Boolean,
        val liveTranscript: NoteTranscript?,
        val details: NoteDetails?,
        val awaitingTranscription: Boolean,
    )

    private data class ProvisionalState(
        val draft: DraftShown? = null,
        val ownRecording: Boolean = false,
        val retired: Boolean = false,
        val provisional: NoteTranscript? = null,
    )

    private fun nextProvisional(prev: ProvisionalState, input: ProvisionalInput): ProvisionalState {
        if (input.ownRecording) {
            return ProvisionalState(
                draft = input.draft,
                ownRecording = true,
                retired = false,
                provisional = input.liveTranscript,
            )
        }
        val replacedByDraft = input.draft != null && input.draft.transcript.turns.isNotEmpty()
        val detail = input.details
        val finishedRow = detail != null && detail.job == null && detail.note.audioKind != AudioKind.LIVE_CAPTURE
        val handoffEnded = finishedRow && !input.awaitingTranscription
        val retired = prev.retired || replacedByDraft || handoffEnded
        return ProvisionalState(
            draft = input.draft,
            ownRecording = false,
            retired = retired,
            provisional = if (retired) null else input.liveTranscript,
        )
    }

    private data class RecordingLiveTarget(val forThisNote: Boolean, val active: Boolean)

    private data class RecordingLiveFrame(
        val words: List<Word> = emptyList(),
        val labels: Map<String, String> = emptyMap(),
        val tentativeFromMs: Long? = null,
        val transcript: NoteTranscript? = null,
    )

    private enum class SheetKind { ACTIONS, VERSIONS, INFO, NAME, VOICES }

    private data class Loaded(val details: NoteDetails?)

    private data class WordsKey(val variantId: String, val signature: String?, val words: Int) {
        companion object {
            fun of(details: NoteDetails): WordsKey? {
                if (details.note.audioKind != AudioKind.DOCUMENT) return null
                val variant = NoteMapping.selected(details) ?: return null
                return WordsKey(variant.variantId, details.note.documentSignature, variant.wordCount)
            }
        }
    }

    private data class LoadedWords(val key: WordsKey, val words: List<Word>)

    private data class LoadedPrints(val variantId: String?, val prints: Map<String, SpeakerPrint>)

    private data class InfoKey(val signature: String?, val variantId: String?) {
        constructor(details: NoteDetails) : this(
            details.note.documentSignature,
            NoteMapping.selected(details)?.variantId,
        )
    }

    private data class LoadedInfo(val key: InfoKey, val facts: DocumentFacts)

    private class SealedShown(val key: WordsKey, val transcript: NoteTranscript, val prints: Map<String, SpeakerPrint>)

    /**
     * A draft on screen: its [transcript], its [words] (merges applied, for the speaker numbers of the Name sheet),
     * the voice suggestions with their scores, whether naming is open, and the live matches by speaker.
     */
    private class DraftShown(
        val transcript: NoteTranscript,
        val words: List<Word>,
        val scores: Map<String, Float>,
        val namingOpen: Boolean,
        val names: CheckpointNames,
        val generation: String?,
    ) {
        val live: Map<String, Match> get() = names.live

        fun rememberChoice(speakerId: String): Boolean? = when {
            speakerId in names.remembered -> true
            speakerId in names.labels && speakerId !in names.automatic -> false
            else -> null
        }
    }

    private sealed interface DraftSource {
        data object None : DraftSource

        data object Running : DraftSource

        /** A paused or failed job; [updatedAt] reloads the draft when the row changes. */
        data class Saved(val updatedAt: Long) : DraftSource
    }

    private class Core(
        val loaded: Loaded?,
        val job: NoteJobState?,
        val sealed: SealedShown?,
        val draft: DraftShown?,
        val people: SavedVoices,
        val recording: RecordingCore = RecordingCore(ownRecording = false, transcript = null),
    ) {
        val ownRecording: Boolean get() = recording.ownRecording
        val recordingLive: NoteTranscript? get() = recording.transcript
        val details: NoteDetails? get() = loaded?.details
        val currentSealed: SealedShown?
            get() {
                val expected = details?.let(WordsKey::of) ?: return null
                return sealed?.takeIf {
                    it.key == expected || (it.key.variantId == expected.variantId && it.key.words == expected.words)
                }
            }
        val card get() = NoteMapping.card(job?.phase)
        val mode: NoteMode get() = details?.let { NoteMapping.mode(it, job, card) } ?: NoteMode.Loading
        val namingOpen: Boolean get() = job?.phase !is JobPhase.Stopping && (draft?.namingOpen ?: true)

        /** A transcript (sealed or draft) has loaded. */
        val shownLoaded: Boolean get() = currentSealed != null || draft != null

        fun shown(): NoteTranscript {
            if (ownRecording) return recordingLive ?: NoteTranscript.EMPTY
            val mode = mode
            return if (NoteMapping.showsDraft(mode)) {
                val processing = draft?.transcript
                if (processing != null && processing.turns.isNotEmpty()) {
                    processing
                } else {
                    recordingLive ?: processing ?: NoteTranscript.EMPTY
                }
            } else {
                currentSealed?.transcript ?: NoteTranscript.EMPTY
            }
        }
    }

    private class Live(
        val playback: PlaybackState,
        val facts: NoticeFacts,
        val recording: RecordingState,
        val voiceModelReady: Boolean,
        val recordingLevels: WaveformLevels = WaveformLevels.Empty,
    )

    private fun build(
        core: Core?,
        matches: ImmutableList<TranscriptMatch>,
        live: Live,
        ui: Local,
        freeBytes: Long,
    ): NoteUiState {
        val details = core?.details ?: return failedCaptureState(ui) ?: loading()
        val note = details.note
        val mode = modeOf(details, core, live, ui)
        val transcript = if (mode is NoteMode.Recording) core.recordingLive ?: NoteTranscript.EMPTY else core.shown()
        val draft = NoteMapping.showsDraft(mode)
        val now = Instant.now(clock)
        val playback = playbackUi(details, mode, live.playback, ui)
        return NoteUiState(
            noteId = noteId,
            title = recordingTitleOf(live.recording, noteId)?.ifBlank { null } ?: note.title,
            subtitle = NoteMapping.subtitle(note, now, clock.zone, NoteMapping.selected(details)),
            mode = mode,
            readOnlyReason = NoteMapping.readOnly(details, mode, core.namingOpen),
            chips = if (draft) null else NoteMapping.chips(details),
            banners = banners(details, core, mode, live, ui, freeBytes),
            turns = transcript.turns,
            meetingSpeakers = transcript.meetingSpeakers,
            moments = momentsUi(details, transcript, draft),
            activeWord = activeWordOf(draft, live.playback, playback, transcript),
            playback = playback,
            search = searchUi(ui, matches),
            sheet = sheet(details, mode, live, ui, now),
            dialog = ui.dialog,
            notificationsOff = live.facts.notificationsOff,
            snackbar = ui.snackbar,
            noWords = isNoWords(draft, core, details, transcript),
            documentKind = documentKindOf(note),
        )
    }

    private fun activeWordOf(
        draft: Boolean,
        state: PlaybackState,
        playback: PlaybackUi?,
        transcript: NoteTranscript,
    ): WordRef? {
        val ours = state.noteId == noteId && !state.failed
        return if (!draft && ours && playback != null) {
            transcript.activeWord(playback.positionMs)
        } else {
            null
        }
    }

    private fun searchUi(ui: Local, matches: ImmutableList<TranscriptMatch>): TranscriptSearchUi? =
        ui.search?.let { query ->
            TranscriptSearchUi(query, matches, ui.current.coerceIn(0, (matches.size - 1).coerceAtLeast(0)))
        }

    // Only a loaded sealed version with 0 words says "No speech"; not a draft, loading, or unreadable transcript.
    private fun isNoWords(
        draft: Boolean,
        core: Core,
        details: NoteDetails,
        transcript: NoteTranscript,
    ): Boolean {
        val emptySealed = !draft && core.currentSealed != null && transcript.turns.isEmpty()
        val realZeroWords = wordsKey(details)?.words == 0 &&
            NoteMapping.selected(details)?.kind != VariantKind.PLACEHOLDER
        return emptySealed && realZeroWords
    }

    private fun documentKindOf(note: io.codemyriad.zirmeto.data.db.NoteEntity): DocumentKindUi =
        if (note.audioKind == AudioKind.DOCUMENT) {
            DocumentKindUi.Document
        } else {
            DocumentKindUi.Plain(note.audioFile.substringAfterLast('.', "opus"), imported = note.origin.imported)
        }

    private fun effectiveRecordingEnded(ui: Local): RecordingOutcome? = ui.failedFinalization ?: ui.recordingEnded

    private fun modeOf(details: NoteDetails, core: Core, live: Live, ui: Local): NoteMode {
        val recording = NoteMapping.recordingMode(live.recording, noteId, live.recordingLevels)
        val failedSave = effectiveRecordingEnded(ui) != null && details.note.audioKind == AudioKind.LIVE_CAPTURE
        val awaitingHandoff = ui.awaitingTranscription && details.job == null &&
            details.note.audioKind != AudioKind.DOCUMENT
        val failedElapsed = ui.failedFinalization?.elapsedMs ?: ui.lastElapsedMs
        return when {
            recording != null -> recording
            failedSave -> NoteMode.Recording(
                RecordingBarUi(phase = RecordingPhase.Failed, elapsedMs = failedElapsed),
            )
            awaitingHandoff -> NoteMode.Recording(
                RecordingBarUi(phase = RecordingPhase.Stopping, elapsedMs = ui.lastElapsedMs),
            )
            else -> core.mode
        }
    }

    private fun recordingBanners(
        audioKind: AudioKind,
        recording: RecordingState,
        ended: RecordingOutcome?,
    ): List<BannerSpec> = when {
        ended is RecordingOutcome.SaveFailed -> listOf(
            BannerSpec(
                kind = BannerKind.REC_MIC_FAILED,
                args = BannerArgs(saveFailed = true),
                actions = persistentListOf(BannerAction.RETRY_FINALIZE),
                announce = true,
            ),
        )
        ended == RecordingOutcome.MicrophoneFailed && audioKind == AudioKind.LIVE_CAPTURE -> listOf(
            BannerSpec(
                kind = BannerKind.REC_MIC_FAILED,
                args = BannerArgs(noAudioSaved = true),
                actions = persistentListOf(BannerAction.BACK_TO_LIBRARY),
                announce = true,
            ),
        )
        else -> Notices.recording(state = recording, micOff = false, ended = ended)
    }

    private fun loading() = NoteUiState(noteId, "", mode = NoteMode.Loading)

    private fun failedCaptureState(ui: Local): NoteUiState? {
        val outcome = effectiveRecordingEnded(ui) ?: return null
        val banner = if (outcome == RecordingOutcome.MicrophoneFailed) {
            BannerSpec(
                kind = BannerKind.REC_MIC_FAILED,
                args = BannerArgs(noAudioSaved = true),
                actions = persistentListOf(BannerAction.BACK_TO_LIBRARY),
                announce = true,
            )
        } else {
            Notices.recording(state = RecordingState.Idle, micOff = false, ended = outcome).firstOrNull()
        }
        return NoteUiState(
            noteId = noteId,
            title = ui.lastTitle,
            mode = NoteMode.Recording(RecordingBarUi(phase = RecordingPhase.Failed, elapsedMs = 0L)),
            banners = listOfNotNull(banner).toImmutableList(),
        )
    }

    private fun playbackUi(details: NoteDetails, mode: NoteMode, playback: PlaybackState, ui: Local): PlaybackUi? {
        if (!NoteMapping.hasPlayer(mode)) return null
        val ours = playback.noteId == noteId && !playback.failed
        val duration = if (ours && playback.durationMs > 0) playback.durationMs else details.note.durationMs
        val position = ui.seekingMs ?: if (ours) playback.positionMs else details.note.positionMs
        val playing = ours && playback.playing
        // While this note plays, the sealed transcript extrapolates the position each frame; not during a seek drag.
        val anchor = if (playing && ui.seekingMs == null && !NoteMapping.showsDraft(mode)) {
            PlaybackAnchor(
                playback.positionMs,
                playback.sampledAtNanos,
                playing = true,
                epoch = playback.epoch,
                durationMs = duration,
                speed = playback.speed,
            )
        } else {
            null
        }
        return PlaybackUi(
            position,
            duration,
            playing = playing,
            following = ui.following,
            anchor = anchor,
            speed = playback.speed,
        )
    }

    // One branch per banner source of features.md sections 3 and 13.
    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    private fun banners(
        details: NoteDetails,
        core: Core,
        mode: NoteMode,
        live: Live,
        ui: Local,
        freeBytes: Long,
    ): ImmutableList<BannerSpec> {
        val note = details.note
        val facts = live.facts
        val list = mutableListOf<BannerSpec>()
        val ended = effectiveRecordingEnded(ui)
        if (mode is NoteMode.Recording || ended != null) {
            list += recordingBanners(note.audioKind, live.recording, ended)
        }
        when (mode) {
            NoteMode.AudioOnly -> {
                // Audio longer than one transcription takes (architecture 3.7): say why, and offer no Transcribe.
                val tooLong = note.durationMs > Limits.MAX_TRANSCRIBE_MS
                val noTranscribe = note.audioKind == AudioKind.LIVE_CAPTURE || tooLong
                list += BannerSpec(
                    BannerKind.PLAIN_AUDIO,
                    BannerArgs(text = if (tooLong) ports.failureText(Failure.LONG.name) else null),
                    actions = if (noTranscribe) persistentListOf() else BannerKind.PLAIN_AUDIO.actions,
                )
            }
            NoteMode.Unplayable -> list += BannerSpec(BannerKind.UNPLAYABLE)
            NoteMode.Reading -> {
                // Keep the version picker and the document intact. An explicit action appends a version.
                if (details.job == null && NoteMapping.selected(details)?.kind == VariantKind.PLACEHOLDER) {
                    list += BannerSpec(BannerKind.PLAIN_AUDIO, actions = persistentListOf(BannerAction.TRANSCRIBE_AGAIN))
                }
            }
            else -> Unit
        }
        val overDocument = mode == NoteMode.Reading || (mode as? NoteMode.Queued)?.overDocument == true ||
            (mode as? NoteMode.Failed)?.overDocument == true
        if (overDocument) trustBanner(details, ui)?.let { list += it }
        val phase = core.job?.phase.takeIf { mode !is NoteMode.Processing }
        val failure = details.job?.failure?.let { ports.failureText(it) }
        val refused = LibraryMapping.transcribeAgainRefused(details) ||
            (NoteMapping.oneVoice(details) && note.documentState != DocumentState.OK)
        list += Notices.job(
            details.job, phase, NoteMapping.oneVoice(details) && facts.speakerSeparationEnabled, failure, freeBytes, refused,
            speakerModel = facts.speakerModel,
        )
        if (overDocument && facts.parakeet.firstWhistleNote == note.id) {
            Notices.parakeetSuggestion(facts)?.let { list += it }
        }
        if (mode is NoteMode.Paused && facts.hold && facts.queued > 0) {
            list += BannerSpec(BannerKind.TX_QUEUE_HELD, BannerArgs(count = facts.queued))
        }
        return list.filter { it.id !in ui.dismissed }.distinctBy { it.id }.toImmutableList()
    }

    /** The trust banner: non-OK states show it (UNVERIFIED until Play anyway); the chip toggles it. */
    private fun trustBanner(details: NoteDetails, ui: Local): BannerSpec? {
        val trust = NoteMapping.trust(details.note.documentState)
        val shownByDefault = trust != TrustUi.VERIFIED &&
            !(trust == TrustUi.NOT_VERIFIED && details.note.trustAcknowledged)
        if (shownByDefault == ui.trustToggled) return null
        val kind = when (trust) {
            TrustUi.VERIFIED -> BannerKind.TRUST_VERIFIED
            TrustUi.NOT_VERIFIED -> BannerKind.TRUST_NOT_VERIFIED
            TrustUi.AUDIO_CHANGED -> BannerKind.TRUST_AUDIO_CHANGED
            TrustUi.UNREADABLE -> BannerKind.TRUST_UNREADABLE
            TrustUi.NEWER_FORMAT -> BannerKind.TRUST_NEWER_FORMAT
        }
        return BannerSpec(kind)
    }

    private fun sheet(details: NoteDetails, mode: NoteMode, live: Live, ui: Local, now: Instant): NoteSheet? =
        when (ui.sheet) {
            null -> null
            SheetKind.ACTIONS -> {
                val active = activeNoteId(live.recording)
                val stopBusy = (mode as? NoteMode.Processing)?.stopBusy == true
                val actions = LibraryMapping.actions(
                    details,
                    active,
                    now,
                    clock.zone,
                    live.voiceModelReady,
                    stopBusy,
                    ui.actionsBytes,
                )
                NoteSheet.Actions(if (ui.busyRow != null) actions.copy(busyRow = ui.busyRow) else actions)
            }
            SheetKind.VERSIONS -> NoteSheet.Versions(NoteMapping.versions(details, now, clock.zone))
            SheetKind.INFO -> NoteSheet.Info(info(details, ui.info))
            SheetKind.VOICES -> NoteSheet.VoicesQuestion(ui.voicesSaving, ui.voicesError)
            SheetKind.NAME -> ui.naming?.let { naming ->
                SpeakerNaming.mergeUi(naming)?.let { NoteSheet.Merge(it) }
                    ?: NoteSheet.NameSpeaker(SpeakerNaming.ui(naming, sampling = live.playback.sample))
            }
        }

    private fun info(details: NoteDetails, loaded: LoadedInfo?): InfoUi {
        val facts = loaded?.takeIf { it.key == InfoKey(details) }?.facts
        val note = details.note
        val recording = note.recordingTime()
        val at = (recording?.instant ?: Instant.EPOCH).atZone(clock.zone)
        val selected = NoteMapping.selected(details)
        val inference = selected?.inferenceMs?.takeIf { it > 0 }
        return InfoUi(
            trust = NoteMapping.trust(note.documentState),
            title = note.title,
            recordedDate = at.toLocalDate(),
            recordedTime = at.toLocalTime(),
            recordedLabel = recording?.label,
            recordingTimeKnown = recording?.instant != null,
            durationMs = note.durationMs,
            versions = details.variants.size,
            speakers = selected?.speakerCount ?: 0,
            language = Transcript.knownLanguage(selected?.language),
            processingMs = inference,
            realtimeFactor = inference?.let { note.durationMs.toDouble() / it }?.takeIf { it > 0 },
            model = facts?.model,
            verbatim = facts?.style?.let { it == TranscriptStyle.VERBATIM },
            speakersToldApart = selected?.speakersToldApart,
            namesFromVoices = facts?.namesFromVoices ?: 0,
            resumedFromMs = facts?.resumedFromMs,
            fileBytes = facts?.fileBytes ?: 0,
            meetingId = note.meetingId,
            readError = note.documentError,
        )
    }

    // Events. --------------------------------------------------------------------------------------------------------

    @Suppress("CyclomaticComplexMethod", "LongMethod") // one branch per event of ui.md section 7
    fun onEvent(event: NoteEvent) {
        when (event) {
            NoteEvent.Back -> emit(NoteEffect.Close)
            NoteEvent.More -> openSheet(SheetKind.ACTIONS)
            NoteEvent.Stop -> if (core.value?.job?.phase !is JobPhase.Stopping) ports.stop(noteId)
            NoteEvent.RemoveFromQueue -> launch { ports.dequeue(noteId) }
            is NoteEvent.WordTap -> wordTap(event.word)
            is NoteEvent.PlayTurn -> launch { playTurn(event.turnId) }
            is NoteEvent.SpeakerTap -> if (activeNoteId(ports.recording.value) != noteId) {
                launch { openNaming(event.speakerId) }
            }
            is NoteEvent.AcceptSuggestion -> launch { accept(event.speakerId, event.voiceId) }
            is NoteEvent.RejectSuggestion -> launch { reject(event.speakerId, event.voiceId) }
            NoteEvent.PlayPause -> if (playerFailed()) launch { retryPlayer(null) } else ports.togglePlay()
            is NoteEvent.Seek -> local.update { it.copy(seekingMs = event.positionMs) }
            NoteEvent.SeekFinished -> seekFinished()
            is NoteEvent.Skip -> ports.skip(if (event.forward) SKIP_MS else -SKIP_MS)
            NoteEvent.NextSpeed -> ports.setSpeed(PlaybackSpeeds.next(ports.playback.value.speed))
            NoteEvent.MarkCurrentMoment -> launch { markCurrentMoment() }
            is NoteEvent.MarkTurnMoment -> launch { markTurnMoment(event.turnId) }
            is NoteEvent.SeekToMoment -> seekAndPlay(event.atMs)
            is NoteEvent.RemoveMoment -> launch { ports.removeMoment(noteId, event.id) }
            NoteEvent.PauseFollowing -> local.update { it.copy(following = false) }
            NoteEvent.FollowPlayback -> local.update { it.copy(following = true) }
            NoteEvent.TrustChip -> local.update { it.copy(trustToggled = !it.trustToggled) }
            NoteEvent.OpenVersions -> openVersions()
            is NoteEvent.PickVersion -> launch { pickVersion(event.index) }
            NoteEvent.OpenSearch -> setSearch(local.value.search ?: "")
            is NoteEvent.SearchQuery -> setSearch(event.query)
            NoteEvent.NextMatch -> stepMatch(1)
            NoteEvent.PreviousMatch -> stepMatch(-1)
            NoteEvent.CloseSearch -> setSearch(null)
            is NoteEvent.SheetAction -> launch { sheetAction(event.action) }
            is NoteEvent.RenameConfirmed -> {
                local.update { it.copy(dialog = null) }
                if (!ports.setRecordingTitle(noteId, event.title)) {
                    launch { ports.rename(noteId, event.title) }
                }
            }
            is NoteEvent.DateTimeConfirmed -> {
                local.update { it.copy(dialog = null) }
                launch {
                    val startedAt = StartPrefill.startedAt(event.date, event.time, clock.zone)
                    if (!ports.setStartedAt(noteId, startedAt)) Log.w(TAG, "Set date and time: not stored")
                }
            }
            NoteEvent.ConfirmDialog -> confirmDialog()
            is NoteEvent.NameSheet -> nameSheet(event.event)
            is NoteEvent.Merge -> mergeSheet(event.event)
            is NoteEvent.BannerAction -> launch { bannerAction(event.id, event.action) }
            is NoteEvent.DismissBanner -> dismissBanner(event.id)
            is NoteEvent.VoicesAnswer -> answerVoicesQuestion(event.remember)
            NoteEvent.DismissSheet -> dismissSheet()
            NoteEvent.DismissDialog -> local.update { it.copy(dialog = null) }
            NoteEvent.SnackbarTimeout -> {
                if (local.value.snackbar?.kind == SnackbarKind.RENAME_FAILED) {
                    ports.dismissRecordingTitleFailed(noteId)
                }
                pendingUndo = null
                local.update { it.copy(snackbar = null) }
            }
            NoteEvent.SnackbarUndo -> {
                if (local.value.snackbar?.kind == SnackbarKind.RENAME_FAILED) {
                    local.update { it.copy(snackbar = null) }
                    ports.retryRecordingTitle(noteId)
                } else {
                    undoSpeakers()
                }
            }
            NoteEvent.RecordingPauseResume -> toggleRecordingPause()
            NoteEvent.RecordingFinish -> finishActiveRecording()
            NoteEvent.RecordingMarkMoment -> ports.markRecordingMoment()
            NoteEvent.RecordingOpenLibrary -> emit(NoteEffect.CloseToLibrary)
            NoteEvent.RecordingOpenSettings -> emit(NoteEffect.OpenNotificationSettings)
        }
    }

    /**
     * Waits until the screen drew its first turns, or [FIRST_TURNS_WAIT_MS] (a screen that does not draw them). The
     * time runs on [compute], so a main thread that is busy or paused does not hold it.
     */
    private suspend fun awaitFirstTurns() {
        withContext(compute) { withTimeoutOrNull(FIRST_TURNS_WAIT_MS) { firstTurnsShown.await() } }
    }

    /** The screen drew its first transcript turns: the rest of a long transcript may follow (FAST NOTE OPENING). */
    fun onTurnsShown() {
        firstTurnsShown.complete(Unit)
    }

    /** The screen is shown (the player may open) or left (the player saves its position and releases). */
    fun onVisible(shown: Boolean) {
        visible.value = shown
    }

    /** The Uri that the "Save a copy" picker returned; null when the user cancelled it. */
    fun onExportTarget(uri: String?) {
        val kind = saved.get<String>(KEY_EXPORT)?.let { name -> ExportKind.entries.firstOrNull { it.name == name } }
        saved[KEY_EXPORT] = null
        if (kind == null || uri == null) return
        launch { export(kind, uri) }
    }

    /** The screen is visible again (ON_RESUME): the notification permission may have changed. */
    fun onResume() = ports.refreshNotices()

    // Playback. ------------------------------------------------------------------------------------------------------

    /**
     * Opens the player while the screen is shown and the mode has one; prepares again after a document replace. A
     * newer key cancels only the wait for the first turns: a screen left in that time does not open the player. The
     * player calls are not cancelled, so [opened] always tells what is open. A ViewModel cleared during an open
     * leaves the player when the open ends.
     */
    private suspend fun followPlayer() {
        var opened: String? = null
        var signature: String? = null
        val keys = combine(details, job, visible, ownRecording, ::playerKey)
            .distinctUntilChanged { a, b -> a.file == b.file && a.signature == b.signature }
        keys.collectLatest { key ->
            val file = key.file
            // Preparing a long file takes a while: the first turns come first (FAST NOTE OPENING).
            if (file != null && opened == null && key.hasWords) awaitFirstTurns()
            withContext(NonCancellable) {
                when {
                    file == null -> if (opened != null) {
                        ports.leavePlayer(noteId)
                        opened = null
                    }
                    // A cleared ViewModel already left the player (onCleared): it must not open it again.
                    !viewModelScope.isActive -> Unit
                    file != opened -> {
                        ports.openPlayer(noteId, file, key.positionMs)
                        opened = file
                        // Cleared while the file prepared: leave here too. The leave of onCleared is asynchronous,
                        // and a leave of a screen that no longer owns the player does nothing.
                        if (!viewModelScope.isActive) {
                            ports.leavePlayer(noteId)
                            opened = null
                        }
                    }
                    key.signature != signature -> ports.reloadPlayer(noteId, file)
                }
                signature = key.signature
            }
        }
    }

    private fun playerKey(loaded: Loaded?, job: NoteJobState?, shown: Boolean, recording: Boolean): PlayerKey {
        val details = loaded?.details
        val mode = details?.let { NoteMapping.mode(it, job, null) }
        val playable = shown && !recording && details?.note?.audioKind != AudioKind.LIVE_CAPTURE &&
            mode != null && NoteMapping.hasPlayer(mode)
        return PlayerKey(
            file = details?.note?.audioFile?.takeIf { playable },
            signature = details?.note?.documentSignature,
            positionMs = details?.note?.positionMs ?: 0,
            hasWords = details?.let(::wordsKey)?.let { it.words > 0 } == true,
        )
    }

    private data class PlayerKey(val file: String?, val signature: String?, val positionMs: Long, val hasWords: Boolean)

    private fun wordTap(word: WordRef) {
        val start = core.value?.shown()?.wordStart(word) ?: return
        seekAndPlay(start)
    }

    private suspend fun playTurn(turnId: String) {
        val start = core.filterNotNull().first().shown().turnStart(turnId) ?: return
        seekAndPlay(start)
    }

    private fun momentsUi(
        details: NoteDetails,
        transcript: NoteTranscript,
        draft: Boolean,
    ): ImmutableList<MarkedMomentUi> {
        if (details.moments.isEmpty()) return persistentListOf()
        val previews = transcript.momentPreviews
        return details.moments.sortedBy { it.atMs }.map { moment ->
            val preview = previews?.at(moment.atMs, fallbackToLast = !draft)
            MarkedMomentUi(
                id = moment.id,
                atMs = moment.atMs,
                label = moment.label,
                speakerLabel = preview?.speakerLabel,
                previewText = preview?.text,
            )
        }.toImmutableList()
    }

    private suspend fun markCurrentMoment() {
        val atMs = state.value.playback?.positionMs ?: core.value?.details?.note?.positionMs ?: 0L
        ports.markMoment(noteId, atMs)
    }

    private suspend fun markTurnMoment(turnId: String) {
        val turn = core.filterNotNull().first().shown().turns.firstOrNull { it.id == turnId } ?: return
        val atMs = turn.words.firstOrNull()?.startMs ?: turn.startMs
        ports.markMoment(noteId, atMs)
    }

    private fun seekAndPlay(positionMs: Long) {
        if (core.value?.mode?.let(NoteMapping::hasPlayer) != true) return
        local.update { it.copy(following = true) }
        if (playerFailed()) {
            launch { retryPlayer(positionMs) }
            return
        }
        ports.seekTo(positionMs)
        ports.play()
    }

    /** This note's player failed (it could not prepare the file, or an error stopped it) and was released. */
    private fun playerFailed(): Boolean = ports.playback.value.let { it.noteId == noteId && it.failed }

    /**
     * Play after a failure: the player is opened again on the note's file, at [positionMs] or the saved position,
     * and plays. A file that still cannot play shows "Can't play" again.
     */
    private suspend fun retryPlayer(positionMs: Long?) {
        val note = details.value?.details?.note ?: return
        if (ports.openPlayer(noteId, note.audioFile, positionMs ?: note.positionMs)) {
            ports.play()
        } else {
            snackbar(SnackbarKind.PLAYBACK_FAILED, null)
        }
    }

    /** "Can't play" each time this note's player fails, so the screen never shows a player that silently does nothing. */
    private suspend fun announcePlayerFailures() {
        ports.playback.map { it.noteId == noteId && it.failed }.distinctUntilChanged().collect { failed ->
            if (failed) snackbar(SnackbarKind.PLAYBACK_FAILED, null)
        }
    }

    private fun seekFinished() {
        val target = local.value.seekingMs ?: return
        ports.seekTo(target)
        local.update { it.copy(seekingMs = null) }
    }

    // Search. --------------------------------------------------------------------------------------------------------

    private fun setSearch(query: String?) {
        saved[KEY_SEARCH] = query
        local.update { it.copy(search = query, current = 0) }
    }

    private fun stepMatch(delta: Int) {
        val total = state.value.search?.total ?: 0
        if (total == 0) return
        local.update { it.copy(current = Math.floorMod(it.current + delta, total)) }
    }

    /**
     * Keeps the open sheet and dialog in [saved] (architecture 6), so that they come back after process death. The
     * Name sheet has its own keys (KEY_NAME_SHEET).
     */
    private suspend fun saveOverlays() {
        local.map { it.sheet to it.dialog }.distinctUntilChanged().collect { (sheet, dialog) ->
            // The voices question is not restored: askVoicesQuestion asks it again while it is unanswered.
            saved[KEY_SHEET] = sheet?.takeIf { it != SheetKind.NAME && it != SheetKind.VOICES }?.name
            saved[KEY_DIALOG] = when (dialog) {
                null -> null
                is NoteDialog.Rename -> DIALOG_RENAME
                NoteDialog.StartOver -> DIALOG_START_OVER
                NoteDialog.TranscribeFresh -> DIALOG_FRESH
                NoteDialog.StopAndTrash -> DIALOG_STOP_AND_TRASH
                is NoteDialog.ReadOnly -> DIALOG_READ_ONLY + dialog.reason.name
                is NoteDialog.SetDateTime -> DIALOG_SET_DATE_TIME
            }
            saved[KEY_DIALOG_TITLE] = when (dialog) {
                is NoteDialog.Rename -> dialog.title
                is NoteDialog.SetDateTime -> StartPrefill.encode(dialog.ui)
                else -> null
            }
        }
    }

    private fun savedSheet(): SheetKind? =
        saved.get<String>(KEY_SHEET)?.let { name -> SheetKind.entries.firstOrNull { it.name == name } }

    private fun savedDialog(): NoteDialog? {
        val key = saved.get<String>(KEY_DIALOG) ?: return null
        val readOnly = key.takeIf { it.startsWith(DIALOG_READ_ONLY) }?.removePrefix(DIALOG_READ_ONLY)
        return when {
            key == DIALOG_RENAME -> saved.get<String>(KEY_DIALOG_TITLE)?.let(NoteDialog::Rename)
            key == DIALOG_START_OVER -> NoteDialog.StartOver
            key == DIALOG_FRESH -> NoteDialog.TranscribeFresh
            key == DIALOG_STOP_AND_TRASH -> NoteDialog.StopAndTrash
            key == DIALOG_SET_DATE_TIME -> StartPrefill.decode(saved.get<String>(KEY_DIALOG_TITLE))
                ?.let(NoteDialog::SetDateTime)
            readOnly != null -> ReadOnlyReason.entries.firstOrNull { it.name == readOnly }?.let(NoteDialog::ReadOnly)
            else -> null
        }
    }

    private fun searchAtOpen(query: String?): String? {
        if (!saved.contains(KEY_SEARCH)) saved[KEY_SEARCH] = query?.trim()?.ifEmpty { null }
        return saved.get<String>(KEY_SEARCH)
    }

    // Sheets and dialogs. --------------------------------------------------------------------------------------------

    private fun openSheet(kind: SheetKind) {
        local.update { it.copy(sheet = kind) }
    }

    /** Reads the document size while the Actions sheet is open; cancels the read as soon as it closes. */
    private suspend fun loadActionsBytes() {
        local.map { it.sheet == SheetKind.ACTIONS }.distinctUntilChanged().collectLatest { open ->
            if (!open) {
                local.update { it.copy(actionsBytes = null) }
            } else {
                val bytes = try {
                    ports.documentBytes(noteId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                    Log.w(TAG, "Cannot read the document size", error)
                    null
                }
                local.update { if (it.sheet == SheetKind.ACTIONS) it.copy(actionsBytes = bytes) else it }
            }
        }
    }

    /** A swipe, scrim tap or back: the voices question counts as asked without an answer. */
    private fun dismissSheet() {
        if (local.value.sheet == SheetKind.VOICES) answerVoicesQuestion(null) else closeSheet()
    }

    private fun closeSheet() {
        if (local.value.sheet == SheetKind.NAME) ports.stopSample()
        savingNames = null
        saved[KEY_NAME_SHEET] = null
        saved[KEY_NAME_DRAFT] = null
        saved[KEY_NAME_GENERATION] = null
        local.update { it.copy(sheet = null, naming = null, busyRow = null, actionsBytes = null) }
    }

    // The voices question (D103, L-60). ---------------------------------------------------------------------------

    /**
     * Asks the voices question once, over the first meeting that shows more than one speaker (sealed or draft), while
     * the screen is visible and no other sheet or dialog is open. Nothing is asked while the saved voices cannot be
     * changed. Only while the question is unanswered does this follow the transcript, and only while the screen shows.
     */
    private suspend fun askVoicesQuestion() {
        if (asked()) return
        val ready = visible.flatMapLatest { shown ->
            if (!shown) {
                flowOf(false)
            } else {
                combine(core, local) { core, ui ->
                    core != null && !core.ownRecording && !core.people.readOnly &&
                        ui.sheet == null && ui.dialog == null && core.shown().meetingSpeakers.size > 1
                }
            }
        }.distinctUntilChanged()
        while (true) {
            ready.first { it }
            if (asked()) return
            var opened = false
            local.update { ui ->
                opened = ui.sheet == null && ui.dialog == null
                if (opened) ui.copy(sheet = SheetKind.VOICES) else ui
            }
            if (opened) return
        }
    }

    private suspend fun asked(): Boolean = runCatching { ports.voicesQuestionAsked.first() }.getOrDefault(true)

    /** Keeps the answer visible until it is stored; a failed write leaves both choices available for retry. */
    private fun answerVoicesQuestion(remember: Boolean?) {
        if (local.value.sheet != SheetKind.VOICES || local.value.voicesSaving) return
        local.update { it.copy(voicesSaving = true, voicesError = false) }
        launch {
            try {
                ports.answerVoicesQuestion(remember)
                closeSheet()
                local.update { it.copy(voicesSaving = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                Log.w(TAG, "Cannot save the voices choice", error)
                local.update { it.copy(voicesSaving = false, voicesError = true) }
            }
        }
    }

    private fun showReadOnly(reason: ReadOnlyReason) {
        closeSheet()
        local.update { it.copy(dialog = NoteDialog.ReadOnly(reason)) }
    }

    private fun openVersions() {
        val core = core.value ?: return
        val details = core.details ?: return
        if (NoteMapping.readOnly(details, core.mode, core.namingOpen) == ReadOnlyReason.JOB_PENDING) {
            showReadOnly(ReadOnlyReason.JOB_PENDING)
        } else {
            openSheet(SheetKind.VERSIONS)
        }
    }

    private suspend fun pickVersion(index: Int) {
        val details = details.value?.details ?: return
        val variant = details.variants.sortedBy { it.ordinal }.getOrNull(index)
        closeSheet()
        if (variant != null && variant.readable) ports.selectVariant(noteId, variant.variantId)
    }

    private fun confirmDialog() {
        val dialog = local.value.dialog ?: return
        local.update { it.copy(dialog = null) }
        when (dialog) {
            NoteDialog.StartOver -> launch { consentOrDone(ports.startOver(noteId)) }
            NoteDialog.TranscribeFresh -> details.value?.details?.let { document ->
                launch { transcribe(JobKind.TRANSCRIBE_AGAIN, newVersionOf = document) }
            }
            NoteDialog.StopAndTrash -> launch { moveToTrash() }
            is NoteDialog.Rename, is NoteDialog.ReadOnly, is NoteDialog.SetDateTime -> Unit
        }
    }

    @Suppress("CyclomaticComplexMethod") // one branch per row of the Note actions sheet
    private suspend fun sheetAction(action: NoteAction) {
        val details = details.value?.details ?: return closeSheet()
        when (action) {
            NoteAction.SAVE_DOCUMENT -> requestExport(ExportKind.DOCUMENT)
            NoteAction.SAVE_TEXT -> requestExport(ExportKind.TEXT)
            NoteAction.SAVE_MARKDOWN -> requestExport(ExportKind.MARKDOWN)
            NoteAction.SAVE_SRT -> requestExport(ExportKind.SRT)
            NoteAction.SAVE_VTT -> requestExport(ExportKind.VTT)
            NoteAction.SHARE_DOCUMENT -> share(ExportKind.DOCUMENT)
            NoteAction.SHARE_TEXT -> share(ExportKind.TEXT)
            NoteAction.SHARE_MARKDOWN -> share(ExportKind.MARKDOWN)
            NoteAction.SHARE_SRT -> share(ExportKind.SRT)
            NoteAction.SHARE_VTT -> share(ExportKind.VTT)
            NoteAction.RENAME -> {
                closeSheet()
                val currentTitle = recordingTitleOf(ports.recording.value, noteId)?.ifBlank { null } ?: details.note.title
                local.update { it.copy(dialog = NoteDialog.Rename(currentTitle)) }
            }
            NoteAction.STAR, NoteAction.UNSTAR -> {
                closeSheet()
                ports.setStarred(noteId, action == NoteAction.STAR)
            }
            NoteAction.SET_DATE_TIME -> {
                closeSheet()
                val prefill = StartPrefill.of(details.note, Instant.now(clock), clock.zone)
                local.update { it.copy(dialog = NoteDialog.SetDateTime(prefill)) }
            }
            NoteAction.TRANSCRIBE -> {
                closeSheet()
                transcribe(JobKind.TRANSCRIBE, newVersionOf = details)
            }
            NoteAction.TRANSCRIBE_AGAIN -> {
                closeSheet()
                transcribeAgain(details)
            }
            NoteAction.STOP -> {
                closeSheet()
                if (core.value?.job?.phase !is JobPhase.Stopping) ports.stop(noteId)
            }
            NoteAction.REMOVE_FROM_QUEUE -> {
                closeSheet()
                ports.dequeue(noteId)
            }
            NoteAction.RESUME -> {
                closeSheet()
                transcribe(details.job?.kind ?: JobKind.TRANSCRIBE)
            }
            NoteAction.START_OVER -> {
                closeSheet()
                local.update { it.copy(dialog = NoteDialog.StartOver) }
            }
            NoteAction.DOCUMENT_INFO -> openSheet(SheetKind.INFO)
            NoteAction.MOVE_TO_TRASH -> {
                closeSheet()
                trash(details)
            }
        }
    }

    /** A job can finish or the file can refresh while Document info is open. Read only the version on screen. */
    private suspend fun loadDocumentInfo() {
        combine(local.map { it.sheet == SheetKind.INFO }.distinctUntilChanged(), details) { open, loaded ->
            if (open) loaded?.details?.let(::InfoKey) else null
        }.distinctUntilChanged().collectLatest { key ->
            val info = try {
                key?.let { LoadedInfo(it, ports.documentFacts(noteId, it.variantId)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                Log.w(TAG, "Document info cannot be read", error)
                null
            }
            local.update { it.copy(info = info) }
        }
    }

    /** The Library's actions sheet row that opened this screen (NoteKey.start), once. */
    private suspend fun startRow(row: NoteStart) {
        if (details.filterNotNull().first().details == null) return
        when (row) {
            NoteStart.SAVE_DOCUMENT -> requestExport(ExportKind.DOCUMENT)
            NoteStart.SAVE_TEXT -> requestExport(ExportKind.TEXT)
            NoteStart.SAVE_MARKDOWN -> requestExport(ExportKind.MARKDOWN)
            NoteStart.SAVE_SRT -> requestExport(ExportKind.SRT)
            NoteStart.SAVE_VTT -> requestExport(ExportKind.VTT)
            NoteStart.SHARE_DOCUMENT -> share(ExportKind.DOCUMENT)
            NoteStart.SHARE_TEXT -> share(ExportKind.TEXT)
            NoteStart.SHARE_MARKDOWN -> share(ExportKind.MARKDOWN)
            NoteStart.SHARE_SRT -> share(ExportKind.SRT)
            NoteStart.SHARE_VTT -> share(ExportKind.VTT)
            NoteStart.DOCUMENT_INFO -> openSheet(SheetKind.INFO)
        }
    }

    // Queue actions. -------------------------------------------------------------------------------------------------

    /** Transcribe, Transcribe again and Resume: POST_NOTIFICATIONS once first, then the queue. */
    private suspend fun transcribe(kind: JobKind, newVersionOf: NoteDetails? = null) {
        if (details.value?.details?.note?.audioKind == AudioKind.LIVE_CAPTURE) return
        if (ports.shouldAskNotifications()) {
            ports.markNotificationsAsked()
            emit(NoteEffect.RequestNotifications)
        }
        consentOrDone(ports.transcribe(noteId, kind, newVersionOf))
    }

    private fun consentOrDone(outcome: TranscribeOutcome) {
        if (outcome == TranscribeOutcome.NeedsConsent) emit(NoteEffect.OpenModelDownload(ModelDownloadKey(noteId)))
    }

    /** Hides the banner [id]; a dismissed final failure also removes its job row, so the document shows again. */
    private fun dismissBanner(id: String) {
        if (id == BannerKind.PARAKEET_RECOMMENDED.name) {
            ports.dismissParakeetSuggestion()
            return
        }
        val details = details.value?.details
        val job = details?.job
        val final = id == BannerKind.TX_FAILED.name && job != null &&
            Notices.finalFailure(job, LibraryMapping.transcribeAgainRefused(details))
        if (final) {
            launch { ports.clearFailed(noteId) }
        } else {
            local.update { it.copy(dismissed = it.dismissed + id) }
        }
    }

    /** Transcribe again: a document that is not OK asks first ("Earlier versions can't be kept…"). */
    private suspend fun transcribeAgain(details: NoteDetails) {
        if (LibraryMapping.transcribeAgainRefused(details)) {
            Log.w(TAG, "Transcribe again is not possible for this document")
        } else if (LibraryMapping.needsFreshConfirmation(details)) {
            local.update { it.copy(dialog = NoteDialog.TranscribeFresh) }
        } else {
            transcribe(JobKind.TRANSCRIBE_AGAIN, newVersionOf = details)
        }
    }

    /** Move to trash: a running job asks first; then the note goes, and the Library offers Undo. */
    private suspend fun trash(details: NoteDetails) {
        when {
            details.note.audioKind == AudioKind.LIVE_CAPTURE -> Unit
            details.job?.state == JobState.RUNNING -> local.update { it.copy(dialog = NoteDialog.StopAndTrash) }
            else -> moveToTrash()
        }
    }

    private suspend fun moveToTrash() {
        val title = details.value?.details?.note?.title.orEmpty()
        closing = true
        if (!ports.moveToTrash(noteId)) {
            closing = false
            return
        }
        ports.leavePlayer(noteId)
        ports.offerUndo(TrashedNote(noteId, title))
        emit(NoteEffect.CloseToLibrary)
    }

    /** Leaves the screen when the note goes (trashed or deleted elsewhere). */
    private suspend fun closeWhenGone() {
        combine(details, local, ports.recording) { loaded, ui, rec ->
            val note = loaded?.details?.note
            val gone = loaded != null && (note == null || note.trashedAt != null)
            val failedCapture = rec is RecordingState.Ended && rec.failedNoteId == noteId &&
                rec.outcome !is RecordingOutcome.Saved
            val holdForRecording = activeNoteId(rec) == noteId ||
                effectiveRecordingEnded(ui) != null ||
                failedCapture
            gone && !holdForRecording
        }.first { it }
        if (!closing) {
            closing = true
            emit(NoteEffect.Close)
        }
    }

    private suspend fun bannerAction(id: String, action: BannerAction) {
        if (action == BannerAction.BACK_TO_LIBRARY) {
            emit(NoteEffect.Close)
        } else {
            val details = details.value?.details ?: return
            bannerActionWithDetails(id, action, details)
        }
    }

    @Suppress("CyclomaticComplexMethod") // one branch per banner action of features.md section 13
    private suspend fun bannerActionWithDetails(id: String, action: BannerAction, details: NoteDetails) {
        val kind = details.job?.kind ?: JobKind.TRANSCRIBE
        when (action) {
            BannerAction.OPEN_NOTE -> local.update { it.copy(recordingEnded = null) }
            BannerAction.RETRY_FINALIZE -> retryRecordingFinalize()
            BannerAction.RESUME -> {
                if (activeNoteId(ports.recording.value) == noteId) {
                    ports.resumeRecording()
                } else {
                    transcribe(kind)
                }
            }
            BannerAction.TRY_AGAIN, BannerAction.RETRY, BannerAction.DOWNLOAD_AGAIN -> transcribe(kind)
            BannerAction.START_OVER -> local.update { it.copy(dialog = NoteDialog.StartOver) }
            BannerAction.TRANSCRIBE -> transcribe(JobKind.TRANSCRIBE, newVersionOf = details)
            BannerAction.TRANSCRIBE_AGAIN -> transcribeAgain(details)
            BannerAction.PLAY_ANYWAY -> {
                ports.acknowledgeTrust(noteId)
                ports.play()
            }
            BannerAction.CONTINUE -> ports.continueQueue()
            BannerAction.CANCEL -> ports.cancelDownload()
            BannerAction.TURN_ON, BannerAction.OPEN_SETTINGS -> emit(NoteEffect.OpenNotificationSettings)
            BannerAction.DOWNLOAD -> {
                val key = if (id == BannerKind.PARAKEET_RECOMMENDED.name) {
                    ModelDownloadKey(parakeetOnly = true)
                } else {
                    if (id == BannerKind.TX_SPEAKERS_MISSING.name &&
                        (!NoteMapping.oneVoice(details) || details.note.documentState != DocumentState.OK)
                    ) {
                        return
                    }
                    val requested = ModelPart.SPEAKERS.takeIf { id == BannerKind.TX_SPEAKERS_MISSING.name }
                    ModelDownloadKey(noteId, part = requested)
                }
                emit(NoteEffect.OpenModelDownload(key))
            }
            BannerAction.NOT_NOW -> ports.dismissParakeetSuggestion()
            else -> Log.w(TAG, "No Note handler for $action on $id")
        }
    }

    // Exports. -------------------------------------------------------------------------------------------------------

    private suspend fun requestExport(kind: ExportKind) {
        val details = details.filterNotNull().first().details ?: return
        val file = NoteExports.file(details, kind) ?: return
        saved[KEY_EXPORT] = kind.name
        local.update { it.copy(sheet = SheetKind.ACTIONS) }
        emit(NoteEffect.CreateFile(file.mime, file.name))
    }

    private suspend fun export(kind: ExportKind, uri: String) {
        // After process death the picker answers before the row is back: wait for it.
        val details = details.filterNotNull().first().details ?: return
        val file = NoteExports.file(details, kind) ?: return
        val ok = write(details, kind, uri)
        val name = if (ok) ports.displayName(uri) ?: file.name else null
        closeSheet()
        snackbar(if (ok) SnackbarKind.SAVED_FILE else SnackbarKind.SAVE_FAILED, name)
    }

    /**
     * Share (coordination D53): writes the export of [kind] into a fresh share file (`ports.shareTarget`), the same
     * bytes as "Save a copy", then hands it to the system chooser ([NoteEffect.Share]). Refreshes first and verifies
     * the document version so filename, MIME type, and copied bytes always come from the same version (retrying once
     * if transcription completes mid-share). A failed write shows "Couldn't share the file".
     */
    private suspend fun share(kind: ExportKind) {
        val initial = details.filterNotNull().first().details ?: return
        val first = tryShare(initial, kind)
        if (first is ShareAttempt.Unavailable) return
        val finalAttempt = if (first is ShareAttempt.Retry) tryShare(initial, kind) else first
        closeSheet()
        if (finalAttempt is ShareAttempt.Ready) {
            emit(finalAttempt.effect)
        } else {
            snackbar(SnackbarKind.SHARE_FAILED, null)
        }
    }

    private suspend fun tryShare(fallback: NoteDetails, kind: ExportKind): ShareAttempt {
        ports.refreshIfStale(noteId)
        val current = ports.note(noteId).first() ?: fallback
        val file = NoteExports.file(current, kind)
        val target = file?.let { ports.shareTarget(it.name) }
        return when {
            file == null -> ShareAttempt.Unavailable
            target == null -> ShareAttempt.Failed
            else -> when (writeOutcome(current, kind, target.file, verifyDocumentVersion = true)) {
                is ExportOutcome.Saved -> ShareAttempt.Ready(
                    NoteEffect.Share(target.shared, file.mime, file.name, current.note.title),
                )
                is ExportOutcome.VersionChanged -> ShareAttempt.Retry
                else -> ShareAttempt.Failed
            }
        }
    }

    private sealed interface ShareAttempt {
        data class Ready(val effect: NoteEffect.Share) : ShareAttempt
        data object Retry : ShareAttempt
        data object Unavailable : ShareAttempt
        data object Failed : ShareAttempt
    }

    /** Writes the export of [kind] to [uri] with the row showing its progress; true when it was written. */
    private suspend fun write(initial: NoteDetails, kind: ExportKind, uri: String): Boolean {
        ports.refreshIfStale(noteId)
        val details = ports.note(noteId).first() ?: initial
        return writeOutcome(details, kind, uri, verifyDocumentVersion = false) is ExportOutcome.Saved
    }

    private suspend fun writeOutcome(
        details: NoteDetails,
        kind: ExportKind,
        uri: String,
        verifyDocumentVersion: Boolean,
    ): ExportOutcome {
        local.update { it.copy(sheet = SheetKind.ACTIONS, busyRow = NoteExports.row(kind)) }
        val format = NoteExports.format(kind)
        val outcome = if (format == null) {
            if (verifyDocumentVersion) {
                ports.exportCopy(noteId, uri, details.note.audioKind, details.note.audioFile)
            } else {
                ports.exportCopy(noteId, uri)
            }
        } else {
            val selected = NoteMapping.selected(details)
            val speakers = selected?.speakerCount ?: 0
            val markdown = if (kind == ExportKind.MARKDOWN) {
                ports.markdownOptions(details.note.recordingTime(), details.note.durationMs)
            } else {
                null
            }
            val request = NoteExports.request(
                details,
                format,
                ports::placeholderLabel,
                ports.exportSubtitle(details.note.recordingTime(), details.note.durationMs, speakers),
                ports.exportEmptyText(placeholder = selected?.kind == VariantKind.PLACEHOLDER),
            ).copy(markdown = markdown)
            ports.exportTranscript(noteId, request, uri)
        }
        if (outcome !is ExportOutcome.Saved) Log.w(TAG, "Export of $kind ended $outcome")
        return outcome
    }

    private fun snackbar(kind: SnackbarKind, text: String?) {
        pendingUndo = null
        val snackbar = SnackbarSpec(
            kind = kind,
            text = text,
            durationMs = ports.snackbarTimeoutMs(),
            id = ++snackbarCount,
        )
        local.update { it.copy(snackbar = snackbar) }
    }

    // Naming. --------------------------------------------------------------------------------------------------------

    /** Settings can forget a person or erase every print while the form is still open. */
    private suspend fun followNamingVoices() {
        local.map { it.naming != null }.distinctUntilChanged().collectLatest { open ->
            if (!open) return@collectLatest
            people.map { saved -> saved.voices.map { it.voice } to saved.readOnly }.distinctUntilChanged()
                .collect { (voices, readOnly) ->
                    val session = local.value.naming ?: return@collect
                    val removed = session.forms.values.asSequence().flatMap { it.input.voices }
                        .map { it.id }.toSet() - voices.map { it.id }.toSet()
                    local.update { it.copy(naming = it.naming?.withSavedVoices(voices, readOnly, removed)) }
                    // Forgetting the last person keeps the note's prints. Forget everyone deletes them.
                    if (removed.isNotEmpty() && session.forms.values.any { it.input.print != null }) {
                        val prints = readPrints(details.value?.details?.let(NoteMapping::selected)?.variantId)
                        local.update { it.copy(naming = it.naming?.retainingPrints(prints)) }
                    }
                }
        }
    }

    /**
     * The name sheet stays open in the ViewModel while Settings covers the note. A model download can finish
     * there or after Back. A running job that skipped matching cannot start collecting voice clips mid-run.
     */
    private suspend fun followNamingModel() {
        val matching = job.map(::canMatchDraft).distinctUntilChanged()
        local.map { it.naming?.active }.distinctUntilChanged().collectLatest { speaker ->
            if (speaker == null) return@collectLatest
            combine(ports.voiceModelReady, matching, ::Pair).collect { (ready, canMatch) ->
                local.update { it.copy(naming = it.naming?.withVoiceModel(ready, canMatch)) }
            }
        }
    }

    private fun canMatchDraft(note: NoteJobState?): Boolean {
        // While Stop saves a checkpoint the open form still belongs to the last published draft.
        val run = when (val phase = note?.phase) {
            is JobPhase.Transcribing -> phase
            is JobPhase.Stopping -> phase.last
            else -> null
        }
        return if (run == null) note != null else run.draft.namingOpen && !run.progress.matchingSkipped
    }

    /** Opens the Name sheet for [speakerId], or the read-only message when renaming is not allowed now. */
    private suspend fun openNaming(speakerId: String, restoring: Boolean = false) {
        val core = core.filterNotNull().first { !restoring || it.details != null && it.shownLoaded }
        val details = core.details ?: return
        NoteMapping.readOnly(details, core.mode, core.namingOpen)?.let { return showReadOnly(it) }
        val input = namingInput(core, details, speakerId)
        if (input == null) {
            saved[KEY_NAME_SHEET] = null
            return
        }
        var naming = SpeakerNaming.open(input)
        saved.get<String>(KEY_NAME_TEXT)?.takeIf { restoring }?.let {
            naming = SpeakerNaming.reduce(naming, NamingEvent.NameChanged(it)).state ?: naming
        }
        saved[KEY_NAME_SHEET] = speakerId
        saved[KEY_NAME_TEXT] = naming.name
        // Speaker IDs are local to the transcript. A finished transcript can reuse the same IDs.
        val originalJob = if (restoring) saved.get<Long>(KEY_NAME_DRAFT) else null
        val draftJob = originalJob ?: core.job?.job?.enqueuedAt?.takeIf { input.draft }
        val generation = if (originalJob != null) {
            saved.get<String>(KEY_NAME_GENERATION)
        } else {
            core.draft?.generation?.takeIf { input.draft }
        }
        saved[KEY_NAME_DRAFT] = draftJob
        saved[KEY_NAME_GENERATION] = generation
        val session = NamingSession.of(naming, core.shown().rowSpeakers).copy(
            draftEnqueuedAt = draftJob,
            draftGeneration = generation,
        )
        savingNames = null
        local.update { it.copy(sheet = SheetKind.NAME, naming = session) }
    }

    private suspend fun namingInput(core: Core, details: NoteDetails, speakerId: String): NamingInput? {
        val input = if (NoteMapping.showsDraft(core.mode)) {
            draftInput(core, speakerId)
        } else {
            sealedInput(core, details, speakerId)
        }
        // Core can still contain the pre-Settings list. While the sheet is open, followNamingVoices keeps people
        // live. Read it after all suspending work so a new form cannot miss a refresh during the switch.
        val savedVoices = people.value
        return input?.copy(voices = savedVoices.voices.map { it.voice }, voicesReadOnly = savedVoices.readOnly)
    }

    /**
     * A chip of the speaker row (D112 / L-86): the form of [speakerId], kept as it was left, or a new one. The
     * changes made in the other forms stay.
     */
    private suspend fun selectSpeaker(speakerId: String) {
        val session = local.value.naming ?: return
        if (session.active == speakerId) return
        ports.stopSample()
        val next = session.forms[speakerId]?.let(session::show) ?: run {
            val core = core.filterNotNull().first()
            val details = core.details ?: return
            if (!core.sameTranscript(session)) return keepNamingEdit()
            val input = namingInput(core, details, speakerId) ?: return
            if (local.value.naming !== session) return
            session.show(SpeakerNaming.open(input))
        }
        editNaming(next)
    }

    /** A new edit or a speaker switch keeps the sheet open. Refreshing models or saved voices does not. */
    private fun editNaming(next: NamingSession) {
        if (next != local.value.naming) savingNames?.edited = true
        saved[KEY_NAME_SHEET] = next.active
        saved[KEY_NAME_TEXT] = next.form.name
        local.update { it.copy(naming = next) }
    }

    private suspend fun sealedInput(core: Core, details: NoteDetails, speakerId: String): NamingInput? {
        val variant = NoteMapping.selected(details) ?: return null
        val speakers = details.speakers.filter { it.variantId == variant.variantId }
        val speaker = speakers.firstOrNull { it.speakerId == speakerId } ?: return null
        val transcript = core.shown()
        val tones = transcript.speakerMetadata.mapValues { it.value.tone }
        val print = runCatching { ports.prints(noteId, variant.variantId)[speakerId] }.getOrNull()
        val sample = speaker.sampleStartMs?.let { start ->
            speaker.sampleEndMs?.let { end -> SampleWindow(start, end) }
        }
        val targets = speakers.filter { it.speakerId != speakerId && it.wordCount > 0 }.sortedBy { it.ordinal }.map {
            MergeTargetUi(it.speakerId, NoteTranscripts.name(it), tones[it.speakerId] ?: AMBER, it.speakingMs)
        }
        val live = livePlayer()
        return NamingInput(
            speakerId = speakerId,
            label = NoteTranscripts.name(speaker),
            quote = withContext(compute) { transcript.namingQuote(speakerId) },
            tone = tones[speakerId] ?: AMBER,
            speakingMs = speaker.speakingMs,
            sample = sample,
            draft = false,
            print = print?.embedding,
            printSeconds = print?.seconds ?: 0.0,
            match = print?.match,
            voiceModelReady = ports.voiceModelReady.first(),
            rememberDefault = ports.rememberVoices.first(),
            mergeTargets = targets,
            sealedVersions = MergeVersionsUi(shown = variant.ordinal + 1, added = details.variants.size + 1),
            canSample = live,
            background = speaker.background,
            canBackground = true,
        )
    }

    private suspend fun draftInput(core: Core, speakerId: String): NamingInput? {
        val draft = core.draft ?: return null
        val speakers = draft.transcript.speakerMetadata
        val speaker = speakers[speakerId] ?: return null
        val stats = SpeakerStats.of(draft.words)
        val targets = speakers.filterKeys { it != speakerId }.map { (id, metadata) ->
            MergeTargetUi(id, metadata.name, metadata.tone, stats[id]?.speakingMs ?: 0)
        }
        val modelReady = ports.voiceModelReady.first()
        return NamingInput(
            speakerId = speakerId,
            label = speaker.name,
            quote = withContext(compute) { draft.transcript.namingQuote(speakerId) },
            tone = speaker.tone,
            speakingMs = stats[speakerId]?.speakingMs ?: 0,
            sample = stats[speakerId]?.sample,
            draft = true,
            willHavePrint = modelReady && canMatchDraft(core.job),
            match = draft.live[speakerId],
            voiceModelReady = modelReady,
            rememberDefault = ports.rememberVoices.first(),
            remembered = draft.rememberChoice(speakerId),
            mergeTargets = targets,
            canSample = livePlayer() && core.mode !is NoteMode.Processing,
        )
    }

    private fun livePlayer(): Boolean = ports.playback.value.let { it.noteId == noteId && !it.failed }

    @Suppress("CyclomaticComplexMethod") // one branch per Name sheet event
    private fun nameSheet(event: NameSheetEvent) {
        val naming = local.value.naming?.form ?: return
        if (event == NameSheetEvent.OpenSettings) {
            ports.stopSample()
            // The sheet stays in the state: it shows again when the user comes back from Settings.
            emit(NoteEffect.OpenSettings)
            return
        }
        val mapped = when (event) {
            is NameSheetEvent.NameChanged -> NamingEvent.NameChanged(event.text)
            NameSheetEvent.PlaySample ->
                if (ports.playback.value.sample) NamingEvent.StopSample else NamingEvent.PlaySample
            NameSheetEvent.StopSample -> NamingEvent.StopSample
            is NameSheetEvent.PickVoice -> NamingEvent.PickVoice(event.voiceId)
            NameSheetEvent.ShowAll -> NamingEvent.ShowAll
            NameSheetEvent.SamePerson -> NamingEvent.SamePerson
            NameSheetEvent.SomeoneElse -> if (SpeakerNaming.samePerson(naming) != null) {
                NamingEvent.SomeoneElse
            } else {
                NamingEvent.KeepSaved
            }
            NameSheetEvent.RenameSaved -> NamingEvent.RenameSaved
            NameSheetEvent.NotName -> NamingEvent.NotThisPerson
            is NameSheetEvent.RememberChanged -> NamingEvent.RememberToggled(event.remember)
            NameSheetEvent.MergeInto -> {
                ports.stopSample()
                NamingEvent.MergeInto
            }
            is NameSheetEvent.BackgroundChanged -> NamingEvent.BackgroundToggled(event.background)
            is NameSheetEvent.SelectSpeaker -> {
                launch { selectSpeaker(event.speakerId) }
                return
            }
            NameSheetEvent.Cancel -> NamingEvent.Cancel
            NameSheetEvent.Save, NameSheetEvent.SaveBlocked -> NamingEvent.Save
            NameSheetEvent.OpenSettings -> return
        }
        naming(mapped)
    }

    private fun mergeSheet(event: MergeEvent) = naming(
        when (event) {
            is MergeEvent.PickTarget -> NamingEvent.MergeTarget(event.speakerId)
            MergeEvent.Confirm -> NamingEvent.ConfirmMerge
            MergeEvent.CancelConfirm -> NamingEvent.CancelMerge
        },
    )

    private fun mayApply(session: NamingSession, event: NamingEvent): Boolean = when (event) {
        NamingEvent.Save, NamingEvent.ConfirmMerge, NamingEvent.NotThisPerson -> when {
            savingNames != null -> false
            core.value?.sameTranscript(session) == true -> true
            else -> {
                keepNamingEdit()
                false
            }
        }
        else -> true
    }

    private fun naming(event: NamingEvent) {
        val naming = local.value.naming ?: return
        if (!mayApply(naming, event)) return
        val result = SpeakerNaming.reduce(naming, event)
        val next = result.session
        if (next == null && event == NamingEvent.Save && naming.form.input.draft) {
            saveDraft(naming, result.effects)
            return
        }
        if (next == null) {
            closeSheet()
        } else {
            editNaming(next)
        }
        val effects = result.effects.filter { it != NamingEffect.Close && it != NamingEffect.FocusQuestion }
        val (playback, edits) = effects.partition { it is NamingEffect.PlayRange || it is NamingEffect.StopSample }
        playback.forEach { effect ->
            when (effect) {
                is NamingEffect.PlayRange -> ports.playRange(noteId, effect.startMs, effect.endMs)
                NamingEffect.StopSample -> ports.stopSample()
                else -> Unit
            }
        }
        if (edits.isNotEmpty()) launch { apply(edits, naming.takeIf { event == NamingEvent.Save }) }
    }

    /**
     * Carries out the sheet's effects in order; a refused sealed edit shows why. The names and background voices of
     * every speaker go into the document in one write, before the voice effects. After a Save ([saved] is the
     * session that was saved) that switched a background voice on, one snackbar sums the change up with Undo.
     */
    private suspend fun apply(effects: List<NamingEffect>, saved: NamingSession? = null) {
        val details = details.value?.details ?: return
        val variant = NoteMapping.selected(details)?.variantId
        val draft = ports.draft(noteId)
        val labels = effects.filterIsInstance<NamingEffect.Relabel>().associate { it.speakerId to it.label }
        val background = effects.filterIsInstance<NamingEffect.Background>().associate { it.speakerId to it.background }
        val undo = saved?.let { SpeakerUndo.of(it, effects, variant, ::speakerName) }
        val recorder = saved?.let(SpeakerUndo::Recorder)
        if (labels.isNotEmpty() || background.isNotEmpty()) {
            refusal(ports.relabel(noteId, labels, background))?.let {
                showReadOnly(it)
                return
            }
        }
        for (effect in effects) {
            val savedEffect = if (effect is NamingEffect.MoveEnrolments) {
                // Later enrolments depend on the source having been released by this move.
                val moved = variant?.let { ports.moveEnrolments(noteId, it, effect.bindings) }
                if (moved != null) recorder?.onMoved(effect.bindings, moved)
                moved != null
            } else {
                val refused = applyEffect(effect, details, variant, draft, recorder)
                if (refused != null) showReadOnly(refused)
                refused == null
            }
            if (!savedEffect) break
        }
        printsVersion.update { it + 1 }
        undo?.copy(voiceOps = recorder?.ops().orEmpty())?.takeIf { it.summary != null }?.let(::offerUndo)
    }

    private suspend fun applyEffect(
        effect: NamingEffect,
        details: NoteDetails,
        variant: String?,
        draft: DraftNaming,
        recorder: SpeakerUndo.Recorder?,
    ): ReadOnlyReason? = when (effect) {
        is NamingEffect.Relabel, is NamingEffect.Background -> null
        is NamingEffect.Reject -> reject(effect, details, variant, draft)
        is NamingEffect.MergeSealed -> mergeSealed(effect, variant)
        else -> {
            applyOther(effect, variant, draft, recorder)
            null
        }
    }

    /** How [name] reads in the snackbar: a placeholder without a stored label is "Speaker N" in the UI language. */
    private fun speakerName(name: SpeakerNameUi): String = when (name) {
        is SpeakerNameUi.Named -> name.text
        is SpeakerNameUi.Placeholder -> name.stored ?: ports.placeholderLabel(name.number)
    }

    /** The speakers' Undo snackbar (D112 / L-86), reusing the trash snackbar. */
    private fun offerUndo(undo: SpeakerUndo) {
        val summary = undo.summary ?: return
        pendingUndo = undo
        val snackbar = SnackbarSpec(
            kind = summary.kind,
            text = summary.name,
            count = summary.count,
            undo = true,
            durationMs = ports.snackbarTimeoutMs(),
            id = ++snackbarCount,
        )
        local.update { it.copy(snackbar = snackbar) }
    }

    /** Undo: every speaker of that Save goes back to its name and background state, and its voice changes back. */
    private fun undoSpeakers() {
        val undo = pendingUndo ?: return
        pendingUndo = null
        local.update { it.copy(snackbar = null) }
        launch {
            refusal(ports.relabel(noteId, undo.labels, undo.background))?.let { return@launch showReadOnly(it) }
            val variant = undo.variantId
            if (variant != null) {
                undo.voiceOps.asReversed().forEach { replayVoiceUndo(variant, it) }
            }
            printsVersion.update { it + 1 }
        }
    }

    private suspend fun replayVoiceUndo(variant: String, op: VoiceUndoOp) {
        when (op) {
            is VoiceUndoOp.Unenrol -> {
                ports.unenrol(noteId, variant, op.speakerId)
                op.previousMatch?.let { ports.setMatch(noteId, variant, op.speakerId, it) }
            }
            is VoiceUndoOp.RestoreUnenrol -> ports.restoreUnenrol(op.rollback)
            is VoiceUndoOp.MoveEnrolments -> ports.moveEnrolments(noteId, variant, op.bindings)
            is VoiceUndoOp.RestoreMatch -> ports.setMatch(noteId, variant, op.speakerId, op.match)
            is VoiceUndoOp.RenameVoice -> ports.renameVoice(op.voiceId, op.previousName)
        }
    }

    /** The remaining effects, after the draft or sealed names have been handled. */
    private suspend fun applyOther(
        effect: NamingEffect,
        variant: String?,
        draft: DraftNaming,
        recorder: SpeakerUndo.Recorder?,
    ) {
        when (effect) {
            is NamingEffect.RememberVoice -> applyRemember(effect, variant, recorder)
            is NamingEffect.RenameVoice -> {
                if (ports.renameVoice(effect.voiceId, effect.name) == VoiceEdit.Done) {
                    recorder?.onRenamedVoice(effect.voiceId, effect.name)
                }
            }
            is NamingEffect.ClearMatch -> variant?.let {
                if (ports.setMatch(noteId, it, effect.speakerId, null)) recorder?.onClearedMatch(effect.speakerId)
            }
            is NamingEffect.Unenrol -> variant?.let {
                ports.unenrolWithRollback(noteId, it, effect.speakerId).second?.let { rollback ->
                    recorder?.onUnenrolled(effect.speakerId, rollback)
                }
            }
            is NamingEffect.MergeDraft -> draft.merge(effect.source, effect.target, effect.targetLabel)
            is NamingEffect.DraftName -> error("Draft names must be saved together")
            is NamingEffect.PlayRange, NamingEffect.StopSample, is NamingEffect.Relabel, is NamingEffect.Reject,
            is NamingEffect.MergeSealed, is NamingEffect.Background, NamingEffect.FocusQuestion,
            is NamingEffect.MoveEnrolments, NamingEffect.Close -> Unit
        }
    }

    private suspend fun applyRemember(
        effect: NamingEffect.RememberVoice,
        variant: String?,
        recorder: SpeakerUndo.Recorder?,
    ) {
        val target = variant ?: return
        if (ports.enrol(noteId, target, effect.speakerId, effect.voiceId, effect.name) != null) {
            recorder?.onEnrolled(effect.speakerId)
        }
    }

    private fun refusal(outcome: EditOutcome): ReadOnlyReason? = when (outcome) {
        EditOutcome.JobPending -> ReadOnlyReason.JOB_PENDING
        is EditOutcome.NotEditable -> ReadOnlyReason.TRUST
        else -> null.also { if (outcome !is EditOutcome.Done) Log.w(TAG, "Edit ended $outcome") }
    }

    private suspend fun reject(
        effect: NamingEffect.Reject,
        details: NoteDetails,
        variant: String?,
        draft: DraftNaming,
    ): ReadOnlyReason? {
        if (effect.draft) {
            draft.reject(effect.speakerId, effect.voiceId, effect.voiceName)
            return null
        }
        variant ?: return null
        val match = ports.prints(noteId, variant)[effect.speakerId]?.match
        if (effect.unenrol) ports.unenrol(noteId, variant, effect.speakerId)
        val rejected = Match(effect.voiceId, match?.score ?: 0f, Match.State.REJECTED)
        ports.setMatch(noteId, variant, effect.speakerId, rejected)
        if (!effect.restorePlaceholder) return null
        val speaker = details.speakers.firstOrNull { it.variantId == variant && it.speakerId == effect.speakerId }
        val number = speaker?.placeholderNumber ?: ((speaker?.ordinal ?: 0) + 1)
        return refusal(ports.relabel(noteId, mapOf(effect.speakerId to ports.placeholderLabel(number))))
    }

    private suspend fun mergeSealed(effect: NamingEffect.MergeSealed, variant: String?): ReadOnlyReason? {
        variant ?: return null
        val outcome = ports.mergeSpeakers(noteId, variant, effect.source, effect.target)
        val added = (outcome as? EditOutcome.Done)?.variantId
        if (added != null) ports.copyPrints(noteId, variant, added, without = effect.source)
        return refusal(outcome)
    }

    private fun Core.sameTranscript(session: NamingSession): Boolean {
        val draftForm = session.form.input.draft
        if (NoteMapping.showsDraft(mode) != draftForm) return false
        if (!draftForm) return session.draftEnqueuedAt == null
        // Stop prevents opening a new sheet. The last published draft can still accept an existing edit.
        return draft?.namingOpen == true && draft.generation == session.draftGeneration &&
            job != null && job.job.enqueuedAt == session.draftEnqueuedAt
    }

    private fun keepNamingEdit() {
        local.update { it.copy(dialog = NoteDialog.ReadOnly(ReadOnlyReason.DRAFT_CHANGED)) }
    }

    private class PendingNameSave(var edited: Boolean = false)

    private var savingNames: PendingNameSave? = null
    private val draftWrites = Mutex()

    /** Keep the sheet and its saved text until the job accepts the whole edit. */
    private fun saveDraft(session: NamingSession, effects: List<NamingEffect>) {
        val enqueuedAt = session.draftEnqueuedAt ?: return keepNamingEdit()
        val generation = session.draftGeneration ?: return keepNamingEdit()
        val edits = effects.filterIsInstance<NamingEffect.DraftName>()
        val pending = PendingNameSave()
        savingNames = pending
        launch {
            var accepted = false
            try {
                // Dismiss and reopen can overlap an earlier Save. Keep both writes and voice effects in tap order.
                draftWrites.withLock {
                    accepted = ports.draft(noteId).save(enqueuedAt, generation, edits)
                    if (accepted) {
                        effects.filterIsInstance<NamingEffect.RenameVoice>().forEach {
                            ports.renameVoice(it.voiceId, it.name)
                        }
                    }
                }
            } finally {
                // A dismissed/reopened sheet and text typed during the write belong to the user.
                if (savingNames === pending) {
                    savingNames = null
                    if (!accepted) keepNamingEdit() else if (!pending.edited) closeSheet()
                }
            }
        }
    }

    /** "Yes, Luca" on a suggestion card. */
    private suspend fun accept(speakerId: String, voiceId: String) {
        val core = core.filterNotNull().first()
        val details = core.details ?: return
        NoteMapping.readOnly(details, core.mode, core.namingOpen)?.let { return showReadOnly(it) }
        val name = core.people.voices.firstOrNull { it.id == voiceId }?.name ?: return
        if (NoteMapping.showsDraft(core.mode)) {
            val score = core.draft?.scores?.get(speakerId) ?: 1f
            ports.draft(noteId).confirm(speakerId, voiceId, name, score)
            return
        }
        val variant = NoteMapping.selected(details)?.variantId ?: return
        refusal(ports.relabel(noteId, mapOf(speakerId to name)))?.let { return showReadOnly(it) }
        ports.enrol(noteId, variant, speakerId, voiceId, name)
        printsVersion.update { it + 1 }
    }

    /** "Not Luca" on a suggestion card. */
    private suspend fun reject(speakerId: String, voiceId: String) {
        val core = core.filterNotNull().first()
        val details = core.details ?: return
        NoteMapping.readOnly(details, core.mode, core.namingOpen)?.let { return showReadOnly(it) }
        if (NoteMapping.showsDraft(core.mode)) {
            val name = core.people.voices.firstOrNull { it.id == voiceId }?.name
            ports.draft(noteId).reject(speakerId, voiceId, name)
            return
        }
        val variant = NoteMapping.selected(details)?.variantId ?: return
        val score = core.currentSealed?.prints?.get(speakerId)?.match?.score ?: 0f
        ports.setMatch(noteId, variant, speakerId, Match(voiceId, score, Match.State.REJECTED))
        printsVersion.update { it + 1 }
    }

    // Drafts. --------------------------------------------------------------------------------------------------------

    private fun draftSource(job: NoteJobState?): DraftSource = when (job?.state) {
        JobState.RUNNING -> DraftSource.Running
        JobState.PAUSED, JobState.FAILED, JobState.QUEUED -> DraftSource.Saved(job.job.updatedAt)
        else -> DraftSource.None
    }

    private fun runningDraft(): Flow<DraftShown?> = job.map { job ->
        when (val phase = job?.phase) {
            is JobPhase.Transcribing -> phase.draft
            is JobPhase.Stopping -> phase.last?.draft
            else -> null
        }
    }.distinctUntilChanged().flatMapLatest { draft ->
        // Resume can load models or wait before the tracker restores its first publication.
        if (draft == null) savedDraft() else liveDraft(draft)
    }

    private fun draftNames(): Flow<DraftNamesState> = ports.draftNames(noteId)
        .catch { emit(DraftNamesState(CheckpointNames(emptyMap(), emptyMap()), null)) }

    private fun liveDraft(state: DraftState): Flow<DraftShown?> = combine(
        people,
        draftNames(),
    ) { people, names ->
        val voiceNames = people.voices.associate { it.id to it.name }
        val suggestions = state.suggestions.filter { it.voiceId in voiceNames }
            .associate { it.speakerId to SuggestionUi(it.voiceId, it.name) }
        val transcript = NoteTranscripts.draft(
            state.words,
            state.labels,
            state.automatic,
            suggestions,
            state.tentativeFromMs,
            ports::placeholderLabel,
            colourIndices = state.colourIndices,
        )
        DraftShown(
            transcript,
            state.words,
            state.suggestions.associate { it.speakerId to it.score },
            state.namingOpen,
            names.names,
            names.generation,
        )
    }

    private fun savedDraft(): Flow<DraftShown?> = combine(
        draftNames(),
        people,
    ) { names, people -> names to people }
        .mapLatest { (snapshot, people) ->
            val names = snapshot.names
            val draft = runCatching { ports.loadDraft(noteId) }.getOrNull() ?: return@mapLatest null
            val voiceNames = people.voices.associate { it.id to it.name }
            val suggestions = names.live.filterValues { it.state == Match.State.SUGGESTED && it.voiceId in voiceNames }
                .filter { (speaker, match) -> match.voiceId !in names.rejected[speaker].orEmpty() }
                .mapValues { (_, match) -> SuggestionUi(match.voiceId, voiceNames.getValue(match.voiceId)) }
            val automatic = names.automatic.filter { (id, name) -> draft.labels[id] == name }.keys
            val transcript = NoteTranscripts.draft(
                draft.words,
                draft.labels,
                automatic,
                suggestions,
                null,
                ports::placeholderLabel,
                colourIndices = draft.colourIndices,
            )
            DraftShown(
                transcript,
                draft.words,
                names.live.mapValues { it.value.score },
                namingOpen = true,
                names = names,
                generation = snapshot.generation,
            )
        }

    // Helpers. -------------------------------------------------------------------------------------------------------

    private fun wordsKey(details: NoteDetails): WordsKey? = WordsKey.of(details)

    private fun word(entity: WordEntity) = Word(entity.speaker, entity.startMs, entity.endMs, entity.text)

    private fun activeNoteId(state: RecordingState): String? = when (state) {
        is RecordingState.Starting -> state.noteId
        is RecordingState.Active -> state.noteId
        is RecordingState.Finishing -> state.noteId
        else -> null
    }

    private fun recordingTitleOf(state: RecordingState, id: String): String? = when {
        state is RecordingState.Starting && state.noteId == id -> state.title
        state is RecordingState.Active && state.noteId == id -> state.title
        state is RecordingState.Finishing && state.noteId == id -> state.title
        else -> null
    }

    private fun recordingLiveTarget(recorder: RecordingState): RecordingLiveTarget = when {
        recorder is RecordingState.Active && recorder.noteId == noteId ->
            RecordingLiveTarget(forThisNote = true, active = recorder.pause == null)
        recorder is RecordingState.Finishing && recorder.noteId == noteId ->
            RecordingLiveTarget(forThisNote = true, active = false)
        else -> RecordingLiveTarget(forThisNote = false, active = false)
    }

    private fun nextRecordingLive(
        frame: RecordingLiveFrame,
        target: RecordingLiveTarget,
        live: RecordingLiveTranscript?,
    ): RecordingLiveFrame {
        if (!target.forThisNote) return frame
        val matching = live?.takeIf { it.noteId == noteId && it.words.isNotEmpty() } ?: return frame
        val tentativeFromMs = if (target.active) (matching.doneMs - RECORDING_SETTLE_MS).coerceAtLeast(0L) else null
        val reuse = matching.words === frame.words && matching.labels == frame.labels &&
            tentativeFromMs == frame.tentativeFromMs
        val transcript = if (reuse) {
            frame.transcript
        } else {
            NoteTranscripts.draft(
                matching.words,
                labels = matching.labels,
                automatic = matching.labels.keys,
                suggestions = emptyMap(),
                tentativeFromMs = tentativeFromMs,
                placeholderLabel = ports::placeholderLabel,
                renamable = false,
            )
        }
        return RecordingLiveFrame(matching.words, matching.labels, tentativeFromMs, transcript)
    }

    private fun toggleRecordingPause() {
        val active = ports.recording.value as? RecordingState.Active ?: return
        if (active.noteId != noteId) return
        if (active.pause != null) ports.resumeRecording() else ports.pauseRecording()
    }

    private fun finishActiveRecording() {
        val active = ports.recording.value as? RecordingState.Active ?: return
        if (active.noteId != noteId) return
        val title = active.title.ifBlank { details.value?.details?.note?.title }
        ports.finishRecording(title)
    }

    private suspend fun followRecordingEnded() {
        var sawOwn = false
        var lastElapsedMs = 0L
        var lastConsumed: RecordingState.Ended? = null
        ports.recording.collect { recorder ->
            val endedForThisNote = recorder is RecordingState.Ended &&
                (recorder.noteId == noteId || recorder.failedNoteId == noteId)
            when {
                activeNoteId(recorder) == noteId -> {
                    val freshCapture = !sawOwn
                    sawOwn = true
                    lastConsumed = null
                    lastElapsedMs = recordingElapsedOf(recorder, lastElapsedMs)
                    syncActiveRecordingLocal(recorder, freshCapture)
                }
                endedForThisNote && recorder != lastConsumed -> {
                    val observedActive = sawOwn || local.value.recordingEnded is RecordingOutcome.SaveFailed
                    sawOwn = false
                    lastConsumed = recorder
                    ports.dismissRecordingEnded()
                    handleRecordingOutcome(recorder.outcome, lastElapsedMs, observedActive)
                }
            }
        }
    }

    private fun recordingElapsedOf(recorder: RecordingState, fallback: Long): Long = when (recorder) {
        is RecordingState.Active -> recorder.elapsedMs
        is RecordingState.Finishing -> recorder.elapsedMs
        else -> fallback
    }

    private fun syncActiveRecordingLocal(recorder: RecordingState, freshCapture: Boolean) {
        val title = recordingTitleOf(recorder, noteId)
            ?: (recorder as? RecordingState.Active)?.defaultTitle
            ?: local.value.lastTitle
        val resetHandoff = freshCapture && local.value.observedHandoff
        if (local.value.recordingEnded != null || local.value.lastTitle != title || resetHandoff) {
            local.update {
                it.copy(
                    recordingEnded = null,
                    lastTitle = title,
                    observedHandoff = if (freshCapture) false else it.observedHandoff,
                )
            }
        }
    }

    private suspend fun handleRecordingOutcome(
        outcome: RecordingOutcome,
        elapsedMs: Long,
        observedActive: Boolean,
    ) {
        when (outcome) {
            is RecordingOutcome.Saved -> {
                if (outcome.next == AfterFinish.TRANSCRIBE) {
                    val detail = details.value?.details
                    val alreadyHandedOff = detail?.job != null ||
                        detail?.note?.audioKind == AudioKind.DOCUMENT ||
                        local.value.observedHandoff
                    val hold = observedActive && !alreadyHandedOff
                    local.update {
                        it.copy(
                            recordingEnded = null,
                            awaitingTranscription = hold,
                            observedHandoff = false,
                            lastElapsedMs = if (hold) elapsedMs else it.lastElapsedMs,
                        )
                    }
                    if (hold && !runCatching { ports.hasTranscriptionHandoff(noteId) }.getOrDefault(false)) {
                        local.update { it.copy(awaitingTranscription = false) }
                    }
                } else {
                    local.update { it.copy(recordingEnded = null, awaitingTranscription = false) }
                    if (outcome.next == AfterFinish.ASK_CONSENT &&
                        runCatching { ports.modelsMissingForRecording() }.getOrDefault(false)
                    ) {
                        emit(NoteEffect.OpenModelDownload(ModelDownloadKey(noteId)))
                    }
                }
            }
            else -> local.update { it.copy(recordingEnded = outcome, observedHandoff = false) }
        }
    }

    private suspend fun retryRecordingFinalize() {
        val after = ports.retryRecordingFinalize(noteId) ?: return
        handleRecordingOutcome(RecordingOutcome.Saved(after), local.value.lastElapsedMs, observedActive = true)
    }

    private suspend fun followRecordingFailedFinalization() {
        ports.recordingFailedFinalizations
            .map { it[noteId] }
            .distinctUntilChanged()
            .collect { failed ->
                local.update {
                    it.copy(
                        failedFinalization = failed,
                        recordingEnded = if (failed == null && it.recordingEnded is RecordingOutcome.SaveFailed) {
                            null
                        } else {
                            it.recordingEnded
                        },
                    )
                }
            }
    }

    private suspend fun followRecordingTitleFailure() {
        ports.recordingTitleSaveFailed.collect { failure ->
            if (failure?.noteId == noteId) {
                val spec = SnackbarSpec(
                    kind = SnackbarKind.RENAME_FAILED,
                    text = failure.title,
                    undo = true,
                    durationMs = ports.snackbarTimeoutMs(),
                    id = ++snackbarCount,
                )
                local.update { it.copy(snackbar = spec) }
            } else if (local.value.snackbar?.kind == SnackbarKind.RENAME_FAILED) {
                local.update { it.copy(snackbar = null) }
            }
        }
    }

    private fun emit(effect: NoteEffect) {
        effectChannel.trySend(effect)
    }

    /** Runs [block] on the ViewModel scope; a failure is logged, never thrown at the screen. */
    private fun launch(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            Log.w(TAG, "A Note action failed", error)
        }
    }

    override fun onCleared() {
        ports.leavePlayer(noteId)
    }

    companion object {
        /** The words loaded before the rest: more than a screen of turns. */
        const val FIRST_PAGE = 400

        /** How long the rest of the words waits for the first turns on the screen (a screen that is not shown). */
        const val FIRST_TURNS_WAIT_MS = 1_000L

        const val SKIP_MS = 10_000L
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val RECORDING_SETTLE_MS = 2_000L
        private const val TAG = "ZirmetoNote"
        private val AMBER = SpeakerTone.Unnamed

        private const val KEY_SEARCH = "search"
        private const val KEY_EXPORT = "export"
        private const val KEY_NAME_SHEET = "nameSheet"
        private const val KEY_NAME_TEXT = "nameText"
        private const val KEY_NAME_DRAFT = "nameDraft"
        private const val KEY_NAME_GENERATION = "nameDraftGeneration"
        private const val KEY_STARTED = "started"
        private const val KEY_SHEET = "sheet"
        private const val KEY_DIALOG = "dialog"
        private const val KEY_DIALOG_TITLE = "dialogTitle"
        private const val DIALOG_RENAME = "rename"
        private const val DIALOG_START_OVER = "startOver"
        private const val DIALOG_FRESH = "transcribeFresh"
        private const val DIALOG_STOP_AND_TRASH = "stopAndTrash"
        private const val DIALOG_READ_ONLY = "readOnly:"
        private const val DIALOG_SET_DATE_TIME = "setDateTime"
    }
}
