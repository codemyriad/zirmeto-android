@file:Suppress("FunctionNaming", "MagicNumber") // D130 unified recording strip & bottom dock.

package io.codemyriad.zirmeto.ui.note

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.DISABLED_ALPHA
import io.codemyriad.zirmeto.ui.components.RecordingControls
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.components.WaveformMotion
import io.codemyriad.zirmeto.ui.format.Durations
import io.codemyriad.zirmeto.ui.format.Spoken
import io.codemyriad.zirmeto.ui.recording.RecordingHint
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Slot 1 of the D130 unified Meeting screen while recording: compact pinned strip directly under [MeetingTopBar]
 * showing live/paused dot + status label, subtle level meter, tabular timer, and optional capture caption.
 */
@Composable
internal fun RecordingStrip(
    recording: RecordingBarUi,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val c = ZirmetoTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = if (compact) 4.dp else 8.dp)
            .testTag("recording-status-strip"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (compact) {
                RecordingStripStatus(
                    phase = recording.phase,
                    modifier = Modifier.weight(1f, fill = false),
                    compact = true,
                )
                Spacer(Modifier.weight(1f))
            } else {
                RecordingStripStatus(recording.phase)
                CompactRecordingLevels(
                    levels = recording.levels,
                    running = recording.phase == RecordingPhase.Recording,
                    modifier = Modifier.weight(1f),
                )
            }
            val spoken = Spoken.duration(recording.elapsedMs)
            Text(
                text = Durations.clock(recording.elapsedMs),
                modifier = Modifier
                    .testTag("recording-timer")
                    .clearAndSetSemantics { contentDescription = spoken },
                style = ZirmetoTheme.type.monoTime.copy(fontWeight = FontWeight.SemiBold),
                color = c.ink,
                maxLines = 1,
                softWrap = false,
            )
        }
        recordingCaption(recording)?.let { caption ->
            Text(
                text = caption,
                style = ZirmetoTheme.type.caption,
                color = c.text2,
                maxLines = 2,
                modifier = Modifier.testTag("recording-caption"),
            )
        }
    }
}

@Composable
private fun RecordingStripStatus(
    phase: RecordingPhase,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val c = ZirmetoTheme.colors
    val live = phase == RecordingPhase.Recording
    val capturing = live || phase == RecordingPhase.Paused
    val label = stringResource(R.string.ui_recording_status_label)
    val state = stringResource(recordingStatusState(phase))
    if (!capturing) {
        NonCaptureStripStatus(phase, state, label, modifier, compact)
        return
    }
    Row(
        modifier = modifier.clearAndSetSemantics {
            contentDescription = label
            stateDescription = state
            liveRegion = LiveRegionMode.Polite
        },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val dotModifier = if (live) {
            Modifier.size(9.dp).clip(CircleShape).background(c.record)
        } else {
            Modifier.size(9.dp).border(1.5.dp, c.text2, CircleShape)
        }
        Box(dotModifier)
        Text(
            text = state,
            style = ZirmetoTheme.type.label14,
            color = if (live) c.recordInk else c.text2,
            maxLines = 1,
            softWrap = false,
            overflow = if (compact) TextOverflow.Ellipsis else TextOverflow.Clip,
        )
    }
}

@Composable
private fun NonCaptureStripStatus(
    phase: RecordingPhase,
    state: String,
    label: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    if (phase == RecordingPhase.NeedsPermission) {
        Box(
            modifier.clearAndSetSemantics {
                contentDescription = label
                stateDescription = state
                liveRegion = LiveRegionMode.Polite
            },
        )
    } else {
        Text(
            text = state,
            style = ZirmetoTheme.type.label14,
            color = ZirmetoTheme.colors.text2,
            maxLines = 1,
            softWrap = false,
            overflow = if (compact) TextOverflow.Ellipsis else TextOverflow.Clip,
            modifier = modifier,
        )
    }
}

@StringRes
private fun recordingStatusState(phase: RecordingPhase): Int = when (phase) {
    RecordingPhase.Recording -> R.string.ui_recording_status_recording
    RecordingPhase.Paused -> R.string.ui_recording_status_paused
    RecordingPhase.NeedsPermission -> R.string.ui_banner_rec_mic_off_title
    RecordingPhase.Starting -> R.string.ui_recording_starting
    RecordingPhase.Stopping -> R.string.ui_recording_stopping
    RecordingPhase.Failed -> R.string.ui_banner_rec_mic_failed_title
}

@Composable
private fun CompactRecordingLevels(
    levels: WaveformLevels,
    running: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = ZirmetoTheme.colors
    val description = stringResource(R.string.ui_recording_waveform)
    val motion = remember { WaveformMotion() }
    val latest by rememberUpdatedState(levels)
    if (running) {
        LaunchedEffect(motion) { motion.run { latest } }
    }
    Canvas(
        modifier
            .height(22.dp)
            .testTag("recording-levels")
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Image
            },
    ) {
        val moving = if (running) motion.levels else null
        val fresh = c.recordInk
        val idle = c.line2
        if (moving == null) {
            val bars = levels.bars
            drawCompactBars(bars, 0f, bars.lastOrNull() ?: 0f, 0f, fresh, idle)
        } else {
            clipRect {
                drawCompactBars(moving.bars, motion.offset, motion.newest, motion.older, fresh, idle)
            }
        }
    }
}

