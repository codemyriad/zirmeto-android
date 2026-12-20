@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.ZirmetoTopBar
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.format.Sizes
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import io.codemyriad.zirmeto.ui.settings.modelStatusLabel
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

data class GuideModel(
    val name: Int,
    val status: ModelStatusUi,
    val remaining: Long,
    val selected: Boolean = false,
)

data class GuideState(
    val whistle: GuideModel?,
    val parakeet: GuideModel,
    val nano: GuideModel?,
    val speakers: GuideModel,
    val voices: GuideModel,
    val tellApart: Boolean,
    val search: GuideModel,
    val title: GuideModel?,
    val pending: Boolean,
)

@Composable
internal fun GuideLink(label: Int, open: () -> Unit) {
    val text = stringResource(label)
    Text(
        buildAnnotatedString { withLink(LinkAnnotation.Clickable("guide") { open() }) { append(text) } },
        style = ZirmetoTheme.type.rowTitle,
        color = ZirmetoTheme.colors.accentInk,
        modifier = Modifier.padding(vertical = 12.dp),
    )
}

@Composable
internal fun Explanation(label: Int) {
    Text(stringResource(label), style = ZirmetoTheme.type.heroBody, color = ZirmetoTheme.colors.text2)
}

@Composable
internal fun Remaining(bytes: Long) {
    Text(
        stringResource(R.string.ui_guide_remaining, Sizes.storage(bytes)),
        style = ZirmetoTheme.type.button,
        color = ZirmetoTheme.colors.ink,
    )
}

@Composable
private fun Question(label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(top = 16.dp).semantics { heading() },
        style = ZirmetoTheme.type.sheetTitle,
        color = ZirmetoTheme.colors.ink,
    )
}

@Composable
private fun Model(model: GuideModel) {
    val status = when {
        model.status is ModelStatusUi.Downloading ->
            stringResource(R.string.ui_status_downloading, model.status.percent.toString())
        model.status == ModelStatusUi.Checking ->
            modelStatusLabel(model.status)
        model.status != ModelStatusUi.Ready -> stringResource(R.string.ui_status_not_downloaded)
        model.selected -> stringResource(R.string.ui_status_in_use)
        model.name == R.string.ui_model_cohere_nano && model.status == ModelStatusUi.Ready -> stringResource(R.string.ui_included)
        else -> stringResource(R.string.ui_status_downloaded)
    }
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(stringResource(model.name), style = ZirmetoTheme.type.rowTitle, color = ZirmetoTheme.colors.ink)
        Text(status, style = ZirmetoTheme.type.body15, color = ZirmetoTheme.colors.text2)
        if (model.remaining > 0) Remaining(model.remaining)
    }
}

@Composable
fun ModelGuide(state: GuideState, back: () -> Unit, details: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(ZirmetoTheme.colors.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing).screenContentWidth(),
    ) {
        ZirmetoTopBar(
            title = stringResource(R.string.ui_guide_title),
            onBack = back,
            backLabel = stringResource(R.string.ui_back),
        )
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Speech(state)
            Question(R.string.ui_guide_speakers_question)
            Model(state.speakers)
            Explanation(R.string.ui_tell_apart_description)
            Model(state.voices)
            Explanation(R.string.ui_guide_voices)
            if (!state.tellApart || state.voices.status != ModelStatusUi.Ready && state.speakers.status != ModelStatusUi.Ready) {
                Explanation(R.string.ui_status_needs_tell_apart)
            } else if (state.speakers.status != ModelStatusUi.Ready) {
                Explanation(R.string.ui_status_off_until_tell_apart)
            }
            Question(R.string.ui_guide_search_question)
            Explanation(R.string.ui_guide_words)
            Model(state.search)
            Explanation(R.string.ui_guide_search)
            Question(R.string.ui_guide_titles_question)
            Explanation(R.string.ui_guide_draft)
            state.title?.let {
                Model(it)
                Explanation(R.string.ui_guide_refine)
            }
            if (state.pending) {
                Question(R.string.ui_guide_wifi_question)
                Explanation(R.string.ui_guide_wait)
            }
            GuideLink(R.string.ui_guide_details, details)
        }
    }
}

@Composable
private fun Speech(state: GuideState) {
    state.nano?.let {
        Question(R.string.ui_guide_nano_question)
        Explanation(R.string.ui_guide_nano)
        Model(it)
    }
    val ready = listOfNotNull(state.parakeet, state.nano, state.speakers, state.voices, state.search, state.title)
        .filter {
            val usable = it != state.voices || state.speakers.status == ModelStatusUi.Ready && state.tellApart
            it.status == ModelStatusUi.Ready && usable
        }
    if (state.whistle != null || ready.isNotEmpty()) {
        Question(R.string.ui_guide_ready_question)
        if (state.whistle != null) Explanation(R.string.ui_guide_whistle)
        ready.forEach { Explanation(it.name) }
    }
    Question(R.string.ui_guide_speech_question)
    state.whistle?.let {
        Model(it)
        Explanation(R.string.ui_guide_whistle_languages)
    }
    Model(state.parakeet)
    Explanation(R.string.ui_guide_parakeet)
    Explanation(R.string.ui_guide_parakeet_languages)
    if (state.nano != null) {
        Explanation(R.string.ui_model_cohere_nano)
        Explanation(R.string.ui_guide_nano_languages)
    }
}
