// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md sections 6 and 8.
@file:Suppress("FunctionNaming", "MagicNumber", "TooManyFunctions")

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.BannerCard
import io.codemyriad.zirmeto.ui.components.LargeChip
import io.codemyriad.zirmeto.ui.components.SuggestionCard
import io.codemyriad.zirmeto.ui.components.TurnHeader
import io.codemyriad.zirmeto.ui.components.TurnMatches
import io.codemyriad.zirmeto.ui.components.TurnMode
import io.codemyriad.zirmeto.ui.components.TurnParagraph
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.VersionChip
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.components.display
import io.codemyriad.zirmeto.ui.format.Counts
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.Tone
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay

/** The chips' 48 dp layouts hold 8 dp above and below their 32 dp visuals; the chips row gives them back. */
private val ChipSlack = 8.dp

/** Auto-follow puts the active line at 30 % of the transcript's height, once it leaves the top 70 %. */
private const val FOLLOW_AT = 0.3f
private const val FOLLOW_BAND = 0.7f

/** The extra space between a turn header and its paragraph in Read and Draft modes (see [Turn]). */
internal val ParagraphGap = 1.5.dp

/** Auto-follow resumes after 4 s without scrolling (ui.md section 6, TurnParagraph). */
private const val FOLLOW_RESUME_MS = 4_000L

/**
 * The chips row of Read & listen (board 03): the trust chip (a tap toggles its banner), the version chip with 2 or
 * more readable variants (opens the Versions sheet) and "3 speakers" (hidden at 0), 8 dp apart, wrapping. Board
 * padding top 6, horizontal 16, bottom 10. The tappable chips are 48 dp high around their 32 dp visuals: the row is
 * drawn 4 dp into the top bar's layout (whose 48 dp buttons end 2 dp below their visuals) and the wrapped row
 * takes the chips' bottom slack as its gap, so the board's pixels do not move (ui.md section 5). With no speaker
 * count the last row is a chip row, and its slack adds 8 dp above the banners.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NoteChipsRow(chips: NoteChipsUi, onEvent: (NoteEvent) -> Unit, showSpeakerCount: Boolean = true) {
    val c = ZirmetoTheme.colors
    // QA 25 Nov: no "Verified" tag; a document that is fine says nothing (Document info still shows its trust).
    val trust = chips.trust.takeIf { it != TrustUi.VERIFIED }
    val speakers = showSpeakerCount && chips.speakers > 0
    if (trust == null && chips.version == null && !speakers) return
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .trimVertical(top = ChipSlack - 4.dp, bottom = 0.dp)
            .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        // The 8 dp below a chip's visual is its slack; the speaker count's line is 32 dp with no slack.
        verticalArrangement = Arrangement.spacedBy(8.dp - ChipSlack),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (trust != null) {
            val (label, tone) = trustChip(trust)
            LargeChip(text = label, tone = tone, onClick = { onEvent(NoteEvent.TrustChip) })
        }
        chips.version?.let { version ->
            val suffix = when (version.kind) {
                VersionKindUi.ORIGINAL -> null
                VersionKindUi.MERGED -> stringResource(R.string.ui_version_suffix_merged)
                VersionKindUi.TRANSCRIBED_AGAIN -> stringResource(R.string.ui_version_suffix_again)
            }
            val text = stringResource(R.string.ui_version_chip, version.index, version.count)
            VersionChip(
                text = if (suffix == null) text else stringResource(R.string.ui_join_space, text, suffix),
                onClick = { onEvent(NoteEvent.OpenVersions) },
            )
        }
        if (speakers) {
            Box(Modifier.heightIn(min = 32.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = Counts.plural(R.plurals.ui_count_speakers, chips.speakers),
                    style = ZirmetoTheme.type.caption,
                    color = c.text2,
                )
            }
        }
    }
}

/** The trust chip's copy and tone (features.md section 3.3). */
@Composable
internal fun trustChip(trust: TrustUi): Pair<String, Tone> = when (trust) {
    TrustUi.VERIFIED -> stringResource(R.string.ui_trust_verified) to Tone.Ok
    TrustUi.NOT_VERIFIED -> stringResource(R.string.ui_trust_not_verified) to Tone.Warn
    TrustUi.AUDIO_CHANGED -> stringResource(R.string.ui_trust_audio_changed) to Tone.Warn
    TrustUi.UNREADABLE -> stringResource(R.string.ui_trust_unreadable) to Tone.Error
    TrustUi.NEWER_FORMAT -> stringResource(R.string.ui_trust_newer_format) to Tone.Error
}