@Suppress("LongParameterList") // Frame values and the two theme colours, read once per draw.
private fun DrawScope.drawCompactBars(
    bars: List<Float>,
    offset: Float,
    newest: Float,
    older: Float,
    fresh: Color,
    idle: Color,
) {
    val count = bars.size
    if (count == 0) return
    val gap = 2.dp.toPx()
    val minWidth = 1.dp.toPx()
    val maxFit = floor((size.width + gap) / (minWidth + gap)).toInt().coerceAtLeast(1)
    val visibleCount = minOf(count, maxFit)
    val start = count - visibleCount
    val width = ((size.width - (visibleCount - 1) * gap) / visibleCount).coerceAtLeast(minWidth)
    val maxBarDp = 20
    val radius = CornerRadius(1.dp.toPx())
    for (slot in floor(-offset).toInt() - 1..ceil(visibleCount - offset).toInt()) {
        val index = start + slot
        val x = (slot + offset) * (width + gap)
        if (x + width <= 0f || x >= size.width) continue
        val level = when {
            index == count - 1 -> newest
            index in 0 until count -> bars[index]
            index == -1 -> older
            else -> 0f
        }
        val height = maxOf(3, (level.coerceIn(0f, 1f) * maxBarDp).roundToInt()).dp.toPx()
        drawRoundRect(
            color = if (index >= count - FRESH_BARS) fresh else idle,
            topLeft = Offset(x, (size.height - height) / 2f),
            size = Size(width, height),
            cornerRadius = radius,
        )
    }
}

@Composable
private fun recordingCaption(recording: RecordingBarUi): String? = when (recording.phase) {
    RecordingPhase.NeedsPermission,
    RecordingPhase.Starting,
    RecordingPhase.Stopping,
    RecordingPhase.Failed,
    -> null
    RecordingPhase.Recording, RecordingPhase.Paused -> when (val hint = recording.hint) {
        is RecordingHint.Space -> Durations.spaceHint(hint.ms)
        null -> stringResource(R.string.ui_recording_hint)
    }
}

/**
 * Slot 2 of the D130 unified Meeting screen while recording: pinned bottom dock with [MarkMomentPill] (including
 * live marked-moment count badge) and theme-aware [RecordingControls].
 */
@Composable
internal fun RecordingDock(
    recording: RecordingBarUi,
    momentCount: Int,
    onEvent: (NoteEvent) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val c = ZirmetoTheme.colors
    val capturing = recording.phase == RecordingPhase.Recording || recording.phase == RecordingPhase.Paused
    val verticalPadding = if (compact) 6.dp else 12.dp
    Column(
        modifier
            .fillMaxWidth()
            .background(c.meetingSurface)
            .testTag("recording-dock"),
    ) {
        HorizontalDivider(color = c.line)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, top = verticalPadding, end = 16.dp, bottom = verticalPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp),
        ) {
            if (!compact) {
                MarkMomentPill(
                    enabled = capturing,
                    elapsedMs = recording.elapsedMs,
                    momentCount = momentCount,
                    onClick = { onEvent(NoteEvent.RecordingMarkMoment) },
                )
            }
            RecordingControls(
                paused = recording.phase == RecordingPhase.Paused,
                onLibrary = { onEvent(NoteEvent.RecordingOpenLibrary) },
                onPauseResume = { onEvent(NoteEvent.RecordingPauseResume) },
                onFinish = { onEvent(NoteEvent.RecordingFinish) },
                captureEnabled = capturing,
                themeColors = true,
            )
        }
    }
}

/**
 * D116 / D130: theme-aware "Mark a moment" pill button with a live count badge when moments have been marked.
 */
@Composable
private fun MarkMomentPill(
    enabled: Boolean,
    elapsedMs: Long,
    momentCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = ZirmetoTheme.colors
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val announced = stringResource(R.string.ui_moments_marked_at_a11y, Durations.clock(elapsedMs))
    Row(
        modifier = modifier
            .testTag("recording-mark-moment")
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clip(CircleShape)
            .background(c.surface)
            .border(1.dp, c.line, CircleShape)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    // Deprecated in API 36 in favour of live regions; the button speaks the new state at once on
                    // every API level, which a live region on a control that keeps its own label would not.
                    @Suppress("DEPRECATION")
                    view.announceForAccessibility(announced)
                    onClick()
                },
            )
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ZirmetoIcon(Glyph.Bookmark, 16.dp, 1.8f, c.ink, contentDescription = null)
        Text(
            text = stringResource(R.string.ui_moments_mark_recording),
            style = ZirmetoTheme.type.body14,
            color = c.ink,
            maxLines = 1,
        )
        if (momentCount > 0) {
            MomentCountBadge(momentCount)
        }
    }
}

@Composable
private fun MomentCountBadge(count: Int) {
    val c = ZirmetoTheme.colors
    Box(
        modifier = Modifier
            .testTag("recording-mark-moment-count")
            .clip(CircleShape)
            .background(c.accentTint)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = count.toString(),
            style = ZirmetoTheme.type.monoTime.copy(fontWeight = FontWeight.SemiBold),
            color = c.ink,
            maxLines = 1,
        )
    }
}

private const val FRESH_BARS = 7
