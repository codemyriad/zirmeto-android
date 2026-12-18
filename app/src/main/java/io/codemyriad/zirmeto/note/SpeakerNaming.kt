package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.NameMatch
import io.codemyriad.zirmeto.core.speakers.SampleWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.SpeakerTint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.core.speakers.VoiceStaleness
import io.codemyriad.zirmeto.core.speakers.Voiceprints
import io.codemyriad.zirmeto.data.voices.VoiceBinding
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.note.MergeTargetUi
import io.codemyriad.zirmeto.ui.note.MergeUi
import io.codemyriad.zirmeto.ui.note.MergeVersionsUi
import io.codemyriad.zirmeto.ui.note.NameSheetUi
import io.codemyriad.zirmeto.ui.note.RememberReason
import io.codemyriad.zirmeto.ui.note.SaveState
import io.codemyriad.zirmeto.ui.note.SpeakerChipUi
import io.codemyriad.zirmeto.ui.note.VoiceOptionUi
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.toImmutableList

/**
 * What the Name a speaker sheet knows about one speaker when it opens (features.md section 4).
 *
 * - [label] is the label as shown; a [SpeakerNameUi.Named] label is also the stored label.
 * - [draft] is true while the job runs or is paused (naming open): the save goes to `DraftNames`.
 * - [print] is the speaker's voiceprint (sealed notes only); [printSeconds] its speech. [willHavePrint] says that a
 *   draft speaker gets a print at the end of the job (the voiceprint model is installed).
 * - [match] is the speaker's link (sealed) or live match (draft) to a saved voice, with [autoName] true when the
 *   label comes from an AUTO match.
 * - [voices] are the saved people; [voicesReadOnly] when `people.json` cannot be changed.
 * - [rememberDefault] is "Remember people I name" (D103, the voices question): whether Remember starts on for a
 *   speaker not yet bound to a saved voice.
 * - [mergeTargets] are the other speakers of the shown transcript; [sealedVersions] the versions of a sealed merge.
 * - [canSample] is false when no player is open (the Transcribing mode has none).
 * - [background] is whether the file marks the speaker as a background voice (zirmeto-ux D112 / L-86);
 *   [canBackground] shows the switch (sealed notes only: a running job's draft names have no such flag).
 */
data class NamingInput(
    val speakerId: String,
    val label: SpeakerNameUi,
    val tone: SpeakerTone,
    val speakingMs: Long,
    val sample: SampleWindow?,
    val draft: Boolean,
    val print: FloatArray? = null,
    val printSeconds: Double = 0.0,
    val willHavePrint: Boolean = false,
    val match: Match? = null,
    val voices: List<Voice> = emptyList(),
    val voicesReadOnly: Boolean = false,
    val voiceModelReady: Boolean = true,
    val rememberDefault: Boolean = true,
    /** An explicit draft choice, when this speaker was already named; it wins over the global default. */
    val remembered: Boolean? = null,
    val mergeTargets: List<MergeTargetUi> = emptyList(),
    val sealedVersions: MergeVersionsUi? = null,
    val canSample: Boolean = true,
    val quote: String = "",
    val background: Boolean = false,
    val canBackground: Boolean = false,
) {
    /** The stored name, or null for a placeholder speaker. */
    val namedLabel: String? get() = (label as? SpeakerNameUi.Named)?.text

    /** A print exists for the same-person question and the Remember checkbox. */
    val hasPrint: Boolean get() = if (draft) willHavePrint else print != null

    @Suppress("CyclomaticComplexMethod") // field by field, with the print compared by content
    override fun equals(other: Any?): Boolean = this === other ||
        other is NamingInput && speakerId == other.speakerId && label == other.label && tone == other.tone &&
        speakingMs == other.speakingMs && sample == other.sample && draft == other.draft &&
        print contentEquals other.print && printSeconds == other.printSeconds &&
        willHavePrint == other.willHavePrint && match == other.match && voices == other.voices &&
        voicesReadOnly == other.voicesReadOnly && voiceModelReady == other.voiceModelReady &&
        rememberDefault == other.rememberDefault && remembered == other.remembered &&
        mergeTargets == other.mergeTargets && sealedVersions == other.sealedVersions && canSample == other.canSample &&
        quote == other.quote && background == other.background && canBackground == other.canBackground

    override fun hashCode(): Int = speakerId.hashCode() * HASH + label.hashCode()

    private companion object {
        const val HASH = 31
    }
}

/**
 * The open sheet: the typed [name], the saved voice it is bound to ([boundVoiceId]), the Remember checkbox, the
 * answers given so far, and the Merge step ([merge]: null while the Name sheet shows; an empty [MergeStep] for the
 * list; a target for the confirmation). [initialName] and [initialBound] are the values at open, for the Save rule.
 */
