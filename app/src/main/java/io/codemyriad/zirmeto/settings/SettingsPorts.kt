package io.codemyriad.zirmeto.settings

import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.BuildConfig
import io.codemyriad.zirmeto.core.backup.BackupChoices
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.settings.ExperimentalChoices
import io.codemyriad.zirmeto.data.settings.SpeakerChoices
import io.codemyriad.zirmeto.models.SpeechChoice
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.processing.CohereNanoStatus
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.settings.LanguageChoice
import io.codemyriad.zirmeto.ui.settings.SemanticModelUi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * What the Settings ViewModel reads and changes (features.md section 11). [GraphSettingsPorts] binds it to
 * [AppGraph] and AppCompat's per-app language; the ViewModel tests pass a fake.
 */
@Suppress("TooManyFunctions") // One command per Settings action, as for LibraryPorts and NotePorts.
interface SettingsPorts {
    /**
     * The app language now: [LanguageChoice.PHONE] when the app follows the system, [LanguageChoice.OTHER] for a
     * language that is not one of the six app languages.
     */
    fun language(): LanguageChoice

    /**
     * Sets the app language (`AppCompatDelegate.setApplicationLocales`; Phone is the empty list). Main thread. Never
     * [LanguageChoice.OTHER], which is no segment.
     */
    fun setLanguage(language: LanguageChoice)

    val backup: Flow<BackupChoices?> get() = flowOf(null)

    val transferAvailable: Boolean get() = Build.VERSION.SDK_INT >= BackupChoices.TRANSPORT_FLAGS_API

    /** Cloud backup needs API 28's transport flags and the build flag (D98). */
    val cloudAvailable: Boolean get() = transferAvailable && BuildConfig.CLOUD_BACKUP_ENABLED

    suspend fun setTransfer(enabled: Boolean) { error("Backup choices are unavailable") }

    suspend fun setCloud(enabled: Boolean) { error("Backup choices are unavailable") }

    suspend fun setVoices(enabled: Boolean) { error("Backup choices are unavailable") }

    val speakers: Flow<SpeakerChoices> get() = flowOf(SpeakerChoices())

    suspend fun setSpeakerChoice(part: ModelPart, enabled: Boolean) { error("Speaker choices are unavailable") }

    /** "Remember people I name" (D103); it also answers the voices question. */
    suspend fun setRememberVoices(enabled: Boolean) { error("Speaker choices are unavailable") }

    /** "Name people automatically" (D106, L-58); off by default. */
    suspend fun setAutoNameVoices(enabled: Boolean) { error("Speaker choices are unavailable") }

    val transcribeRightAway: Flow<Boolean> get() = flowOf(true)

    suspend fun setTranscribeRightAway(enabled: Boolean) { error("Transcription choices are unavailable") }

    /** Experimental features and "Voice recorder" (D-1178); locked by default. */
    val experimental: Flow<ExperimentalChoices> get() = flowOf(ExperimentalChoices())

    /** Eight taps on the version in Settings › About. */
    suspend fun unlockExperimental() { error("Experimental features are unavailable") }

    /** The "Experimental features" switch; off turns every experimental feature off too. */
    suspend fun setExperimentalFeatures(enabled: Boolean) { error("Experimental features are unavailable") }

    /** "Voice recorder" in Settings › Experimental features. */
    suspend fun setVoiceRecorder(enabled: Boolean) { error("Experimental features are unavailable") }

    fun meetings(): Flow<Int> = flowOf(0)

    fun audioDuration(): Flow<Long> = flowOf(0L)

    val speech: Flow<SpeechChoice>

    val style: Flow<TranscriptStyle> get() = flowOf(TranscriptStyle.CLEAN)
    suspend fun chooseStyle(style: TranscriptStyle) = Unit
    suspend fun chooseSpeech(model: SpeechModel)

    /** The status of each model part. */
    val models: Flow<Map<ModelPart, ModelStatus>>

    val semanticModel: Flow<SemanticModelUi?> get() = flowOf(null)
    fun cancelSemantic() {}
    fun removeSemantic() {}

    val cohereNano: Flow<CohereNanoStatus> get() = flowOf(CohereNanoStatus.Unavailable)

    fun cancelCohereNano() {}
    suspend fun removeCohereNano() {}

    /** Reads the installed models and the consent again. */
    suspend fun refreshModels()

    /** Deletes a downloaded part's files (D117); only the confirmed second step of confirmation 6 calls it. */
    suspend fun removeModel(part: ModelPart) { error("Model removal is unavailable") }

    /** D117: a transcription or precomputation holds the models; [removeModel] would refuse. */
    val modelsInUse: Flow<Boolean> get() = flowOf(false)

    /** The number of saved voices. */
    fun voices(): Flow<Int>

    /** The number of notes in Trash. */
    fun trash(): Flow<Int>

    val notices: Flow<NoticeFacts>

    /** Reads the notification permission again (ON_RESUME). */
    fun refreshNotices()

    fun dismissParakeetSuggestion()

    fun dismissParakeetDefault()

    /** The app's `versionName`. */
    val version: String
}

/** [SettingsPorts] over the app's graph. */
@Suppress("TooManyFunctions") // One binding per Settings port function.
class GraphSettingsPorts(private val graph: AppGraph) : SettingsPorts {
    override fun language(): LanguageChoice = languageOf(AppCompatDelegate.getApplicationLocales())

