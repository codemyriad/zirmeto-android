@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.ConfirmDialog
import io.codemyriad.zirmeto.ui.components.HelperText
import io.codemyriad.zirmeto.ui.components.Radio
import io.codemyriad.zirmeto.ui.components.SecondaryButton
import io.codemyriad.zirmeto.ui.components.SectionHeader
import io.codemyriad.zirmeto.ui.components.SettingsRow
import io.codemyriad.zirmeto.ui.components.SettingsTrailing
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.Sizes
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

@Composable
internal fun TranscriptionSettings(state: SettingsUiState, onEvent: (SettingsEvent) -> Unit) {
    SectionHeader(stringResource(R.string.ui_transcription_for_new), first = true)
    ParakeetNotices(state, onEvent)
    SettingsGroup(Modifier.selectableGroup()) {
        SpeechChoiceRow(state, SpeechModelUi.COHERE_NANO, onEvent)
        SpeechChoiceRow(state, SpeechModelUi.PARAKEET, onEvent)
    }
    HelperText(stringResource(R.string.ui_models_keep_transcript))
    if (state.speechModel == SpeechModelUi.COHERE_NANO) TranscriptStyleSettings(state.verbatim, onEvent)
    SectionHeader(stringResource(R.string.ui_transcription_after_recording), topPadding = 30.dp)
    SettingsGroup {
        BackupSwitch(
            stringResource(R.string.ui_transcription_right_away),
            body = null,
            checked = state.transcribeRightAway,
            enabled = true,
        ) { onEvent(SettingsEvent.TranscribeRightAway(it)) }
    }
    HelperText(stringResource(R.string.ui_transcription_right_away_subtitle))
    SectionHeader(stringResource(R.string.ui_transcription_online_heading), topPadding = 30.dp)
    SettingsGroup {
        SettingsRow(
            stringResource(R.string.ui_guide_entry),
            trailing = SettingsTrailing.Chevron,
            onClick = { onEvent(SettingsEvent.OpenGuide) },
        )
    }
    HelperText(stringResource(R.string.ui_transcription_online))
}

@Composable
private fun TranscriptStyleSettings(verbatim: Boolean, onEvent: (SettingsEvent) -> Unit) {
    SectionHeader(stringResource(R.string.ui_transcript_style), topPadding = 30.dp)
    SettingsGroup(Modifier.selectableGroup()) {
        for (choice in listOf(false, true)) {
            val selected = verbatim == choice
            Row(
                Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) {
                    onEvent(SettingsEvent.ChooseStyle(choice))
                }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Radio(selected)
                val label = if (choice) R.string.ui_transcript_style_verbatim else R.string.ui_transcript_style_clean
                Text(
                    stringResource(label),
                    Modifier.padding(start = 12.dp),
                    style = ZirmetoTheme.type.button,
                    color = ZirmetoTheme.colors.ink,
                )
            }
        }
    }
    HelperText(stringResource(R.string.ui_transcript_style_help))
}

/** The bold name of each speech model (Cohere Transcribe 2 Nano is a proper name, never translated). */
internal val SpeechModelUi.label: Int
    get() = when (this) {
        SpeechModelUi.INCLUDED -> R.string.ui_model_whistle
        SpeechModelUi.PARAKEET -> R.string.ui_model_parakeet
        SpeechModelUi.COHERE_NANO -> R.string.ui_model_cohere_nano
    }

private val SpeechModelUi.description: Int
    get() = when (this) {
        SpeechModelUi.INCLUDED -> R.string.ui_model_whistle_short
        SpeechModelUi.PARAKEET -> R.string.ui_model_parakeet_short
        SpeechModelUi.COHERE_NANO -> R.string.ui_model_cohere_nano_short
    }

private fun SettingsUiState.downloaded(model: SpeechModelUi): Pair<ModelStatusUi, Long>? = when (model) {
    SpeechModelUi.INCLUDED -> null
    SpeechModelUi.PARAKEET -> models.firstOrNull { it.part == ModelPartUi.SPEECH }?.let { it.status to it.bytes }
    SpeechModelUi.COHERE_NANO -> cohereNano?.let { it to cohereNanoBytes }
}