data class NamingState(
    val input: NamingInput,
    val name: String,
    val boundVoiceId: String?,
    val remember: Boolean,
    val initialName: String,
    val initialBound: String?,
    val initialRemember: Boolean,
    val showAll: Boolean = false,
    /** The normalised name the user answered "Someone else" to: the question stays closed for it. */
    val declinedSamePerson: String? = null,
    /** The answer to "Also rename the saved voice?": true renames it, false keeps it (someone else). */
    val renameAnswer: Boolean? = null,
    val merge: MergeStep? = null,
    /** The Background voice switch; it starts as the file has it ([NamingInput.background]). */
    val background: Boolean = input.background,
)

/**
 * The open sheet with its speaker row (zirmeto-ux D112 / L-86): every speaker of the shown transcript in [chips], in
 * the order of the names under the meeting title, and one form per speaker visited so far in [forms]. [active] is the
 * speaker whose form shows. Each form keeps its changes while the user moves between speakers; one Save applies them
 * all.
 */
data class NamingSession(
    val chips: List<SessionChip>,
    val forms: Map<String, NamingState>,
    val active: String,
    /** Identity of the draft that supplied the speaker IDs. Resume may move its queue position. */
    val draftEnqueuedAt: Long? = null,
    val draftGeneration: String? = null,
) {
    val form: NamingState get() = forms.getValue(active)

    /** [state] as the form of its speaker, shown. */
    fun show(state: NamingState): NamingSession =
        copy(forms = forms + (state.input.speakerId to state), active = state.input.speakerId)

    /** Refresh eligibility on every visited form without changing its name, choices or saved voice binding. */
    fun withVoiceModel(ready: Boolean, canMatch: Boolean): NamingSession = copy(
        forms = forms.mapValues { (_, state) ->
            val input = state.input.copy(
                voiceModelReady = ready,
                willHavePrint = state.input.draft && ready && canMatch,
            )
            state.copy(input = input)
        },
    )

    /** Forget removes the binding, never the typed name. Consent to one person cannot create another. */
    fun withSavedVoices(voices: List<Voice>, readOnly: Boolean, removed: Set<String>): NamingSession = copy(
        forms = forms.mapValues { (_, state) ->
            val input = state.input
            val match = input.match?.takeUnless { it.voiceId in removed }
            val lost = when {
                removed.isEmpty() -> false
                state.boundVoiceId != null -> state.boundVoiceId in removed
                else -> state.initialBound in removed || match != input.match || SpeakerNaming.samePerson(state)?.id in removed
            }
            state.copy(
                input = input.copy(voices = voices, voicesReadOnly = readOnly, match = match),
                boundVoiceId = state.boundVoiceId?.takeUnless { it in removed },
                initialBound = state.initialBound?.takeUnless { it in removed },
                remember = state.remember && !lost,
                initialRemember = state.initialRemember && !lost,
                renameAnswer = state.renameAnswer.takeIf { match != null },
            )
        },
    )

    /** A later read can invalidate a print, but must never substitute another speaker's print. */
    fun retainingPrints(prints: Map<String, SpeakerPrint>): NamingSession = copy(
        forms = forms.mapValues { (id, state) ->
            val print = state.input.print
            if (print == null || print.contentEquals(prints[id]?.embedding)) {
                state
            } else {
                state.copy(
                    input = state.input.copy(print = null, printSeconds = 0.0, match = null),
                    remember = false,
                    initialRemember = false,
                )
            }
        },
    )

    companion object {
        fun of(state: NamingState, chips: List<SessionChip>): NamingSession =
            NamingSession(chips, mapOf(state.input.speakerId to state), state.input.speakerId)
    }
}

/** One speaker of the row as stored: its label, colour and whether it is a background voice. */
data class SessionChip(
    val speakerId: String,
    val label: SpeakerNameUi,
    val tone: SpeakerTone,
    val background: Boolean = false,
)

/** What one form would save. */
enum class FormChange {
    NONE,
    READY,

    /** A question is open: answer it first. */
    BLOCKED,
}

/** The Merge sheet: [target] null shows the list of speakers, a speaker id shows the confirmation. */
data class MergeStep(val target: String? = null)

/** What the sheet asks for (features.md section 4). The screen's events map onto these. */
sealed interface NamingEvent {
    data class NameChanged(val text: String) : NamingEvent

    data class PickVoice(val voiceId: String) : NamingEvent

    data object ShowAll : NamingEvent

    /** "Same person" in the same-person question. */
    data object SamePerson : NamingEvent

    /** "Someone else" in the same-person question: Save makes a new voice. */
    data object SomeoneElse : NamingEvent

