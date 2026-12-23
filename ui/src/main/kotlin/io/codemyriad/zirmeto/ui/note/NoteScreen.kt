// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md sections 6 and 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.note

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.FollowChip
import io.codemyriad.zirmeto.ui.components.IconButton44
import io.codemyriad.zirmeto.ui.components.PlaybackBar
import io.codemyriad.zirmeto.ui.components.SpeedControl
import io.codemyriad.zirmeto.ui.components.TopBarStyle
import io.codemyriad.zirmeto.ui.components.ZirmetoSnackbarHost
import io.codemyriad.zirmeto.ui.components.ZirmetoTopBar
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/**
 * The Note screen (boards 02 and 03; features.md section 3; ui.md section 8): one destination whose body follows
 * [NoteUiState.mode]. The header is the top bar or, while [NoteUiState.search] is set, the in-note search header;
 * system back then closes the search first ([NoteEvent.CloseSearch]) and only a second back leaves the screen
 * (the navigation in :app handles that one). The player sits at the bottom whenever [NoteUiState.playback] is set.
 *
 * Reading mode and draft modes (Processing, Paused, Failed without a document) share [MeetingTopBar],
 * [MeetingHeader], [ZirmetoTheme.colors.meetingSurface] and one [LazyListState], so scroll position and typography
 * stay continuous when transcription completes. The sheets and dialogs are [NoteOverlays].
 */
@Composable
fun NoteScreen(
    state: NoteUiState,
    onEvent: (NoteEvent) -> Unit,
    modifier: Modifier = Modifier,
    isCurrent: Boolean = true,
    summary: @Composable () -> Unit = {},
) {
    val search = state.search
    BackHandler(enabled = isCurrent && search != null) { onEvent(NoteEvent.CloseSearch) }
    val listState = rememberLazyListState()
    val draftFollow = rememberSaveable(state.noteId) { mutableStateOf(true) }
    var followLiveRequest by remember(state.noteId) { mutableIntStateOf(0) }
    MeetingFindPosition(search != null, state.usesMeetingLayout(), listState, state.turns.firstOrNull()?.id)
    DraftScrollContinuity(state, listState)
    val scrolled by remember { derivedStateOf { listState.pastTop() } }
    val canScrollForward by remember { derivedStateOf { listState.canScrollForward } }
    val followLive = state.shouldShowFollowLive(draftFollow.value, canScrollForward)
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(ZirmetoTheme.colors.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            // While the search is open, the keyboard pushes the transcript and the player up (ui.md section 9).
            .then(if (search != null) Modifier.imePadding() else Modifier)
            .screenContentWidth(),
    ) {
        val compactRecording = state.mode is NoteMode.Recording && maxHeight < CompactRecordingHeight
        Column(Modifier.fillMaxSize()) {
            if (!compactRecording || search != null) NoteHeader(state, scrolled, onEvent)
            if (state.showSummary()) summary()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize()) {
                    when (state.mode) {
                        NoteMode.Reading -> ReadAndListenBody(state, listState, onEvent)
                        else -> NoteModeBody(
                            state,
                            listState,
                            scrolled,
                            draftFollow,
                            followLiveRequest,
                            compactRecording,
                            onEvent,
                        )
                    }
                }
                NoteFloating(
                    state = state,
                    followLive = followLive,
                    onFollowLive = {
                        draftFollow.value = true
                        followLiveRequest++
                    },
                    onEvent = onEvent,
                )
            }
            NoteBottomDock(state, compactRecording, onEvent)
        }
    }
    // Predictive Back previews the note before Settings has popped. A sheet or dialog
    // would take window focus and cancel the gesture. The ViewModel keeps the edit.
    if (isCurrent) NoteOverlays(state, onEvent)
}

private fun LazyListState.pastTop(): Boolean = firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0

private fun NoteUiState.shouldShowFollowLive(following: Boolean, canScrollForward: Boolean): Boolean {
    val liveDraft = (mode is NoteMode.Processing || mode is NoteMode.Recording) && turns.isNotEmpty()
    val scrolledUp = !following && canScrollForward
    return liveDraft && search == null && scrolledUp
}

private val CompactRecordingHeight = 420.dp

/** The bottom dock: recording controls while recording, or the player when playback is available. */
@OptIn(ExperimentalLayoutApi::class) // WindowInsets.isImeVisible
@Composable
private fun NoteBottomDock(state: NoteUiState, compactRecording: Boolean, onEvent: (NoteEvent) -> Unit) {
    if (state.search != null && WindowInsets.isImeVisible) return
    val recording = (state.mode as? NoteMode.Recording)?.recording
    val playback = state.playback
    when {
        recording != null -> RecordingDock(
            recording = recording,
            momentCount = state.moments.size,
            onEvent = onEvent,
            compact = compactRecording,
        )
        playback != null -> PlaybackBar(
            positionMs = playback.positionMs,
            durationMs = playback.durationMs,
            playing = playback.playing,
            onSeek = { onEvent(NoteEvent.Seek(it)) },
            onSkipBack = { onEvent(NoteEvent.Skip(forward = false)) },
            onSkipForward = { onEvent(NoteEvent.Skip(forward = true)) },
            onPlayPause = { onEvent(NoteEvent.PlayPause) },
            onSeekFinished = { onEvent(NoteEvent.SeekFinished) },
            speed = SpeedControl(playback.speed) { onEvent(NoteEvent.NextSpeed) },
            onMarkMoment = { onEvent(NoteEvent.MarkCurrentMoment) },
        )
    }
}

