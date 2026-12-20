@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.HelperText
import io.codemyriad.zirmeto.ui.components.SectionHeader
import io.codemyriad.zirmeto.ui.components.SettingsRow
import io.codemyriad.zirmeto.ui.components.SettingsTrailing
import io.codemyriad.zirmeto.ui.format.Counts
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.Sizes
import io.codemyriad.zirmeto.ui.theme.Glyph
import io.codemyriad.zirmeto.ui.theme.Tone

@Composable
internal fun SpeakerSettings(state: SettingsUiState, onEvent: (SettingsEvent) -> Unit) {
    SectionHeader(stringResource(R.string.ui_speakers_who), first = true)
    SettingsGroup {
        BackupSwitch(
            stringResource(R.string.ui_speakers_tell_apart),
            stringResource(R.string.ui_speakers_tell_apart_short),
            state.tellSpeakersApart,
            !state.speakerSaving,
        ) { onEvent(SettingsEvent.SpeakerChoice(ModelPartUi.SPEAKERS, it)) }
        BackupSwitch(
            stringResource(R.string.ui_speakers_recognise),
            stringResource(R.string.ui_speakers_recognise_short),
            state.recogniseVoices,
            !state.speakerSaving,
        ) { onEvent(SettingsEvent.SpeakerChoice(ModelPartUi.VOICES, it)) }
    }
    HelperText(stringResource(R.string.ui_speakers_on_device))
    if (state.speakerError) HelperText(stringResource(R.string.ui_settings_transfer_choice_failed))
    SectionHeader(stringResource(R.string.ui_settings_voices))
    SettingsGroup {
        // D103 (L-60): the default of "Remember this voice"; the voices question sets it first.
        BackupSwitch(
            stringResource(R.string.ui_speakers_remember),
            stringResource(R.string.ui_speakers_remember_short),
            state.rememberVoices,
            !state.speakerSaving,
        ) { onEvent(SettingsEvent.RememberVoices(it)) }
        // D106 (L-58): "Name people automatically"; off by default.
        BackupSwitch(
            stringResource(R.string.ui_speakers_auto_name),
            stringResource(R.string.ui_speakers_auto_name_subtitle),
            state.autoNameVoices,
            !state.speakerSaving,
        ) { onEvent(SettingsEvent.AutoNameVoices(it)) }
        MapRow(
            stringResource(R.string.ui_settings_voices),
            Counts.plural(R.plurals.ui_settings_people, state.voices),
            Glyph.People,
        ) {
            onEvent(SettingsEvent.OpenVoices)
        }
    }
    HelperText(stringResource(R.string.ui_voices_privacy_phone))
    SpeakerModels(state, onEvent)
}

/** The On-device models group of Speakers: the speaker model rows and the offline guide. */
@Composable
private fun SpeakerModels(state: SettingsUiState, onEvent: (SettingsEvent) -> Unit) {
    SectionHeader(stringResource(R.string.ui_settings_models))
    SettingsGroup {
        state.models.filterNot { it.part == ModelPartUi.SPEECH || it.part == ModelPartUi.COHERE }.forEach { row ->
            // D117: a downloaded speaker model has its options menu ("Remove…") at the row's trailing end.
            Row(verticalAlignment = Alignment.CenterVertically) {
                SettingsRow(
                    row.part.label(),
                    modifier = Modifier.weight(1f),
                    subtitle = Sizes.megabytes(row.bytes),
                    trailing = SettingsTrailing.Status(modelStatusLabel(row.status), Tone.Plain),
                    onClick = { onEvent(SettingsEvent.OpenModel(row.part)) }.takeIf { row.status.canOpenDownload },
                )
                val removable = row.status.canRemove && !state.modelsInUse
                if (removable) ModelOptions(row.part, onEvent, Modifier.padding(end = 4.dp))
            }
        }
        state.semanticModel?.let { SemanticModelRow(it, onEvent) }
        SettingsRow(
            stringResource(R.string.ui_guide_entry),
            trailing = SettingsTrailing.Chevron,
            onClick = { onEvent(SettingsEvent.OpenGuide) },
        )
    }
}