/**
 * Lays the content out [top] higher and [bottom] shorter than it measures (negative values add space), as a
 * negative margin. The touch areas keep their full size: nothing clips them.
 */
internal fun Modifier.trimVertical(top: Dp, bottom: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val topPx = top.roundToPx()
    val height = (placeable.height - topPx - bottom.roundToPx()).coerceAtLeast(0)
    layout(placeable.width, height) { placeable.place(0, -topPx) }
}

/**
 * The in-note search header (no board; ui.md section 8), in the top bar's place and height: Close search (48 dp),
 * the compact search field "Search in transcript", the counter "2 of 7" (or "No matches"), then Previous and Next
 * match. Opening with an empty query focuses the field.
 */
/**
 * Where the active line is: the list's and the active paragraph's coordinates, the line's top in the paragraph and
 * the list's height (px).
 * Plain fields, not state: only the follow effect reads them, after a frame.
 */
internal class ActiveLine {
    var list: LayoutCoordinates? = null
    var paragraph: LayoutCoordinates? = null
    var top: Float? = null
    var height: Int = 0

    /** The line's top in the list's coordinates, or null while the active paragraph is not laid out. */
    fun y(): Float? {
        val list = list
        val paragraph = paragraph?.takeIf { it.isAttached }
        val top = top
        return if (list != null && paragraph != null && top != null) {
            list.localPositionOf(paragraph, Offset(0f, top)).y
        } else {
            null
        }
    }
}

/**
 * The transcript pane (board 03): surface with a 1 dp line top border, padding 0/20/16. One item per turn, keyed by
 * its id: the speaker header (or the inline suggestion card) and the paragraph. Only the turn that holds the
 * active word gets it, so a new word recomposes two turns at most. While [anchor] plays, the active word comes from
 * the position extrapolated each frame instead of [activeWord] (the published position).
 *
 * While [following], a new active word scrolls its line to 30 % of the pane once it leaves the top 70 %; a drag
 * pauses following ([NoteEvent.PauseFollowing]) and, while [followPaused], 4 s without scrolling resume it
 * ([NoteEvent.FollowPlayback]). The current search match scrolls into view. With [noWords] and no turns, the pane
 * shows the empty state ("No speech").
 *
 * Background voices (D112 / L-86): each run of consecutive background turns folds into one row, "2 background voices
 * hidden" ([BackgroundFold]); a tap opens the run in place, its turns greyed, and a tap on a greyed name opens the
 * Name sheet. Every turn keeps its own item (a folded turn draws nothing), so the follow and search scrolls still
 * find a turn by its index.
 */
