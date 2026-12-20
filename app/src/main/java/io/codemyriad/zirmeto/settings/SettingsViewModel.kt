package io.codemyriad.zirmeto.settings

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.settings.ExperimentalChoices
import io.codemyriad.zirmeto.nav.LicenseDetailKey
import io.codemyriad.zirmeto.nav.LicensesKey
import io.codemyriad.zirmeto.nav.ModelDownloadKey
import io.codemyriad.zirmeto.nav.ModelGuideKey
import io.codemyriad.zirmeto.nav.OptionalDownloadKey
import io.codemyriad.zirmeto.nav.SavedVoicesKey
import io.codemyriad.zirmeto.nav.TrashKey
import io.codemyriad.zirmeto.notices.Notices
import io.codemyriad.zirmeto.processing.CohereNanoStatus
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.licenses.LicenseEntry
import io.codemyriad.zirmeto.ui.licenses.SOURCE_CODE_URL
import io.codemyriad.zirmeto.ui.models.OptionalModel
import io.codemyriad.zirmeto.ui.settings.BackupSettingsUi
import io.codemyriad.zirmeto.ui.settings.LanguageChoice
import io.codemyriad.zirmeto.ui.settings.ModelRowUi
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import io.codemyriad.zirmeto.ui.settings.SettingsEvent
import io.codemyriad.zirmeto.ui.settings.SettingsUiState
import io.codemyriad.zirmeto.ui.settings.SpeechModelUi
import io.codemyriad.zirmeto.ui.settings.canOpenDownload
import io.codemyriad.zirmeto.ui.settings.canRemove
import io.codemyriad.zirmeto.ui.settings.isInstalling
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the Settings route does for the ViewModel. */
sealed interface SettingsEffect {
    data class OpenUrl(val url: String) : SettingsEffect

    data object Close : SettingsEffect

    data class Open(val key: NavKey) : SettingsEffect

    /** The app's notification settings ("Turn on"). */
    data object OpenNotificationSettings : SettingsEffect
}

/**
 * Settings (board 08, features.md section 11; ui.md section 7): the app language, the model rows (status from
 * `ModelRepository.status`, which holds the consent and the install progress), the counts of the Privacy rows, the
 * version and the notifications-off banner.
 *
 * A language change goes to AppCompat at once; the activity is created again in the new language, and this
 * ViewModel (kept by the back stack entry) keeps the chosen segment.
 */
@Suppress("TooManyFunctions") // One command per Settings action.
class SettingsViewModel(private val ports: SettingsPorts) : ViewModel() {
    private val effectChannel = Channel<SettingsEffect>(Channel.BUFFERED)

    /** One-shot navigation requests; the route collects them. */
    val effects: Flow<SettingsEffect> = effectChannel.receiveAsFlow()

    private val language = MutableStateFlow(ports.language())

    private val backupSaving = MutableStateFlow(false)
    private val backupError = MutableStateFlow(false)
    private val backup = combine(ports.backup, backupSaving, backupError) { choices, saving, error ->
        choices?.let {
            BackupSettingsUi(
                transfer = it.transfer,
                transferAvailable = ports.transferAvailable,
                quotaExceeded = it.quotaExceeded,
                saving = saving,
                error = error,
                cloud = it.cloud,
                cloudAvailable = ports.cloudAvailable,
                voices = it.voices,
                cloudQuotaExceeded = it.cloudQuotaExceeded,
            )
        }
    }

    private val baseState = combine(
        combine(language, backup) { language, backup -> language to backup },
        ports.models.onStart { emit(emptyMap()) }.combine(ports.speech) { models, speech -> models to speech }
            .combine(ports.cohereNano) { (models, speech), cohere -> Triple(models, speech, cohere) },
        ports.voices().guarded("voices"),
        ports.trash().guarded("trash"),
        ports.notices,
    ) { preferences, modelState, voices, trash, facts ->
        val (language, backup) = preferences
        val (models, speech, cohere) = modelState
        val activeSpeechPart = speech.selected.speechPart
        val speechStatus = activeSpeechPart?.let(models::get)
        val canStartSpeech = speechStatus == ModelStatus.Ready || (speechStatus as? ModelStatus.Missing)?.consented == true
        val cohereModelStatus = models[ModelPart.COHERE]
        val resolvedCohere = if (cohere == CohereNanoStatus.Unavailable) {
            null
        } else {
            cohereModelStatus?.let(SettingsViewModel::status) ?: cohereRow(cohere)
        }
        SettingsUiState(
            language = language,
            backup = backup,
            models = rows(models).map {
                if ((activeSpeechPart == null || !canStartSpeech) && it.status == ModelStatusUi.Pending) {
                    it.copy(status = ModelStatusUi.NotDownloaded)
                } else {
                    it
                }
            }.toImmutableList(),
            speechModel = speechUi(speech.selected),
            cohereNano = resolvedCohere,
            cohereNanoBytes = if (resolvedCohere == ModelStatusUi.Ready) {
                ModelCatalog.COHERE_NANO.artifactBytes
            } else {
                ModelCatalog.cohereNanoBytes
            },
            includedAvailable = speech.includedAvailable,
            speechChecking = false,
            voices = voices,
            trash = trash,
            version = ports.version,
            notificationsOff = facts.notificationsOff,
            parakeetSuggestion = Notices.parakeetSuggestion(facts),
            parakeetNowDefault = facts.parakeetNowDefault,
        )
    }

