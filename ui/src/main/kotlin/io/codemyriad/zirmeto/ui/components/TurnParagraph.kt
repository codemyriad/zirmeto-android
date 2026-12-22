// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md section 6.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.components

import android.view.ViewConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.theme.SANS_NORMAL_LINE_HEIGHT
import io.codemyriad.zirmeto.ui.theme.ZirmetoColors
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.theme.speaker
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A test probe: when provided, every composition of a [TurnParagraph] calls it once. The recomposition test uses it
 * to check that changing the active word recomposes only the paragraphs that hold the old or the new active word.
 */
internal val LocalTurnParagraphProbe = staticCompositionLocalOf<(() -> Unit)?> { null }

/**
 * One turn's paragraph: a single `Text` built from [words] (joined by spaces, none inside Chinese or Japanese text,
 * see [turnText]).
 *
 * [TurnMode.Read] (`transcript`, ink for every speaker): a tap calls [onWordTap] with the index of
 * the word under it; a tap on a space reaches the nearer word on the same line. The pressed word gets the accentTint
 * background. [activeIndex] is the word being played: its glyphs turn onAccentFill and a rounded accentFill
 * rectangle (radius 4, 3 dp wider on each side, the height of the font's content area as on board 03) is drawn
 * behind them from the text layout, one rectangle per line when the word wraps, so the text never reflows.
 *
 * [TurnMode.Draft] (`transcript`, ink; unsettled words use text4): plain text, taps do nothing.
 *
 * The paragraph that holds the active word has [ActiveWordStart] in its semantics: that word's start (ms), for tests.
 * It is not given to accessibility services.
 *
 * [matches] are search hits on the highlight wash; the current one is also set in weight 600.
 * [onPlayFromStart] adds the "Play from start of turn" accessibility action. [onActiveLine] receives the top of the
 * active word's line (px, in this paragraph's coordinates) on every text layout and when the active word changes.
 * The Note screen passes it only to the turn that holds the active word, to follow playback.
 *
 * Known gaps against ui.md section 6 and features.md sections 3.3 and 14, for the owner's review:
 * - The words are not links, so TalkBack has no action for each word, only "Play from start of turn". A tap gives
 *   a position, and the paragraph finds the word at that position in its text layout. A link for each word made
 *   one child node for each word, and long notes were then too slow to scroll, to open and to draw. The device
 *   accessibility checks still permit small inline word links, which no longer exist.
 *
 * The annotated text is built once per words, mode, unsettled range and matches. The active and the pressed word are
 * drawn from the text layout in the draw phase, so a new [activeIndex] does not lay out the text again. In a list
 * only the turns with the old and the new active word recompose. The screen keys the list items by turn id and
 * passes null to every other turn.
 */
