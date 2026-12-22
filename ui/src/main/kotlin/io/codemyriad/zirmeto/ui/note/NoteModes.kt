// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md sections 6 and 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.QueuedCard
import io.codemyriad.zirmeto.ui.components.SuggestionCard
import io.codemyriad.zirmeto.ui.components.TurnHeader
import io.codemyriad.zirmeto.ui.components.TurnMatches
import io.codemyriad.zirmeto.ui.components.TurnMode
import io.codemyriad.zirmeto.ui.components.TurnParagraph
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.display
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive

/** The large step that scrolls the draft to its end; the list stops at the end. */
private const val TO_END_PX = 1_000_000f

/** The margins of a banner or card at the progress card's place: 8 dp above, 16 dp at the sides. */
private val TopItemPadding = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp)

/**
 * The body of every Note mode except Reading (features.md section 3, table; ui.md section 8):
 *
 * - Audio only and Unplayable: the banners.
 * - Queued: the Queued card and the banners; over a document, the Read & listen content follows.
 * - Processing: the pinned compact status, optional details sheet, shared [MeetingHeader] and live draft.
 * - Paused: the shared [MeetingHeader] with the pause banner and the read-only draft.
 * - Failed: the shared [MeetingHeader] with the failure banner and the draft so far; over a document, the Read &
 *   listen content follows.
 *
 * Without a player, the content keeps clear of the navigation bar.
 *
 * Processing, Paused, Failed without a document and Reading share the screen's single [listState], so transitions
 * between them (Stop, Resume, a failure, or transcription completing) keep the scroll position seamlessly.
 */
@Composable
@Suppress("LongParameterList") // State, shared list/scroll state, draft follow controls and events.
internal fun ColumnScope.NoteModeBody(
    state: NoteUiState,
    listState: LazyListState,
    scrolled: Boolean,
    draftFollow: MutableState<Boolean>,
    followLiveRequest: Int,
    onEvent: (NoteEvent) -> Unit,
) {
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottom = if (state.playback == null && state.mode !is NoteMode.Recording) navigationBar else 0.dp
    if (state.showsDraftList()) {
        DraftList(
            state = state,
            listState = listState,
            scrolled = scrolled,
            follow = draftFollow,
            followLiveRequest = followLiveRequest,
            bottom = bottom,
            onEvent = onEvent,
        )
    } else {
        OtherModeBody(state, listState, onEvent)
    }
}

/** The modes without a draft: banners, the Queued card, and the document below a card or a failure banner. */
@Composable
private fun ColumnScope.OtherModeBody(state: NoteUiState, listState: LazyListState, onEvent: (NoteEvent) -> Unit) {
    when (val mode = state.mode) {
        NoteMode.AudioOnly, NoteMode.Unplayable -> {
            TopBanners(state.banners, onEvent)
            Spacer(Modifier.weight(1f))
        }
        is NoteMode.Queued -> {
            QueuedCard(ahead = mode.ahead, onRemove = { onEvent(NoteEvent.RemoveFromQueue) }, modifier = TopItemPadding)
            if (mode.overDocument) {
                DocumentBelow(state, banners = true, listState, onEvent)
            } else {
                TopBanners(state.banners, onEvent)
                Spacer(Modifier.weight(1f))
            }
        }
        is NoteMode.Failed -> {
            TopBanners(state.banners, onEvent)
            DocumentBelow(state, banners = false, listState, onEvent)
        }
        else -> Spacer(Modifier.weight(1f))
    }
}

/** The banners at the progress card's place, 8 dp apart. */
@Composable
private fun TopBanners(banners: ImmutableList<BannerSpec>, onEvent: (NoteEvent) -> Unit) {
    banners.forEach { spec -> NoteBanner(spec, onEvent, TopItemPadding) }
}

@Composable
private fun NoteBanner(spec: BannerSpec, onEvent: (NoteEvent) -> Unit, modifier: Modifier) {
    Banner(
        spec = spec,
        onAction = { onEvent(NoteEvent.BannerAction(spec.id, it)) },
        modifier = modifier,
        onDismiss = { onEvent(NoteEvent.DismissBanner(spec.id)) },
    )
}