@Composable
@Suppress("LongParameterList") // The transcript inputs and the follow state.
internal fun TranscriptPane(
    turns: ImmutableList<TurnUi>,
    activeWord: WordRef?,
    search: TranscriptSearchUi?,
    following: Boolean,
    followPaused: Boolean,
    listState: LazyListState,
    onEvent: (NoteEvent) -> Unit,
    modifier: Modifier = Modifier,
    noWords: Boolean = false,
    anchor: PlaybackAnchor? = null,
    header: (@Composable () -> Unit)? = null,
) {
    val c = ZirmetoTheme.colors
    val playingWord = frameWord(turns, anchor, activeWord)
    val matches = remember(search) { search?.byTurn() ?: emptyMap() }
    val active = remember { ActiveLine() }
    val match = remember { ActiveLine() }
    val onLine = remember { { top: Float -> active.top = top } }
    val onPlaced = remember { { coordinates: LayoutCoordinates -> active.paragraph = coordinates } }
    val onMatchLine = remember { { top: Float -> match.top = top } }
    val onMatchPlaced = remember { { coordinates: LayoutCoordinates -> match.paragraph = coordinates } }
    val headerItems = if (header == null) 0 else 1
    val runs = remember(turns) { backgroundRuns(turns) }
    var open by rememberSaveable { mutableStateOf(listOf<String>()) }
    val followed = followed(playingWord, runs, open)
    FollowEffects(turns, followed, following, followPaused, listState, active, onEvent, headerItems)
    SearchScroll(turns, search, listState, headerItems, match)
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("transcript-list")
            .background(c.meetingSurface)
            .drawBehind { if (header == null) drawRect(c.line, Offset.Zero, Size(size.width, 1.dp.toPx())) }
            .onGloballyPositioned {
                active.list = it
                active.height = it.size.height
                match.list = it
                match.height = it.size.height
            },
        state = listState,
        contentPadding = PaddingValues(top = if (header == null) 0.5.dp else 0.dp, bottom = 16.dp),
    ) {
        if (header != null) item(key = Int.MIN_VALUE) { header() }
        if (noWords && turns.isEmpty()) {
            item(key = "no-words") { Box(Modifier.padding(horizontal = 20.dp)) { NoWordsCard() } }
        }
        items(turns, key = { it.id }) { turn ->
            val activeIndex = playingWord?.takeIf { it.turnId == turn.id }?.index
            val turnMatches = matches[turn.id] ?: TurnMatches.None
            val hasCurrentMatch = turnMatches.current != null
            val run = runs[turn.id]
            TranscriptItem(
                turn = turn,
                run = run,
                open = run == null || run.key in open,
                onToggle = { key -> open = if (key in open) open - key else open + key },
                activeIndex = activeIndex,
                matches = turnMatches,
                onEvent = onEvent,
                onActiveLine = if (activeIndex != null) onLine else null,
                onMatchLine = if (hasCurrentMatch) onMatchLine else null,
                onParagraphPlaced = paragraphPlacement(activeIndex != null, hasCurrentMatch, onPlaced, onMatchPlaced),
            )
        }
    }
}

private fun paragraphPlacement(
    trackActive: Boolean,
    trackMatch: Boolean,
    onPlaced: (LayoutCoordinates) -> Unit,
    onMatchPlaced: (LayoutCoordinates) -> Unit,
): ((LayoutCoordinates) -> Unit)? = when {
    trackActive && trackMatch -> { coords ->
        onPlaced(coords)
        onMatchPlaced(coords)
    }
    trackActive -> onPlaced
    trackMatch -> onMatchPlaced
    else -> null
}

/**
 * One item of the transcript: a turn, or a turn of a run of background voices ([run]): the run's first turn carries
 * the folded row, and the run's turns show greyed only while [open].
 */
@Composable
@Suppress("LongParameterList") // The turn, its run, its active word and matches, the events and the follow hooks.
private fun TranscriptItem(
    turn: TurnUi,
    run: BackgroundRun?,
    open: Boolean,
    onToggle: (String) -> Unit,
    activeIndex: Int?,
    matches: TurnMatches,
    onEvent: (NoteEvent) -> Unit,
    onActiveLine: ((Float) -> Unit)?,
    onMatchLine: ((Float) -> Unit)?,
    onParagraphPlaced: ((LayoutCoordinates) -> Unit)?,
) {
    Column(Modifier.padding(horizontal = 20.dp)) {
        if (run != null && run.first) BackgroundFold(run, open = open) { onToggle(run.key) }
        if (open) {
            Box(
                Modifier
                    .testTag("transcript-turn-${turn.id}")
                    .then(if (run != null) Modifier.alpha(BACKGROUND_TURN_ALPHA) else Modifier),
            ) {
                Turn(turn, activeIndex, matches, onEvent, onActiveLine, onMatchLine, onParagraphPlaced)
            }
        }
    }
}

/** An opened background turn is greyed (D112 / L-86). */
private const val BACKGROUND_TURN_ALPHA = 0.5f

/**
 * The empty transcript: a document with no words (the Library row says "· No speech"). A plain card, 16 dp below
 * the top of the pane: "No speech" — "No words were found in this recording." (the copy of the TXT export).
 */