@Composable
@Suppress("CyclomaticComplexMethod") // The model choices share availability and install states.
private fun SpeechChoiceRow(state: SettingsUiState, model: SpeechModelUi, onEvent: (SettingsEvent) -> Unit) {
    val included = model == SpeechModelUi.INCLUDED
    val download = state.downloaded(model)
    val status = download?.first
    val available = if (included) state.includedAvailable else model == SpeechModelUi.PARAKEET || status != null
    val enabled = !state.speechChecking && available && (included || status?.isInstalling != true)
    val selected = state.speechModel == model && !state.speechChecking
    val choose = { onEvent(SettingsEvent.ChooseSpeech(model)) }
    val removable = !state.speechChecking && !state.modelsInUse && status?.canRemove == true
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        SpeechChoiceContent(state, model, download, available, selected, enabled, choose, Modifier.weight(1f))
        val actionModifier = Modifier.padding(top = 4.dp, end = 4.dp)
        if (removable && model == SpeechModelUi.PARAKEET) ModelOptions(ModelPartUi.SPEECH, onEvent, actionModifier)
        if (removable && model == SpeechModelUi.COHERE_NANO) {
            CohereRemoval(state.cohereNanoBytes, onEvent, actionModifier)
        }
        if (model == SpeechModelUi.COHERE_NANO && status is ModelStatusUi.Downloading) {
            SecondaryButton(stringResource(R.string.ui_action_cancel), { onEvent(SettingsEvent.CancelCohereNano) })
        }
    }
}

@Composable
private fun CohereRemoval(bytes: Long, onEvent: (SettingsEvent) -> Unit, modifier: Modifier) {
    val name = stringResource(SpeechModelUi.COHERE_NANO.label)
    var confirming by rememberSaveable { mutableStateOf(false) }
    ModelOptions(name, { confirming = true }, modifier)
    if (confirming) {
        ConfirmDialog(
            spec = removeModelSpec(name, bytes),
            onConfirm = {
                confirming = false
                onEvent(SettingsEvent.RemoveCohereNano)
            },
            onDismiss = { confirming = false },
        )
    }
}

@Composable
@Suppress("LongParameterList", "CyclomaticComplexMethod") // The row's resolved availability, shared with its options.
private fun SpeechChoiceContent(
    state: SettingsUiState,
    model: SpeechModelUi,
    download: Pair<ModelStatusUi, Long>?,
    available: Boolean,
    selected: Boolean,
    enabled: Boolean,
    choose: () -> Unit,
    modifier: Modifier,
) {
    val included = model == SpeechModelUi.INCLUDED
    val status = download?.first
    val ready = if (included) available else status == ModelStatusUi.Ready
    Row(
        modifier
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = choose)
            .padding(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Radio(selected)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(stringResource(model.label), style = ZirmetoTheme.type.button, color = ZirmetoTheme.colors.ink)
            Text(
                stringResource(model.description),
                style = ZirmetoTheme.type.caption,
                color = ZirmetoTheme.colors.text2,
            )
        }
        Column(Modifier.weight(0.6f).padding(start = 12.dp), horizontalAlignment = Alignment.End) {
            val label = when {
                state.speechChecking -> stringResource(R.string.ui_settings_model_checking)
                included && ready -> stringResource(R.string.ui_model_built_in)
                !available -> stringResource(R.string.ui_settings_unavailable)
                else -> modelStatusLabel(status ?: ModelStatusUi.Checking)
            }
            if (status?.canOpenDownload == true) {
                SecondaryButton(stringResource(R.string.ui_model_download), choose, enabled = enabled)
            } else {
                Text(label, style = ZirmetoTheme.type.caption, color = ZirmetoTheme.colors.text2)
            }
            if (download != null) {
                Text(
                    Sizes.megabytes(download.second),
                    style = ZirmetoTheme.type.caption,
                    color = ZirmetoTheme.colors.text2,
                )
            }
        }
    }
}

@Composable
internal fun modelStatusLabel(status: ModelStatusUi): String = when (status) {
    ModelStatusUi.Ready -> stringResource(R.string.ui_settings_model_ready)
    is ModelStatusUi.Downloading -> stringResource(R.string.ui_settings_model_downloading, status.percent)
    ModelStatusUi.Checking -> stringResource(R.string.ui_settings_model_checking)
    ModelStatusUi.Pending -> stringResource(R.string.ui_settings_model_pending)
    ModelStatusUi.NotDownloaded -> stringResource(R.string.ui_settings_model_not_downloaded)
    ModelStatusUi.Failed -> stringResource(R.string.ui_settings_model_failed)
}

@Composable
private fun ParakeetNotices(state: SettingsUiState, onEvent: (SettingsEvent) -> Unit) {
    if (state.parakeetNowDefault) {
        Banner(
            BannerSpec(BannerKind.PARAKEET_NOW_DEFAULT),
            onAction = {},
            onDismiss = { onEvent(SettingsEvent.DismissParakeetDefault) },
            modifier = Modifier.padding(16.dp),
        )
    }
    state.parakeetSuggestion?.let { suggestion ->
        Banner(
            suggestion,
            onAction = {
                onEvent(
                    if (it == BannerAction.DOWNLOAD) SettingsEvent.DownloadParakeet else SettingsEvent.DismissParakeet,
                )
            },
            onDismiss = { onEvent(SettingsEvent.DismissParakeet) },
            modifier = Modifier.padding(16.dp),
        )
    }
}