/**
 * The Read & listen content below a Queued card or a failure banner (a document being transcribed again). The
 * chips row is drawn 4 dp up into what is above it (see [NoteChipsRow]); 8 dp more keep it clear of the card.
 */
@Composable
private fun ColumnScope.DocumentBelow(
    state: NoteUiState,
    banners: Boolean,
    listState: LazyListState,
    onEvent: (NoteEvent) -> Unit,
) {
    Spacer(Modifier.height(8.dp))
    ReadAndListenBody(state = if (banners) state else state.copy(banners = persistentListOf()), listState, onEvent)
}

/**
 * One draft list survives Processing, Paused and Failed. The compact status stays pinned above the list;
 * the details sheet uses current state and is never owned by a lazy item. New text follows only while
 * the user is at the end and not searching; opening details or stopping/resuming does not move the draft.
 */
@Composable
@Suppress("LongParameterList") // State, shared list/scroll state, draft follow controls, inset and events.
private fun ColumnScope.DraftList(
    state: NoteUiState,
    listState: LazyListState,
    scrolled: Boolean,
    follow: MutableState<Boolean>,
    followLiveRequest: Int,
    bottom: Dp,
    onEvent: (NoteEvent) -> Unit,
) {
    val card = (state.mode as? NoteMode.Processing)?.card
    var momentScrollSeq by remember(state.noteId) { mutableIntStateOf(0) }
    var momentScroll by remember(state.noteId) { mutableStateOf<MomentScrollRequest?>(null) }
    DraftScrollEffects(state, listState, follow, followLiveRequest, momentScroll)
    var detailsOpen by rememberSaveable(state.noteId) { mutableStateOf(false) }
    LaunchedEffect(card != null) {
        if (card == null) detailsOpen = false
    }
    Column(Modifier.weight(1f).fillMaxWidth()) {
        val queued = state.mode as? NoteMode.Queued
        if (queued != null) {
            QueuedCard(queued.ahead, onRemove = { onEvent(NoteEvent.RemoveFromQueue) }, modifier = TopItemPadding)
        }
        DraftStatusStrip(state, scrolled, onDetails = { detailsOpen = true }, onEvent = onEvent)
        DraftItems(state, listState, bottom, onEvent) { index ->
            follow.value = false
            momentScroll = MomentScrollRequest(++momentScrollSeq, index)
        }
    }
    if (detailsOpen && card != null) {
        TranscribingDetails(
            progress = card,
            stopBusy = state.mode.stopBusy, // card != null: the mode is Processing
            notificationsOff = state.notificationsOff,
            onStop = { onEvent(NoteEvent.Stop) },
            onDownloadAction = { action ->
                card.download?.let { onEvent(NoteEvent.BannerAction(it.banner().id, action)) }
            },
            onDismiss = { detailsOpen = false },
        )
    }
}

@Composable
private fun DraftStatusStrip(
    state: NoteUiState,
    scrolled: Boolean,
    onDetails: () -> Unit,
    onEvent: (NoteEvent) -> Unit,
) {
    val surface = if (scrolled || state.search != null) {
        ZirmetoTheme.colors.meetingSurface
    } else {
        ZirmetoTheme.colors.bg
    }
    when (val mode = state.mode) {
        is NoteMode.Recording -> {
            RecordingStrip(recording = mode.recording, modifier = Modifier.background(surface))
            if (scrolled || state.search != null) HorizontalDivider(color = ZirmetoTheme.colors.line)
        }
        is NoteMode.Processing -> {
            TranscribingStatus(
                progress = mode.card,
                stopBusy = mode.stopBusy,
                onDetails = onDetails,
                onStop = { onEvent(NoteEvent.Stop) },
                modifier = Modifier.background(surface),
            )
            if (scrolled || state.search != null) HorizontalDivider(color = ZirmetoTheme.colors.line)
        }
        else -> Unit
    }
}

