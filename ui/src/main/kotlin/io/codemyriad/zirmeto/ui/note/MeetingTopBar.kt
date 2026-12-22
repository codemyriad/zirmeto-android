@file:Suppress("FunctionNaming", "MagicNumber") // Native M3 bar with approved phone type.

package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.DISABLED_ALPHA
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/**
 * The meeting's top bar; its scrolled edge has the native phone hairline (L-55). The full title is a heading under the
 * bar (QA 25 Nov, [MeetingHeader]); the bar shows it, cut to one line, only once that heading has scrolled away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MeetingTopBar(
    state: NoteUiState,
    scrolled: Boolean,
    onEvent: (NoteEvent) -> Unit,
    showDivider: Boolean = true,
) {
    val c = ZirmetoTheme.colors
    val canSearch = state.turns.isNotEmpty() || state.mode == NoteMode.Reading
    Column {
        TopAppBar(
            modifier = Modifier.testTag("meeting-app-bar"),
            title = {
                if (scrolled) {
                    Text(
                        state.title,
                        style = ZirmetoTheme.type.noteTitle.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                }
            },
            navigationIcon = {
                MeetingIcon(Glyph.Back, stringResource(R.string.ui_back_to_library)) { onEvent(NoteEvent.Back) }
            },
            actions = {
                MeetingIcon(
                    Glyph.Search,
                    stringResource(R.string.ui_note_search),
                    enabled = canSearch,
                ) {
                    onEvent(NoteEvent.OpenSearch)
                }
                MeetingIcon(
                    Glyph.Share,
                    stringResource(R.string.ui_actions_share, stringResource(R.string.ui_export_zirmeto_file)),
                ) {
                    onEvent(NoteEvent.SheetAction(NoteAction.SHARE_DOCUMENT))
                }
                MeetingIcon(Glyph.More, stringResource(R.string.ui_note_more_actions)) { onEvent(NoteEvent.More) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = if (scrolled) c.meetingSurface else c.bg),
            windowInsets = WindowInsets(0, 0, 0, 0),
        )
        if (scrolled && showDivider) {
            HorizontalDivider(color = c.line, modifier = Modifier.testTag("meeting-scrolled-edge"))
        }
    }
}

@Composable
private fun MeetingIcon(glyph: Glyph, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).alpha(if (enabled) 1f else DISABLED_ALPHA),
    ) {
        ZirmetoIcon(
            glyph,
            21.dp,
            if (glyph == Glyph.More) 0f else 1.8f,
            if (glyph == Glyph.Back) ZirmetoTheme.colors.ink else ZirmetoTheme.colors.text2,
            label,
        )
    }
}
