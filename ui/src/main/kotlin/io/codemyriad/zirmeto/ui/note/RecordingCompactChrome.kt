@file:Suppress("FunctionNaming", "MagicNumber") // Pinned draft status strip and compact recording actions.

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.DISABLED_ALPHA
import io.codemyriad.zirmeto.ui.format.Durations
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/**
 * Whether recording banners stay pinned under [RecordingStrip] instead of scrolling inside [MeetingHeader].
 * Pinned on normal heights, and on compact heights whenever live turns are present or in-meeting search is open so
 * urgent warnings remain visible while following a live transcript or searching.
 */
internal fun pinRecordingBanners(state: NoteUiState, compactRecording: Boolean): Boolean =
    state.mode is NoteMode.Recording && (!compactRecording || state.turns.isNotEmpty() || state.search != null)

/**
 * Pinned status strip under [MeetingTopBar] for Recording and Transcribing. Urgent recording warnings stay pinned
 * directly below [RecordingStrip] whenever [pinRecordingBanners] is true. On compact heights (`< 420 dp`), compact
 * icon actions for Mark a moment, Search, and More sit on their own full-width row below [RecordingStrip] so long
 * localised status labels and large font scales can never squeeze them out.
 */
@Composable
internal fun DraftStatusStrip(
    state: NoteUiState,
    scrolled: Boolean,
    compactRecording: Boolean,
    onDetails: () -> Unit,
    onEvent: (NoteEvent) -> Unit,
) {
    val surface = if (scrolled || state.search != null) {
        ZirmetoTheme.colors.meetingSurface
    } else {
        ZirmetoTheme.colors.bg
    }
    when (val mode = state.mode) {
        is NoteMode.Recording -> RecordingStatusHeader(
            state = state,
            recording = mode.recording,
            scrolled = scrolled,
            compactRecording = compactRecording,
            surface = surface,
            onEvent = onEvent,
        )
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

@Composable
@Suppress("LongParameterList") // State, recording bar, scroll/compact flags, header surface and event handler.
private fun RecordingStatusHeader(
    state: NoteUiState,
    recording: RecordingBarUi,
    scrolled: Boolean,
    compactRecording: Boolean,
    surface: Color,
    onEvent: (NoteEvent) -> Unit,
) {
    val phase = recording.phase
    val capturing = phase == RecordingPhase.Recording || phase == RecordingPhase.Paused
    val showCompactActions = compactRecording && (capturing || state.turns.isNotEmpty())
    Column(Modifier.background(surface)) {
        RecordingStrip(recording = recording, compact = compactRecording)
        if (showCompactActions) {
            CompactRecordingActions(state, recording, onEvent)
        }
        if (pinRecordingBanners(state, compactRecording) && state.banners.isNotEmpty()) {
            val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
            val maxBannerHeight = (windowHeight * 0.4f).coerceAtLeast(96.dp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxBannerHeight)
                    .verticalScroll(rememberScrollState()),
            ) {
                MeetingBanners(state, onEvent)
            }
        }
        if (scrolled || state.search != null) HorizontalDivider(color = ZirmetoTheme.colors.line)
    }
}

@Composable
private fun CompactRecordingActions(
    state: NoteUiState,
    recording: RecordingBarUi,
    onEvent: (NoteEvent) -> Unit,
) {
    val c = ZirmetoTheme.colors
    val capturing = recording.phase == RecordingPhase.Recording || recording.phase == RecordingPhase.Paused
    val canSearch = state.turns.isNotEmpty()
    val showMore = state.noteId.isNotEmpty() && capturing
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val announced = stringResource(R.string.ui_moments_marked_at_a11y, Durations.clock(recording.elapsedMs))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag("recording-compact-actions"),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                @Suppress("DEPRECATION")
                view.announceForAccessibility(announced)
                onEvent(NoteEvent.RecordingMarkMoment)
            },
            enabled = capturing,
            modifier = Modifier
                .size(48.dp)
                .alpha(if (capturing) 1f else DISABLED_ALPHA)
                .testTag("recording-mark-moment"),
        ) {
            ZirmetoIcon(
                Glyph.Bookmark,
                20.dp,
                1.8f,
                c.ink,
                stringResource(R.string.ui_moments_mark_recording),
            )
        }
        IconButton(
            onClick = { onEvent(NoteEvent.OpenSearch) },
            enabled = canSearch,
            modifier = Modifier.size(48.dp).alpha(if (canSearch) 1f else DISABLED_ALPHA),
        ) {
            ZirmetoIcon(Glyph.Search, 20.dp, 1.8f, c.text2, stringResource(R.string.ui_note_search))
        }
        if (showMore) {
            IconButton(
                onClick = { onEvent(NoteEvent.More) },
                modifier = Modifier.size(48.dp),
            ) {
                ZirmetoIcon(Glyph.More, 20.dp, 0f, c.text2, stringResource(R.string.ui_note_more_actions))
            }
        }
    }
}

@Composable
internal fun RecordingListeningPlaceholder() {
    Text(
        text = stringResource(R.string.ui_live_listening),
        style = ZirmetoTheme.type.transcript,
        color = ZirmetoTheme.colors.text4,
        modifier = Modifier
            .padding(horizontal = 20.dp, vertical = 20.dp)
            .testTag("recording-listening"),
    )
}
