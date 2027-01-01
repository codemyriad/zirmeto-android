package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.core.export.ReadingText
import io.codemyriad.zirmeto.core.export.ReadingTurns
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.MomentPreviewIndex
import io.codemyriad.zirmeto.core.library.indicesByStart
import io.codemyriad.zirmeto.core.speakers.DefaultLabels
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.NameMatch
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.SpeakerTint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.ui.components.InlineSuggestionUi
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.SuggestionUi
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.components.WordUi
import io.codemyriad.zirmeto.ui.note.MeetingSpeakerUi
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import java.util.Arrays

/**
 * Naming metadata for every speaker, including speakers shown only inside a chip. [background] marks a background
 * voice (zirmeto-ux D112 / L-86).
 */
data class TranscriptSpeaker(
    val name: SpeakerNameUi,
    val tone: SpeakerTone,
    val auto: Boolean = false,
    val background: Boolean = false,
)

/**
 * The transcript the Note screen shows: its [turns] (one LazyColumn item each) and an [index] from audio time to
 * word, for the active word. Built off the main thread, once per transcript; the position ticks only search
 * [index].
 */
class NoteTranscript(
    val turns: ImmutableList<TurnUi>,
    internal val index: WordIndex,
    val speakerMetadata: Map<String, TranscriptSpeaker> = emptyMap(),
    val momentPreviews: MomentPreviewIndex? = null,
) {
    /** The word playing at [positionMs]: the last word that started at or before it; null before the first. */
    fun activeWord(positionMs: Long): WordRef? = index.at(positionMs)

    /** Where turn [turnId] starts in the audio, or null for an unknown turn. */
    fun turnStart(turnId: String): Long? = turns.firstOrNull { it.id == turnId }?.startMs

    /** Where [word] starts in the audio. */
    fun wordStart(word: WordRef): Long? =
        turns.firstOrNull { it.id == word.turnId }?.words?.getOrNull(word.index)?.startMs

    /** The speakers in order of their first turn. */
    val speakers: List<String>

    /**
     * The names under the meeting title, built once with the transcript, including speakers occurring only in an
     * inline overlap. Background voices are left out (D112 / L-86).
     */
    val meetingSpeakers: ImmutableList<MeetingSpeakerUi>

    init {
        val firstStarts = LinkedHashMap<String, Long>()
        turns.forEach { turn ->
            turn.words.forEach { word ->
                val id = word.speakerId.ifEmpty { turn.speakerId }
                firstStarts[id] = minOf(firstStarts[id] ?: Long.MAX_VALUE, word.startMs)
            }
        }
        speakers = firstStarts.keys.toImmutableList()
        meetingSpeakers = speakers.mapNotNull { id ->
            speakerMetadata[id]?.takeIf { !it.background }?.let { metadata ->
                MeetingSpeakerUi(id, metadata.name, metadata.tone, metadata.auto, firstStarts.getValue(id))
            }
        }.toImmutableList()
    }

    /** Every speaker in the order of the names under the title, background voices included: the Name sheet's row. */
    val rowSpeakers: List<SessionChip> get() = speakers.mapNotNull { id ->
        speakerMetadata[id]?.let { SessionChip(id, it.name, it.tone, it.background) }
    }

    companion object {
        val EMPTY = NoteTranscript(persistentListOf(), WordIndex(LongArray(0), emptyArray(), IntArray(0)))
    }
}

/** Word starts sorted by time, with canonical order breaking ties, mapped to explicit display references. */
class WordIndex(private val starts: LongArray, private val turnIds: Array<String>, private val inTurn: IntArray) {
    fun at(positionMs: Long): WordRef? {
        val found = Arrays.binarySearch(starts, positionMs)
        // binarySearch finds any of equal starts; the last of a run of equal starts is the one that plays.
        var index = if (found >= 0) found else -found - 2
        while (index >= 0 && index + 1 < starts.size && starts[index + 1] == starts[index]) index++
        return if (index < 0) null else WordRef(turnIds[index], inTurn[index])
    }
}

/** Assign each displayed word directly to its playback position, including words in inline replies. */
private class PlaybackIndexBuilder(words: List<Word>) {
    private val slots = IntArray(words.size)
    private val starts = LongArray(words.size)
    private val turnIds = Array(words.size) { "" }
    private val inTurn = IntArray(words.size) { -1 }

