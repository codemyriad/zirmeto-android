// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md section 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.GroupCard
import io.codemyriad.zirmeto.ui.components.IconButton44
import io.codemyriad.zirmeto.ui.components.PrimaryButton
import io.codemyriad.zirmeto.ui.components.PrimaryButtonSize
import io.codemyriad.zirmeto.ui.components.TextButton
import io.codemyriad.zirmeto.ui.components.TextButtonSize
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.Sizes
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

@Composable
fun ModelDownloadScreen(
    state: ModelDownloadUiState,
    onEvent: (ModelDownloadEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = ZirmetoTheme.colors
    Column(
        modifier
            .fillMaxSize()
            .background(c.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .screenContentWidth()
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 24.dp),
    ) {
        IconButton44(
            glyph = Glyph.Close,
            contentDescription = stringResource(R.string.ui_action_close),
            onClick = { onEvent(ModelDownloadEvent.Close) },
            modifier = Modifier.offset(x = (-12).dp),
            stroke = 1.8f,
        )
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Android lays a 28 sp line out about 2 dp taller than its 32.2 dp line box (it never goes below the
            // font's own height); 1 dp less above and below the title keeps it and the body on the board's pixels.
            Text(
                text = stringResource(state.heading()),
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        val trim = TitleTrim.roundToPx()
                        layout(placeable.width, placeable.height - 2 * trim) { placeable.place(0, -trim) }
                    }
                    .semantics { heading() },
                style = ZirmetoTheme.type.hero,
                color = c.ink,
            )
            if (state.parts.isNotEmpty() || state.optional != null) {
                DownloadBreakdown(state, onEvent)
            }
        }
        ModelDownloadActions(state, onEvent)
    }
}

@Composable
private fun DownloadBreakdown(state: ModelDownloadUiState, onEvent: (ModelDownloadEvent) -> Unit) {
    val totalBytes = state.parts.sumOf { it.bytes } + state.optionalBytes
    var breakdownExpanded by rememberSaveable { mutableStateOf(true) }
    Benefits(state)
    GuideLink(R.string.ui_offer_guide_link) { onEvent(ModelDownloadEvent.OpenGuide) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { breakdownExpanded = !breakdownExpanded }
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Remaining(totalBytes)
    }
    if (breakdownExpanded) {
        GroupCard(bordered = true) {
            state.parts.forEach { PartRow(it.part.label(), it.bytes) }
            state.optional?.let { PartRow(stringResource(it.label()), state.optionalBytes) }
        }
    }
    ModelDownloadFootnote(state, onEvent)
    if (state.withNote) Explanation(R.string.ui_guide_wait)
}

@Composable
private fun ModelDownloadFootnote(state: ModelDownloadUiState, onEvent: (ModelDownloadEvent) -> Unit) {
    val c = ZirmetoTheme.colors
    val spaceNeeded = stringResource(R.string.ui_models_space_needed, Sizes.storage(state.requiredFreeBytes))
    val linkLabel = stringResource(R.string.ui_guide_details)
    Text(
        text = buildAnnotatedString {
            append(spaceNeeded)
            append(' ')
            withLink(
                LinkAnnotation.Clickable(
                    tag = "sources",
                    styles = TextLinkStyles(SpanStyle(color = c.accentInk, fontWeight = FontWeight.SemiBold)),
                ) {
                    onEvent(ModelDownloadEvent.OpenSources)
                },
            ) {
                append(linkLabel)
            }
        },
        style = ZirmetoTheme.type.caption.copy(lineHeight = ZirmetoTheme.type.caption.fontSize * 1.45f),
        color = c.text2,
    )
}

/** What the title gives back above and below: see the comment at its use. */
private val TitleTrim = 1.dp

internal fun OptionalModel.label() = when (this) {
    OptionalModel.NANO -> R.string.ui_model_cohere_nano
    OptionalModel.SEARCH -> R.string.ui_semantic_name
    OptionalModel.TITLE -> R.string.ui_title_label
}

private fun ModelDownloadUiState.heading(): Int = when {
    optional != null -> optional.label()
    parts.any { it.part == ModelPartUi.COHERE || it.part == ModelPartUi.SPEECH } -> R.string.ui_models_title
    else -> R.string.ui_speakers_title
}

@Composable
private fun Benefits(state: ModelDownloadUiState) {
    when (state.optional) {
        OptionalModel.NANO -> Explanation(R.string.ui_guide_nano_offer)
        OptionalModel.SEARCH -> Explanation(R.string.ui_guide_search)
        OptionalModel.TITLE -> Explanation(R.string.ui_guide_refine)
        null -> state.parts.forEach {
            Explanation(
                when (it.part) {
                    ModelPartUi.COHERE -> R.string.ui_guide_nano_offer
                    ModelPartUi.SPEECH -> R.string.ui_guide_parakeet
                    ModelPartUi.SPEAKERS -> R.string.ui_tell_apart_description
                    ModelPartUi.VOICES -> R.string.ui_guide_voices
                },
            )
        }
    }
    if (
        state.optional != OptionalModel.NANO &&
        state.parts.none { it.part == ModelPartUi.COHERE || it.part == ModelPartUi.SPEECH }
    ) {
        Explanation(R.string.ui_guide_offline)
    }
}

/** One missing part: padding 14/16, the name in `body15` ink and the size in `monoSize` text2 at the end. */
@Composable
private fun PartRow(label: String, bytes: Long) {
    val c = ZirmetoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            // Board padding 14 with a 19.5 dp mono line; Android sets that line 0.5 dp taller, so 13.5 here.
            .padding(horizontal = 16.dp, vertical = 13.5.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = ZirmetoTheme.type.body15,
            color = c.ink,
        )
        Text(
            text = Sizes.downloadMegabytes(bytes),
            style = ZirmetoTheme.type.monoSize,
            color = c.text2,
        )
    }
}

/**
 * The bottom column (gap 10): the banner, the primary button, and "Not now — keep the audio" (`models.offer.notNow`, D106).
 */
@Composable
private fun ModelDownloadActions(state: ModelDownloadUiState, onEvent: (ModelDownloadEvent) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val banner = state.banner
        if (banner != null) {
            Banner(
                spec = banner,
                onAction = { onEvent(ModelDownloadEvent.BannerAction(banner.id, it)) },
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        if (state.parts.isNotEmpty() || state.optional != null) {
            val totalBytes = state.parts.sumOf { it.bytes } + state.optionalBytes
            val buttonLabel = when {
                state.withNote -> stringResource(R.string.ui_models_download_and_transcribe)
                totalBytes > 0L -> stringResource(R.string.ui_models_download_size, Sizes.downloadMegabytes(totalBytes))
                else -> stringResource(R.string.ui_models_download)
            }
            PrimaryButton(
                text = buttonLabel,
                onClick = { onEvent(ModelDownloadEvent.Download) },
                size = PrimaryButtonSize.Large,
                busy = state.busy,
            )
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            TextButton(
                text = stringResource(R.string.ui_models_not_now),
                onClick = { onEvent(ModelDownloadEvent.NotNow) },
                size = TextButtonSize.Tall,
                enabled = !state.busy,
            )
        }
    }
}