@Composable
@Suppress("LongParameterList") // ui.md section 6: words, active word, unsettled range, matches, tap, mode.
fun TurnParagraph(
    words: ImmutableList<WordUi>,
    activeIndex: Int?,
    onWordTap: (Int) -> Unit,
    modifier: Modifier = Modifier,
    mode: TurnMode = TurnMode.Read,
    unsettledFrom: Int? = null,
    matches: TurnMatches = TurnMatches.None,
    onPlayFromStart: (() -> Unit)? = null,
    onMarkMoment: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onActiveLine: ((top: Float) -> Unit)? = null,
    onMatchLine: ((top: Float) -> Unit)? = null,
) {
    val probe = LocalTurnParagraphProbe.current
    if (probe != null) SideEffect { probe() }
    val c = ZirmetoTheme.colors
    val style = ZirmetoTheme.type.transcript
    val color = c.ink
    val tap by rememberUpdatedState(onWordTap)
    val longPress by rememberUpdatedState(onLongPress)
    val starts = remember(words) { wordStarts(words) }
    val text = remember(words, mode, unsettledFrom, matches, c) {
        paragraph(words, starts, mode, unsettledFrom, matches, c)
    }
    val activeWord = activeIndex?.takeIf { mode == TurnMode.Read && it in words.indices }
    val active = activeWord?.let { starts[it] until starts[it] + words[it].text.length }?.takeIf { !it.isEmpty() }
    val highlights = remember { Highlights() }
    val measurer = rememberTextMeasurer()
    val line by rememberUpdatedState(onActiveLine)
    val currentActive by rememberUpdatedState(active)
    val currentMatch = matches.current?.let(matches.ranges::getOrNull)
    val matchLine by rememberUpdatedState(onMatchLine)
    val currentMatchRange by rememberUpdatedState(currentMatch)
    if (active != null && onActiveLine != null) {
        // A new active word does not lay out the text again, so this effect reports its line too.
        LaunchedEffect(active) {
            snapshotFlow { highlights.layout }.collect { if (it != null) reportActiveLine(it, active, line) }
        }
    }
    if (currentMatch != null && onMatchLine != null) {
        LaunchedEffect(currentMatch) {
            snapshotFlow { highlights.layout }.collect { if (it != null) reportActiveLine(it, currentMatch, matchLine) }
        }
    }
    // The same callback and tap modifier in each composition, so a new active word does not update the text node
    // or the tap detection.
    val onLayout = remember(highlights, measurer, words, starts, c, mode) {
        fun(result: TextLayoutResult) {
            highlights.layout = result
            highlights.glyphLayout = if (mode == TurnMode.Read) measurer.highlightLayout(result) else result
            highlights.chips = chipBackgrounds(words, starts, result, c)
            reportActiveLine(result, currentActive, line)
            reportActiveLine(result, currentMatchRange, matchLine)
        }
    }
    val taps = remember(words, starts, mode, highlights) {
        if (mode == TurnMode.Read) {
            Modifier.wordTaps(words, starts, highlights, onTap = { tap(it) }, onLongPress = { longPress?.invoke() })
        } else {
            Modifier
        }
    }
    val playLabel = stringResource(R.string.ui_turn_play_from_start)
    val markLabel = stringResource(R.string.ui_moments_mark_this)
    Text(
        text = text,
        modifier = modifier
            .fillMaxWidth()
            .then(taps)
            .drawWithContent {
                with(highlights) {
                    val current = matches.current?.let(matches.ranges::getOrNull)
                    draw(active, current, style.fontSize.toPx() * SANS_NORMAL_LINE_HEIGHT, c)
                }
            }
            .paragraphSemantics(
                activeWord?.takeIf { active != null },
                words,
                playLabel,
                onPlayFromStart,
                markLabel,
                onMarkMoment,
            ),
        style = style,
        color = color,
        onTextLayout = onLayout,
    )
}

/**
 * The text layout and the pressed word of one paragraph. Only the draw phase, the taps and the line effect read
 * them, so a new layout or a press does not recompose the paragraph.
 */
private class Highlights {
    var layout by mutableStateOf<TextLayoutResult?>(null)
    var pressed by mutableStateOf<IntRange?>(null)
    var glyphLayout: TextLayoutResult? = null
    var chips: List<Pair<Path, Color>> = emptyList()
    private val activeRects = WordRects()
    private val matchRects = WordRects()
    private val pressedRects = WordRects()