private data class MomentScrollRequest(val seq: Int, val index: Int)

/**
 * Tracks user drags to disengage auto-follow immediately, isolates [MutatorMutex] scroll cancellations from user
 * gestures so the collector stays alive, and handles Follow live and covered-moment jumps.
 */
@Composable
private fun DraftScrollEffects(
    state: NoteUiState,
    listState: LazyListState,
    follow: MutableState<Boolean>,
    followLiveRequest: Int,
    momentScroll: MomentScrollRequest?,
) {
    var stick by follow
    var programmatic by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) stick = false }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .drop(1)
            .collect { scrolling -> if (!scrolling && !programmatic) stick = !listState.canScrollForward }
    }
    val currentTurns by rememberUpdatedState(state.turns)
    val searching by rememberUpdatedState(state.search != null)
    LaunchedEffect(listState) {
        // drop(1): the turns shown on opening do not scroll; only new text does.
        snapshotFlow { currentTurns }.drop(1).collect { latest ->
            if (stick && !searching && latest.isNotEmpty()) {
                programmatic = true
                val done = try {
                    listState.scrollDraftToEnd()
                } finally {
                    programmatic = false
                }
                if (!done) stick = false
            }
        }
    }
    LaunchedEffect(followLiveRequest) {
        if (followLiveRequest > 0 && currentTurns.isNotEmpty()) {
            stick = true
            programmatic = true
            val done = try {
                listState.scrollDraftToEnd()
            } finally {
                programmatic = false
            }
            if (!done) stick = false
        }
    }
    LaunchedEffect(momentScroll) {
        val request = momentScroll ?: return@LaunchedEffect
        stick = false
        programmatic = true
        try {
            listState.scrollToItem(request.index)
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
        } finally {
            programmatic = false
        }
    }
}

/**
 * Scrolls the draft to its end, swallowing only a [MutatorMutex] interruption from a concurrent user drag while still
 * propagating cancellation of the owning coroutine scope.
 */