    private val speakerSaving = MutableStateFlow(false)
    private val speakerError = MutableStateFlow(false)
    private val speakerState = combine(ports.speakers, speakerSaving, speakerError) { choices, saving, error ->
        Triple(choices, saving, error)
    }
    private val totals = combine(
        ports.meetings().guarded("meetings"),
        ports.audioDuration().onStart { emit(0L) }.catch { emit(0L) },
        ports.transcribeRightAway,
    ) { count, duration, rightAway ->
        Triple(count, duration.coerceAtLeast(0L), rightAway)
    }

    /** D117: the part whose confirmation 6 is open, and whether the speech model in use fell back to Whistle. */
    private val removeConfirm = MutableStateFlow<ModelPartUi?>(null)
    private val removedFallback = MutableStateFlow<SpeechModelUi?>(null)
    private val removal = combine(
        removeConfirm,
        removedFallback,
        ports.modelsInUse.onStart { emit(false) }.catch { emit(false) },
    ) { confirm, fallback, inUse -> Triple(confirm, fallback, inUse) }

    private val experimental = ports.experimental.onStart { emit(ExperimentalChoices()) }.catch { error ->
        Log.w(TAG, "Cannot read the experimental features", error)
        emit(ExperimentalChoices())
    }
    val state: StateFlow<SettingsUiState> = combine(
        baseState,
        speakerState,
        totals,
        experimental,
        removal,
    ) { base, speakers, totals, experimental, removal ->
        val (confirm, fallback, inUse) = removal
        val speechRow = base.models.firstOrNull { it.part == ModelPartUi.SPEECH }
        base.copy(
            // The dialog closes by itself if the part stops being removable (a reinstall started elsewhere) or a
            // transcription starts reading the models (the repository would refuse the removal).
            removeConfirm = base.models.firstOrNull { it.part == confirm && it.status.canRemove }.takeUnless { inUse },
            modelsInUse = inUse,
            // Shown until the speech model is downloaded again, and only while new meetings really use Whistle.
            cohereRemovedFallback = fallback == SpeechModelUi.COHERE_NANO && base.cohereNano != ModelStatusUi.Ready &&
                base.speechModel == SpeechModelUi.INCLUDED && base.includedAvailable,
            speechRemovedFallback = fallback == SpeechModelUi.PARAKEET && speechRow?.status?.canRemove != true &&
                base.speechModel == SpeechModelUi.INCLUDED && base.includedAvailable,
            experimentalUnlocked = experimental.unlocked,
            voiceRecorderEnabled = experimental.voiceRecorder,
            tellSpeakersApart = speakers.first.tellApart,
            recogniseVoices = speakers.first.recognise,
            rememberVoices = speakers.first.remember,
            autoNameVoices = speakers.first.autoName,
            transcribeRightAway = totals.third,
            speakerSaving = speakers.second,
            speakerError = speakers.third,
            meetings = totals.first,
            audioDurationMs = totals.second,
        )
    }.combine(ports.style) { base, style -> base.copy(verbatim = style == TranscriptStyle.VERBATIM) }
        .combine(ports.semanticModel) { base, semantic -> base.copy(semanticModel = semantic) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), initial())

    init {
        viewModelScope.launch {
            try {
                ports.refreshModels()
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                Log.w(TAG, "Cannot read the models", error)
            }
        }
    }

    @Suppress("CyclomaticComplexMethod") // Exhaustive dispatch of independent UI events.
    fun onEvent(event: SettingsEvent) {
        when (event) {
            SettingsEvent.CancelCohereNano -> ports.cancelCohereNano()
            SettingsEvent.RemoveCohereNano -> removeCohereNano()
            SettingsEvent.DownloadSemantic -> emit(SettingsEffect.Open(OptionalDownloadKey(OptionalModel.SEARCH)))
            SettingsEvent.CancelSemantic -> ports.cancelSemantic()
            SettingsEvent.RemoveSemantic -> ports.removeSemantic()
            SettingsEvent.DownloadParakeet -> emit(SettingsEffect.Open(ModelDownloadKey(parakeetOnly = true)))
            SettingsEvent.DismissParakeet -> ports.dismissParakeetSuggestion()
            SettingsEvent.DismissParakeetDefault -> ports.dismissParakeetDefault()
            is SettingsEvent.Transfer, is SettingsEvent.Cloud, is SettingsEvent.IncludeVoices -> backupChoice(event)
            SettingsEvent.Back -> emit(SettingsEffect.Close)
            is SettingsEvent.Language -> choose(event.language)
            is SettingsEvent.ChooseStyle -> saveChoice("Transcript style") {
                ports.chooseStyle(if (event.verbatim) TranscriptStyle.VERBATIM else TranscriptStyle.CLEAN)
            }
            is SettingsEvent.ChooseSpeech -> chooseSpeech(event.model)
            is SettingsEvent.OpenModel -> openModel(event)
            is SettingsEvent.SpeakerChoice -> speakerChoice(event)
            is SettingsEvent.RemoveModel -> askToRemove(event.part)
            SettingsEvent.ConfirmRemoveModel -> confirmRemove()
            SettingsEvent.DismissRemoveModel -> removeConfirm.value = null
            is SettingsEvent.RememberVoices -> saveSpeakerChoice { ports.setRememberVoices(event.enabled) }
            is SettingsEvent.AutoNameVoices -> saveSpeakerChoice { ports.setAutoNameVoices(event.enabled) }
            is SettingsEvent.TranscribeRightAway ->
                saveChoice("transcribe right away choice") { ports.setTranscribeRightAway(event.enabled) }
            SettingsEvent.OpenPrivacy -> emit(SettingsEffect.Open(LicenseDetailKey(LicenseEntry.PRIVACY.name)))
            SettingsEvent.OpenGuide -> emit(SettingsEffect.Open(ModelGuideKey()))
            SettingsEvent.OpenHelp -> emit(SettingsEffect.OpenUrl(HELP_URL))
            SettingsEvent.OpenReportProblem -> emit(SettingsEffect.OpenUrl(REPORT_PROBLEM_URL))
            SettingsEvent.OpenSourceCode -> emit(SettingsEffect.OpenUrl(SOURCE_CODE_URL))
            SettingsEvent.OpenVoices -> emit(SettingsEffect.Open(SavedVoicesKey))
            SettingsEvent.OpenTrash -> emit(SettingsEffect.Open(TrashKey))
            SettingsEvent.OpenLicenses -> emit(SettingsEffect.Open(LicensesKey))
            SettingsEvent.TurnOnNotifications -> emit(SettingsEffect.OpenNotificationSettings)
            SettingsEvent.UnlockExperimental -> saveChoice("experimental unlock") { ports.unlockExperimental() }
            is SettingsEvent.ExperimentalFeatures ->
                saveChoice("experimental features") { ports.setExperimentalFeatures(event.enabled) }
            is SettingsEvent.VoiceRecorder -> saveChoice("voice recorder") { ports.setVoiceRecorder(event.enabled) }
        }
    }

    private fun removeCohereNano() {
        val current = state.value
        if (current.modelsInUse || current.cohereNano != ModelStatusUi.Ready) return
        saveChoice("Cohere model removal") {
            ports.removeCohereNano()
            // SpeechSelection resolves the installed fallback on refresh. Saving it here
            // would replace both an automatic default and a user's explicit Nano choice.
            if (current.speechModel == SpeechModelUi.COHERE_NANO) {
                removedFallback.value = SpeechModelUi.COHERE_NANO
            }
        }
    }

    /** D117 step 1: opens confirmation 6 for a downloaded part; nothing is deleted. */
    private fun askToRemove(part: ModelPartUi) {
        val current = state.value
        if (!current.modelsInUse && current.models.firstOrNull { it.part == part }?.status?.canRemove == true) {
            removeConfirm.value = part
        }
    }

    /**
     * D117 step 2: deletes the files of the part confirmation 6 names. Removing the speech model in use falls back to
     * Whistle (SpeechSelection, with `models.parakeetUltra.removedFallback`) only where Whistle is supported; where it
     * is not (D75.2), selection stays on the downloadable model, which now offers its download again.
     */
    private fun confirmRemove() {
        val current = state.value
        val row = current.removeConfirm ?: return
        removeConfirm.value = null
        val selectedSpeech = row.part == ModelPartUi.SPEECH &&
            current.speechModel == SpeechModelUi.PARAKEET
        val part = ModelPart.entries.single { Notices.partUi(it) == row.part }
        viewModelScope.launch {
            try {
                ports.removeModel(part)
                if (selectedSpeech && current.includedAvailable) removedFallback.value = SpeechModelUi.PARAKEET
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                // ModelsInUseException: a transcription started after the dialog closed; nothing was deleted.
                Log.w(TAG, "Cannot remove the $part model", error)
            }
        }
    }

    /** Saves a choice that shows no saving state; a failure is only logged, and the switch shows the stored value. */
    private fun saveChoice(what: String, save: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                save()
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                Log.w(TAG, "Cannot save the $what", error)
            }
        }
    }

    private fun speakerChoice(event: SettingsEvent.SpeakerChoice) {
        if (event.part == ModelPartUi.SPEECH || event.part == ModelPartUi.COHERE) return
        saveSpeakerChoice {
            val part = ModelPart.entries.single { Notices.partUi(it) == event.part }
            ports.setSpeakerChoice(part, event.enabled)
            if (event.enabled) openModel(SettingsEvent.OpenModel(event.part))
        }
    }

    /** One speaker switch at a time: the switches are disabled while [save] runs and a failure shows the error. */
    private fun saveSpeakerChoice(save: suspend () -> Unit) {
        if (speakerSaving.value) return
        speakerSaving.value = true
        speakerError.value = false
        viewModelScope.launch {
            try {
                save()
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                speakerError.value = true
                Log.w(TAG, "Cannot save the speaker choice", error)
            } finally {
                speakerSaving.value = false
            }
        }
    }

    /**
     * ON_RESUME: the notification permission or the app language may have changed in the system settings. A language
     * change there creates the activity again but keeps this ViewModel.
     */
    fun onResume() {
        language.value = ports.language()
        ports.refreshNotices()
    }

    /** A Moving and backup switch; a channel Android cannot use on this phone never pretends to save. */
    private fun backupChoice(event: SettingsEvent) {
        when (event) {
            is SettingsEvent.Transfer -> if (ports.transferAvailable) saveBackup { ports.setTransfer(event.enabled) }
            is SettingsEvent.Cloud -> if (ports.cloudAvailable) saveBackup { ports.setCloud(event.enabled) }
            is SettingsEvent.IncludeVoices -> if (ports.transferAvailable || ports.cloudAvailable) {
                saveBackup { ports.setVoices(event.enabled) }
            }
            else -> Unit
        }
    }

    private fun saveBackup(write: suspend () -> Unit) {
        if (backupSaving.value) return
        backupSaving.value = true
        backupError.value = false
        viewModelScope.launch {
            try {
                write()
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                backupError.value = true
                Log.w(TAG, "Cannot save the backup choice", error)
            } finally {
                backupSaving.value = false
            }
        }
    }

    private fun choose(next: LanguageChoice) {
        // With Other (a language that is not an app language) every choice differs, so Phone clears it.
        if (next == language.value || next == LanguageChoice.OTHER) return
        language.value = next
        ports.setLanguage(next)
    }

    private fun chooseSpeech(model: SpeechModelUi) {
        if (state.value.speechChecking || (model == SpeechModelUi.INCLUDED && !state.value.includedAvailable)) return
        if (model == SpeechModelUi.COHERE_NANO) return chooseCohereNano()
        viewModelScope.launch {
            try {
                val status = state.value.models.firstOrNull { it.part == ModelPartUi.SPEECH }?.status
                if (model == SpeechModelUi.PARAKEET && status?.isInstalling == true) {
                    return@launch
                }
                if (model == SpeechModelUi.PARAKEET && status != ModelStatusUi.Ready) {
                    emit(SettingsEffect.Open(ModelDownloadKey(parakeetOnly = true)))
                } else {
                    val selected = if (model == SpeechModelUi.INCLUDED) SpeechModel.INCLUDED else SpeechModel.PARAKEET
                    ports.chooseSpeech(selected)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                Log.w(TAG, "Cannot save the model choice", error)
            }
        }
    }

    /**
     * Only a press on an installed model saves an explicit choice. A missing or failed model opens its download offer.
     * When there is no saved choice, SpeechSelection prefers Nano as soon as the installation is ready (D128).
     */
    private fun chooseCohereNano() {
        val status = state.value.cohereNano ?: return
        when {
            status == ModelStatusUi.Ready -> viewModelScope.launch {
                try {
                    ports.chooseSpeech(SpeechModel.COHERE_NANO)
                } catch (error: CancellationException) {
                    throw error
                } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                    Log.w(TAG, "Cannot save the model choice", error)
                }
            }
            status.canOpenDownload -> {
                val key = if (state.value.speechModel == SpeechModelUi.COHERE_NANO) {
                    ModelDownloadKey()
                } else {
                    ModelDownloadKey(part = ModelPart.COHERE)
                }
                emit(SettingsEffect.Open(key))
            }
        }
    }

    /**
     * A missing or failed row opens Model download for its own part, without a note. A pending row can restart
     * an install after Cancel or process restart.
     */
    private fun openModel(event: SettingsEvent.OpenModel) {
        val status = state.value.models.firstOrNull { it.part == event.part }?.status
        if (status?.canOpenDownload == true) {
            val part = ModelPart.entries.single { Notices.partUi(it) == event.part }
            emit(SettingsEffect.Open(ModelDownloadKey(part = part)))
        }
    }

    private fun initial() = SettingsUiState(
        language = language.value,
        models = rows(emptyMap()),
        voices = 0,
        trash = 0,
        version = ports.version,
        speechChecking = true,
    )

    private fun emit(effect: SettingsEffect) {
        effectChannel.trySend(effect)
    }

    private fun Flow<Int>.guarded(what: String): Flow<Int> = onStart { emit(0) }.catch { error ->
        Log.w(TAG, "Cannot count the $what", error)
        emit(0)
    }

    companion object {
        private const val TAG = "ZirmetoSettings"
        private const val STOP_TIMEOUT_MS = 5_000L

        /** About › Help (D103 §6). Opened in the browser only when tapped; the app sends nothing itself. */
        internal const val HELP_URL = "https://zirmeto.talk/help"

        /** About › Report a problem (D110). Opened like Help; nothing is attached (HARMONY §12). */
        internal const val REPORT_PROBLEM_URL = "https://zirmeto.talk/report"

        /** The On-device models rows in [ModelPart] order; a part whose status is not known yet is left out. */
        fun rows(models: Map<ModelPart, ModelStatus>) = ModelPart.entries.mapNotNull { part ->
            models[part]?.let { ModelRowUi(Notices.partUi(part), part.models.sumOf { it.downloadBytes }, status(it)) }
        }.toImmutableList()

        fun status(status: ModelStatus): ModelStatusUi = when (status) {
            ModelStatus.Ready -> ModelStatusUi.Ready
            is ModelStatus.Missing -> if (status.consented) ModelStatusUi.Pending else ModelStatusUi.NotDownloaded
            is ModelStatus.Downloading -> ModelStatusUi.Downloading(status.percent)
            is ModelStatus.Verifying -> ModelStatusUi.Checking
            is ModelStatus.Failed -> ModelStatusUi.Failed
        }
    }
}

private fun speechUi(model: SpeechModel): SpeechModelUi = when (model) {
    SpeechModel.INCLUDED -> SpeechModelUi.INCLUDED
    SpeechModel.PARAKEET -> SpeechModelUi.PARAKEET
    SpeechModel.COHERE_NANO -> SpeechModelUi.COHERE_NANO
}

/** Cohere Transcribe 2 Nano's row status; null hides its actions on a phone that cannot run it. */
internal fun cohereRow(status: CohereNanoStatus): ModelStatusUi? = when (status) {
    CohereNanoStatus.Unavailable -> null
    CohereNanoStatus.Checking -> ModelStatusUi.Checking
    CohereNanoStatus.NotDownloaded -> ModelStatusUi.NotDownloaded
    is CohereNanoStatus.Downloading -> ModelStatusUi.Downloading(status.percent)
    is CohereNanoStatus.Verifying -> ModelStatusUi.Checking
    CohereNanoStatus.Ready -> ModelStatusUi.Ready
    is CohereNanoStatus.Failed -> ModelStatusUi.Failed
}