    /**
     * Draws the paragraph with the pressed word on accentTint and the [active] word on highlight in highlightInk.
     * [height] is the height of the word rectangles.
     */
    fun ContentDrawScope.draw(active: IntRange?, current: IntRange?, height: Float, c: ZirmetoColors) {
        val result = layout
        if (result == null) {
            drawContent()
            return
        }
        for ((path, tint) in chips) drawPath(path, tint)
        pressed?.let { drawWord(pressedRects.of(this, result, it, height), c.accentTint) }
        val rects = if (active != null) activeRects.of(this, result, active, height) else emptyList()
        drawWord(rects, c.highlight)
        drawContent()
        drawActiveGlyphs(glyphLayout ?: result, rects, c.highlight, c.highlightInk)
        if (current != null) {
            val stroke = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx())
            for (rect in matchRects.of(this, result, current, height)) {
                drawRoundRect(c.ink, rect.topLeft, rect.size, CornerRadius(4.dp.toPx()), style = stroke)
            }
        }
    }

    /** Draws [rects] in [color] with 4 dp corners. */
    private fun DrawScope.drawWord(rects: List<Rect>, color: Color) {
        val radius = CornerRadius(4.dp.toPx())
        for (rect in rects) drawRoundRect(color, rect.topLeft, rect.size, radius)
    }

    /**
     * Draws the active word's glyphs in [glyphs] over the paragraph. In each of [rects] it draws the [fill]
     * background again, which hides the glyphs in the paragraph colour, and then the same [layout] in [glyphs].
     */
    private fun DrawScope.drawActiveGlyphs(layout: TextLayoutResult, rects: List<Rect>, fill: Color, glyphs: Color) {
        val radius = CornerRadius(4.dp.toPx())
        for (rect in rects) {
            // 1 px inside the edge, so the background's antialiased edge is drawn once.
            clipRect(rect.left + 1f, rect.top + 1f, rect.right - 1f, rect.bottom - 1f) {
                drawRoundRect(color = fill, topLeft = rect.topLeft, size = rect.size, cornerRadius = radius)
                drawText(layout, color = glyphs)
            }
        }
    }
}

/**
 * The word taps of a Read paragraph: [onTap] gets the index of the tapped word, and [highlights] holds the pressed
 * word while the finger is down. A drag cancels the tap, so the list still scrolls.
 *
 * As `clickable` does in a scrolling list, the pressed word shows only after the tap timeout, so a scroll that
 * starts on a word does not flash it. A tap released before the timeout shows it for one frame.
 */
private fun Modifier.wordTaps(
    words: List<WordUi>,
    starts: IntArray,
    highlights: Highlights,
    onTap: (Int) -> Unit,
    onLongPress: (() -> Unit)? = null,
): Modifier = pointerInput(words) {
    fun wordAt(position: Offset): Int? = highlights.layout?.let { wordAt(it, words, starts, position) }
    detectTapGestures(
        onLongPress = if (onLongPress != null) ({ onLongPress() }) else null,
        onPress = { position ->
            val range = wordAt(position)?.let { starts[it] until starts[it] + words[it].text.length }
            try {
                coroutineScope {
                    val show = launch {
                        delay(ViewConfiguration.getTapTimeout().toLong())
                        highlights.pressed = range
                    }
                    val released = tryAwaitRelease()
                    val shown = show.isCompleted
                    show.cancel()
                    if (released && !shown) {
                        highlights.pressed = range
                        // The first frame can resume before it draws; the second one comes after a drawn frame.
                        withFrameNanos {}
                        withFrameNanos {}
                    }
                }
            } finally {
                // Also when the detector stops during a press: new words or a Draft paragraph.
                highlights.pressed = null
            }
        },
        onTap = { position -> wordAt(position)?.let(onTap) },
    )
}

/** The start (ms) of the word that a [TurnParagraph] shows as playing. Only tests read it. */
val ActiveWordStart = SemanticsPropertyKey<Long>("ActiveWordStart")

private var SemanticsPropertyReceiver.activeWordStart by ActiveWordStart

/** The start of the [active] word, for tests, and the "Play from start of turn" action of [onPlayFromStart]. */
@Suppress("LongParameterList")
private fun Modifier.paragraphSemantics(
    active: Int?,
    words: List<WordUi>,
    playLabel: String,
    onPlayFromStart: (() -> Unit)?,
    markLabel: String,
    onMarkMoment: (() -> Unit)?,
): Modifier = semantics {
    if (active != null) activeWordStart = words[active].startMs
    val actions = buildList {
        if (onPlayFromStart != null) {
            add(
                CustomAccessibilityAction(playLabel) {
                    onPlayFromStart()
                    true
                },
            )
        }
        if (onMarkMoment != null) {
            add(
                CustomAccessibilityAction(markLabel) {
                    onMarkMoment()
                    true
                },
            )
        }
    }
    if (actions.isNotEmpty()) customActions = actions
}

