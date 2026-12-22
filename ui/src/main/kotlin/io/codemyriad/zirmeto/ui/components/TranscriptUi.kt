package io.codemyriad.zirmeto.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.res.stringResource
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** One transcript word: its [text] as the paragraph shows it (with its punctuation) and where it starts in the audio. */
@Immutable
data class WordUi(
    val text: String,
    val startMs: Long,
    val canonicalIndex: Int = -1,
    val endMs: Long = startMs,
    val speakerId: String = "",
    val prefix: String = "",
    val suffix: String = "",
    val interjectionTone: SpeakerTone? = null,
    val unsettled: Boolean = false,
)

/** How a transcript is shown: [Read] is the sealed transcript of Read & listen, [Draft] the Transcribing draft. */
enum class TurnMode { Read, Draft }

/**
 * Search hits in one paragraph: [ranges] are character ranges of [turnText] (end exclusive is `last + 1`), in text
 * order; [current] indexes the current match in [ranges], when it is in this paragraph.
 */
@Immutable
data class TurnMatches(val ranges: ImmutableList<IntRange>, val current: Int? = null) {
    companion object {
        val None: TurnMatches = TurnMatches(persistentListOf())
    }
}

/**
 * The text of a paragraph: the words joined by [wordSeparator], a single space except inside Chinese or Japanese
 * text. [TurnMatches] ranges index into this string, so transcript search maps spoken hits onto these offsets.
 */
fun turnText(words: List<WordUi>): String = buildString {
    words.forEachIndexed { index, word ->
        if (index > 0) append(wordSeparator(words[index - 1], word))
        append(word.prefix).append(word.text).append(word.suffix)
    }
}

/** One contiguous spoken span inside [turnText], omitting synthetic inline speaker labels, with its rendered [offset]. */
data class SpokenSegment(val text: String, val offset: Int)

/**
 * Splits [words] into contiguous spoken spans matching [turnText] offsets while excluding synthetic inline speaker
 * labels ([WordUi.prefix] and [WordUi.suffix]) so search never matches unspoken labels (BUG-CLASSES #9).
 */
fun spokenSegments(words: List<WordUi>): List<SpokenSegment> {
    if (words.isEmpty()) return emptyList()
    val spans = ArrayList<SpokenSegment>()
    val current = StringBuilder()
    var spanOffset = 0
    var renderedOffset = 0
    words.forEachIndexed { index, word ->
        val sep = if (index > 0) wordSeparator(words[index - 1], word) else ""
        renderedOffset += sep.length
        if (word.prefix.isNotEmpty() && current.isNotEmpty()) {
            spans += SpokenSegment(current.toString(), spanOffset)
            current.setLength(0)
        }
        renderedOffset += word.prefix.length
        if (current.isEmpty()) spanOffset = renderedOffset else current.append(sep)
        current.append(word.text)
        renderedOffset += word.text.length
        if (word.suffix.isNotEmpty()) {
            spans += SpokenSegment(current.toString(), spanOffset)
            current.setLength(0)
            renderedOffset += word.suffix.length
        }
    }
    if (current.isNotEmpty()) spans += SpokenSegment(current.toString(), spanOffset)
    return spans
}

/** The start offset of each word in [turnText]. */
internal fun wordStarts(words: List<WordUi>): IntArray {
    val starts = IntArray(words.size)
    var offset = 0
    words.forEachIndexed { index, word ->
        if (index > 0) offset += wordSeparator(words[index - 1], word).length
        starts[index] = offset + word.prefix.length
        offset += word.prefix.length + word.text.length + word.suffix.length
    }
    return starts
}

/**
 * What [turnText] puts between [previous] and [next]: nothing when the last letter of [previous] and the first letter
 * of [next] are both Han, Hiragana or Katakana, else one space (D-1483). Chinese and Japanese are written without
 * spaces, and a mixed-language transcript times each of their characters or short pieces as its own word, so a space
 * there would split the sentence. Punctuation between the letters is kept as stored ("刚刚,呃"); a Latin word, a
 * number and an interjection's parentheses keep their spaces.
 */