    /** "Rename saved voice" in the rename-saved question. */
    data object RenameSaved : NamingEvent

    /** "Someone else" in the rename-saved question: the saved voice keeps its name, this speaker is someone else. */
    data object KeepSaved : NamingEvent

    /** "Not <name>?". */
    data object NotThisPerson : NamingEvent

    data class RememberToggled(val remember: Boolean) : NamingEvent

    /** The Background voice card (D112 / L-86). */
    data class BackgroundToggled(val background: Boolean) : NamingEvent

    data object PlaySample : NamingEvent

    data object StopSample : NamingEvent

    /** "Merge into…": the list of the other speakers. */
    data object MergeInto : NamingEvent

    /** A row of the Merge list: the confirmation for [speakerId]. */
    data class MergeTarget(val speakerId: String) : NamingEvent

    /** The confirmation's Cancel: back to the list. */
    data object CancelMerge : NamingEvent

    data object ConfirmMerge : NamingEvent

    data object Save : NamingEvent

    data object Cancel : NamingEvent
}

/** What the ViewModel carries out for the sheet, in list order. */
sealed interface NamingEffect {
    /** Sealed: write [label] for [speakerId] into the document. */
    data class Relabel(val speakerId: String, val label: String) : NamingEffect

    /** Sealed: mark [speakerId] as a background voice, or switch that off (D112 / L-86), in the same write. */
    data class Background(val speakerId: String, val background: Boolean) : NamingEffect

    /** Sealed: enrol the speaker's print into [voiceId] (a new person when null) called [name]; CONFIRMED. */
    data class RememberVoice(val speakerId: String, val voiceId: String?, val name: String) : NamingEffect

    /** Sealed: rename the saved voice [voiceId] to [name] (the rename-saved question answered yes). */
    data class RenameVoice(val voiceId: String, val name: String) : NamingEffect

    /** Sealed: drop an AUTO match to a voice this speaker is no longer called. */
    data class ClearMatch(val speakerId: String) : NamingEffect

    /** Sealed: take back the CONFIRMED enrolment of [speakerId] (it was confirmed as someone else). */
    data class Unenrol(val speakerId: String) : NamingEffect

    /** Existing people losing and gaining a print in this same Save, including swaps. */
    data class MoveEnrolments(val bindings: List<VoiceBinding>) : NamingEffect

    /**
     * "Not <name>": [voiceId] is rejected for [speakerId]; [unenrol] takes a CONFIRMED enrolment back first, and
     * [restorePlaceholder] returns a label equal to that name to "Speaker N". In a draft it is `DraftNames.reject`.
     */
    data class Reject(
        val speakerId: String,
        val voiceId: String,
        val voiceName: String,
        val unenrol: Boolean,
        val restorePlaceholder: Boolean,
        val draft: Boolean,
    ) : NamingEffect

    /** Sealed: merge [source] into [target]; this adds a MERGED version. */
    data class MergeSealed(val source: String, val target: String) : NamingEffect

    /** Draft: merge [source] into [target] in `names.json`; [targetLabel] is the target's name, if it has one. */
    data class MergeDraft(val source: String, val target: String, val targetLabel: String?) : NamingEffect

    /**
     * Draft save: name [speakerId] [name]. [voiceId] is the Remember choice (a saved voice, "" for a new one, null
     * for none); [confirm] binds the saved voice at once ("Yes, Luca" through the sheet) with [score].
     */
    data class DraftName(
        val speakerId: String,
        val name: String,
        val voiceId: String?,
        val confirm: Boolean,
        val score: Float,
    ) : NamingEffect {
        fun applyTo(names: CheckpointNames, generation: Long): CheckpointNames =
            if (confirm && voiceId != null) {
                names.confirm(speakerId, voiceId, name, generation, score)
            } else {
                names.rename(speakerId, name).remember(speakerId, voiceId, generation)
            }
    }

    /** Play the speaker sample. */
    data class PlayRange(val startMs: Long, val endMs: Long) : NamingEffect

    /** Stop the playing speaker sample. */
    data object StopSample : NamingEffect

    /** Save was pressed with a question open: focus the question and say "Answer the question above first". */
    data object FocusQuestion : NamingEffect

    /** Close the sheet. */
    data object Close : NamingEffect
}

/** The sheet after an event ([state] null once it closed) and the effects to carry out. */
data class NamingResult(val state: NamingState?, val effects: List<NamingEffect> = emptyList())

/** The session after an event ([session] null once the sheet closed) and the effects to carry out. */
data class SessionResult(val session: NamingSession?, val effects: List<NamingEffect> = emptyList())

