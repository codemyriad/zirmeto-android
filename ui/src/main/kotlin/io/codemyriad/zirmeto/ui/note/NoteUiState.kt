package io.codemyriad.zirmeto.ui.note

import androidx.compose.runtime.Immutable
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.ProcessingCardUi
import io.codemyriad.zirmeto.ui.components.SnackbarSpec
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.recording.RecordingHint
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import java.time.LocalTime

/**
 * The Note screen (boards 02 and 03, features.md section 3; ui.md section 7). One destination with modes.
 *
 * - [subtitle] is "Today, 10:02 · 48:13"; shown in the scrolling meeting header in Reading mode.
 * - [readOnlyReason] is set while the sealed transcript cannot be renamed, merged or switched (and, for SAVING,
 *   while the draft cannot be named). The screen does not draw it and does not block anything for it: the speaker
 *   headers, the suggestion card buttons and the version chip stay active and send their events. The ViewModel
 *   answers a blocked event with [NoteDialog.ReadOnly] and this reason, which shows the reason's message.
 * - [chips], [turns], [activeWord], [playback] and [search] belong to the transcript; [banners] come before it
 *   (trust, failure, pause and download banners).
 * - [sheet] and [dialog] are the open overlay; [notificationsOff] switches the progress footnote.
 * - [snackbar] ("Saved “<file>”", "Couldn't save the file") is an addition to ui.md section 7: exports finish on
 *   this screen.
 * - [noWords] is true when the sealed transcript has loaded and has no words. With no [turns], the transcript pane
 *   then shows "No speech". It stays false while the transcript loads and for a transcript that cannot be read, so
 *   that the pane does not say "No speech" for those (an addition to ui.md section 7).
 */
@Immutable
data class NoteUiState(
    val noteId: String,
    val title: String,
    val subtitle: NoteSubtitleUi? = null,
    val mode: NoteMode,
    val readOnlyReason: ReadOnlyReason? = null,
    val chips: NoteChipsUi? = null,
    val banners: ImmutableList<BannerSpec> = persistentListOf(),
    val turns: ImmutableList<TurnUi> = persistentListOf(),
    val meetingSpeakers: ImmutableList<MeetingSpeakerUi> = persistentListOf(),
    /** D116 (D-1290): marked moments sorted ascending by `atMs`, shown in the collapsible card above the transcript. */
    val moments: ImmutableList<MarkedMomentUi> = persistentListOf(),
    val activeWord: WordRef? = null,
    val playback: PlaybackUi? = null,
    val search: TranscriptSearchUi? = null,
    val sheet: NoteSheet? = null,
    val dialog: NoteDialog? = null,
    val notificationsOff: Boolean = false,
    val snackbar: SnackbarSpec? = null,
    val noWords: Boolean = false,
    val documentKind: DocumentKindUi = DocumentKindUi.Document,
)

/**
 * The top bar and meeting header subtitle: "<day>, <time> · <duration>", followed for a note not recorded on this
 * device by its [provenance] (L-10, D99: "… · Imported", or "… · Imported · Transcribed on another device").
 */
@Immutable
data class NoteSubtitleUi(
    val day: DayLabel,
    val time: LocalTime,
    val durationMs: Long,
    val recordedLabel: String? = null,
    val provenance: ProvenanceUi? = null,
)

/**
 * How an imported note came here (zirmeto-ux `format.previewSubtitle.received` and `.importedOtherDevice`): any
 * imported note, or an imported Zirmeto file whose transcript on screen was made on another device.
 */
enum class ProvenanceUi { IMPORTED, IMPORTED_OTHER_DEVICE }

/** The mode of the Note screen (features.md section 3, table; D130). */
sealed interface NoteMode {
    data object Loading : NoteMode

    /** An active or stopping recording on the unified Meeting screen (D130). */
    @Immutable
    data class Recording(val recording: RecordingBarUi) : NoteMode

    /** A plain note or one without consent: the PLAIN_AUDIO banner and the player. */
    data object AudioOnly : NoteMode

    /** A queued job: the Queued card ([ahead] notes before it); over a document, the Read & listen content follows. */
    @Immutable
    data class Queued(val ahead: Int, val overDocument: Boolean) : NoteMode

    /** A running job: the progress card and draft. [stopBusy] prevents repeat Stop while checkpointing ends. */
    @Immutable
    data class Processing(val card: ProcessingCardUi, val stopBusy: Boolean = false) : NoteMode

    /** A paused job at [doneMs] of [totalMs]: the pause banner, the read-only draft and the player. */
    @Immutable
    data class Paused(val doneMs: Long, val totalMs: Long, val hasCheckpoint: Boolean) : NoteMode

    /** A failed job: the failure banner; over a document, the Read & listen content follows. */
    @Immutable
    data class Failed(val overDocument: Boolean) : NoteMode

    /** A document and no job: board 03. */
    data object Reading : NoteMode

    /** The audio cannot play: the UNPLAYABLE banner, no player. */
    data object Unplayable : NoteMode
}

/** Why the sealed transcript is read-only, and the message a rename or merge attempt shows. */
enum class ReadOnlyReason {
    /** "Wait until transcription finishes" (a job row exists for a document note). */
    JOB_PENDING,

    /** "Fix the transcript first: Transcribe again" (trust other than OK). */
    TRUST,

