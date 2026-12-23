@file:Suppress("FunctionNaming", "MagicNumber") // Approved Meeting-Android dimensions.

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.AutoBadge
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.display
import io.codemyriad.zirmeto.ui.components.turnHeaderSemantics
import io.codemyriad.zirmeto.ui.format.Spoken
import io.codemyriad.zirmeto.ui.theme.ZirmetoSpacing
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.theme.colors
import kotlin.math.max
import kotlin.math.min

/**
 * Metadata scrolls with the transcript; speaker names keep the transcript's stored identity and colour. Reading shows the
 * full meeting title as a heading first (QA 25 Nov: the top bar no longer cuts it), then the date, then the speaker
 * names just under it; when the names wrap, their lines stay 8 dp apart so they read as one group.
 */
@Composable
internal fun MeetingHeader(
    state: NoteUiState,
    onEvent: (NoteEvent) -> Unit,
    momentAction: ((MarkedMomentUi) -> (() -> Unit)?)? = null,
    showBanners: Boolean = true,
) {
    val c = ZirmetoTheme.colors
    val speakers = remember(state.meetingSpeakers, state.turns) {
        state.meetingSpeakers.ifEmpty {
            state.turns.filterNot { it.background }.distinctBy { it.speakerId }.map {
                MeetingSpeakerUi(it.speakerId, it.name, it.tone, it.auto, it.startMs)
            }
        }
    }
    Column(Modifier.fillMaxWidth().background(c.bg).testTag("meeting-header")) {
        if (state.usesMeetingLayout()) {
            // The bottom padding holds the last line's 48 dp touch targets, which reach past the names: TalkBack and the
            // accessibility checks see a node only inside its parents' bounds.
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = TitleTopPadding, bottom = TouchReach)) {
                MeetingTitle(state.title, onEvent)
                Spacer(Modifier.height(4.dp))
                state.subtitle?.let {
                    Text(
                        subtitleText(it),
                        style = ZirmetoTheme.type.monoTime,
                        color = c.text2,
                        modifier = Modifier.testTag("meeting-date"),
                    )
                }
                if (speakers.isNotEmpty()) {
                    val canRenameSpeakers = state.mode !is NoteMode.Recording &&
                        (state.turns.isEmpty() || state.turns.any { it.renamable })
                    FlowRow(
                        Modifier.padding(top = if (state.subtitle != null) SpeakerLineGap else TouchReach),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalArrangement = Arrangement.spacedBy(SpeakerLineGap),
                    ) {
                        speakers.forEach { speaker ->
                            val onSpeakerClick: (() -> Unit)? = if (canRenameSpeakers) {
                                { onEvent(NoteEvent.SpeakerTap(speaker.id)) }
                            } else {
                                null
                            }
                            InlineSpeaker(
                                speaker = speaker,
                                onClick = onSpeakerClick,
                            )
                        }
                    }
                }
            }
        }
        // Existing trust/version controls stay available and scroll with the rest of the metadata.
        state.chips?.let {
            NoteChipsRow(it, onEvent, showSpeakerCount = !state.usesMeetingLayout() || speakers.isEmpty())
        }
        if (showBanners) MeetingBanners(state, onEvent)
        MarkedMomentsCard(
            moments = state.moments,
            onEvent = onEvent,
            canSeek = state.playback != null,
            momentAction = momentAction,
        )
        HorizontalDivider(color = c.line, modifier = Modifier.testTag("meeting-header-divider"))
    }
}

@Composable
private fun MeetingTitle(title: String, onEvent: (NoteEvent) -> Unit) {
    val renameLabel = stringResource(R.string.ui_action_rename)
    val placeholder = title.isBlank()
    TitleTouchTarget(
        maxTopReach = TitleTopPadding,
        modifier = Modifier
            .testTag("meeting-title")
            .clickable(
                role = Role.Button,
                onClickLabel = renameLabel,
                onClick = { onEvent(NoteEvent.SheetAction(NoteAction.RENAME)) },
            )
            .semantics(mergeDescendants = true) { heading() },
    ) {
        Text(
            text = if (placeholder) stringResource(R.string.ui_recording_title_placeholder) else title,
            style = ZirmetoTheme.type.screenTitle,
            color = if (placeholder) ZirmetoTheme.colors.text2 else ZirmetoTheme.colors.ink,
        )
    }
}