/**
 * The pure reducer of the Name a speaker sheet (features.md section 4; architecture section 6): events in, sheet
 * state and effects out. The ViewModel owns one [NamingState] while the sheet is open, builds the [NameSheetUi] and
 * [MergeUi] with [ui] and [mergeUi], and carries out the [NamingEffect]s through the repositories (sealed notes) or
 * `coordinator.draft` (drafts).
 *
 * The sealed save follows 0.1.0 `rememberVoice`: a CONFIRMED voice that is no longer this speaker is unenrolled, a
 * stale AUTO match is cleared, then the print is enrolled into the bound or a new voice (CONFIRMED with its score).
 */
@Suppress("TooManyFunctions") // one handler per sheet event
object SpeakerNaming {
    /** The longest name the field takes. */
    const val MAX_NAME = 80

    /** Remember needs at least this much speech (features.md section 4, item 7). */
    const val MIN_REMEMBER_MS = 4_000L

    /** Rows of saved voices before "Show all". */
    const val VISIBLE_VOICES = 3

    /** The sheet at open: the field holds the label (empty for a placeholder), bound to a matching saved voice. */
    fun open(input: NamingInput): NamingState {
        val name = input.namedLabel.orEmpty()
        val linked = input.match?.takeIf { it.state == Match.State.AUTO || it.state == Match.State.CONFIRMED }
        val voice = linked?.let { match -> input.voices.firstOrNull { it.id == match.voiceId } }
        // A CONFIRMED voice is this speaker even when the label was written differently; an AUTO one only by name.
        val bound = voice?.takeIf { linked.state == Match.State.CONFIRMED || same(it.name, name) }?.id
        // "Remember people I name" (D103) is the default for a new voice; a voice already bound stays remembered.
        val chosen = input.remembered ?: (input.rememberDefault || bound != null)
        val remember = rememberReason(input) == null && !input.voicesReadOnly && chosen
        return NamingState(input, name, bound, remember, name, bound, remember)
    }

    /** One event. */
    @Suppress("CyclomaticComplexMethod") // one branch per event of features.md section 4
    fun reduce(state: NamingState, event: NamingEvent): NamingResult = when (event) {
        is NamingEvent.NameChanged -> NamingResult(nameChanged(state, event.text))
        is NamingEvent.PickVoice -> NamingResult(pick(state, event.voiceId))
        NamingEvent.ShowAll -> NamingResult(state.copy(showAll = true))
        NamingEvent.SamePerson -> NamingResult(samePerson(state)?.let { pick(state, it.id) } ?: state)
        NamingEvent.SomeoneElse -> NamingResult(state.copy(declinedSamePerson = NameMatch.normalise(state.name)))
        NamingEvent.RenameSaved -> NamingResult(state.copy(renameAnswer = true, remember = rememberable(state)))
        NamingEvent.KeepSaved -> NamingResult(state.copy(renameAnswer = false))
        NamingEvent.NotThisPerson -> notThisPerson(state)
        is NamingEvent.RememberToggled -> NamingResult(state.copy(remember = event.remember && rememberable(state)))
        is NamingEvent.BackgroundToggled ->
            NamingResult(state.copy(background = event.background && state.input.canBackground))
        NamingEvent.PlaySample -> NamingResult(state, playSample(state))
        NamingEvent.StopSample -> NamingResult(state, listOf(NamingEffect.StopSample))
        NamingEvent.MergeInto ->
            NamingResult(if (canMerge(state) && !state.background) state.copy(merge = MergeStep()) else state)
        is NamingEvent.MergeTarget -> NamingResult(mergeTarget(state, event.speakerId))
        NamingEvent.CancelMerge -> NamingResult(state.copy(merge = state.merge?.copy(target = null)))
        NamingEvent.ConfirmMerge -> confirmMerge(state)
        NamingEvent.Save -> save(state)
        NamingEvent.Cancel -> NamingResult(null, listOf(NamingEffect.Close))
    }

    // The sheet as the screen shows it. ---------------------------------------------------------------------------

