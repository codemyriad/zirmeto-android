@file:Suppress("FunctionNaming", "MagicNumber") // Approved Android recording controls, L-48/L-49.

package io.codemyriad.zirmeto.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoIcon
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/** Stop keeps the existing finish callback; capture actions stay disabled before capture and while saving. */
@Composable
@Suppress("LongParameterList") // The existing capture state, three actions, and theme palette toggle.
fun RecordingControls(
    paused: Boolean,
    onLibrary: () -> Unit,
    onPauseResume: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
    captureEnabled: Boolean = true,
    themeColors: Boolean = false,
) {
    val palette = recordingControlPalette(themeColors)
    val sideAxis = with(LocalDensity.current) { 26.dp.roundToPx() }
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).alignBy { sideAxis }, contentAlignment = Alignment.Center) {
            RecordingSideControl(
                label = stringResource(R.string.ui_recording_library),
                onClick = onLibrary,
                palette = palette,
            ) {
                ZirmetoIcon(Glyph.List, 22.dp, 1.8f, palette.text, null)
            }
        }
        Button(
            onClick = onFinish,
            enabled = captureEnabled,
            modifier = Modifier.heightIn(min = 48.dp).alignBy { it.measuredHeight / 2 },
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.finish,
                contentColor = palette.onFinish,
                disabledContainerColor = palette.finish.copy(alpha = DISABLED_ALPHA),
                disabledContentColor = palette.onFinish.copy(alpha = DISABLED_ALPHA),
            ),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(18.dp).clip(ZirmetoTheme.shapes.small).background(LocalContentColor.current),
                )
                Text(stringResource(R.string.ui_recording_finish), style = ZirmetoTheme.type.label14)
            }
        }
        Box(Modifier.weight(1f).alignBy { sideAxis }, contentAlignment = Alignment.Center) {
            val label = stringResource(
                if (paused) R.string.ui_recording_resume_label else R.string.ui_recording_pause_label,
            )
            val description = stringResource(if (paused) R.string.ui_recording_resume else R.string.ui_recording_pause)
            RecordingSideControl(label, onPauseResume, palette, captureEnabled, description) {
                if (paused) {
                    Box(Modifier.size(20.dp).clip(CircleShape).background(palette.dot))
                } else {
                    ZirmetoIcon(Glyph.Pause, 24.dp, 0f, palette.text, null)
                }
            }
        }
    }
}

private data class RecordingControlPalette(
    val text: Color,
    val text2: Color,
    val line: Color,
    val finish: Color,
    val onFinish: Color,
    val dot: Color,
)

@Composable
private fun recordingControlPalette(themeColors: Boolean): RecordingControlPalette {
    val c = ZirmetoTheme.colors
    val rec = ZirmetoTheme.recording
    return if (themeColors) {
        RecordingControlPalette(
            text = c.ink,
            text2 = c.text2,
            line = c.line2,
            finish = c.record,
            onFinish = c.onRecord,
            dot = c.record,
        )
    } else {
        RecordingControlPalette(
            text = rec.text,
            text2 = rec.text2,
            line = rec.line,
            finish = rec.finish,
            onFinish = c.onRed,
            dot = rec.dot,
        )
    }
}

/** A labelled outline control, with its full spoken capture action retained for Pause/Resume. */
@Composable
@Suppress("LongParameterList") // Label, action, palette, enabled state, spoken description, and glyph slot.
private fun RecordingSideControl(
    label: String,
    onClick: () -> Unit,
    palette: RecordingControlPalette,
    enabled: Boolean = true,
    description: String? = null,
    glyph: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Column(
        Modifier.alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { if (description != null) contentDescription = description },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(52.dp).testTag("recording-side-circle").clip(CircleShape)
                .border(1.dp, palette.line, CircleShape)
                .indication(interaction, ripple(color = palette.text)),
            contentAlignment = Alignment.Center,
        ) { glyph() }
        Text(
            label,
            style = ZirmetoTheme.type.caption.copy(fontSize = 12.sp),
            color = palette.text2,
            textAlign = TextAlign.Center,
        )
    }
}