@Composable
private fun InlineSpeaker(speaker: MeetingSpeakerUi, onClick: (() -> Unit)?) {
    if (onClick == null) {
        InlineSpeakerRow(
            speaker = speaker,
            modifier = Modifier.testTag("meeting-speaker-${speaker.id}").semantics(mergeDescendants = true) {},
        )
        return
    }
    CompactTouchTarget(
        Modifier.testTag("meeting-speaker-${speaker.id}")
            .turnHeaderSemantics(
                description = stringResource(
                    R.string.ui_join_dot,
                    stringResource(R.string.ui_turn_name_action),
                    Spoken.turn(speaker.name.display(), speaker.startMs, speaker.auto),
                ),
                clickLabel = stringResource(R.string.ui_turn_name_action),
                onClick = onClick,
            ),
    ) {
        InlineSpeakerRow(speaker = speaker, modifier = Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun InlineSpeakerRow(speaker: MeetingSpeakerUi, modifier: Modifier) {
    val c = ZirmetoTheme.colors
    val unnamed = speaker.name is SpeakerNameUi.Placeholder
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).background(speaker.tone.colors.ink, CircleShape))
        Text(
            speaker.name.display(),
            style = ZirmetoTheme.type.body14Plain.copy(fontSize = 15.sp),
            color = c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).drawBehind {
                if (unnamed) {
                    drawLine(
                        c.text2.copy(alpha = 0.55f),
                        Offset(0f, size.height),
                        Offset(size.width, size.height),
                        1.dp.toPx(),
                    )
                }
            },
        )
        if (speaker.auto) {
            AutoBadge(stringResource(R.string.ui_turn_auto), Modifier.testTag("meeting-auto-${speaker.id}"))
        }
    }
}

/** Top padding above the meeting title; bounds how far the title's 48 dp touch target may reach upward. */
private val TitleTopPadding = 8.dp

/** The space between the date and the names, and between wrapped lines of names (QA 25 Nov: about 8 dp, not 40). */
private val SpeakerLineGap = 8.dp

/** Below the names: half of a 48 dp target less a 20 dp line of names, so the last line's targets are not clipped. */
private val TouchReach = 14.dp

/** How far the 48 dp touch target reaches above (and below) the visual content of a [CompactTouchTarget]. */
private val VisualInset = HorizontalAlignmentLine(::min)

private val TitleTopReach = HorizontalAlignmentLine(::min)
private val TitleBottomReach = HorizontalAlignmentLine(::min)

/**
 * Keeps the title's visual placement unchanged while expanding its touch target to at least 48 dp, reaching at most
 * [maxTopReach] upward so the target stays inside [MeetingHeader]'s bounds.
 */
@Composable
private fun TitleTouchTarget(maxTopReach: Dp, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(
        content = content,
        modifier = Modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minHeight = 0))
                val top = placeable[TitleTopReach].takeIf { it != AlignmentLine.Unspecified } ?: 0
                val bottom = placeable[TitleBottomReach].takeIf { it != AlignmentLine.Unspecified } ?: 0
                layout(placeable.width, (placeable.height - top - bottom).coerceAtLeast(0)) {
                    placeable.place(0, -top)
                }
            }
            .then(modifier),
    ) { measurables, constraints ->
        val minimum = ZirmetoSpacing.touchTarget.roundToPx()
        val visual = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val width = max(visual.width, minimum).coerceAtMost(constraints.maxWidth)
        val height = max(visual.height, minimum)
        val extra = height - visual.height
        val top = min(extra / 2, maxTopReach.roundToPx())
        val bottom = extra - top
        layout(width, height, mapOf(TitleTopReach to top, TitleBottomReach to bottom)) {
            visual.place(0, top)
        }
    }
}

/**
 * A control whose touch target is at least 48 x 48 dp ([ZirmetoSpacing.touchTarget]) with its [content] centred
 * vertically and at the start, but laid out in its row at the content's own height: the target reaches past it above
 * and below, unclipped. Wrapped speaker names thus keep their full touch targets with their lines close together.
 */
@Composable
private fun CompactTouchTarget(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(
        content = content,
        modifier = Modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minHeight = 0))
                val inset = placeable[VisualInset].takeIf { it != AlignmentLine.Unspecified } ?: 0
                layout(placeable.width, placeable.height - 2 * inset) { placeable.place(0, -inset) }
            }
            .then(modifier),
    ) { measurables, constraints ->
        val minimum = ZirmetoSpacing.touchTarget.roundToPx()
        val visual = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val width = max(visual.width, minimum).coerceAtMost(constraints.maxWidth)
        val height = max(visual.height, minimum)
        val inset = (height - visual.height) / 2
        layout(width, height, mapOf(VisualInset to inset)) { visual.place(0, inset) }
    }
}
