// Composables are nouns in PascalCase; dimensions follow the Zirmeto Android design system.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.IconButton44
import io.codemyriad.zirmeto.ui.format.Counts
import io.codemyriad.zirmeto.ui.format.Durations
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.ImmutableList

/**
 * Collapsible "N marked moments" card above the transcript (zirmeto-ux D116, D-1289, D-1290).
 *
 * Hidden when [moments] is empty. Each row shows a monospaced timestamp, a 1-line speaker/words preview (or user
 * label when set), taps to seek to `atMs`, and offers a remove action keying by `id`.
 */
@Composable
internal fun MarkedMomentsCard(
    moments: ImmutableList<MarkedMomentUi>,
    onEvent: (NoteEvent) -> Unit,
    modifier: Modifier = Modifier,
    canSeek: Boolean = true,
    momentAction: ((MarkedMomentUi) -> (() -> Unit)?)? = null,
) {
    if (moments.isEmpty()) return
    val c = ZirmetoTheme.colors
    val t = ZirmetoTheme.type
    var expanded by rememberSaveable { mutableStateOf(true) }
    val toggleLabel = stringResource(R.string.ui_moments_card_toggle_a11y)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
            .testTag("marked-moments-card")
            .clip(ZirmetoTheme.shapes.row)
            .background(c.surface)
            .border(1.dp, c.line, ZirmetoTheme.shapes.row),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("marked-moments-toggle")
                .clickable(role = Role.Button, onClickLabel = toggleLabel) { expanded = !expanded }
                .semantics(mergeDescendants = true) { contentDescription = toggleLabel }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ZirmetoIcon(Glyph.Bookmark, 16.dp, 1.8f, c.text2, contentDescription = null)
            Text(
                text = Counts.plural(R.plurals.ui_moments_card_heading, moments.size),
                style = t.body14.copy(fontWeight = FontWeight.W600),
                color = c.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            ZirmetoIcon(
                glyph = if (expanded) Glyph.ChevronUp else Glyph.ChevronDown,
                size = 18.dp,
                stroke = 1.8f,
                tint = c.text2,
                contentDescription = null,
            )
        }
        if (expanded) {
            moments.forEach { moment ->
                HorizontalDivider(color = c.line)
                val scroll = if (canSeek) null else momentAction?.invoke(moment)
                MarkedMomentRow(moment, canSeek, scroll, onEvent)
            }
        }
    }
}

@Composable
private fun MarkedMomentRow(
    moment: MarkedMomentUi,
    canSeek: Boolean,
    scrollAction: (() -> Unit)?,
    onEvent: (NoteEvent) -> Unit,
) {
    val c = ZirmetoTheme.colors
    val t = ZirmetoTheme.type
    val clock = Durations.clock(moment.atMs)
    val preview = momentPreviewText(moment)
    val seekDescription = stringResource(R.string.ui_moments_seek_a11y, clock)
    val markedAt = stringResource(R.string.ui_moments_marked_at_a11y, clock)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("marked-moment-${moment.id}")
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .testTag("marked-moment-content-${moment.id}")
                .momentRowModifier(
                    atMs = moment.atMs,
                    seekDescription = seekDescription,
                    markedAt = markedAt,
                    preview = preview,
                    canSeek = canSeek,
                    scrollAction = scrollAction,
                    onEvent = onEvent,
                ),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = clock, style = t.monoTime, color = c.accent, maxLines = 1, softWrap = false)
            if (preview != null) {
                Text(text = preview, style = t.body14, color = c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconButton44(
            glyph = Glyph.Close,
            contentDescription = stringResource(R.string.ui_moments_remove),
            onClick = { onEvent(NoteEvent.RemoveMoment(moment.id)) },
            modifier = Modifier.testTag("marked-moment-remove-${moment.id}"),
            iconSize = 16.dp,
            stroke = 1.8f,
            tint = c.text2,
        )
    }
}

@Suppress("LongParameterList") // Timestamp, a11y labels, interaction mode, scroll handler and events.
private fun Modifier.momentRowModifier(
    atMs: Long,
    seekDescription: String,
    markedAt: String,
    preview: String?,
    canSeek: Boolean,
    scrollAction: (() -> Unit)?,
    onEvent: (NoteEvent) -> Unit,
): Modifier = when {
    canSeek ->
        this
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = seekDescription) {
                onEvent(NoteEvent.SeekToMoment(atMs))
            }
            .semantics(mergeDescendants = true) { contentDescription = seekDescription }
            .padding(vertical = 10.dp)
    scrollAction != null ->
        this
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button) { scrollAction() }
            .semantics(mergeDescendants = true) { if (preview == null) contentDescription = markedAt }
            .padding(vertical = 10.dp)
    else ->
        this
            .heightIn(min = 48.dp)
            .semantics(mergeDescendants = true) {}
            .padding(vertical = 10.dp)
}

private fun momentPreviewText(moment: MarkedMomentUi): String? = when {
    !moment.label.isNullOrBlank() -> moment.label
    !moment.speakerLabel.isNullOrBlank() && !moment.previewText.isNullOrBlank() ->
        "${moment.speakerLabel}: ${moment.previewText}"
    !moment.previewText.isNullOrBlank() -> moment.previewText
    else -> null
}