    override fun setLanguage(language: LanguageChoice) = AppCompatDelegate.setApplicationLocales(localesOf(language))

    override val backup: Flow<BackupChoices?> get() = graph.backupChoices.choices

    override suspend fun setTransfer(enabled: Boolean) = graph.backupChoices.setTransfer(enabled)

    override suspend fun setCloud(enabled: Boolean) = graph.backupChoices.setCloud(enabled)

    override suspend fun setVoices(enabled: Boolean) = graph.backupChoices.setVoices(enabled)

    override val speakers: Flow<SpeakerChoices> get() = graph.settings.speakerChoices

    override suspend fun setSpeakerChoice(part: ModelPart, enabled: Boolean) =
        graph.settings.setSpeakerChoice(part, enabled)

    override suspend fun setRememberVoices(enabled: Boolean) = graph.settings.setRememberVoices(enabled)

    override suspend fun setAutoNameVoices(enabled: Boolean) = graph.settings.setAutoNameVoices(enabled)

    override val transcribeRightAway: Flow<Boolean> get() = graph.settings.transcribeRightAway

    override suspend fun setTranscribeRightAway(enabled: Boolean) = graph.settings.setTranscribeRightAway(enabled)

    override val experimental: Flow<ExperimentalChoices> get() = graph.experimentalChoices

    override suspend fun unlockExperimental() = graph.settings.unlockExperimental()

    override suspend fun setExperimentalFeatures(enabled: Boolean) = graph.settings.setExperimentalFeatures(enabled)

    override suspend fun setVoiceRecorder(enabled: Boolean) = graph.settings.setVoiceRecorderEnabled(enabled)

    override fun meetings(): Flow<Int> = flow { emitAll(graph.awaitCatalogue().notes.counts()) }.map { it.live }

    override fun audioDuration(): Flow<Long> = flow { emitAll(graph.awaitCatalogue().notes.audioDuration()) }

    override val speech: Flow<SpeechChoice> get() = graph.speech.state

    override val style get() = graph.settings.transcriptStyle
    override suspend fun chooseStyle(style: TranscriptStyle) = graph.settings.chooseStyle(style)
    override suspend fun chooseSpeech(model: SpeechModel) = graph.speech.choose(model)

    override val models: Flow<Map<ModelPart, ModelStatus>> get() = graph.models.status

    override val semanticModel get() = graph.semantic.status
    override fun cancelSemantic() = graph.semantic.cancel()
    override fun removeSemantic() = graph.semantic.remove()

    override val cohereNano: Flow<CohereNanoStatus> get() = graph.cohere.status

    override fun cancelCohereNano() {
        graph.cohere.cancel()
        graph.installOwner.cancel()
    }

    override suspend fun removeCohereNano() {
        try {
            graph.models.removeCohereNano()
        } finally {
            graph.cohere.refresh()
        }
    }

    override suspend fun refreshModels() {
        graph.models.refresh()
        graph.cohere.refresh()
        graph.semantic.refresh()
    }

    override suspend fun removeModel(part: ModelPart) {
        graph.models.remove(part)
    }

    override val modelsInUse: Flow<Boolean> get() = graph.models.inUse

    override fun voices(): Flow<Int> = flow { emitAll(graph.awaitCatalogue().voices.people()) }.map { it.voices.size }

    override fun trash(): Flow<Int> = flow { emitAll(graph.awaitCatalogue().notes.counts()) }.map { it.trashed }

    override val notices: Flow<NoticeFacts> get() = graph.notices.facts

    override fun refreshNotices() {
        graph.backupChoices.refresh()
        graph.notices.refreshNotifications()
    }

    override fun dismissParakeetSuggestion() = graph.notices.dismiss(BannerKind.PARAKEET_RECOMMENDED)

    override fun dismissParakeetDefault() = graph.notices.dismiss(BannerKind.PARAKEET_NOW_DEFAULT)

    override val version: String get() = BuildConfig.VERSION_NAME

    companion object {
        /**
         * The choice of the app locales, by the first locale: Phone for none; a regional variant gives its language
         * (en-GB English, es-MX Spanish); Portuguese follows D50.1 (pt-BR and a bare pt Brazilian, every other region
         * European). Other for a language that is not an app language.
         */
        fun languageOf(locales: LocaleListCompat): LanguageChoice {
            val locale = locales[0] ?: return LanguageChoice.PHONE
            return when (locale.language) {
                "en" -> LanguageChoice.ENGLISH
                "it" -> LanguageChoice.ITALIAN
                "fr" -> LanguageChoice.FRENCH
                "es" -> LanguageChoice.SPANISH
                "pt" -> if (locale.country in setOf("", "BR")) {
                    LanguageChoice.PORTUGUESE_BRAZIL
                } else {
                    LanguageChoice.PORTUGUESE_PORTUGAL
                }
                else -> LanguageChoice.OTHER
            }
        }

        /** The app locales of a choice; Phone is the empty list (follow the system). */
        fun localesOf(language: LanguageChoice): LocaleListCompat {
            require(language != LanguageChoice.OTHER) { "Other is no choice of the sheet and sets no language" }
            return language.tag?.let(LocaleListCompat::forLanguageTags) ?: LocaleListCompat.getEmptyLocaleList()
        }
    }
}
