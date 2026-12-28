package io.codemyriad.zirmeto.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.codemyriad.zirmeto.core.asr.ProcessingSpeed
import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.io.IOException

/** Why the queue does not start its next job (architecture 5.2 rule 10). Stored by name. */
enum class QueueHold {
    /** "Stop" in the notification; cleared by Continue or any explicit Transcribe or Resume. */
    USER,

    /** `onTimeout` of the foreground service; cleared only by Continue or Resume from a visible screen. */
    SYSTEM,
}

/** Every setting at once, for one-shot reads. */
data class Settings(
    val consentAt: Long?,
    val declinedAt: Long?,
    val finalizationMs: Long?,
    val queueHold: QueueHold?,
    val lastRecordingFormat: String?,
    val recoveredAck: Long,
    val opusNativeAck: Boolean,
    val notificationsAsked: Boolean,
    val trashLastPurgeAt: Long?,
)

/**
 * Processing choices are independent of permission to download the optional files. [remember] is "Remember people
 * I name" (D103, L-60): the default of "Remember this voice" when a speaker is named. It is on until the voices
 * question or Settings › Speakers turns it off.
 */
data class SpeakerChoices(
    val tellApart: Boolean = true,
    val recognise: Boolean = true,
    val remember: Boolean = true,
    /** "Name people automatically" (D-1662 / D-1664): on by default once CAM++ is ready; explicit opt-out respected. */
    val autoName: Boolean = true,
) {
    fun enabled(part: ModelPart): Boolean = when (part) {
        ModelPart.COHERE, ModelPart.SPEECH -> true
        ModelPart.SPEAKERS -> tellApart
        ModelPart.VOICES -> recognise
    }
}

/**
 * Experimental features (D-1178): [unlocked] after eight taps on the version in Settings › About; [voiceRecorder] is
 * the "Voice recorder" switch of Settings › Experimental features, off until turned on and never on while the
 * features are locked.
 */
data class ExperimentalChoices(val unlocked: Boolean = false, val voiceRecorder: Boolean = false)

/**
 * The small settings in `settings.preferences_pb` (docs/architecture.md, section 3.4), with one typed accessor per
 * key. The app creates one instance per process with [create]: DataStore allows one instance per file.
 */