/** Native header actions stay fixed; Reading, Recording and draft modes share [MeetingTopBar]. */
@Composable
private fun NoteHeader(state: NoteUiState, scrolled: Boolean, onEvent: (NoteEvent) -> Unit) {
    val search = state.search
    when {
        search != null -> TranscriptSearchHeader(search, onEvent)
        state.usesMeetingLayout() -> MeetingTopBar(
            state = state,
            scrolled = scrolled,
            onEvent = onEvent,
            showDivider = state.mode !is NoteMode.Processing && state.mode !is NoteMode.Recording,
        )
        else -> NoteTopBar(state, onEvent)
    }
}

/**
 * What floats at the bottom of the content box: the Follow playback chip (above the player while playback runs with
 * auto-follow paused), the Follow live chip (during live transcription when scrolled up away from the bottom), and
 * the snackbar host, above the chip while it shows.
 */
@Composable
private fun BoxScope.NoteFloating(
    state: NoteUiState,
    followLive: Boolean,
    onFollowLive: () -> Unit,
    onEvent: (NoteEvent) -> Unit,
) {
    val playback = state.playback
    val hasBottomDock = playback != null || state.mode is NoteMode.Recording
    val followPlayback = playback != null && !playback.following && playback.playing
    val chip = followPlayback || followLive
    if (followPlayback) {
        FollowChip(
            text = stringResource(R.string.ui_follow_playback),
            onClick = { onEvent(NoteEvent.FollowPlayback) },
            // The chip's 48 dp layout holds 8 dp of the 16 dp gap.
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 8.dp),
        )
    } else if (followLive) {
        FollowChip(
            text = stringResource(R.string.ui_follow_live),
            onClick = onFollowLive,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .then(if (hasBottomDock) Modifier else Modifier.navigationBarsPadding())
                .padding(bottom = 8.dp)
                .testTag("follow-live-chip"),
        )
    }
    ZirmetoSnackbarHost(
        spec = state.snackbar,
        onTimeout = { onEvent(NoteEvent.SnackbarTimeout) },
        onUndo = { onEvent(NoteEvent.SnackbarUndo) },
        // Without a bottom dock the box reaches the bottom of the window, so it keeps clear of the navigation bar.
        // Over the chip, the snackbar sits 8 dp above the chip's 48 dp layout (the host adds 24 dp of its own).
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .then(if (hasBottomDock) Modifier else Modifier.navigationBarsPadding())
            .then(if (chip) Modifier.padding(bottom = SnackbarOverChip) else Modifier),
    )
}

/** The chip's 8 dp gap and 48 dp layout, plus 8 dp, less the snackbar host's own 24 dp. */
private val SnackbarOverChip = 40.dp

/** The top bar for non-meeting modes (Audio only, Unplayable, Queued/Failed over a document): subtitle and More. */
@Composable
private fun NoteTopBar(state: NoteUiState, onEvent: (NoteEvent) -> Unit) {
    val subtitle = state.subtitle?.let { subtitleText(it) }
    ZirmetoTopBar(
        title = state.title,
        onBack = { onEvent(NoteEvent.Back) },
        backLabel = stringResource(R.string.ui_back_to_library),
        style = TopBarStyle.Note,
        subtitle = subtitle,
    ) {
        IconButton44(
            glyph = Glyph.More,
            contentDescription = stringResource(R.string.ui_note_more_actions),
            onClick = { onEvent(NoteEvent.More) },
            stroke = 0f,
        )
    }
}

private fun NoteUiState.showSummary() = mode == NoteMode.Reading && search == null && turns.isNotEmpty()

/** Read & listen (board 03): the chips row, the banners (margin 16 horizontal, 10 below) and the transcript pane. */
@Composable
internal fun ColumnScope.ReadAndListenBody(
    state: NoteUiState,
    listState: LazyListState,
    onEvent: (NoteEvent) -> Unit,
) {
    val scrollingHeader = state.mode == NoteMode.Reading && state.search == null
    if (state.mode != NoteMode.Reading && state.search == null) {
        state.chips?.let { NoteChipsRow(it, onEvent) }
        MeetingBanners(state, onEvent)
        MarkedMomentsCard(state.moments, onEvent, canSeek = state.playback != null)
    }
    TranscriptPane(
        turns = state.turns,
        activeWord = state.activeWord,
        anchor = state.playback?.anchor,
        search = state.search,
        following = state.playback?.let { it.following && it.playing } ?: false,
        followPaused = state.playback?.let { !it.following && it.playing } ?: false,
        listState = listState,
        onEvent = onEvent,
        modifier = Modifier.weight(1f),
        noWords = state.noWords,
        header = if (scrollingHeader) ({ MeetingHeader(state, onEvent) }) else null,
    )
}

/** Reading banners travel with their controls; other document modes keep them above the transcript. */
@Composable
internal fun MeetingBanners(state: NoteUiState, onEvent: (NoteEvent) -> Unit) {
    state.banners.forEach { spec ->
        Banner(
            spec = spec,
            onAction = { onEvent(NoteEvent.BannerAction(spec.id, it)) },
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                .testTag("meeting-banner-${spec.id}"),
            onDismiss = { onEvent(NoteEvent.DismissBanner(spec.id)) },
        )
    }
}