    init {
        words.indicesByStart().forEachIndexed { slot, canonical ->
            slots[canonical] = slot
            starts[slot] = words[canonical].startMs
        }
    }

    fun place(canonical: Int, turnId: String, index: Int) {
        val slot = slots[canonical]
        turnIds[slot] = turnId
        inTurn[slot] = index
    }

    fun build(): WordIndex {
        check(inTurn.all { it >= 0 })
        return WordIndex(starts, turnIds, inTurn)
    }
}

/**
 * The pure mapping from cached words (sealed notes) or the draft (a running or paused job) to [NoteTranscript]
 * (features.md sections 3.1 and 3.3; ui.md section 7, `TurnUi`).
 */
object NoteTranscripts {
    /** The colour of each speaker ([SpeakerTint] to the theme's tone). */
    fun tone(tint: SpeakerTint): SpeakerTone = when (tint) {
        SpeakerTint.ONE -> SpeakerTone.One
        SpeakerTint.TWO -> SpeakerTone.Two
        SpeakerTint.THREE -> SpeakerTone.Three
        SpeakerTint.FOUR -> SpeakerTone.Four
        SpeakerTint.FIVE -> SpeakerTone.Five
        SpeakerTint.SIX -> SpeakerTone.Six
        SpeakerTint.UNNAMED -> SpeakerTone.Unnamed
    }

    /**
     * The name of a speaker row: the stored label verbatim (D47). A placeholder keeps its number (from the label, else
     * the first-speaking order); without a stored label it shows as "Speaker N" in the UI language (D53.3).
     */
    fun name(speaker: SpeakerEntity): SpeakerNameUi = if (speaker.isPlaceholder) {
        SpeakerNameUi.Placeholder(
            speaker.placeholderNumber ?: (speaker.ordinal + 1),
            DefaultLabels.stored(speaker.speakerId, speaker.label),
        )
    } else {
        SpeakerNameUi.Named(speaker.label)
    }

    /**
     * The sealed transcript of one variant: [words] in canonical order, the variant's [speakers], the speakers'
     * [prints] (their matches give the "auto" badge and the suggestion card) and the saved [voices].
     *
     * - "auto" shows when the link is AUTO and the label equals the voice's name.
     * - The suggestion card sits at a placeholder speaker's first turn when its link is SUGGESTED to a voice that
     *   still exists.
     */
    @Suppress("LongParameterList") // Shared words, names, matches and display provenance.
    fun sealed(
        words: List<Word>,
        speakers: List<SpeakerEntity>,
        prints: Map<String, SpeakerPrint>,
        voices: List<Voice>,
        placeholderLabel: (Int) -> String = { "Speaker $it" },
        endsBoundedByAudio: Boolean = false,
    ): NoteTranscript {
        val byId = speakers.associateBy { it.speakerId }
        val order = words.map { it.speaker }.distinct()
        val names = order.associateWith { id -> byId[id]?.let(::name) ?: SpeakerNameUi.Placeholder(order.indexOf(id) + 1) }
        val tints = SpeakerTint.assign(order, byId.mapValues { it.value.colourIndex }) { id ->
            names[id] is SpeakerNameUi.Placeholder
        }
        val voiceNames = voices.associate { it.id to it.name }
        val suggested = HashSet<String>()
        return build(words, placeholdersForTranscript(placeholderLabel), endsBoundedByAudio) { speaker, first ->
            val name = names.getValue(speaker)
            val match = prints[speaker]?.match
            val voiceName = match?.voiceId?.let(voiceNames::get)
            val auto = match?.state == Match.State.AUTO && voiceName != null && name is SpeakerNameUi.Named &&
                NameMatch.normalise(name.text) == NameMatch.normalise(voiceName)
            // The card sits at a placeholder speaker's first turn, once.
            val suggestion = match?.takeIf { it.state == Match.State.SUGGESTED && first }
                ?.takeIf { name is SpeakerNameUi.Placeholder && voiceName != null && suggested.add(speaker) }
                ?.let { SuggestionUi(it.voiceId, voiceName.orEmpty()) }
            TurnTemplate(name, tone(tints.getValue(speaker)), auto, suggestion, byId[speaker]?.background == true)
        }
    }