@Composable
private fun NoWordsCard() {
    BannerCard(
        tone = Tone.Plain,
        title = stringResource(R.string.ui_note_no_words_title),
        body = stringResource(R.string.ui_note_no_words_body),
        modifier = Modifier.padding(top = 16.dp),
    )
}

/**
 * Auto-follow (see [TranscriptPane]): a drag pauses it, 4 s without scrolling resume it, and a new active word
 * scrolls its line to 30 % of the pane once it leaves the top 70 %.
 */
@Composable
@Suppress("LongParameterList") // The transcript, the follow state and where the active line is.
private fun FollowEffects(
    turns: ImmutableList<TurnUi>,
    activeWord: WordRef?,
    following: Boolean,
    followPaused: Boolean,
    listState: LazyListState,
    active: ActiveLine,
    onEvent: (NoteEvent) -> Unit,
    headerItems: Int,
) {
    val event by rememberUpdatedState(onEvent)
    val follows by rememberUpdatedState(following)
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect {
            // Only a drag during playback pauses auto-follow: with playback paused there is nothing to follow.
            if (it is DragInteraction.Start && follows) event(NoteEvent.PauseFollowing)
        }
    }
    if (followPaused) {
        LaunchedEffect(listState.isScrollInProgress) {
            if (!listState.isScrollInProgress) {
                delay(FOLLOW_RESUME_MS)
                event(NoteEvent.FollowPlayback)
            }
        }
    }
    if (following && activeWord != null) {
        LaunchedEffect(activeWord, headerItems) {
            val turnIndex = turns.indexOfFirst { it.id == activeWord.turnId }
            if (turnIndex < 0) return@LaunchedEffect
            val index = turnIndex + headerItems
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) listState.scrollToItem(index)
            withFrameNanos {}
            val y = active.y() ?: return@LaunchedEffect
            val pane = active.height
            if (y < 0f || y > pane * FOLLOW_BAND) listState.animateScrollBy(y - pane * FOLLOW_AT)
        }
    }
}

/** Scrolls the current search match line into view using its text-layout coordinates. */
@Composable
internal fun SearchScroll(
    turns: ImmutableList<TurnUi>,
    search: TranscriptSearchUi?,
    listState: LazyListState,
    headerItems: Int,
    match: ActiveLine,
) {
    val current = search?.matches?.getOrNull(search.current) ?: return
    LaunchedEffect(current, headerItems) {
        val turnIndex = turns.indexOfFirst { it.id == current.turnId }
        if (turnIndex < 0) return@LaunchedEffect
        val index = turnIndex + headerItems
        val headerVisible = listState.firstVisibleItemIndex < headerItems
        val targetVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == index }
        val targetClipped = listState.firstVisibleItemIndex == index && listState.firstVisibleItemScrollOffset > 0
        if (headerVisible || !targetVisible || targetClipped) {
            listState.scrollToItem(index)
        }
        withFrameNanos {}
        val y = match.y() ?: run {
            withFrameNanos {}
            match.y()
        } ?: return@LaunchedEffect
        val pane = match.height
        if (pane > 0 && (y < 0f || y > pane * FOLLOW_BAND)) {
            listState.animateScrollBy(y - pane * FOLLOW_AT)
        }
    }
}

/**
 * One turn: the 48 dp speaker header, or the suggestion card with the paragraph 6 dp below it. Below a header the
 * paragraph starts [ParagraphGap] lower than TurnHeader's 6 dp give: board 03 measures 1.5 dp more between the
 * speaker line and the first text line, because the browser's 1.6 line box is 27.2 dp and the header's mono time
 * sets a 17 dp line.
 */