/** Gives [onActiveLine] the top of the line that holds [active] in [layout]; nothing without either. */
private fun reportActiveLine(layout: TextLayoutResult, active: IntRange?, onActiveLine: ((Float) -> Unit)?) {
    if (onActiveLine == null || active == null || active.isEmpty()) return
    if (active.first < layout.layoutInput.text.length) {
        onActiveLine(layout.getLineTop(layout.getLineForOffset(active.first)))
    }
}

/**
 * The index of the word at [position] in [layout], or null without words. On the space between two words of the
 * tapped line, the word with the smaller horizontal distance wins.
 */
private fun wordAt(layout: TextLayoutResult, words: List<WordUi>, starts: IntArray, position: Offset): Int? {
    if (words.isEmpty()) return null
    val length = layout.layoutInput.text.length
    val offset = characterAt(layout, position, layout.getOffsetForPosition(position).coerceIn(0, length))
    var low = 0
    var high = starts.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (starts[mid] - words[mid].prefix.length <= offset) low = mid + 1 else high = mid
    }
    var index = (low - 1).coerceAtLeast(0)
    val first = starts[index] - words[index].prefix.length
    val line = layout.getLineForVerticalPosition(position.y)
    // Right of the last word of a wrapped line, the offset can be the start of the next line.
    if (index > 0 && first < length && layout.getLineForOffset(first) > line) index -= 1
    return nearerWord(layout, words, starts, index, offset, position)
}

/**
 * The offset of the character under [position]. [caret], the caret offset nearest to it, is the character after the
 * tapped one on the right half of a glyph. Between two Chinese words without a space that is the next word (D-1483),
 * so the character before [caret] wins when its box on the tapped line holds the position.
 */
private fun characterAt(layout: TextLayoutResult, position: Offset, caret: Int): Int {
    // One code point back: a supplementary-plane character such as 𠮷 is two UTF-16 units.
    val text = layout.layoutInput.text.text
    val before = if (caret > 0) caret - Character.charCount(text.codePointBefore(caret)) else -1
    val holds = before >= 0 &&
        layout.getLineForOffset(before) == layout.getLineForVerticalPosition(position.y) &&
        layout.getBoundingBox(before).let { position.x >= it.left && position.x <= it.right }
    return if (holds) before else caret
}

/**
 * [index], or the word after it when [offset] is on the space between the two, both words are on the line of
 * [position] and the next word is nearer to it. The space is the character before the next word's start.
 */
@Suppress("LongParameterList") // Text geometry and the selected hit.
private fun nearerWord(
    layout: TextLayoutResult,
    words: List<WordUi>,
    starts: IntArray,
    index: Int,
    offset: Int,
    position: Offset,
): Int {
    val next = index + 1
    val nextStart = if (next < starts.size) starts[next] - words[next].prefix.length else -1
    val space = nextStart - 1
    val line = layout.getLineForVerticalPosition(position.y)
    val end = starts[index] + words[index].text.length + words[index].suffix.length
    // Chinese and Japanese words have no space between them (wordSeparator): the tapped character decides.
    val between = nextStart > end && space > starts[index] && offset >= space &&
        nextStart < layout.layoutInput.text.length &&
        layout.getLineForOffset(space - 1) == line && layout.getLineForOffset(nextStart) == line
    if (!between) return index
    val before = horizontalDistance(layout.getBoundingBox(end - 1), position.x)
    val after = horizontalDistance(layout.getBoundingBox(nextStart), position.x)
    return if (after < before) next else index
}

/** The distance from [x] to [box] along the line; 0 inside it. */
private fun horizontalDistance(box: Rect, x: Float): Float = maxOf(box.left - x, x - box.right, 0f)