// One flow and one setter per key.
@Suppress("TooManyFunctions")
class SettingsRepository(private val store: DataStore<Preferences>) {
    private val preferences: Flow<Preferences> = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }

    val speakerChoices: Flow<SpeakerChoices> = preferences.map {
        SpeakerChoices(
            it[Keys.TELL_SPEAKERS_APART] ?: true,
            it[Keys.RECOGNISE_VOICES] ?: true,
            it[Keys.REMEMBER_VOICES] ?: true,
            it[Keys.AUTO_NAME_VOICES] ?: !hasLegacyVoiceDefaults(it),
        )
    }.distinctUntilChanged()

    private fun hasLegacyVoiceDefaults(prefs: Preferences): Boolean =
        prefs[Keys.COHERE_CONSENT_AT] == null && (
            prefs[Keys.CONSENT_AT] != null ||
                prefs[Keys.SPEECH_CONSENT_AT] != null ||
                prefs[Keys.SPEAKERS_CONSENT_AT] != null ||
                prefs[Keys.VOICES_CONSENT_AT] != null ||
                prefs[Keys.VOICES_QUESTION_ASKED] != null
            )

    private fun preserveAutoNameDefault(prefs: MutablePreferences) {
        if (prefs[Keys.AUTO_NAME_VOICES] == null) {
            prefs[Keys.AUTO_NAME_VOICES] = !hasLegacyVoiceDefaults(prefs)
        }
    }

    /**
     * The voices question (D103, L-60) was answered or closed, or "Remember people I name" was set in Settings: it is
     * asked once, over the first meeting with more than one speaker.
     */
    val voicesQuestionAsked: Flow<Boolean> = flag(Keys.VOICES_QUESTION_ASKED)

    /**
     * Records the voices question. [remember] is the answer ("Yes, remember voices" true, "Not now" false) and becomes
     * the "Remember people I name" default; null (the sheet closed without an answer) keeps the default as it is.
     */
    suspend fun answerVoicesQuestion(remember: Boolean?) {
        store.edit { prefs ->
            preserveAutoNameDefault(prefs)
            prefs[Keys.VOICES_QUESTION_ASKED] = true
            if (remember != null) prefs[Keys.REMEMBER_VOICES] = remember
        }
    }

    /** "Remember people I name" in Settings › Speakers; a choice made there also answers the voices question. */
    suspend fun setRememberVoices(remember: Boolean) = answerVoicesQuestion(remember)

    suspend fun setSpeakerChoice(part: ModelPart, enabled: Boolean) {
        require(!part.isSpeech)
        set(if (part == ModelPart.SPEAKERS) Keys.TELL_SPEAKERS_APART else Keys.RECOGNISE_VOICES, enabled)
    }

    /** "Name people automatically" in Settings › Speakers (D106, L-58); off by default. */
    suspend fun setAutoNameVoices(enabled: Boolean) = set(Keys.AUTO_NAME_VOICES, enabled)

    /**
     * Non-UI transcription lifecycle mode (`contract/HEAD-START-TRANSCRIPTION.md`, D-1124 / D111) together with
     * whether the value came from the default rather than an explicit preference.
     */
    val transcriptionModeResolution: Flow<TranscriptionMode.ParseResult> = preferences.map { prefs ->
        val raw = prefs[Keys.TRANSCRIPTION_MODE]
        when {
            raw != null -> TranscriptionMode.parse(raw)
            prefs[Keys.TRANSCRIBE_RIGHT_AWAY] == false ->
                TranscriptionMode.ParseResult(TranscriptionMode.RECORD_ONLY, fellBackToDefault = false)
            else -> TranscriptionMode.ParseResult(TranscriptionMode.DEFAULT, fellBackToDefault = true)
        }
    }.distinctUntilChanged()

    /**
     * Non-UI transcription lifecycle mode (`contract/HEAD-START-TRANSCRIPTION.md`, D-1124 / D111).
     * Defaults to [TranscriptionMode.TRANSCRIBE_WHILE_RECORDING]; invalid stored values fall back deterministically
     * to [TranscriptionMode.DEFAULT].
     */
    val transcriptionMode: Flow<TranscriptionMode> = transcriptionModeResolution.map {
        it.mode
    }.distinctUntilChanged()

    suspend fun setTranscriptionMode(mode: TranscriptionMode) {
        store.edit { prefs ->
            prefs[Keys.TRANSCRIPTION_MODE] = mode.canonical
            prefs[Keys.TRANSCRIBE_RIGHT_AWAY] = mode.autoEnqueueOnStop
        }
    }

    /** "Transcribe right away" in Settings › Transcription (D106, L-58); on by default. */
    val transcribeRightAway: Flow<Boolean> = transcriptionMode.map {
        it.autoEnqueueOnStop
    }.distinctUntilChanged()

    suspend fun setTranscribeRightAway(enabled: Boolean) {
        store.edit { prefs ->
            prefs[Keys.TRANSCRIBE_RIGHT_AWAY] = enabled
            val current = prefs[Keys.TRANSCRIPTION_MODE]?.let { TranscriptionMode.parse(it).mode }
            when {
                !enabled -> prefs[Keys.TRANSCRIPTION_MODE] = TranscriptionMode.RECORD_ONLY.canonical
                current == TranscriptionMode.AFTER_STOP || current == TranscriptionMode.TRANSCRIBE_WHILE_RECORDING ->
                    prefs[Keys.TRANSCRIPTION_MODE] = current.canonical
                else -> prefs.remove(Keys.TRANSCRIPTION_MODE)
            }
        }
    }

    /** Every setting at once. */
    val settings: Flow<Settings> = preferences.map(::settings).distinctUntilChanged()

    suspend fun snapshot(): Settings = settings.first()

    /** Both optional parts are authorized; legacy group consent remains valid for existing installations. */
    val consentAt: Flow<Long?> = preferences.map(::optionalConsentAt).distinctUntilChanged()

    /** Only explicitly authorized parts; the legacy optional key authorizes SPEAKERS and VOICES together. */
    val consentedParts: Flow<Set<ModelPart>> = preferences.map { prefs ->
        ModelPart.entries.filter { consentAt(prefs, it) != null }.toSet()
    }.distinctUntilChanged()

    suspend fun recordConsent(at: Long, parts: Set<ModelPart>) {
        store.edit { prefs ->
            preserveAutoNameDefault(prefs)
            parts.forEach { prefs[consentKey(it)] = at }
            // D-1662: accepting saved-voice recognition in the combined setup retires the second recognition opt-in.
            if (ModelPart.VOICES in parts) prefs[Keys.VOICES_QUESTION_ASKED] = true
        }
    }

    /**
     * Withdraws the download permission of [part] alone (D117: its downloaded files were removed). The legacy group key
     * authorized both optional parts, so it is split first: the other optional part keeps its permission.
     */
    suspend fun revokeConsent(part: ModelPart) {
        store.edit { prefs ->
            preserveAutoNameDefault(prefs)
            val legacy = prefs[Keys.CONSENT_AT]
            if (legacy != null && !part.isSpeech) {
                ModelPart.entries.filter { !it.isSpeech && it != part }.forEach { other ->
                    if (prefs[consentKey(other)] == null) prefs[consentKey(other)] = legacy
                }
                prefs.remove(Keys.CONSENT_AT)
            }
            prefs.remove(consentKey(part))
        }
    }

    /** Compatibility for callers whose consent screen covers Parakeet and optional parts together. */
    suspend fun recordConsent(at: Long, includeSpeech: Boolean = true, includeOptional: Boolean = true) = recordConsent(
        at,
        buildSet {
            if (includeSpeech) add(ModelPart.SPEECH)
            if (includeOptional) {
                add(ModelPart.SPEAKERS)
                add(ModelPart.VOICES)
            }
        },
    )

    private fun consentKey(part: ModelPart): Preferences.Key<Long> = when (part) {
        ModelPart.COHERE -> Keys.COHERE_CONSENT_AT
        ModelPart.SPEECH -> Keys.SPEECH_CONSENT_AT
        ModelPart.SPEAKERS -> Keys.SPEAKERS_CONSENT_AT
        ModelPart.VOICES -> Keys.VOICES_CONSENT_AT
    }

    private fun consentAt(prefs: Preferences, part: ModelPart): Long? =
        prefs[consentKey(part)] ?: prefs[Keys.CONSENT_AT].takeIf { !part.isSpeech }

    private fun optionalConsentAt(prefs: Preferences): Long? {
        val speakers = consentAt(prefs, ModelPart.SPEAKERS)
        val voices = consentAt(prefs, ModelPart.VOICES)
        return if (speakers != null && voices != null) maxOf(speakers, voices) else null
    }

    val cohereConsentAt: Flow<Long?> = key(Keys.COHERE_CONSENT_AT)
    val speechConsentAt: Flow<Long?> = key(Keys.SPEECH_CONSENT_AT)

    /** When the user pressed "Not now — keep the audio"; it suppresses the automatic consent screen. */
    val declinedAt: Flow<Long?> = key(Keys.DECLINED_AT)

    suspend fun recordDeclined(at: Long) = set(Keys.DECLINED_AT, at)

    /** The running estimate of matching plus saving time. */
    val finalizationMs: Flow<Long?> = key(Keys.FINALIZATION_MS)

    /** Folds [measuredMs] into the estimate as `(old * 3 + new) / 4` (the first measure is taken as it is). */
    suspend fun recordFinalization(measuredMs: Long): Long {
        var estimate = measuredMs
        store.edit { prefs ->
            estimate = prefs[Keys.FINALIZATION_MS]?.let { (it * OLD_WEIGHT + measuredMs) / WEIGHTS } ?: measuredMs
            prefs[Keys.FINALIZATION_MS] = estimate
        }
        return estimate
    }

    /** Persisted per-model whole-job realtime speed (`audioMs / elapsedMs`), or null before any completed run. */
    fun processingSpeed(model: String): Flow<Double?> {
        if (model.isBlank()) return flowOf(null)
        val prefKey = Keys.processingSpeed(model)
        return preferences.map { prefs ->
            prefs[prefKey]?.takeIf { ProcessingSpeed.rate(it) != null }
        }.distinctUntilChanged()
    }

    /**
     * Folds a completed job's whole-job realtime speed into `processing.speed.<model>` via EMA
     * (`old * 0.75 + new * 0.25`). Invalid or out-of-range readings leave the stored value unchanged.
     */
    suspend fun recordProcessingSpeed(model: String, audioMs: Long, elapsedMs: Long): Double? {
        if (model.isBlank()) return null
        val measured = ProcessingSpeed.realtime(audioMs, elapsedMs)
        return if (measured == null) {
            processingSpeed(model).first()
        } else {
            val prefKey = Keys.processingSpeed(model)
            var result: Double? = null
            store.edit { prefs ->
                val previous = prefs[prefKey]?.takeIf { ProcessingSpeed.rate(it) != null }
                val updated = ProcessingSpeed.update(previous, measured)
                if (updated != null) prefs[prefKey] = updated
                result = updated
            }
            result
        }
    }

    /** The queue hold, or null when the queue may start its next job. An unknown stored value reads as no hold. */
    val queueHold: Flow<QueueHold?> = preferences.map { hold(it) }.distinctUntilChanged()

    suspend fun setQueueHold(hold: QueueHold?) {
        store.edit { prefs -> if (hold == null) prefs.remove(Keys.QUEUE_HOLD) else prefs[Keys.QUEUE_HOLD] = hold.name }
    }

    /** The last capture format (`opus` or `m4a`), for the format chip before the encoder probe returns. */
    val lastRecordingFormat: Flow<String?> = key(Keys.LAST_FORMAT)

    suspend fun setLastRecordingFormat(format: String) = set(Keys.LAST_FORMAT, format)

    /** The latest recovered-recording time the user has seen or dismissed; 0 when none. */
    val recoveredAck: Flow<Long> = preferences.map { it[Keys.RECOVERED_ACK] ?: 0L }.distinctUntilChanged()

    /** Records that the user saw recovered recordings up to [at]; the stored time never goes back. */
    suspend fun acknowledgeRecovered(at: Long) {
        store.edit { prefs -> prefs[Keys.RECOVERED_ACK] = maxOf(prefs[Keys.RECOVERED_ACK] ?: 0L, at) }
    }

    /** "This phone can't create Zirmeto files" was dismissed. */
    val opusNativeAck: Flow<Boolean> = flag(Keys.OPUS_NATIVE_ACK)

    suspend fun acknowledgeOpusNative() = set(Keys.OPUS_NATIVE_ACK, true)

    /** POST_NOTIFICATIONS was requested once. */
    val notificationsAsked: Flow<Boolean> = flag(Keys.NOTIFICATIONS_ASKED)

    suspend fun markNotificationsAsked() = set(Keys.NOTIFICATIONS_ASKED, true)

    /** The last trash purge (diagnostics only). */
    val trashLastPurgeAt: Flow<Long?> = key(Keys.LAST_PURGE_AT)

    suspend fun recordPurge(at: Long) = set(Keys.LAST_PURGE_AT, at)

    /** The Note screen's playback speed, for every note (coordination D53); null until one is chosen. */
    val playbackSpeed: Flow<Float?> = key(Keys.PLAYBACK_SPEED)

    suspend fun setPlaybackSpeed(speed: Float) = set(Keys.PLAYBACK_SPEED, speed)

    /** New installs resolve the absent choice from verified Included availability (D5/D75). */
    val transcriptStyle = preferences.map { style(it) }.distinctUntilChanged()

    private fun style(prefs: Preferences) = TranscriptStyle.parse(prefs[Keys.STYLE]) ?: TranscriptStyle.CLEAN

    suspend fun chooseStyle(choice: TranscriptStyle) {
        store.edit {
            it[Keys.STYLE] = choice.wire
            it[Keys.STYLE_NOTICE] = false
        }
    }

    // One active phone recording. Keep the handoff durable through Stop, recovery and queue insertion.
    suspend fun freezeRecordingStyle(id: String) {
        // Record-only capture has no job. A later manual transcription is a new choice.
        if (!transcriptionMode.first().autoEnqueueOnStop) return
        store.edit {
            it[Keys.RECORDING_ID] = id
            it[Keys.RECORDING_STYLE] = style(it).wire
        }
    }

    suspend fun jobStyle(id: String?): TranscriptStyle {
        val prefs = preferences.first()
        return if (id != null && prefs[Keys.RECORDING_ID] == id) {
            TranscriptStyle.parse(prefs[Keys.RECORDING_STYLE]) ?: TranscriptStyle.VERBATIM
        } else {
            style(prefs)
        }
    }

    val styleNotice = flag(Keys.STYLE_NOTICE)

    suspend fun dismissStyleNotice() = set(Keys.STYLE_NOTICE, false)

    suspend fun initializeStyleNotice() {
        store.edit {
            if (it[Keys.STYLE_NOTICE] == null) {
                it[Keys.STYLE_NOTICE] = it[Keys.STYLE] == null && SpeechModel.setting(it[Keys.SPEECH_MODEL]) == SpeechModel.COHERE_NANO
            }
        }
    }

    // Keep verified defaults in this process only. A Parakeet preference written by an older build could
    // be an explicit choice, so all stored preferences take precedence, including after a reinstall.
    private val automaticSpeech = MutableStateFlow<SpeechModel?>(null)

    val speechModel: Flow<SpeechModel?> = combine(preferences, automaticSpeech) { prefs, automatic ->
        SpeechModel.setting(prefs[Keys.SPEECH_MODEL]) ?: automatic
    }.distinctUntilChanged()

    suspend fun setSpeechModel(model: SpeechModel) {
        store.edit {
            it[Keys.SPEECH_MODEL] = model.setting
            it[Keys.PARAKEET_DEFAULT_NOTICE] = false
        }
    }

    /** Re-evaluate the installed default as each model finishes verification. Only [setSpeechModel] saves a choice. */
    suspend fun resolveSpeechModel(
        parakeetReady: Boolean,
        includedAvailable: Boolean = true,
        cohereReady: Boolean = false,
    ): SpeechModel? {
        val automatic = if (parakeetReady || cohereReady) {
            SpeechModel.chosen(null, includedAvailable, parakeetReady, cohereReady)
        } else {
            null
        }
        val prefs = store.edit {
            val announce = includedAvailable && automatic == SpeechModel.PARAKEET && it[Keys.SPEECH_MODEL] == null
            if (!announce) {
                it[Keys.PARAKEET_DEFAULT_NOTICE] = false
            } else if (it[Keys.PARAKEET_ACTIVATED] != true) {
                it[Keys.PARAKEET_DEFAULT_NOTICE] = true
            }
            it[Keys.PARAKEET_ACTIVATED] = parakeetReady
        }
        automaticSpeech.value = automatic
        return SpeechModel.setting(prefs[Keys.SPEECH_MODEL]) ?: automatic
    }

    val firstWhistleNote: Flow<String?> = key(Keys.FIRST_WHISTLE_NOTE)

    /** Only a completed transcription counts; later completions cannot repeat the first-use suggestion. */
    suspend fun recordWhistleCompleted(noteId: String) {
        store.edit { if (it[Keys.FIRST_WHISTLE_NOTE] == null) it[Keys.FIRST_WHISTLE_NOTE] = noteId }
    }

    val parakeetSuggestionDismissed: Flow<Boolean> = flag(Keys.PARAKEET_SUGGESTION_DISMISSED)

    suspend fun dismissParakeetSuggestion() = set(Keys.PARAKEET_SUGGESTION_DISMISSED, true)

    val parakeetDefaultNotice: Flow<Boolean> = flag(Keys.PARAKEET_DEFAULT_NOTICE)

    suspend fun dismissParakeetDefaultNotice() = set(Keys.PARAKEET_DEFAULT_NOTICE, false)

    /** The Library shows only starred notes at rest (L-34, D99): its `All` / `Starred` choice, remembered per device. */
    val libraryStarredOnly: Flow<Boolean> = flag(Keys.LIBRARY_STARRED_ONLY)

    suspend fun setLibraryStarredOnly(starredOnly: Boolean) = set(Keys.LIBRARY_STARRED_ONLY, starredOnly)

    /** Experimental features and their switches (D-1178). */
    val experimentalChoices: Flow<ExperimentalChoices> = preferences.map {
        val unlocked = it[Keys.EXPERIMENTAL_UNLOCKED] ?: false
        ExperimentalChoices(unlocked, unlocked && (it[Keys.VOICE_RECORDER] ?: false))
    }.distinctUntilChanged()

    /** Whether the recorder integration may run: Experimental features unlocked and "Voice recorder" on. */
    val voiceRecorderEnabled: Flow<Boolean> = experimentalChoices.map { it.voiceRecorder }.distinctUntilChanged()

    /** Eight taps on the version in Settings › About; "Voice recorder" stays as it was (off when never set). */
    suspend fun unlockExperimental() = set(Keys.EXPERIMENTAL_UNLOCKED, true)

    /**
     * The "Experimental features" switch: off locks them again and turns every experimental feature off, so a later
     * unlock starts with them off; on unlocks them again (as the eight taps do).
     */
    suspend fun setExperimentalFeatures(enabled: Boolean) {
        store.edit { prefs ->
            prefs[Keys.EXPERIMENTAL_UNLOCKED] = enabled
            if (!enabled) {
                prefs[Keys.VOICE_RECORDER] = false
                // D-1394: the retired "Cohere selective context" choice; nothing reads it, clear any leftover.
                prefs.remove(Keys.RETIRED_COHERE_FINAL_PROFILE)
            }
        }
    }

    /** "Voice recorder" in Settings › Experimental features; turning it on while locked does nothing. */
    suspend fun setVoiceRecorderEnabled(enabled: Boolean) {
        store.edit { prefs ->
            if (!enabled || prefs[Keys.EXPERIMENTAL_UNLOCKED] == true) prefs[Keys.VOICE_RECORDER] = enabled
        }
    }

    /**
     * The upgrade of an install made before Experimental features (D-1178), once per install: [recorderBound] (a
     * recorder in `recorder/recorder.json` has a binding) unlocks them and turns "Voice recorder" on, so a paired
     * recorder keeps syncing after the update. Later calls change nothing, so turning them off again sticks.
     * Returns whether this call seeded them.
     */
    suspend fun migrateExperimental(recorderBound: suspend () -> Boolean): Boolean {
        if (preferences.first()[Keys.EXPERIMENTAL_MIGRATED] == true) return false
        val bound = recorderBound()
        var seeded = false
        store.edit { prefs ->
            if (prefs[Keys.EXPERIMENTAL_MIGRATED] != true) {
                prefs[Keys.EXPERIMENTAL_MIGRATED] = true
                if (bound) {
                    prefs[Keys.EXPERIMENTAL_UNLOCKED] = true
                    prefs[Keys.VOICE_RECORDER] = true
                    seeded = true
                }
            }
        }
        return seeded
    }

    private fun <T> key(key: Preferences.Key<T>): Flow<T?> = preferences.map { it[key] }.distinctUntilChanged()

    private fun flag(key: Preferences.Key<Boolean>): Flow<Boolean> =
        preferences.map { it[key] ?: false }.distinctUntilChanged()

    private suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        store.edit { it[key] = value }
    }

    private fun hold(prefs: Preferences): QueueHold? =
        prefs[Keys.QUEUE_HOLD]?.let { name -> QueueHold.entries.firstOrNull { it.name == name } }

    private fun settings(prefs: Preferences) = Settings(
        consentAt = optionalConsentAt(prefs),
        declinedAt = prefs[Keys.DECLINED_AT],
        finalizationMs = prefs[Keys.FINALIZATION_MS],
        queueHold = hold(prefs),
        lastRecordingFormat = prefs[Keys.LAST_FORMAT],
        recoveredAck = prefs[Keys.RECOVERED_ACK] ?: 0L,
        opusNativeAck = prefs[Keys.OPUS_NATIVE_ACK] ?: false,
        notificationsAsked = prefs[Keys.NOTIFICATIONS_ASKED] ?: false,
        trashLastPurgeAt = prefs[Keys.LAST_PURGE_AT],
    )

    /** The stored key names of architecture 3.4. They are persisted: never rename one. */
    object Keys {
        val TELL_SPEAKERS_APART = booleanPreferencesKey("speakers.tellApart")
        val RECOGNISE_VOICES = booleanPreferencesKey("speakers.recognise")
        val AUTO_NAME_VOICES = booleanPreferencesKey("speakers.autoName")
        val REMEMBER_VOICES = booleanPreferencesKey("voices.rememberDefault")
        val TRANSCRIBE_RIGHT_AWAY = booleanPreferencesKey("transcription.rightAway")
        val TRANSCRIPTION_MODE = stringPreferencesKey("transcription.mode")
        val VOICES_QUESTION_ASKED = booleanPreferencesKey("voices.questionAsked")
        val PARAKEET_DEFAULT_NOTICE = booleanPreferencesKey("notices.parakeetDefault")
        val FIRST_WHISTLE_NOTE = stringPreferencesKey("recognition.firstWhistleNote")
        val PARAKEET_SUGGESTION_DISMISSED = booleanPreferencesKey("notices.parakeetSuggestionDismissed")
        val PARAKEET_ACTIVATED = booleanPreferencesKey("recognition.parakeetActivated")
        val STYLE = stringPreferencesKey("recognition.transcriptStyle")
        val STYLE_NOTICE = booleanPreferencesKey("recognition.styleNotice")
        val RECORDING_ID = stringPreferencesKey("recognition.recordingId")
        val RECORDING_STYLE = stringPreferencesKey("recognition.recordingStyle")
        val SPEECH_MODEL = stringPreferencesKey("recognition.model")

        /**
         * The retired "Cohere selective context" choice (D-1352, retired by D-1394). Never read: Cohere always uses
         * `cohere-vad-final-v1`, so a stored `cohere-final-v1` is ignored. Kept only so the key name stays reserved
         * and turning Experimental features off clears it.
         */
        val RETIRED_COHERE_FINAL_PROFILE = stringPreferencesKey("recognition.cohereFinalProfile")
        val COHERE_CONSENT_AT = longPreferencesKey("models.cohereConsentAt")
        val SPEECH_CONSENT_AT = longPreferencesKey("models.speechConsentAt")
        val CONSENT_AT = longPreferencesKey("models.consentAt")
        val SPEAKERS_CONSENT_AT = longPreferencesKey("models.speakersConsentAt")
        val VOICES_CONSENT_AT = longPreferencesKey("models.voicesConsentAt")
        val DECLINED_AT = longPreferencesKey("models.declinedAt")
        val FINALIZATION_MS = longPreferencesKey("processing.finalizationMs")
        const val PROCESSING_SPEED_PREFIX = "processing.speed."
        fun processingSpeed(model: String): Preferences.Key<Double> =
            doublePreferencesKey("$PROCESSING_SPEED_PREFIX$model")
        val QUEUE_HOLD = stringPreferencesKey("queue.hold")
        val LAST_FORMAT = stringPreferencesKey("recording.lastFormat")
        val RECOVERED_ACK = longPreferencesKey("notices.recoveredAck")
        val OPUS_NATIVE_ACK = booleanPreferencesKey("notices.opusNativeAck")
        val NOTIFICATIONS_ASKED = booleanPreferencesKey("notifications.asked")
        val LAST_PURGE_AT = longPreferencesKey("trash.lastPurgeAt")
        val PLAYBACK_SPEED = floatPreferencesKey("playback.speed")
        val LIBRARY_STARRED_ONLY = booleanPreferencesKey("library.starredOnly")
        val EXPERIMENTAL_UNLOCKED = booleanPreferencesKey("experimental.unlocked")
        val VOICE_RECORDER = booleanPreferencesKey("experimental.voiceRecorder")
        val EXPERIMENTAL_MIGRATED = booleanPreferencesKey("experimental.recorderMigrated")
    }

    companion object {
        private const val OLD_WEIGHT = 3
        private const val WEIGHTS = 4

        /**
         * The settings store at [AppPaths.settings], run in [scope] (the application scope on IO). A file that does
         * not parse is replaced with empty settings.
         */
        fun create(paths: AppPaths, scope: CoroutineScope): SettingsRepository = SettingsRepository(
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { paths.settings },
            ),
        )
    }
}