@Composable
@Suppress("LongParameterList") // The turn, its active word and matches, the events and the follow hooks.
private fun Turn(
    turn: TurnUi,
    activeIndex: Int?,
    matches: TurnMatches,
    onEvent: (NoteEvent) -> Unit,
    onActiveLine: ((Float) -> Unit)?,
    onMatchLine: ((Float) -> Unit)?,
    onParagraphPlaced: ((LayoutCoordinates) -> Unit)?,
) {
    val name = turn.name.display()
    val onSpeaker = if (turn.renamable) ({ onEvent(NoteEvent.SpeakerTap(turn.speakerId)) }) else null
    Column {
        val suggestion = turn.suggestion
        if (suggestion != null) {
            SuggestionCard(
                speaker = name,
                tone = turn.tone,
                timeMs = turn.startMs,
                name = suggestion.name,
                onYes = { onEvent(NoteEvent.AcceptSuggestion(turn.speakerId, suggestion.voiceId)) },
                onNo = { onEvent(NoteEvent.RejectSuggestion(turn.speakerId, suggestion.voiceId)) },
                onSpeaker = onSpeaker,
                modifier = Modifier.padding(top = 12.dp),
                continuation = turn.continuation,
                over = turn.over,
                crosstalk = turn.crosstalk,
            )
        } else {
            TurnHeader(
                name = name,
                tone = turn.tone,
                timeMs = turn.startMs,
                auto = turn.auto,
                onClick = onSpeaker,
                continuation = turn.continuation,
                over = turn.over,
                crosstalk = turn.crosstalk,
            )
        }
        turn.inlineSuggestions.forEach { inline ->
            SuggestionCard(
                speaker = inline.name,
                tone = inline.tone,
                timeMs = inline.startMs,
                name = inline.suggestion.name,
                onYes = { onEvent(NoteEvent.AcceptSuggestion(inline.speakerId, inline.suggestion.voiceId)) },
                onNo = { onEvent(NoteEvent.RejectSuggestion(inline.speakerId, inline.suggestion.voiceId)) },
                onSpeaker = if (turn.renamable) ({ onEvent(NoteEvent.SpeakerTap(inline.speakerId)) }) else null,
            )
        }
        TurnParagraphWithMenu(
            turn = turn,
            activeIndex = activeIndex,
            matches = matches,
            hasSuggestion = suggestion != null,
            onEvent = onEvent,
            onActiveLine = onActiveLine,
            onMatchLine = onMatchLine,
            onParagraphPlaced = onParagraphPlaced,
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun TurnParagraphWithMenu(
    turn: TurnUi,
    activeIndex: Int?,
    matches: TurnMatches,
    hasSuggestion: Boolean,
    onEvent: (NoteEvent) -> Unit,
    onActiveLine: ((Float) -> Unit)?,
    onMatchLine: ((Float) -> Unit)?,
    onParagraphPlaced: ((LayoutCoordinates) -> Unit)?,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        TurnParagraph(
            words = turn.words,
            activeIndex = activeIndex,
            onWordTap = { onEvent(NoteEvent.WordTap(WordRef(turn.id, it))) },
            modifier = Modifier
                .then(if (onParagraphPlaced != null) Modifier.onGloballyPositioned(onParagraphPlaced) else Modifier)
                .padding(top = if (hasSuggestion) 6.dp else ParagraphGap),
            mode = TurnMode.Read,
            matches = matches,
            onPlayFromStart = { onEvent(NoteEvent.PlayTurn(turn.id)) },
            onMarkMoment = { onEvent(NoteEvent.MarkTurnMoment(turn.id)) },
            onLongPress = { menuOpen = true },
            onActiveLine = onActiveLine,
            onMatchLine = onMatchLine,
        )
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ui_moments_mark_this)) },
                leadingIcon = {
                    ZirmetoIcon(Glyph.Bookmark, 18.dp, 1.8f, ZirmetoTheme.colors.ink, contentDescription = null)
                },
                onClick = {
                    menuOpen = false
                    onEvent(NoteEvent.MarkTurnMoment(turn.id))
                },
                modifier = Modifier.testTag("turn-mark-moment-${turn.id}"),
            )
        }
    }
}

/** The search hits per turn id, with the current hit marked in its own turn. */
internal fun TranscriptSearchUi.byTurn(): Map<String, TurnMatches> {
    val current = matches.getOrNull(current)
    return matches.groupBy { it.turnId }.mapValues { (_, hits) ->
        TurnMatches(
            ranges = hits.map { it.range }.toImmutableList(),
            current = current?.let { hits.indexOf(it) }?.takeIf { it >= 0 },
        )
    }
}