    /**
     * "Saving — you can rename when it's done" (the job reached the attribute step; draft naming is closed). An
     * addition to ui.md section 7 (features.md section 3.1).
     */
    SAVING,

    /** The name sheet outlived its draft or the job could no longer accept the edit. */
    DRAFT_CHANGED,
}

/** The chips row of Read & listen: trust chip, version chip (2 or more readable variants) and the speaker count. */
@Immutable
data class NoteChipsUi(val trust: TrustUi, val version: VersionChipUi? = null, val speakers: Int)

/** One row in the collapsible Marked moments card above the transcript (D116, D-1290). */
@Immutable
data class MarkedMomentUi(
    val id: String,
    val atMs: Long,
    val label: String? = null,
    val speakerLabel: String? = null,
    val previewText: String? = null,
)

/** "Version [index] of [count]" plus the suffix of [kind]. */
@Immutable
data class VersionChipUi(val index: Int, val count: Int, val kind: VersionKindUi)

/**
 * The player: [positionMs] of [durationMs] at [speed] (1 = normal; the speed button shows it); [following] is false
 * while auto-follow is paused (the Follow chip shows).
 * [anchor] is set while this note plays and no seek is dragged: the transcript extrapolates it every frame, so the
 * active word changes at its start rather than at the next published position.
 */
@Immutable
data class PlaybackUi(
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val following: Boolean = true,
    val anchor: PlaybackAnchor? = null,
    val speed: Float = 1f,
)

/**
 * In-note search: the [query] and its [matches] in text order; [current] indexes [matches] ("2 of 7" shows
 * `current + 1` of [total]; 0 matches show "No matches"). [matches] is an addition to ui.md section 7, which gives
 * only (query, current, total): the screen needs the ranges to draw the hits.
 *
 * [query] is the text of a field. The field keeps its own copy and sends each change as [NoteEvent.SearchQuery]; it
 * takes a different text from the state only when that text is not one it sent (SyncedText). Thus the
 * ViewModel can update this value through its StateFlow.
 */
@Immutable
data class TranscriptSearchUi(
    val query: String,
    val matches: ImmutableList<TranscriptMatch> = persistentListOf(),
    val current: Int = 0,
) {
    val total: Int get() = matches.size
}

/** One search hit: a character [range] of the paragraph text (`turnText`) of turn [turnId]. */
@Immutable
data class TranscriptMatch(val turnId: String, val range: IntRange)

/** The open sheet of the Note screen. [Info] is drawn as a dialog (ui.md section 8). */
sealed interface NoteSheet {
    @Immutable
    data class Actions(val ui: NoteActionsUi) : NoteSheet

    @Immutable
    data class NameSpeaker(val ui: NameSheetUi) : NoteSheet

    @Immutable
    data class Merge(val ui: MergeUi) : NoteSheet

    @Immutable
    data class Versions(val ui: VersionsUi) : NoteSheet

    @Immutable
    data class Info(val ui: InfoUi) : NoteSheet

    /** The one voices question (D103, L-60), over the first meeting with more than one speaker. */
    data class VoicesQuestion(val saving: Boolean = false, val error: Boolean = false) : NoteSheet
}

/** The open dialog of the Note screen. */
sealed interface NoteDialog {
    /** Rename the note; [title] is the current title. */
    @Immutable
    data class Rename(val title: String) : NoteDialog

    /** "Start over? The draft so far is discarded. Your recording is kept." */
    data object StartOver : NoteDialog

    /** "Transcribe again? Earlier versions can't be kept because the audio changed." (a non-OK document). */
    data object TranscribeFresh : NoteDialog

    /** "Stop transcription and move to trash?" (Move to trash while the job runs). */
    data object StopAndTrash : NoteDialog

    /** "When was this recorded?" (D112, L-87), a sheet opened from the actions sheet. */
    @Immutable
    data class SetDateTime(val ui: SetDateTimeUi) : NoteDialog

    /** A rename, merge or version change that [reason] does not allow. */
    @Immutable
    data class ReadOnly(val reason: ReadOnlyReason) : NoteDialog
}

/** Existing transcript metadata in first-speech order; no separate speaker identity or colour allocation. */
@Immutable
data class MeetingSpeakerUi(
    val id: String,
    val name: SpeakerNameUi,
    val tone: SpeakerTone,
    val auto: Boolean = false,
    val startMs: Long = 0,
)

/** Live capture state shown in the unified Meeting screen's recording strip and bottom dock (D130). */
@Immutable
data class RecordingBarUi(
    val phase: RecordingPhase,
    val elapsedMs: Long,
    val levels: WaveformLevels = WaveformLevels.Empty,
    val hint: RecordingHint? = null,
)

/** Modes that render the live or saved draft list rather than a sealed document. */
internal fun NoteUiState.showsDraftList(): Boolean = mode is NoteMode.Recording || mode is NoteMode.Processing ||
    mode is NoteMode.Paused ||
    (mode is NoteMode.Failed && !mode.overDocument) ||
    (mode is NoteMode.Queued && !mode.overDocument && turns.isNotEmpty())

/** Reading and draft modes share the unified Meeting top bar, header, and transcript canvas. */
internal fun NoteUiState.usesMeetingLayout(): Boolean = mode == NoteMode.Reading || showsDraftList()