private suspend fun LazyListState.scrollDraftToEnd(): Boolean = try {
    val last = (layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
    scrollToItem(last)
    scrollBy(TO_END_PX)
    true
} catch (cancelled: CancellationException) {
    if (!currentCoroutineContext().isActive) throw cancelled
    false
}

/** The scrolling [MeetingHeader] and keyed draft turns on [ZirmetoTheme.colors.meetingSurface]. */
@Composable
private fun ColumnScope.DraftItems(
    state: NoteUiState,
    listState: LazyListState,
    bottom: Dp,
    onEvent: (NoteEvent) -> Unit,
    onScrollToTurn: (Int) -> Unit,
) {
    val c = ZirmetoTheme.colors
    val turns = state.turns
    val scrollingHeader = state.search == null
    val headerItems = if (scrollingHeader) 1 else 0
    val matches = remember(state.search) { state.search?.byTurn() ?: emptyMap() }
    val match = remember { ActiveLine() }
    val onMatchLine = remember { { top: Float -> match.top = top } }
    val onMatchPlaced = remember { { coordinates: LayoutCoordinates -> match.paragraph = coordinates } }
    val timeIndex = remember(turns) { TurnTimeIndex.build(turns) }
    val momentAction: ((MarkedMomentUi) -> (() -> Unit)?)? = if (state.playback == null) {
        { moment ->
            timeIndex.coveredTurnIndex(moment.atMs)?.let { turnIndex ->
                {
                    onScrollToTurn(turnIndex + headerItems)
                }
            }
        }
    } else {
        null
    }
    SearchScroll(turns, state.search, listState, headerItems, match)
    LazyColumn(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .testTag("transcribing-draft")
            .background(c.meetingSurface)
            .drawBehind {
                if (!scrollingHeader && state.mode !is NoteMode.Processing && state.mode !is NoteMode.Recording) {
                    drawRect(c.line, Offset.Zero, Size(size.width, 1.dp.toPx()))
                }
            }
            .onGloballyPositioned {
                match.list = it
                match.height = it.size.height
            },
        state = listState,
        contentPadding = PaddingValues(bottom = 16.dp + bottom),
    ) {
        if (scrollingHeader) {
            item(key = Int.MIN_VALUE, contentType = "meeting-header") {
                MeetingHeader(state, onEvent, momentAction = momentAction)
            }
        }
        val recordingPhase = (state.mode as? NoteMode.Recording)?.recording?.phase
        val showListening = turns.isEmpty() && state.search == null &&
            (recordingPhase == RecordingPhase.Recording || recordingPhase == RecordingPhase.Paused)
        if (showListening) {
            item(key = "recording-listening", contentType = "recording-listening") {
                RecordingListeningPlaceholder()
            }
        }
        items(turns, key = { it.id }, contentType = { "turn" }) { turn ->
            val turnMatches = matches[turn.id] ?: TurnMatches.None
            val hasCurrentMatch = turnMatches.current != null
            DraftTurn(
                turn = turn,
                matches = turnMatches,
                onEvent = onEvent,
                onMatchLine = if (hasCurrentMatch) onMatchLine else null,
                onParagraphPlaced = if (hasCurrentMatch) onMatchPlaced else null,
            )
        }
    }
}

@Composable
private fun RecordingListeningPlaceholder() {
    Text(
        text = stringResource(R.string.ui_live_listening),
        style = ZirmetoTheme.type.transcript,
        color = ZirmetoTheme.colors.text4,
        modifier = Modifier
            .padding(horizontal = 20.dp, vertical = 20.dp)
            .testTag("recording-listening"),
    )
}

/**
 * One draft turn on the unified meeting canvas, 20 dp from the sides: the speaker header (a 48 dp button when
 * renaming is allowed) or the suggestion card, then the paragraph in [ZirmetoTheme.type.transcript] with unsettled
 * words in lighter ink (`text4`) and search hits highlighted. The words are not playback seek links.
 */
@Composable
private fun DraftTurn(
    turn: TurnUi,
    matches: TurnMatches,
    onEvent: (NoteEvent) -> Unit,
    onMatchLine: ((Float) -> Unit)? = null,
    onParagraphPlaced: ((LayoutCoordinates) -> Unit)? = null,
) {
    val name = turn.name.display()
    val onSpeaker = if (turn.renamable) ({ onEvent(NoteEvent.SpeakerTap(turn.speakerId)) }) else null
    Column(Modifier.padding(horizontal = 20.dp).testTag("transcript-turn-${turn.id}")) {
        val suggestion = turn.suggestion
        if (suggestion != null) {
            SuggestionCard(
                compact = true,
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
                continuation = turn.continuation,
                over = turn.over,
                crosstalk = turn.crosstalk,
                onClick = onSpeaker,
            )
        }
        turn.inlineSuggestions.forEach { inline ->
            SuggestionCard(
                compact = true,
                speaker = inline.name,
                tone = inline.tone,
                timeMs = inline.startMs,
                name = inline.suggestion.name,
                onYes = { onEvent(NoteEvent.AcceptSuggestion(inline.speakerId, inline.suggestion.voiceId)) },
                onNo = { onEvent(NoteEvent.RejectSuggestion(inline.speakerId, inline.suggestion.voiceId)) },
                onSpeaker = if (turn.renamable) ({ onEvent(NoteEvent.SpeakerTap(inline.speakerId)) }) else null,
            )
        }
        TurnParagraph(
            words = turn.words,
            activeIndex = null,
            onWordTap = {},
            modifier = Modifier
                .then(if (onParagraphPlaced != null) Modifier.onGloballyPositioned(onParagraphPlaced) else Modifier)
                .padding(top = if (suggestion != null) 6.dp else ParagraphGap),
            mode = TurnMode.Draft,
            unsettledFrom = turn.unsettledFrom,
            matches = matches,
            onMatchLine = onMatchLine,
        )
    }
}