/** The paragraph text with its unsettled colour (Draft) and its search highlights. */
@Suppress("LongParameterList") // Everything the cached text depends on.
private fun paragraph(
    words: List<WordUi>,
    starts: IntArray,
    mode: TurnMode,
    unsettledFrom: Int?,
    matches: TurnMatches,
    c: ZirmetoColors,
): AnnotatedString = buildAnnotatedString {
    append(turnText(words))
    val explicitUnsettled = words.any { it.unsettled }
    words.forEachIndexed { index, word ->
        val first = starts[index] - word.prefix.length
        val end = starts[index] + word.text.length + word.suffix.length
        word.interjectionTone?.let { tone ->
            val colors = c.speaker(tone)
            addStyle(SpanStyle(color = colors.ink), first, end)
            if (word.prefix.isNotEmpty()) addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), first, starts[index])
        }
        val unsettled = word.unsettled || (!explicitUnsettled && unsettledFrom != null && index >= unsettledFrom)
        if (mode != TurnMode.Read && unsettled) addStyle(SpanStyle(color = c.text4), starts[index], end)
    }
    matches.ranges.forEachIndexed { index, range ->
        val start = range.first.coerceIn(0, length)
        val end = (range.last + 1).coerceIn(start, length)
        val current = index == matches.current
        val hitStyle = SpanStyle(
            color = c.highlightInk,
            background = c.highlight,
            fontWeight = if (current) FontWeight.W600 else null,
        )
        addStyle(hitStyle, start, end)
    }
}

/**
 * The background rectangles of one word. They stay until the layout or the word changes, so a frame makes no path.
 * Per line of the word: the bounds of its glyphs, 3 dp wider on each side, [of]'s height
 * tall and centred on the line.
 */
private class WordRects {
    private var layout: TextLayoutResult? = null
    private var range: IntRange? = null
    private var rects: List<Rect> = emptyList()

    fun of(density: Density, layout: TextLayoutResult, range: IntRange, height: Float): List<Rect> {
        if (layout !== this.layout || range != this.range) {
            this.layout = layout
            this.range = range
            rects = measure(density, layout, range, height)
        }
        return rects
    }

    private fun measure(density: Density, layout: TextLayoutResult, range: IntRange, height: Float): List<Rect> {
        val end = range.last + 1
        if (range.isEmpty() || range.first < 0 || end > layout.layoutInput.text.length) return emptyList()
        val outset = with(density) { 3.dp.toPx() }
        return (layout.getLineForOffset(range.first)..layout.getLineForOffset(range.last)).mapNotNull { line ->
            val start = maxOf(range.first, layout.getLineStart(line))
            val stop = minOf(end, layout.getLineEnd(line, visibleEnd = true))
            if (start >= stop) return@mapNotNull null
            val bounds = layout.wordBounds(line, start, stop)
            val centre = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
            Rect(bounds.left - outset, centre - height / 2f, bounds.right + outset, centre + height / 2f)
        }
    }

    /**
     * At a soft wrap the range's exclusive end is the start of the next line. Android's selection path
     * includes that line's leading edge, so its bounds can cover this entire line (D-1483). Measure the
     * last character separately, keeping both UTF-16 units of a supplementary character together.
     */
    private fun TextLayoutResult.wordBounds(line: Int, start: Int, stop: Int): Rect {
        if (line + 1 == lineCount || stop != getLineStart(line + 1)) {
            return getPathForRange(start, stop).getBounds()
        }
        val last = layoutInput.text.text.offsetByCodePoints(stop, -1)
        val tail = getBoundingBox(last)
        return if (last <= start) tail else getPathForRange(start, last).apply { addRect(tail) }.getBounds()
    }
}

@Preview
@Composable
internal fun TurnParagraphPreview() {
    val words = (
        "Yes, four hundred. It's the second delivery problem: so the delivery slips to Thursday, but the price " +
            "stays as agreed in the March order."
        ).split(' ').mapIndexed { index, word -> WordUi(word, index * 400L) }.toImmutableList()
    ZirmetoTheme {
        Column(
            Modifier
                .width(390.dp)
                .background(ZirmetoTheme.colors.surface)
                .padding(horizontal = 20.dp),
        ) {
            TurnParagraph(words, activeIndex = 8, onWordTap = {})
            TurnParagraph(words, activeIndex = null, onWordTap = {}, mode = TurnMode.Draft, unsettledFrom = 12)
            TurnParagraph(words, null, {}, matches = TurnMatches(persistentListOf(36..42), current = 0))
        }
    }
}