    /**
     * The draft: [words] with the draft merges applied, [labels] by speaker (draft name, AUTO name, or a placeholder
     * label, shown verbatim; a speaker without one shows as "Speaker N" numbered by first word), [automatic] (the
     * "auto" badge), [suggestions] by speaker (the card sits at that speaker's most recent turn) and
     * [tentativeFromMs]: words that end after it may change (null for a paused draft, which has no unsettled words).
     */
    @Suppress("LongParameterList") // Shared words, draft state and localized fallback labels.
    fun draft(
        words: List<Word>,
        labels: Map<String, String>,
        automatic: Set<String>,
        suggestions: Map<String, SuggestionUi>,
        tentativeFromMs: Long?,
        placeholderLabel: (Int) -> String = { "Speaker $it" },
        colourIndices: Map<String, Int> = emptyMap(),
        renamable: Boolean = true,
    ): NoteTranscript {
        val order = words.map { it.speaker }.distinct()
        val names = order.withIndex().associate { (index, id) ->
            val label = labels[id]
            id to if (label == null || DefaultLabels.isDefault(id, label)) {
                SpeakerNameUi.Placeholder(index + 1, DefaultLabels.stored(id, label))
            } else {
                SpeakerNameUi.Named(label)
            }
        }
        val slots = colourIndices.mapValues { it.value.toLong() }
        val tints = SpeakerTint.assign(order, slots) { id -> names[id] is SpeakerNameUi.Placeholder }
        val placeholder = placeholdersForTranscript(placeholderLabel)
        val transcript = build(
            words,
            placeholder,
            endsBoundedByAudio = false,
            tentativeFromMs = tentativeFromMs,
        ) { speaker, _ ->
            TurnTemplate(
                names.getValue(speaker),
                tone(tints.getValue(speaker)),
                auto = speaker in automatic,
                renamable = renamable,
            )
        }
        if (suggestions.isEmpty()) return transcript

        val lastTurn = suggestionTurns(transcript.turns, suggestions.keys)
        val candidates = lastTurn.values.toHashSet()
        val turns = transcript.turns.map { turn ->
            if (turn.id !in candidates) return@map turn
            val name = turn.name
            val suggestion = suggestions[turn.speakerId]
                ?.takeIf { lastTurn[turn.speakerId] == turn.id && name is SpeakerNameUi.Placeholder }
            val inline = turn.words.distinctBy { it.speakerId }.filter { it.speakerId != turn.speakerId }
                .mapNotNull { word ->
                    val id = word.speakerId
                    val offered = suggestions[id]?.takeIf { lastTurn[id] == turn.id && names[id] is SpeakerNameUi.Placeholder }
                    offered?.let {
                        InlineSuggestionUi(
                            id,
                            displayName(names.getValue(id), placeholder),
                            tone(tints.getValue(id)),
                            word.startMs,
                            it,
                        )
                    }
                }
            turn.copy(suggestion = suggestion, inlineSuggestions = inline.toImmutableList())
        }
        return NoteTranscript(
            turns.toImmutableList(),
            transcript.index,
            transcript.speakerMetadata,
            transcript.momentPreviews,
        )
    }

    /** Include inline replies. On equal starts keep the first word in display order, as maxBy does. */
    private fun suggestionTurns(turns: List<TurnUi>, speakers: Set<String>): Map<String, String> {
        val latest = HashMap<String, WordUi>()
        val owner = HashMap<String, String>()
        for (turn in turns) {
            for (word in turn.words) {
                val id = word.speakerId
                if (id !in speakers) continue
                val previous = latest[id]
                if (previous == null || word.startMs > previous.startMs) {
                    latest[id] = word
                    owner[id] = turn.id
                }
            }
        }
        return owner
    }

    // Building. ---------------------------------------------------------------------------------------------------

    private data class TurnTemplate(
        val name: SpeakerNameUi,
        val tone: SpeakerTone,
        val auto: Boolean = false,
        val suggestion: SuggestionUi? = null,
        val background: Boolean = false,
        val renamable: Boolean = true,
    )