    /** The Name sheet of [state]; [sampling] while the sample plays. */
    fun ui(state: NamingState, sampling: Boolean = false): NameSheetUi {
        val input = state.input
        val ranked = rankedVoices(input)
        val shown = if (state.showAll) ranked else ranked.take(VISIBLE_VOICES)
        val reason = rememberReason(input)
        return NameSheetUi(
            speakerId = input.speakerId,
            label = input.label,
            quote = input.quote,
            tone = input.tone,
            speakingMs = input.speakingMs,
            canSample = input.sample != null && input.canSample,
            sampling = sampling,
            name = state.name,
            voices = shown.map {
                VoiceOptionUi(
                    it.voice.id,
                    it.voice.name,
                    it.likely,
                    NoteTranscripts.tone(SpeakerTint.named(it.voice.colourIndex ?: 0)),
                )
            }.toImmutableList(),
            showAll = !state.showAll && ranked.size > VISIBLE_VOICES,
            ranked = input.print != null,
            samePerson = samePerson(state)?.name,
            renameSaved = renameQuestion(state)?.name,
            notName = notName(input)?.name,
            remember = state.remember && reason == null,
            rememberEnabled = reason == null && !input.voicesReadOnly,
            rememberReason = reason,
            canMerge = canMerge(state),
            save = saveState(state),
            draft = input.draft,
            background = state.background,
            canBackground = input.canBackground,
        )
    }

    // The sheet with its speaker row (D112 / L-86). --------------------------------------------------------------

    /**
     * The session's sheet: the active form, the speaker row (each chip as its form has it, else as stored) and the
     * Save state of every form together.
     */
    fun ui(session: NamingSession, sampling: Boolean = false): NameSheetUi {
        val chips = if (session.chips.size > 1) {
            session.chips.map { chip ->
                SpeakerChipUi(
                    chip.speakerId,
                    chip.label,
                    chip.tone,
                    session.forms[chip.speakerId]?.background ?: chip.background,
                )
            }
        } else {
            emptyList()
        }
        return ui(session.form, sampling).copy(speakers = chips.toImmutableList(), save = saveState(session))
    }

    /** The Merge sheet of the active form, or null. */
    fun mergeUi(session: NamingSession): MergeUi? = mergeUi(session.form)

    /**
     * Save for the whole sheet: enabled when any edited form (or the active form when no other form was edited) has
     * something to save, "answer first" when the shown form has an open question. A question open in another edited
     * form is shown when Save is pressed.
     */
    fun saveState(session: NamingSession): SaveState {
        val anyEdited = session.forms.values.any(::hasEdit)
        val changes = session.forms.mapValues { sessionChange(session, it.value, anyEdited) }
        return when {
            changes[session.active] == FormChange.BLOCKED -> SaveState.BLOCKED_BY_QUESTION
            changes.values.any { it != FormChange.NONE } -> SaveState.ENABLED
            else -> SaveState.DISABLED
        }
    }

    /**
     * One event of the session. Save applies every form with a change, in the row's order, or shows the first form
     * whose question is still open; Cancel drops every change. Other events go to the shown form; when it closes the
     * sheet (Not <name>, a merge) only its own effects run.
     */
    fun reduce(session: NamingSession, event: NamingEvent): SessionResult = when (event) {
        NamingEvent.Save -> saveAll(session)
        NamingEvent.Cancel -> SessionResult(null, listOf(NamingEffect.Close))
        else -> {
            val result = reduce(session.form, event)
            SessionResult(result.state?.let(session::show), result.effects)
        }
    }

    private fun saveAll(session: NamingSession): SessionResult {
        val order = session.chips.map { it.speakerId }.filter { it in session.forms } +
            session.forms.keys.filter { id -> session.chips.none { it.speakerId == id } }
        val forms = order.map { session.forms.getValue(it) }
        val anyEdited = forms.any(::hasEdit)
        val states = forms.map { it to sessionChange(session, it, anyEdited) }
        val blocked = states.firstOrNull { it.second == FormChange.BLOCKED }?.first
        return when {
            blocked != null -> SessionResult(session.show(blocked), listOf(NamingEffect.FocusQuestion))
            states.none { it.second == FormChange.READY } -> SessionResult(session)
            else -> {
                val effects = states.filter { it.second == FormChange.READY }.flatMap { formEffects(it.first) }
                SessionResult(null, moveEnrolments(session, effects) + NamingEffect.Close)
            }
        }
    }

    /**
     * Pair one departure and arrival for each shared voice. Removing its last print first would forget the
     * person, while enrolling first would overwrite the very match we need to remove in a swap.
     */
    private fun moveEnrolments(session: NamingSession, effects: List<NamingEffect>): List<NamingEffect> {
        fun input(id: String) = session.forms.getValue(id).input
        val leaving = effects.filterIsInstance<NamingEffect.Unenrol>()
            .associateBy { input(it.speakerId).match?.voiceId }
        val joining = effects.filterIsInstance<NamingEffect.RememberVoice>().associateBy { it.voiceId }
        val shared = leaving.keys.intersect(joining.keys).filterNotNull()
        if (shared.isEmpty()) return effects

        val sources = shared.map { leaving.getValue(it) }.associateBy { it.speakerId }
        val targets = shared.map { joining.getValue(it) }.associateBy { it.speakerId }
        val rest = effects - sources.values.toSet() - targets.values.toSet()
        // A recipient can leave a different, unpaired voice first. A source may join a new person afterwards.
        val (removals, remaining) = rest.partition { it is NamingEffect.Unenrol }
        val bindings = (sources.keys + targets.keys).map { id ->
            val speaker = input(id)
            val prior = speaker.match?.takeUnless { id !in sources && it.state == Match.State.CONFIRMED }
            val target = targets[id]?.voiceId?.let { Match(it, scores(speaker)[it] ?: 1f, Match.State.CONFIRMED) }
            VoiceBinding(id, SpeakerPrint(checkNotNull(speaker.print), speaker.printSeconds, prior), target)
        }
        return removals + NamingEffect.MoveEnrolments(bindings) + remaining
    }

