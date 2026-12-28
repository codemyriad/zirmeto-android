package io.codemyriad.zirmeto.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** The DataStore settings of architecture 3.4 at AppPaths.settings. */
@RunWith(RobolectricTestRunner::class)
class SettingsRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var paths: AppPaths

    @Before fun setUp() {
        paths = AppPaths(root = folder.newFolder("root"), cache = folder.newFolder("cache"))
    }

    /** Runs [block] with a store over [paths] and closes it after, so the next store can open the same file. */
    private suspend fun <T> withStore(block: suspend (SettingsRepository) -> T): T {
        val job = Job()
        try {
            return block(SettingsRepository.create(paths, CoroutineScope(Dispatchers.IO + job)))
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun sharedStylePreferencesAndUpgradeNotices() = runTest {
        val file = File("../third_party/zirmeto-ux/vectors/transcription-parity/cohere-policy-vectors.json")
        val cases = JSONObject(file.readText()).getJSONArray("styleCases")
        for (index in 0 until cases.length()) {
            paths = AppPaths(root = folder.newFolder(), cache = folder.newFolder())
            val case = cases.getJSONObject(index)
            val events = case.getJSONArray("events")
            val expected = case.getJSONObject("expected")
            withStore { store ->
                if (events.getString(0) == "upgrade") store.setSpeechModel(SpeechModel.COHERE_NANO)
                TranscriptStyle.parse(case.opt("preference") as? String)?.let { store.chooseStyle(it) }
                store.initializeStyleNotice()
                assertEquals(expected.getBoolean("showUpgrade"), store.styleNotice.first())
                store.dismissStyleNotice()
                store.setSpeechModel(SpeechModel.COHERE_NANO)
                if (events.getString(0) == "live") {
                    store.freezeRecordingStyle("phone")
                    store.chooseStyle(TranscriptStyle.CLEAN)
                }
            }
            withStore { store ->
                store.initializeStyleNotice()
                assertFalse(store.styleNotice.first())
                val saved = expected.getJSONObject("writingDown").getString("transcriptStyle")
                assertEquals(saved, store.jobStyle("phone").wire)
            }
        }
    }

    @Test fun recordingAndExplicitChoiceSurviveRecreationIndependently() = runTest {
        withStore {
            it.setSpeechModel(SpeechModel.COHERE_NANO)
            it.initializeStyleNotice()
            assertTrue(it.styleNotice.first())
            it.dismissStyleNotice()
            assertEquals(TranscriptStyle.CLEAN, it.jobStyle(null))
            it.chooseStyle(TranscriptStyle.VERBATIM)
            it.freezeRecordingStyle("phone")
            it.chooseStyle(TranscriptStyle.CLEAN)
            it.setSpeechModel(SpeechModel.INCLUDED)
        }
        withStore {
            it.setSpeechModel(SpeechModel.COHERE_NANO)
            it.initializeStyleNotice()
            assertFalse(it.styleNotice.first())
            assertEquals(TranscriptStyle.VERBATIM, it.jobStyle("phone"))
            assertEquals(TranscriptStyle.CLEAN, it.jobStyle(null))
            assertEquals(SpeechModel.COHERE_NANO, it.speechModel.first())
        }
    }

    @Test fun speakerSwitchesSurviveReopenAndDoNotGrantDownloadConsent() = runTest {
        withStore { store ->
            assertEquals(SpeakerChoices(), store.speakerChoices.first())
            store.setSpeakerChoice(ModelPart.SPEAKERS, false)
            store.setSpeakerChoice(ModelPart.VOICES, false)
        }
        withStore { store ->
            assertEquals(SpeakerChoices(false, false), store.speakerChoices.first())
            store.setSpeakerChoice(ModelPart.SPEAKERS, true)
            assertEquals(SpeakerChoices(true, false), store.speakerChoices.first())
            assertTrue(store.consentedParts.first().isEmpty())
        }
    }

    @Test fun voicesQuestionAnswerBecomesTheRememberDefaultAndSurvivesReopen() = runTest {
        withStore { store ->
            assertFalse(store.voicesQuestionAsked.first())
            assertTrue(store.speakerChoices.first().remember)
            // Closing the sheet without an answer: asked once, the default stays on.
            store.answerVoicesQuestion(null)
            assertTrue(store.voicesQuestionAsked.first())
            assertTrue(store.speakerChoices.first().remember)
            store.answerVoicesQuestion(false)
        }
        withStore { store ->
            assertTrue(store.voicesQuestionAsked.first())
            assertEquals(SpeakerChoices(remember = false), store.speakerChoices.first())
            store.setRememberVoices(true)
            assertTrue(store.speakerChoices.first().remember)
        }
    }

    @Test fun rememberChoiceInSettingsAnswersTheVoicesQuestion() = runTest {
        withStore { store ->
            store.setRememberVoices(false)
            assertTrue(store.voicesQuestionAsked.first())
            assertFalse(store.speakerChoices.first().remember)
        }
    }

    @Test fun autoNameAndTranscribeRightAwayAreOnByDefaultAndRespectOptOut() = runTest {
        withStore { store ->
            assertTrue(store.speakerChoices.first().autoName)
            assertTrue(store.transcribeRightAway.first())
            store.setAutoNameVoices(false)
            store.setTranscribeRightAway(false)
        }
        withStore { store ->
            assertFalse(store.speakerChoices.first().autoName)
            assertFalse(store.transcribeRightAway.first())
            assertEquals(TranscriptionMode.RECORD_ONLY, store.transcriptionMode.first())
        }
    }

    @Test fun transcriptionModeDefaultsToTranscribeWhileRecordingRoundTripsAndFallsBackOnInvalidTokens() = runTest {
        withStore { store ->
            assertEquals(
                TranscriptionMode.ParseResult(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING, fellBackToDefault = true),
                store.transcriptionModeResolution.first(),
            )
            assertEquals(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING, store.transcriptionMode.first())
            assertTrue(store.transcribeRightAway.first())
            store.setTranscriptionMode(TranscriptionMode.RECORD_ONLY)
            assertEquals(
                TranscriptionMode.ParseResult(TranscriptionMode.RECORD_ONLY, fellBackToDefault = false),
                store.transcriptionModeResolution.first(),
            )
            assertFalse(store.transcribeRightAway.first())
            store.setTranscribeRightAway(true)
            assertEquals(
                TranscriptionMode.ParseResult(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING, fellBackToDefault = true),
                store.transcriptionModeResolution.first(),
            )
            assertTrue(store.transcribeRightAway.first())
            store.setTranscriptionMode(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING)
            assertEquals(
                TranscriptionMode.ParseResult(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING, fellBackToDefault = false),
                store.transcriptionModeResolution.first(),
            )
            store.setTranscriptionMode(TranscriptionMode.AFTER_STOP)
            assertEquals(
                TranscriptionMode.ParseResult(TranscriptionMode.AFTER_STOP, fellBackToDefault = false),
                store.transcriptionModeResolution.first(),
            )
            assertTrue(store.transcribeRightAway.first())
            store.setTranscribeRightAway(true)
            assertEquals(TranscriptionMode.AFTER_STOP, store.transcriptionMode.first())
        }
        withStore { store ->
            assertEquals(TranscriptionMode.AFTER_STOP, store.transcriptionMode.first())
        }
        // Invalid stored value deterministically resolves to TRANSCRIBE_WHILE_RECORDING (D111 default).
        val job = Job()
        try {
            val raw = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + job),
                produceFile = { paths.settings },
            )
            raw.edit { it[SettingsRepository.Keys.TRANSCRIPTION_MODE] = "livePreview" }
        } finally {
            job.cancelAndJoin()
        }
        withStore { store ->
            assertEquals(
                TranscriptionMode.ParseResult(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING, fellBackToDefault = true),
                store.transcriptionModeResolution.first(),
            )
            assertEquals(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING, store.transcriptionMode.first())
            assertTrue(store.transcribeRightAway.first())
        }
    }

    @Test fun singlePartConsentSurvivesReopenWithoutAuthorizingAnyOtherPart() = runTest {
        withStore { store -> store.recordConsent(100, setOf(ModelPart.VOICES)) }
        withStore { store ->
            assertEquals(setOf(ModelPart.VOICES), store.consentedParts.first())
            assertNull(store.consentAt.first())
            assertNull(store.speechConsentAt.first())
            store.recordConsent(200, setOf(ModelPart.SPEAKERS))
        }
        withStore { store ->
            assertEquals(setOf(ModelPart.SPEAKERS, ModelPart.VOICES), store.consentedParts.first())
            assertEquals(200L, store.consentAt.first())
            assertNull(store.speechConsentAt.first())
        }
    }

    @Test fun legacyConsentAuthorizesBothOptionalPartsButNeverSpeech() = runTest {
        val job = Job()
        try {
            val legacy = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + job),
                produceFile = { paths.settings },
            )
            legacy.edit { it[SettingsRepository.Keys.CONSENT_AT] = 100L }
        } finally {
            job.cancelAndJoin()
        }
        withStore { store ->
            assertEquals(setOf(ModelPart.SPEAKERS, ModelPart.VOICES), store.consentedParts.first())
            assertEquals(100L, store.consentAt.first())
            assertNull(store.speechConsentAt.first())
        }
    }

    @Test fun speechChoiceSurvivesReopenAndOptionalConsentDoesNotAuthorizeParakeet() = runTest {
        withStore { store ->
            assertNull(store.speechModel.first())
            store.setSpeechModel(SpeechModel.PARAKEET)
            store.recordConsent(100, includeSpeech = false)
        }
        withStore { store ->
            assertEquals(SpeechModel.PARAKEET, store.speechModel.first())
            assertEquals(100L, store.consentAt.first())
            assertNull(store.speechConsentAt.first())
            store.setSpeechModel(SpeechModel.INCLUDED)
            store.recordConsent(200)
        }
        withStore { store ->
            assertEquals(SpeechModel.INCLUDED, store.speechModel.first())
            assertEquals(200L, store.speechConsentAt.first())
        }
    }

    @Test fun verifiedInstallationPromotesOnceAndLaterUserChoiceSurvivesRestart() = runTest {
        withStore { store ->
            assertNull(store.resolveSpeechModel(false))
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true))
            assertTrue(store.parakeetDefaultNotice.first())
            store.dismissParakeetDefaultNotice()
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true))
            assertFalse(store.parakeetDefaultNotice.first())
            store.setSpeechModel(SpeechModel.INCLUDED)
        }
        withStore { store ->
            assertEquals(SpeechModel.INCLUDED, store.resolveSpeechModel(true))
            assertEquals(SpeechModel.INCLUDED, store.resolveSpeechModel(false))
            assertEquals(SpeechModel.INCLUDED, store.resolveSpeechModel(true, cohereReady = true))
            assertFalse(store.parakeetDefaultNotice.first())
        }
    }

    @Test fun verifiedCohereTakesOverAnAutomaticParakeetDefaultWithoutChangingConsent() = runTest {
        withStore { store ->
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true))
            assertTrue(store.parakeetDefaultNotice.first())
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(true, cohereReady = true))
            assertEquals(SpeechModel.COHERE_NANO, store.speechModel.first())
            assertFalse(store.parakeetDefaultNotice.first())
            assertNull(store.speechConsentAt.first())
            assertNull(store.consentAt.first())
        }
        withStore { store ->
            // Restart with Cohere verified first. Availability must be checked afresh.
            assertNull(store.speechModel.first())
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(false, cohereReady = true))
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(true, cohereReady = true))
            assertFalse(store.parakeetDefaultNotice.first())
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true, cohereReady = false))
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(true, cohereReady = true))
            assertNull(store.resolveSpeechModel(false))
        }
        withStore { store -> assertNull(store.speechModel.first()) }
    }

    @Test fun anAutomaticParakeetSelectionDoesNotBecomeAStoredChoiceOnRestart() = runTest {
        withStore { store ->
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true))
        }
        withStore { store ->
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(true, cohereReady = true))
            assertFalse(store.parakeetDefaultNotice.first())
        }
    }

    @Test fun anExistingParakeetPreferenceSurvivesCohereVerificationAndAReinstall() = runTest {
        withStore { store ->
            // The same stored preference can come from an older app's promotion or an explicit selection.
            store.resolveSpeechModel(true)
            store.setSpeechModel(SpeechModel.PARAKEET)
        }
        withStore { store ->
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true, cohereReady = true))
            assertFalse(store.parakeetDefaultNotice.first())
            store.resolveSpeechModel(false, cohereReady = true)
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true, cohereReady = true))
        }
    }

    @Test fun anExplicitWhistleChoiceBeforeEitherDownloadSurvivesVerification() = runTest {
        withStore { store ->
            store.setSpeechModel(SpeechModel.INCLUDED)
            assertEquals(SpeechModel.INCLUDED, store.resolveSpeechModel(true))
            assertEquals(SpeechModel.INCLUDED, store.resolveSpeechModel(true, cohereReady = true))
            assertFalse(store.parakeetDefaultNotice.first())
        }
    }

    @Test fun anExplicitCohereNanoChoiceIsNeverReplacedByTheParakeetPromotion() = runTest {
        withStore { store ->
            store.setSpeechModel(SpeechModel.COHERE_NANO)
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(true))
            assertFalse(store.parakeetDefaultNotice.first())
        }
        withStore { store ->
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(true))
            assertEquals(SpeechModel.COHERE_NANO, store.resolveSpeechModel(false))
        }
    }

    @Test fun parakeetOnlyDevicesNeverAnnounceATransitionFromWhistle() = runTest {
        withStore { store ->
            assertNull(store.resolveSpeechModel(false, includedAvailable = false))
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true, includedAvailable = false))
            assertFalse(store.parakeetDefaultNotice.first())
        }
        withStore { store ->
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true, includedAvailable = false))
            assertFalse(store.parakeetDefaultNotice.first())
            store.resolveSpeechModel(false, includedAvailable = false)
            store.resolveSpeechModel(true, includedAvailable = false)
            assertFalse(store.parakeetDefaultNotice.first())
        }
    }

    @Test fun unavailableWhistleClearsAnAlreadyPendingTransitionNotice() = runTest {
        withStore { store ->
            store.resolveSpeechModel(true)
            assertTrue(store.parakeetDefaultNotice.first())
            store.resolveSpeechModel(true, includedAvailable = false)
            assertFalse(store.parakeetDefaultNotice.first())
        }
    }

    @Test fun unavailableParakeetFallsBackWithoutErasingThePreference() = runTest {
        withStore { store ->
            assertNull(store.resolveSpeechModel(false))
            store.setSpeechModel(SpeechModel.PARAKEET)
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(false))
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true))
            val saved = store.resolveSpeechModel(false)
            assertEquals(SpeechModel.PARAKEET, saved)
            assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(saved, includedAvailable = true))
            assertEquals(SpeechModel.PARAKEET, store.resolveSpeechModel(true))
        }
    }

    /** D-1394: a stored "Cohere selective context" choice from before its retirement is ignored, then cleared. */
    @Test fun retiredCohereFinalProfileIsIgnoredAndClearedWhenExperimentalFeaturesTurnOff() = runTest {
        suspend fun <T> raw(block: suspend (DataStore<Preferences>) -> T): T {
            val job = Job()
            try {
                val store = PreferenceDataStoreFactory.create(
                    scope = CoroutineScope(Dispatchers.IO + job),
                    produceFile = { paths.settings },
                )
                return block(store)
            } finally {
                job.cancelAndJoin()
            }
        }
        raw { store ->
            store.edit {
                it[SettingsRepository.Keys.EXPERIMENTAL_UNLOCKED] = true
                it[SettingsRepository.Keys.RETIRED_COHERE_FINAL_PROFILE] = "cohere-final-v1"
            }
        }
        withStore { store ->
            assertEquals(ExperimentalChoices(unlocked = true, voiceRecorder = false), store.experimentalChoices.first())
            assertEquals(Settings(null, null, null, null, null, 0, false, false, null), store.snapshot())
            store.setExperimentalFeatures(false)
        }
        assertNull(raw { it.data.first()[SettingsRepository.Keys.RETIRED_COHERE_FINAL_PROFILE] })
    }

    @Test fun defaultsBeforeAnyWrite() = runTest {
        val settings = withStore { it.snapshot() }
        assertEquals(Settings(null, null, null, null, null, 0, false, false, null), settings)
    }

    @Test fun parakeetOnlyConsentDoesNotAuthorizeOptionalDownloads() = runTest {
        withStore { store ->
            store.recordConsent(100, includeOptional = false)
            assertEquals(100L, store.speechConsentAt.first())
            assertNull(store.consentAt.first())
        }
        withStore { store ->
            assertEquals(100L, store.speechConsentAt.first())
            assertNull(store.consentAt.first())
            store.recordConsent(200, includeSpeech = false)
            assertEquals(100L, store.speechConsentAt.first())
            assertEquals(200L, store.consentAt.first())
        }
    }

    @Test fun firstWhistleCompletionAndSuggestionDismissalSurviveReopen() = runTest {
        withStore { store ->
            assertNull(store.firstWhistleNote.first())
            assertFalse(store.parakeetSuggestionDismissed.first())
            store.recordWhistleCompleted("first")
            store.recordWhistleCompleted("second")
            store.dismissParakeetSuggestion()
        }
        withStore { store ->
            assertEquals("first", store.firstWhistleNote.first())
            assertTrue(store.parakeetSuggestionDismissed.first())
        }
    }

    @Test fun everyKeyRoundTripsThroughTheFile() = runTest {
        withStore { store ->
            store.recordConsent(1_000)
            store.recordDeclined(900)
            store.recordFinalization(8_000)
            store.setQueueHold(QueueHold.SYSTEM)
            store.setLastRecordingFormat("m4a")
            store.acknowledgeRecovered(5_000)
            store.acknowledgeOpusNative()
            store.markNotificationsAsked()
            store.recordPurge(7_000)
        }
        assertTrue(paths.settings.isFile)

        // A new process reads the same values.
        withStore { store ->
            assertEquals(
                Settings(1_000, 900, 8_000, QueueHold.SYSTEM, "m4a", 5_000, true, true, 7_000),
                store.snapshot(),
            )
            assertEquals(1_000L, store.consentAt.first())
            assertEquals(QueueHold.SYSTEM, store.queueHold.first())
            assertTrue(store.opusNativeAck.first())
        }
    }

    @Test fun keysKeepTheirStoredNames() = runTest {
        withStore { store ->
            store.recordConsent(1)
            store.setQueueHold(QueueHold.USER)
        }
        val text = String(paths.settings.readBytes(), Charsets.ISO_8859_1)
        assertTrue(text.contains("models.speakersConsentAt"))
        assertTrue(text.contains("models.voicesConsentAt"))
        assertEquals("models.consentAt", SettingsRepository.Keys.CONSENT_AT.name)
        assertTrue(text.contains("queue.hold"))
        assertTrue(text.contains("USER"))
    }

    @Test fun finalizationIsARunningEstimate() = runTest {
        withStore { store ->
            assertEquals(8_000L, store.recordFinalization(8_000))
            assertEquals((8_000L * 3 + 4_000) / 4, store.recordFinalization(4_000))
            assertEquals(7_000L, store.finalizationMs.first())
        }
    }

    @Test fun perModelProcessingSpeedPersistsAndUpdatesWithEma() = runTest {
        assertEquals("processing.speed.parakeet", SettingsRepository.Keys.processingSpeed("parakeet").name)
        withStore { store ->
            assertNull(store.processingSpeed("parakeet").first())
            assertEquals(4.0, store.recordProcessingSpeed("parakeet", audioMs = 120_000, elapsedMs = 30_000)!!, 0.0)
            assertEquals(5.0, store.recordProcessingSpeed("parakeet", audioMs = 120_000, elapsedMs = 15_000)!!, 0.0)
            assertEquals(2.0, store.recordProcessingSpeed("cohere-nano", audioMs = 60_000, elapsedMs = 30_000)!!, 0.0)
            // Out-of-range or non-positive measurements leave the stored EMA untouched.
            assertEquals(5.0, store.recordProcessingSpeed("parakeet", audioMs = 0, elapsedMs = 10_000)!!, 0.0)
            assertEquals(5.0, store.recordProcessingSpeed("parakeet", audioMs = 10_000_000, elapsedMs = 100)!!, 0.0)
            assertNull(store.recordProcessingSpeed(" ", audioMs = 60_000, elapsedMs = 30_000))
        }
        withStore { store ->
            assertEquals(5.0, store.processingSpeed("parakeet").first()!!, 0.0)
            assertEquals(2.0, store.processingSpeed("cohere-nano").first()!!, 0.0)
            assertNull(store.processingSpeed("included").first())
        }
    }

    @Test fun holdsClearAndRecoveredAckNeverGoesBack() = runTest {
        withStore { store ->
            store.setQueueHold(QueueHold.USER)
            store.setQueueHold(null)
            assertNull(store.queueHold.first())

            store.acknowledgeRecovered(5_000)
            store.acknowledgeRecovered(3_000)
            assertEquals(5_000L, store.recoveredAck.first())
            assertFalse(store.notificationsAsked.first())
        }
    }

    @Test fun aCorruptFileReadsAsDefaults() = runTest {
        paths.settings.writeBytes(ByteArray(64) { 0x7f })
        withStore { store ->
            assertNull(store.consentAt.first())
            store.recordConsent(42)
            assertEquals(42L, store.consentAt.first())
        }
    }

    @Test fun experimentalFeaturesStartLockedAndTheRecorderNeedsTheUnlock() = runTest {
        withStore { store ->
            assertEquals(ExperimentalChoices(), store.experimentalChoices.first())
            store.setVoiceRecorderEnabled(true)
            assertFalse("Locked features cannot be turned on", store.voiceRecorderEnabled.first())
            store.unlockExperimental()
            assertEquals(ExperimentalChoices(unlocked = true, voiceRecorder = false), store.experimentalChoices.first())
            store.setVoiceRecorderEnabled(true)
        }
        withStore { store ->
            assertEquals(ExperimentalChoices(unlocked = true, voiceRecorder = true), store.experimentalChoices.first())
            assertTrue(store.voiceRecorderEnabled.first())
        }
    }

    @Test fun turningExperimentalFeaturesOffTurnsTheRecorderOffAndAReUnlockKeepsItOff() = runTest {
        withStore { store ->
            store.unlockExperimental()
            store.setVoiceRecorderEnabled(true)
            store.setExperimentalFeatures(false)
            assertEquals(ExperimentalChoices(), store.experimentalChoices.first())
            store.setExperimentalFeatures(true)
            assertEquals(ExperimentalChoices(unlocked = true, voiceRecorder = false), store.experimentalChoices.first())
        }
    }

    @Test fun aBoundRecorderSeedsExperimentalFeaturesOnceAcrossUpgrade() = runTest {
        withStore { store ->
            assertTrue(store.migrateExperimental { true })
            assertEquals(ExperimentalChoices(unlocked = true, voiceRecorder = true), store.experimentalChoices.first())
            store.setExperimentalFeatures(false)
        }
        withStore { store ->
            var asked = false
            val seeded = store.migrateExperimental {
                asked = true
                true
            }
            assertFalse(seeded)
            assertFalse("The migration runs once per install", asked)
            assertEquals(ExperimentalChoices(), store.experimentalChoices.first())
        }
    }

    @Test fun aFreshInstallWithoutARecorderStaysLocked() = runTest {
        withStore { store ->
            assertFalse(store.migrateExperimental { false })
            assertEquals(ExperimentalChoices(), store.experimentalChoices.first())
            assertFalse(store.migrateExperimental { true })
            assertEquals(ExperimentalChoices(), store.experimentalChoices.first())
        }
    }

    @Test fun legacyPerPartVoicesConsentKeepsAutoNameOffAcrossSpeechOnlyCohereDownload() = runTest {
        val job = Job()
        try {
            val legacy = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(Dispatchers.IO + job),
                produceFile = { paths.settings },
            )
            legacy.edit { it[SettingsRepository.Keys.VOICES_CONSENT_AT] = 100L }
        } finally {
            job.cancelAndJoin()
        }
        withStore { store ->
            assertFalse(store.speakerChoices.first().autoName)
            store.recordConsent(200L, setOf(ModelPart.COHERE))
            assertFalse(store.speakerChoices.first().autoName)
        }
        withStore { store ->
            assertFalse(store.speakerChoices.first().autoName)
        }
    }

    @Test fun freshInstallDefaultsAutoNameOnAcrossSpeechOnlyCohereDownload() = runTest {
        withStore { store ->
            assertTrue(store.speakerChoices.first().autoName)
            store.recordConsent(200L, setOf(ModelPart.COHERE))
            assertTrue(store.speakerChoices.first().autoName)
        }
        withStore { store ->
            assertTrue(store.speakerChoices.first().autoName)
        }
    }
}