    /** Build rows and explicit canonical-to-display references; a rejoined row need not own a contiguous range. */
    // One pass maps viewer members, naming cards and canonical playback references.
    @Suppress("LongMethod", "CyclomaticComplexMethod", "ComplexCondition")
    private fun build(
        words: List<Word>,
        placeholderLabel: (Int) -> String,
        endsBoundedByAudio: Boolean,
        tentativeFromMs: Long? = null,
        template: (String, Boolean) -> TurnTemplate,
    ): NoteTranscript {
        val reading = ReadingTurns.of(words, endsBoundedByAudio)
        val seen = HashSet<String>()
        val templates = HashMap<String, TurnTemplate>()
        fun made(speaker: String) = templates.getOrPut(speaker) { template(speaker, seen.add(speaker)) }
        val playback = PlaybackIndexBuilder(words)
        val offered = HashSet<String>()
        val turns = reading.rows.map { row ->
            val speaker = made(row.speaker)
            val id = "w${row.key}"
            val inline = ArrayList<InlineSuggestionUi>()
            val turnWords = ArrayList<WordUi>()
            var unsettledFrom: Int? = null
            for (member in row.members) {
                val chipSpeaker = member.interjectionSpeaker
                val chip = chipSpeaker?.let(::made)
                val label = chip?.let { displayName(it.name, placeholderLabel) }
                if (chipSpeaker != null && chip != null && chip.suggestion != null && offered.add(chipSpeaker)) {
                    inline += InlineSuggestionUi(
                        chipSpeaker,
                        label.orEmpty(),
                        chip.tone,
                        reading.words[member.wordIndices.first()].startMs,
                        chip.suggestion,
                    )
                }
                for ((index, canonical) in member.wordIndices.withIndex()) {
                    val word = reading.words[canonical]
                    // Use the recognizer's end time, before any repair for display.
                    val unsettled = tentativeFromMs != null && words[canonical].endMs > tentativeFromMs
                    if (unsettled && unsettledFrom == null) unsettledFrom = turnWords.size
                    playback.place(canonical, id, turnWords.size)
                    turnWords += WordUi(
                        text = word.text,
                        startMs = word.startMs,
                        canonicalIndex = canonical,
                        endMs = word.endMs,
                        speakerId = word.speaker,
                        prefix = if (label != null && index == 0) "($label: " else "",
                        suffix = if (label != null && index == member.wordIndices.lastIndex) ")" else "",
                        interjectionTone = chip?.tone,
                        unsettled = unsettled,
                    )
                }
            }
            val over = ReadingText.over(row) { displayName(made(it).name, placeholderLabel) }
            val endMs = maxOf(row.startMs, turnWords.maxOfOrNull { maxOf(it.startMs, it.endMs) } ?: row.startMs)
            TurnUi(
                id = id,
                speakerId = row.speaker,
                name = speaker.name,
                tone = speaker.tone,
                startMs = row.startMs,
                endMs = endMs,
                auto = speaker.auto,
                renamable = speaker.renamable,
                words = turnWords.toImmutableList(),
                unsettledFrom = unsettledFrom,
                suggestion = speaker.suggestion?.takeIf { row.key == row.turnKey && offered.add(row.speaker) },
                continuation = row.continuation,
                over = over,
                crosstalk = row.crosstalk,
                inlineSuggestions = inline.toImmutableList(),
                background = speaker.background,
            )
        }
        val metadata = LinkedHashMap<String, TranscriptSpeaker>()
        for (word in words) {
            metadata.getOrPut(word.speaker) {
                val speaker = made(word.speaker)
                TranscriptSpeaker(speaker.name, speaker.tone, speaker.auto, speaker.background)
            }
        }
        val backgroundIds = metadata.filterValues { it.background }.keys
        val displayLabels = metadata.mapValues { (_, sp) -> displayName(sp.name, placeholderLabel) }
        // Hiding voices can change both paragraph boundaries and canonical indices.
        val momentPreviews = if (backgroundIds.isEmpty()) {
            MomentPreviewIndex.build(reading, displayLabels)
        } else {
            MomentPreviewIndex.build(words.filter { it.speaker !in backgroundIds }, displayLabels, endsBoundedByAudio)
        }
        return NoteTranscript(turns.toImmutableList(), playback.build(), metadata, momentPreviews)
    }

    /**
     * Resolving a missing name asks Android for the current app language. Share the result across
     * replies, suggestions and bookmarks in one transcript only. A later build reads the language again.
     */
    private fun placeholdersForTranscript(format: (Int) -> String): (Int) -> String {
        val labels = HashMap<Int, String>()
        return { number -> labels.getOrPut(number) { format(number) } }
    }

    private fun displayName(name: SpeakerNameUi, placeholder: (Int) -> String): String = when (name) {
        is SpeakerNameUi.Named -> name.text
        is SpeakerNameUi.Placeholder -> name.stored ?: placeholder(name.number)
    }
}