    /**
     * What [state] would save inside [session]: an untouched form is excluded whenever another form was edited or
     * another speaker is active, so merely visiting a named or AUTO-matched speaker never enrols it on Save.
     */
    private fun sessionChange(session: NamingSession, state: NamingState, anyEdited: Boolean): FormChange = when {
        hasEdit(state) -> change(state)
        !anyEdited && state.input.speakerId == session.active -> change(state)
        else -> FormChange.NONE
    }

    private fun hasEdit(state: NamingState): Boolean =
        state.background != state.input.background || hasNameEdit(state)

    private fun hasNameEdit(state: NamingState): Boolean =
        state.name.trim() != state.initialName.trim() ||
            state.boundVoiceId != state.initialBound ||
            effectiveRemember(state) != (state.initialRemember && rememberReason(state.input) == null) ||
            state.declinedSamePerson != null ||
            state.renameAnswer != null

    /** What [state] would save: nothing, a change, or a change held back by an open question. */
    fun change(state: NamingState): FormChange {
        val switched = state.background != state.input.background
        return when {
            state.background -> if (switched) FormChange.READY else FormChange.NONE
            switched && !hasNameEdit(state) -> FormChange.READY
            else -> when (nameSaveState(state)) {
                SaveState.DISABLED -> FormChange.NONE
                SaveState.BLOCKED_BY_QUESTION -> FormChange.BLOCKED
                SaveState.ENABLED -> FormChange.READY
            }
        }
    }

    /** The effects of one form with a change: the background switch, then the name and voice effects. */
    private fun formEffects(state: NamingState): List<NamingEffect> {
        val input = state.input
        val switched = state.background != input.background
        val background = listOfNotNull(NamingEffect.Background(input.speakerId, state.background).takeIf { switched })
        // A background voice keeps its name as it is and gets no voiceprint (D112).
        val skipName = state.background || (switched && !hasNameEdit(state))
        if (skipName || nameSaveState(state) != SaveState.ENABLED) return background
        return background + if (input.draft) draftSave(state) else sealedSave(state)
    }

    /** The Merge sheet of [state], or null while the Name sheet shows. */
    fun mergeUi(state: NamingState): MergeUi? {
        val step = state.merge ?: return null
        val targets = state.input.mergeTargets
        return MergeUi(
            sourceId = state.input.speakerId,
            source = state.input.label,
            targets = targets.toImmutableList(),
            confirm = step.target?.let { id -> targets.firstOrNull { it.speakerId == id } },
            sealed = if (state.input.draft) null else state.input.sealedVersions,
        )
    }

    /** The Save button of one form (features.md section 4, item 8), with the Background voice switch (D112). */
    fun saveState(state: NamingState): SaveState = when (change(state)) {
        FormChange.NONE -> SaveState.DISABLED
        FormChange.READY -> SaveState.ENABLED
        FormChange.BLOCKED -> SaveState.BLOCKED_BY_QUESTION
    }

    /** The name part of [saveState]: the rule from before background voices. */
    private fun nameSaveState(state: NamingState): SaveState {
        val trimmed = state.name.trim()
        val unchanged = trimmed == state.initialName.trim() &&
            state.boundVoiceId == state.initialBound &&
            effectiveRemember(state) == (state.initialRemember && rememberReason(state.input) == null) &&
            state.input.match?.state == Match.State.CONFIRMED
        return when {
            trimmed.isEmpty() || unchanged -> SaveState.DISABLED
            samePerson(state) != null || renameQuestion(state) != null -> SaveState.BLOCKED_BY_QUESTION
            else -> SaveState.ENABLED
        }
    }

    // Questions. ----------------------------------------------------------------------------------------------------