internal fun wordSeparator(previous: WordUi, next: WordUi): String {
    if (previous.suffix.isNotEmpty() || next.prefix.isNotEmpty()) return " "
    val last = previous.text.lastLetter()?.takeIf { it.unspaced() }
    val first = next.text.firstLetter()?.takeIf { it.unspaced() }
    return if (last != null && first != null) "" else " "
}

private fun String.lastLetter(): Int? {
    var index = length
    while (index > 0) {
        val point = codePointBefore(index)
        if (Character.isLetterOrDigit(point)) return point
        index -= Character.charCount(point)
    }
    return null
}

private fun String.firstLetter(): Int? {
    var index = 0
    while (index < length) {
        val point = codePointAt(index)
        if (Character.isLetterOrDigit(point)) return point
        index += Character.charCount(point)
    }
    return null
}

/**
 * Whether [this] code point belongs to a script written without spaces between words: Han, Hiragana, Katakana, and
 * the Katakana-Hiragana prolonged sound mark, whose script is Common.
 */
private fun Int.unspaced(): Boolean = this == PROLONGED_SOUND_MARK || when (Character.UnicodeScript.of(this)) {
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
    else -> false
}

private const val PROLONGED_SOUND_MARK = 0x30FC

/**
 * A speaker's label as the transcript shows it (ui.md section 7). The file is the truth (D47): a stored label is shown
 * verbatim, whatever language wrote it.
 * - [Named]: a name.
 * - [Placeholder]: a speaker without a name yet (amber, offered for naming). [stored] is the placeholder label the
 *   file stores, such as "Voce 3" from an Italian writer. It is null only when the file stores no label; the UI then
 *   shows "Speaker [number]" in the UI language (D53.3). [number] is the placeholder's number (the avatar).
 */
sealed interface SpeakerNameUi {
    @Immutable
    data class Named(val text: String) : SpeakerNameUi

    @Immutable
    data class Placeholder(val number: Int, val stored: String? = null) : SpeakerNameUi
}

/** The label of this speaker: the stored label verbatim, or "Speaker N" in the UI language when there is none. */
@Composable
@ReadOnlyComposable
fun SpeakerNameUi.display(): String = when (this) {
    is SpeakerNameUi.Named -> text
    is SpeakerNameUi.Placeholder -> stored ?: stringResource(R.string.ui_speaker_label, number)
}

/** A saved voice that the matcher suggests for a placeholder speaker ("Is this **Luca**?"). */
@Immutable
data class SuggestionUi(val voiceId: String, val name: String)

/**
 * One transcript turn (ui.md section 7): the words of one speaker in a row. [startMs] is the turn header time.
 * [auto] shows the "auto" badge; [renamable] makes the header a button that opens the Name sheet. In the draft,
 * the words from [unsettledFrom] on may still change. [suggestion] puts the inline suggestion card at this turn.
 *
 * [renamable] = false makes the header a plain label, with no tap and no message. Keep it true while a rename is
 * only blocked for a time (`NoteUiState.readOnlyReason`: a pending job, a trust state other than OK, the save
 * step). The tap then reaches the ViewModel, which shows `NoteDialog.ReadOnly` with the reason.
 */
@Immutable
data class TurnUi(
    val id: String,
    val speakerId: String,
    val name: SpeakerNameUi,
    val tone: SpeakerTone,
    val startMs: Long,
    val endMs: Long = startMs,
    val auto: Boolean = false,
    val renamable: Boolean = true,
    val words: ImmutableList<WordUi>,
    val unsettledFrom: Int? = null,
    val suggestion: SuggestionUi? = null,
    val continuation: Boolean = false,
    val over: String = "",
    val crosstalk: Boolean = false,
    val inlineSuggestions: ImmutableList<InlineSuggestionUi> = persistentListOf(),
    /** A background voice's turn (D112 / L-86): consecutive ones fold into "{n} background voices hidden". */
    val background: Boolean = false,
)

/** An inline speaker still gets their naming suggestion, outside the unchanged transcript paragraph. */
@Immutable
data class InlineSuggestionUi(
    val speakerId: String,
    val name: String,
    val tone: SpeakerTone,
    val startMs: Long,
    val suggestion: SuggestionUi,
)

/** One word of the transcript: word [index] of the turn [turnId] (the active word, a word tap). */
@Immutable
data class WordRef(val turnId: String, val index: Int)