    /**
     * The same-person question (item 4): Remember is on, no voice is bound, a print exists, the name was not answered
     * "Someone else", and the typed name equals a saved voice's full name or first word. The best scored one.
     */
    fun samePerson(state: NamingState): Voice? {
        val input = state.input
        val typed = NameMatch.normalise(state.name)
        val open = effectiveRemember(state) && state.boundVoiceId == null && input.hasPrint
        val answerable = typed.isNotEmpty() && typed != state.declinedSamePerson
        return if (open && answerable) NameMatch.samePerson(state.name, input.voices, scores(input)) else null
    }

    /**
     * The rename-saved question (item 5): the match is CONFIRMED to voice V, the user edited the name, and it differs
     * from V's name, with no voice bound and no same-person question open.
     */
    fun renameQuestion(state: NamingState): Voice? {
        val confirmed = confirmedVoice(state.input) ?: return null
        val edited = !same(state.name, state.initialName)
        val open = state.renameAnswer == null && state.boundVoiceId == null && state.name.isNotBlank()
        return confirmed.takeIf { edited && open && !same(it.name, state.name) && samePerson(state) == null }
    }

    /** The voice of "Not <name>?": an AUTO or CONFIRMED match to a saved voice. */
    fun notName(input: NamingInput): Voice? {
        val match = input.match?.takeIf { it.state == Match.State.AUTO || it.state == Match.State.CONFIRMED }
        return match?.let { m -> input.voices.firstOrNull { it.id == m.voiceId } }
    }

    /** Why Remember is disabled, or null when it can be on. */
    fun rememberReason(input: NamingInput): RememberReason? {
        val speech = if (input.draft) input.speakingMs else (input.printSeconds * MS_PER_SECOND).toLong()
        return when {
            !input.voiceModelReady -> RememberReason.NO_MODEL
            input.draft && !input.willHavePrint -> RememberReason.NOT_THIS_RUN
            !input.hasPrint && input.speakingMs >= MIN_REMEMBER_MS -> RememberReason.NO_PRINT
            !input.hasPrint || speech < MIN_REMEMBER_MS -> RememberReason.TOO_LITTLE_SPEECH
            else -> null
        }
    }

    // Event handlers. -----------------------------------------------------------------------------------------------

    private fun nameChanged(state: NamingState, text: String): NamingState {
        val name = text.take(MAX_NAME)
        val bound = state.boundVoiceId?.takeIf { id -> state.input.voices.any { it.id == id && same(it.name, name) } }
        val answer = state.renameAnswer.takeIf { same(name, state.name) }
        return state.copy(name = name, boundVoiceId = bound, renameAnswer = answer)
    }

    private fun pick(state: NamingState, voiceId: String): NamingState {
        val voice = state.input.voices.firstOrNull { it.id == voiceId } ?: return state
        return state.copy(name = voice.name.take(MAX_NAME), boundVoiceId = voice.id, renameAnswer = null)
    }

    private fun notThisPerson(state: NamingState): NamingResult {
        val input = state.input
        val voice = notName(input) ?: return NamingResult(state)
        val reject = NamingEffect.Reject(
            speakerId = input.speakerId,
            voiceId = voice.id,
            voiceName = voice.name,
            unenrol = input.match?.state == Match.State.CONFIRMED,
            restorePlaceholder = input.namedLabel?.let { same(it, voice.name) } == true,
            draft = input.draft,
        )
        return NamingResult(null, listOf(reject, NamingEffect.Close))
    }

    private fun playSample(state: NamingState): List<NamingEffect> {
        val sample = state.input.sample?.takeIf { state.input.canSample } ?: return emptyList()
        return listOf(NamingEffect.PlayRange(sample.startMs, sample.endMs))
    }

    private fun mergeTarget(state: NamingState, speakerId: String): NamingState =
        if (state.merge != null && state.input.mergeTargets.any { it.speakerId == speakerId }) {
            state.copy(merge = MergeStep(speakerId))
        } else {
            state
        }

    private fun confirmMerge(state: NamingState): NamingResult {
        val target = state.merge?.target?.let { id -> state.input.mergeTargets.firstOrNull { it.speakerId == id } }
            ?: return NamingResult(state)
        val source = state.input.speakerId
        val effect = if (state.input.draft) {
            NamingEffect.MergeDraft(source, target.speakerId, (target.label as? SpeakerNameUi.Named)?.text)
        } else {
            NamingEffect.MergeSealed(source, target.speakerId)
        }
        return NamingResult(null, listOf(effect, NamingEffect.Close))
    }

    private fun save(state: NamingState): NamingResult = when (change(state)) {
        FormChange.NONE -> NamingResult(state)
        FormChange.BLOCKED -> NamingResult(state, listOf(NamingEffect.FocusQuestion))
        FormChange.READY -> NamingResult(null, formEffects(state) + NamingEffect.Close)
    }

    /** 0.1.0 `rememberVoice` after the relabel (features.md section 4, sealed save). */
    private fun sealedSave(state: NamingState): List<NamingEffect> {
        val input = state.input
        val name = state.name.trim()
        val effects = mutableListOf<NamingEffect>()
        if (name != input.namedLabel) effects += NamingEffect.Relabel(input.speakerId, name)
        val previous = input.match?.takeIf { it.state == Match.State.CONFIRMED }?.voiceId
        val target = target(state, previous, name)
        if (previous != null && previous != target) effects += NamingEffect.Unenrol(input.speakerId)
        rememberEffect(state, previous, target, name)?.let { effects += it }
        return effects
    }

    /**
     * The voice file part of a sealed save: rename the saved voice (the speaker stays CONFIRMED to it), enrol into
     * [target] or a new voice, or clear an AUTO match to a voice the speaker is no longer called.
     */
    private fun rememberEffect(state: NamingState, previous: String?, target: String?, name: String): NamingEffect? {
        val input = state.input
        val auto = input.match?.takeIf { it.state == Match.State.AUTO }
        val autoName = auto?.let { m -> input.voices.firstOrNull { it.id == m.voiceId }?.name }
        val staleAuto = auto != null && auto.voiceId != target && (autoName == null || !same(autoName, name))
        return when {
            effectiveRemember(state) && previous != null && previous == target -> {
                val saved = input.voices.firstOrNull { it.id == previous }
                val rename = state.renameAnswer == true && saved != null && saved.name != name
                if (rename) NamingEffect.RenameVoice(previous, name) else null
            }
            effectiveRemember(state) -> NamingEffect.RememberVoice(input.speakerId, target, name)
            staleAuto -> NamingEffect.ClearMatch(input.speakerId)
            else -> null
        }
    }

    /** `DraftNames.rename` / `remember` (or `confirm` for a bound voice), with the generation added by the caller. */
    private fun draftSave(state: NamingState): List<NamingEffect> {
        val input = state.input
        val name = state.name.trim()
        val previous = input.match?.takeIf { it.state == Match.State.CONFIRMED }?.voiceId
        val target = target(state, previous, name)
        val remember = effectiveRemember(state)
        val voiceId = if (remember) target ?: "" else null
        val score = target?.let { id -> scores(input)[id] ?: input.match?.takeIf { it.voiceId == id }?.score } ?: 1f
        val effects = mutableListOf<NamingEffect>(
            NamingEffect.DraftName(input.speakerId, name, voiceId, confirm = remember && target != null, score),
        )
        val saved = previous?.let { id -> input.voices.firstOrNull { it.id == id } }
        if (state.renameAnswer == true && saved != null && saved.name != name) {
            effects += NamingEffect.RenameVoice(saved.id, name)
        }
        return effects
    }

    /** The voice the speaker is saved as: the bound one, else the CONFIRMED one if the name still is its name. */
    private fun target(state: NamingState, previous: String?, name: String): String? {
        state.boundVoiceId?.let { return it }
        val saved = previous?.let { id -> state.input.voices.firstOrNull { it.id == id } }
        return previous?.takeIf { state.renameAnswer == true || (saved != null && same(saved.name, name)) }
    }

    // Helpers. ------------------------------------------------------------------------------------------------------

    private fun canMerge(state: NamingState): Boolean = state.input.mergeTargets.isNotEmpty()

    private fun rememberable(state: NamingState): Boolean =
        rememberReason(state.input) == null && !state.input.voicesReadOnly

    private fun effectiveRemember(state: NamingState): Boolean = state.remember && rememberable(state)

    private fun confirmedVoice(input: NamingInput): Voice? {
        val match = input.match?.takeIf { it.state == Match.State.CONFIRMED } ?: return null
        return input.voices.firstOrNull { it.id == match.voiceId }
    }

    private fun rankedVoices(input: NamingInput): List<NameMatch.Ranked> =
        NameMatch.rank(input.print, input.voices, suggestThreshold())

    /** The cosine score of each current voice against the print (none without a print). */
    private fun scores(input: NamingInput): Map<String, Float> {
        val print = input.print ?: return emptyMap()
        return input.voices.filter { !VoiceStaleness.isStale(it) && it.mean.size == print.size }
            .associate { it.id to Voiceprints.cosine(print, it.mean) }
    }

    private fun suggestThreshold(): Float =
        Voiceprints.THRESHOLDS[ModelCatalog.voiceprintModel.sha256]?.suggest ?: DEFAULT_SUGGEST

    private fun same(a: String, b: String): Boolean = NameMatch.normalise(a) == NameMatch.normalise(b)

    private const val MS_PER_SECOND = 1_000
    private const val DEFAULT_SUGGEST = 0.5f
}
