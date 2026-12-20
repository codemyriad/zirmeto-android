package io.codemyriad.zirmeto.settings

import androidx.core.os.LocaleListCompat
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.backup.BackupChoices
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.models.ModelStatus.Missing
import io.codemyriad.zirmeto.data.settings.ExperimentalChoices
import io.codemyriad.zirmeto.data.settings.SpeakerChoices
import io.codemyriad.zirmeto.models.SpeechChoice
import io.codemyriad.zirmeto.nav.LicensesKey
import io.codemyriad.zirmeto.nav.ModelDownloadKey
import io.codemyriad.zirmeto.nav.SavedVoicesKey
import io.codemyriad.zirmeto.nav.TrashKey
import io.codemyriad.zirmeto.notices.NoticeFacts
import io.codemyriad.zirmeto.processing.CohereNanoStatus
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.settings.LanguageChoice
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import io.codemyriad.zirmeto.ui.settings.SettingsEvent
import io.codemyriad.zirmeto.ui.settings.SettingsUiState
import io.codemyriad.zirmeto.ui.settings.SpeechModelUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** The Settings ViewModel over fake ports (features.md section 11). */
@Suppress("LargeClass") // Covers all SettingsViewModel flows (D103, D117, D-1341).
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val ports = FakeSettingsPorts()
    private val effects = mutableListOf<SettingsEffect>()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.viewModel(): SettingsViewModel {
        val viewModel = SettingsViewModel(ports)
        backgroundScope.launch { viewModel.state.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.effects.collect { effects += it } }
        advanceUntilIdle()
        return viewModel
    }

    private fun SettingsViewModel.now(): SettingsUiState = state.value

    @get:org.junit.Rule val folder = org.junit.rules.TemporaryFolder()

    /** A downloaded [part] with one file on disk, as the fake's [FakeSettingsPorts.removeModel] deletes it. */
    private fun downloaded(part: ModelPart): java.io.File {
        val file = java.io.File(folder.newFolder(part.name), "model.onnx").apply { writeText("weights") }
        ports.modelFiles[part] = file.parentFile!!
        ports.models.value = ports.models.value + (part to ModelStatus.Ready)
        return file
    }

    @Test fun theFirstTapOnRemoveOnlyAsksAndCancelKeepsTheFiles() = runTest(dispatcher) {
        // D117 step 1: "Remove…" opens confirmation 6 and deletes nothing; Cancel closes it, files intact.
        val file = downloaded(ModelPart.SPEAKERS)
        val vm = viewModel()
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEAKERS))
        advanceUntilIdle()
        assertEquals(ModelPartUi.SPEAKERS, vm.now().removeConfirm?.part)
        assertTrue(file.isFile)
        assertTrue(ports.removed.isEmpty())

        vm.onEvent(SettingsEvent.DismissRemoveModel)
        advanceUntilIdle()
        assertEquals(null, vm.now().removeConfirm)
        assertTrue(file.isFile)
        assertTrue(ports.removed.isEmpty())
        assertEquals(ModelStatusUi.Ready, vm.now().models.single { it.part == ModelPartUi.SPEAKERS }.status)
    }

    @Test fun onlyTheConfirmedSecondStepDeletesTheModelFiles() = runTest(dispatcher) {
        val speakers = downloaded(ModelPart.SPEAKERS)
        val voices = downloaded(ModelPart.VOICES)
        val vm = viewModel()
        vm.onEvent(SettingsEvent.ConfirmRemoveModel) // No confirmation is open: nothing happens.
        advanceUntilIdle()
        assertTrue(ports.removed.isEmpty())

        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.VOICES))
        advanceUntilIdle()
        vm.onEvent(SettingsEvent.ConfirmRemoveModel)
        advanceUntilIdle()
        assertEquals(listOf(ModelPart.VOICES), ports.removed)
        assertFalse(voices.exists())
        assertTrue(speakers.isFile)
        assertEquals(null, vm.now().removeConfirm)
        assertEquals(ModelStatusUi.NotDownloaded, vm.now().models.single { it.part == ModelPartUi.VOICES }.status)
        assertFalse(vm.now().speechRemovedFallback)
    }

    @Test fun aModelThatIsNotDownloadedHasNothingToRemove() = runTest(dispatcher) {
        ports.models.value = mapOf(
            ModelPart.SPEAKERS to Missing(false),
            ModelPart.VOICES to ModelStatus.Downloading(5, 1, 20),
        )
        val vm = viewModel()
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEAKERS))
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.VOICES))
        advanceUntilIdle()
        assertEquals(null, vm.now().removeConfirm)
    }

    @Test fun removingTheSpeechModelInUseFallsBackToWhistleWithItsLine() = runTest(dispatcher) {
        ports.speech.value = SpeechChoice(SpeechModel.PARAKEET, includedAvailable = true)
        val file = downloaded(ModelPart.SPEECH)
        val vm = viewModel()
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEECH))
        advanceUntilIdle()
        assertTrue(file.isFile)
        assertFalse(vm.now().speechRemovedFallback)

        vm.onEvent(SettingsEvent.ConfirmRemoveModel)
        advanceUntilIdle()
        assertFalse(file.exists())
        assertEquals(SpeechModelUi.INCLUDED, vm.now().speechModel)
        assertTrue(vm.now().speechRemovedFallback)

        // Downloaded again: the line goes.
        ports.models.value = ports.models.value + (ModelPart.SPEECH to ModelStatus.Ready)
        advanceUntilIdle()
        assertFalse(vm.now().speechRemovedFallback)
    }

    @Test fun removingTheSpeechModelInUseWithoutWhistleNeverClaimsWhistle() = runTest(dispatcher) {
        // D117 / D75.2 (x86_64): no Whistle fallback and no removedFallback line; the model offers its download.
        ports.speech.value = SpeechChoice(SpeechModel.PARAKEET, includedAvailable = false)
        val file = downloaded(ModelPart.SPEECH)
        val vm = viewModel()
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEECH))
        advanceUntilIdle()
        vm.onEvent(SettingsEvent.ConfirmRemoveModel)
        advanceUntilIdle()
        assertFalse(file.exists())
        assertEquals(SpeechModelUi.COHERE_NANO, vm.now().speechModel)
        assertFalse(vm.now().speechRemovedFallback)
        assertEquals(ModelStatusUi.NotDownloaded, vm.now().models.single { it.part == ModelPartUi.SPEECH }.status)
    }

    @Test fun noModelIsOfferedForRemovalWhileATranscriptionReadsTheModels() = runTest(dispatcher) {
        // D117 review: a running job holds the models, so "Remove…" is not offered and an open dialog closes.
        val file = downloaded(ModelPart.SPEAKERS)
        val vm = viewModel()
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEAKERS))
        advanceUntilIdle()
        assertEquals(ModelPartUi.SPEAKERS, vm.now().removeConfirm?.part)

        ports.modelsInUse.value = true
        advanceUntilIdle()
        assertTrue(vm.now().modelsInUse)
        assertEquals(null, vm.now().removeConfirm)
        vm.onEvent(SettingsEvent.ConfirmRemoveModel)
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEAKERS))
        advanceUntilIdle()
        assertEquals(null, vm.now().removeConfirm)
        assertTrue(ports.removed.isEmpty())
        assertTrue(file.exists())

        ports.modelsInUse.value = false
        advanceUntilIdle()
        vm.onEvent(SettingsEvent.RemoveModel(ModelPartUi.SPEAKERS))
        advanceUntilIdle()
        assertEquals(ModelPartUi.SPEAKERS, vm.now().removeConfirm?.part)
    }

    @Test fun speakerChoicesPersistBeforeOpeningOnlyTheMissingPart() = runTest(dispatcher) {
        ports.models.value = mapOf(ModelPart.SPEAKERS to Missing(false), ModelPart.VOICES to ModelStatus.Ready)
        val vm = viewModel()
        vm.onEvent(SettingsEvent.SpeakerChoice(ModelPartUi.SPEAKERS, false))
        advanceUntilIdle()
        assertEquals(false, vm.now().tellSpeakersApart)
        assertTrue(effects.isEmpty())
        vm.onEvent(SettingsEvent.SpeakerChoice(ModelPartUi.SPEAKERS, true))
        advanceUntilIdle()
        assertEquals(listOf(SettingsEffect.Open(ModelDownloadKey(part = ModelPart.SPEAKERS))), effects)
        effects.clear()
        vm.onEvent(SettingsEvent.SpeakerChoice(ModelPartUi.VOICES, true))
        advanceUntilIdle()
        assertTrue(effects.isEmpty())
    }

    @Test fun helpAndReportAProblemOpenTheirZirmetoPagesInTheBrowser() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onEvent(SettingsEvent.OpenHelp)
        vm.onEvent(SettingsEvent.OpenReportProblem)
        advanceUntilIdle()
        assertEquals(
            listOf(
                SettingsEffect.OpenUrl("https://zirmeto.talk/help"),
                SettingsEffect.OpenUrl("https://zirmeto.talk/report"),
            ),
            effects,
        )
    }

    @Test fun failedSpeakerWriteKeepsTheStoredAnswerAndDoesNotDownload() = runTest(dispatcher) {
        ports.speakerFailure = true
        val vm = viewModel()
        vm.onEvent(SettingsEvent.SpeakerChoice(ModelPartUi.SPEAKERS, false))
        advanceUntilIdle()
        assertTrue(vm.now().tellSpeakersApart)
        assertTrue(vm.now().speakerError)
        assertTrue(effects.isEmpty())
    }

    @Test fun libraryTotalsPreserveShortAndLongDurations() = runTest(dispatcher) {
        val vm = viewModel()
        ports.meetingCount.value = 38
        ports.duration.value = 41L * 3_600_000 + 3_599_999
        advanceUntilIdle()
        assertEquals(38, vm.now().meetings)
        assertEquals(41L * 3_600_000 + 3_599_999, vm.now().audioDurationMs)
        ports.meetingCount.value = 0
        ports.duration.value = 40L * 60_000
        advanceUntilIdle()
        assertEquals(0, vm.now().meetings)
        assertEquals(40L * 60_000, vm.now().audioDurationMs)
    }

    @Test fun settingsStillUpdateWhileAudioDurationHasNotEmitted() = runTest(dispatcher) {
        ports.durationPending = true
        ports.speakers.value = SpeakerChoices(tellApart = false, recognise = false)
        ports.backup.value = BackupChoices(cloud = false)
        ports.models.value = mapOf(ModelPart.SPEECH to ModelStatus.Ready)
        val vm = viewModel()
        assertEquals(false, vm.now().tellSpeakersApart)
        assertEquals(false, vm.now().recogniseVoices)
        assertEquals(false, vm.now().backup?.cloudOn)
        assertEquals(false, vm.now().speechChecking)
        assertEquals(0L, vm.now().audioDurationMs)
        ports.speakers.value = SpeakerChoices()
        ports.meetingCount.value = 3
        advanceUntilIdle()
        assertTrue(vm.now().tellSpeakersApart)
        assertEquals(3, vm.now().meetings)
    }

    @Test fun optionalRowsStayActionableWhileParakeetStillNeedsConsent() = runTest(dispatcher) {
        ports.models.value = mapOf(
            ModelPart.SPEECH to Missing(false),
            ModelPart.SPEAKERS to Missing(true),
            ModelPart.VOICES to Missing(true),
        )
        val viewModel = viewModel()
        assertTrue(viewModel.now().models.all { it.status == ModelStatusUi.NotDownloaded })
        viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.SPEAKERS))
        advanceUntilIdle()
        assertEquals(listOf(SettingsEffect.Open(ModelDownloadKey(part = ModelPart.SPEAKERS))), effects)
    }

    @Test fun offlineOptionalFailuresRemainRetryableUnderEitherSpeechChoice() = runTest(dispatcher) {
        ports.models.value = mapOf(
            ModelPart.SPEECH to ModelStatus.Ready,
            ModelPart.SPEAKERS to ModelStatus.Failed(Failure.DOWNLOAD, "NO_CONNECTION"),
            ModelPart.VOICES to ModelStatus.Failed(Failure.DOWNLOAD, "NO_CONNECTION"),
        )
        val viewModel = viewModel()
        for (model in SpeechModel.entries) {
            ports.speech.value = SpeechChoice(model, true)
            advanceUntilIdle()
            assertEquals(
                listOf(ModelStatusUi.Ready, ModelStatusUi.Failed, ModelStatusUi.Failed),
                viewModel.now().models.map { it.status },
            )
            effects.clear()
            viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.SPEAKERS))
            viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.VOICES))
            advanceUntilIdle()
            assertEquals(
                listOf(ModelPart.SPEAKERS, ModelPart.VOICES).map { SettingsEffect.Open(ModelDownloadKey(part = it)) },
                effects,
            )
        }
    }

    @Test fun selectedModelPartSurvivesNavigationStateSerialization() {
        for (part in ModelPart.entries) {
            val key = ModelDownloadKey(part = part)
            val encoded = Json.encodeToString(ModelDownloadKey.serializer(), key)
            assertEquals(key, Json.decodeFromString<ModelDownloadKey>(encoded))
        }
    }

    @Test fun progressAndCompletionStayWithTheirPartWhenInputOrderChanges() = runTest(dispatcher) {
        val viewModel = viewModel()
        for (active in ModelPart.entries) {
            for (status in listOf(
                ModelStatus.Downloading(37, 37, 100),
                ModelStatus.Verifying(100),
                ModelStatus.Ready,
                ModelStatus.Failed(Failure.DOWNLOAD, "NO_CONNECTION"),
            )) {
                ports.models.value = ModelPart.entries.reversed().associateWith {
                    if (it == active) status else Missing(false)
                }
                advanceUntilIdle()
                assertEquals(ModelPartUi.entries.toList(), viewModel.now().models.map { it.part })
                for (row in viewModel.now().models) {
                    val expected = if (row.part.name == active.name) {
                        SettingsViewModel.status(status)
                    } else {
                        ModelStatusUi.NotDownloaded
                    }
                    assertEquals(expected, row.status)
                }
            }
        }
    }

    @Test fun optionalRowsIgnoreTapsWhileReadyDownloadingOrChecking() = runTest(dispatcher) {
        val viewModel = viewModel()
        for (status in listOf(
            ModelStatus.Ready,
            ModelStatus.Downloading(37, 37, 100),
            ModelStatus.Verifying(100),
        )) {
            ports.models.value = mapOf(
                ModelPart.SPEECH to ModelStatus.Ready,
                ModelPart.SPEAKERS to status,
                ModelPart.VOICES to status,
            )
            advanceUntilIdle()
            viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.SPEAKERS))
            viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.VOICES))
            advanceUntilIdle()
            assertTrue(effects.isEmpty())
        }
    }

    @Test fun pendingRowsCanRestartTheirOwnDownloadsAfterCancelOrProcessDeath() = runTest(dispatcher) {
        ports.models.value = ModelPart.entries.associateWith { Missing(true) }
        val viewModel = viewModel()
        viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.SPEAKERS))
        viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.VOICES))
        advanceUntilIdle()
        assertEquals(
            listOf(ModelPart.SPEAKERS, ModelPart.VOICES).map { SettingsEffect.Open(ModelDownloadKey(part = it)) },
            effects,
        )
    }

    @Test fun parakeetCannotOpenConsentDuringLoadingDownloadingOrVerification() = runTest(dispatcher) {
        val viewModel = viewModel()
        for (status in listOf(ModelStatus.Downloading(10, 1, 10), ModelStatus.Verifying(10))) {
            ports.models.value = mapOf(ModelPart.SPEECH to status)
            advanceUntilIdle()
            viewModel.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.PARAKEET))
            advanceUntilIdle()
            assertTrue(effects.isEmpty())
        }
        val loading = SettingsViewModel(ports)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { loading.effects.collect { effects += it } }
        loading.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.PARAKEET))
        advanceUntilIdle()
        assertTrue(effects.isEmpty())
    }

    @Test fun recommendationOpensOnlyParakeetConsentAndDismissesWithoutChangingTheModel() = runTest(dispatcher) {
        ports.speech.value = SpeechChoice(SpeechModel.INCLUDED, true)
        ports.notices.value = NoticeFacts(
            parakeet = io.codemyriad.zirmeto.models.ParakeetRecommendationState(true, 123L),
        )
        val viewModel = viewModel()
        assertEquals(123L, requireNotNull(viewModel.now().parakeetSuggestion).args.bytes)
        viewModel.onEvent(SettingsEvent.DownloadParakeet)
        advanceUntilIdle()
        assertEquals(listOf(SettingsEffect.Open(ModelDownloadKey(parakeetOnly = true))), effects)
        effects.clear()
        viewModel.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.PARAKEET))
        advanceUntilIdle()
        assertEquals(listOf(SettingsEffect.Open(ModelDownloadKey(parakeetOnly = true))), effects)
        assertEquals(SpeechModel.INCLUDED, ports.speech.value.selected)
        viewModel.onEvent(SettingsEvent.DismissParakeet)
        advanceUntilIdle()
        assertEquals(null, viewModel.now().parakeetSuggestion)
        assertEquals(SpeechModel.INCLUDED, ports.speech.value.selected)
    }

    @Test fun cohereNanoDownloadsOnItsOwnAndIsChosenOnlyByALaterPress() = runTest(dispatcher) {
        // D-1341: unavailable on this phone, nothing happens; missing, the press opens the offer; installed, it is chosen.
        val viewModel = viewModel()
        advanceUntilIdle()
        assertNull(viewModel.now().cohereNano)
        viewModel.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.COHERE_NANO))
        advanceUntilIdle()
        assertTrue(effects.isEmpty())
        ports.cohereNano.value = CohereNanoStatus.NotDownloaded
        advanceUntilIdle()
        assertEquals(ModelStatusUi.NotDownloaded, viewModel.now().cohereNano)
        assertEquals(297_453_684L, viewModel.now().cohereNanoBytes)
        viewModel.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.COHERE_NANO))
        advanceUntilIdle()
        assertEquals(SettingsEffect.Open(ModelDownloadKey(part = ModelPart.COHERE)), effects.single())
        effects.clear()
        assertTrue(effects.isEmpty())
        ports.cohereNano.value = CohereNanoStatus.Downloading(0)
        advanceUntilIdle()
        assertTrue(effects.isEmpty())
        assertEquals(ModelStatusUi.Downloading(0), viewModel.now().cohereNano)
        assertEquals(SpeechModel.PARAKEET, ports.speech.value.selected)
        // A press while it downloads does nothing.
        viewModel.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.COHERE_NANO))
        advanceUntilIdle()
        assertTrue(effects.isEmpty())
        ports.cohereNano.value = CohereNanoStatus.Ready
        advanceUntilIdle()
        assertEquals(SpeechModel.PARAKEET, ports.speech.value.selected)
        viewModel.onEvent(SettingsEvent.ChooseSpeech(SpeechModelUi.COHERE_NANO))
        advanceUntilIdle()
        assertEquals(SpeechModel.COHERE_NANO, ports.speech.value.selected)
        assertEquals(SpeechModelUi.COHERE_NANO, viewModel.now().speechModel)
        assertTrue(effects.isEmpty())
    }

    @Test fun removingAutomaticCohereReturnsToParakeetUntilCohereIsReadyAgain() = runTest(dispatcher) {
        ports.models.value = mapOf(ModelPart.SPEECH to ModelStatus.Ready)
        ports.speech.value = SpeechChoice(SpeechModel.PARAKEET, includedAvailable = true)
        ports.setCohereReady(true)
        val vm = viewModel()
        advanceUntilIdle()
        assertEquals(SpeechModelUi.COHERE_NANO, vm.now().speechModel)

        vm.onEvent(SettingsEvent.RemoveCohereNano)
        advanceUntilIdle()
        assertNull(ports.savedSpeech)
        assertEquals(SpeechModelUi.PARAKEET, vm.now().speechModel)
        assertFalse(vm.now().cohereRemovedFallback)

        ports.setCohereReady(true)
        advanceUntilIdle()
        assertNull(ports.savedSpeech)
        assertEquals(SpeechModelUi.COHERE_NANO, vm.now().speechModel)
    }

    @Test fun removingSelectedCohereUsesWhistleOnlyWhereAvailable() = runTest(dispatcher) {
        val vm = viewModel()
        for (included in listOf(true, false)) {
            ports.speech.value = SpeechChoice(SpeechModel.COHERE_NANO, included)
            ports.cohereNano.value = CohereNanoStatus.Ready
            ports.chooseSpeech(SpeechModel.COHERE_NANO)
            advanceUntilIdle()
            vm.onEvent(SettingsEvent.RemoveCohereNano)
            advanceUntilIdle()
            assertEquals(ModelStatusUi.NotDownloaded, vm.now().cohereNano)
            assertEquals(if (included) SpeechModelUi.INCLUDED else SpeechModelUi.COHERE_NANO, vm.now().speechModel)
            assertEquals(included, vm.now().cohereRemovedFallback)
            assertEquals(SpeechModel.COHERE_NANO, ports.savedSpeech)
            ports.setCohereReady(true)
            advanceUntilIdle()
            assertEquals(SpeechModelUi.COHERE_NANO, vm.now().speechModel)
            assertFalse(vm.now().cohereRemovedFallback)
        }
    }

    @Test fun includedChoiceNeverOpensDownloadAndUnavailableChoiceIsRefused() = runTest(dispatcher) {
        val viewModel = viewModel()
        val included = SpeechModelUi.INCLUDED
        viewModel.onEvent(SettingsEvent.ChooseSpeech(included))
        advanceUntilIdle()
        assertEquals(SpeechModelUi.PARAKEET, viewModel.now().speechModel)
        ports.speech.value = ports.speech.value.copy(includedAvailable = true)
        advanceUntilIdle()
        viewModel.onEvent(SettingsEvent.ChooseSpeech(included))
        advanceUntilIdle()
        assertEquals(included, viewModel.now().speechModel)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun showsTheModelRowsTheCountsTheVersionAndTheNotificationsBanner() = runTest(dispatcher) {
        ports.models.value = mapOf(
            ModelPart.SPEECH to ModelStatus.Ready,
            ModelPart.SPEAKERS to ModelStatus.Downloading(percent = 46, bytes = 1, total = 2),
            ModelPart.VOICES to Missing(consented = true),
        )
        ports.voices.value = 4
        ports.trash.value = 2
        ports.notices.value = NoticeFacts(notificationsOff = true)
        val state = viewModel().now()
        assertEquals(1, ports.refreshed)
        assertEquals(listOf(ModelPartUi.SPEECH, ModelPartUi.SPEAKERS, ModelPartUi.VOICES), state.models.map { it.part })
        assertEquals(
            listOf(ModelStatusUi.Ready, ModelStatusUi.Downloading(46), ModelStatusUi.Pending),
            state.models.map { it.status },
        )
        // Each row shows its part's full download.
        assertEquals(
            ModelPlan.forSpeech(SpeechModel.PARAKEET) { false }.missing.map { it.downloadBytes },
            state.models.map { it.bytes },
        )
        assertEquals(4, state.voices)
        assertEquals(2, state.trash)
        assertEquals("9.9.9", state.version)
        assertTrue(state.notificationsOff)
    }

    @Test
    fun mapsEveryModelStatus() {
        assertEquals(ModelStatusUi.NotDownloaded, SettingsViewModel.status(Missing(consented = false)))
        assertEquals(ModelStatusUi.Pending, SettingsViewModel.status(Missing(consented = true)))
        assertEquals(ModelStatusUi.Checking, SettingsViewModel.status(ModelStatus.Verifying(80)))
        assertEquals(ModelStatusUi.Failed, SettingsViewModel.status(ModelStatus.Failed(Failure.VERIFY, null)))
        assertEquals(ModelStatusUi.Ready, SettingsViewModel.status(ModelStatus.Ready))
    }

    @Test
    fun onlyANotDownloadedOrAFailedRowOpensModelDownload() = runTest(dispatcher) {
        ports.models.value = mapOf(
            ModelPart.SPEECH to Missing(consented = false),
            ModelPart.SPEAKERS to ModelStatus.Failed(Failure.DOWNLOAD, "INTERRUPTED"),
            ModelPart.VOICES to ModelStatus.Ready,
        )
        val viewModel = viewModel()
        viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.VOICES))
        viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.SPEECH))
        // A download that Android stopped (or that failed) starts again from Model download.
        viewModel.onEvent(SettingsEvent.OpenModel(ModelPartUi.SPEAKERS))
        advanceUntilIdle()
        assertEquals(
            listOf(ModelPart.SPEECH, ModelPart.SPEAKERS).map { SettingsEffect.Open(ModelDownloadKey(part = it)) },
            effects,
        )
    }

    @Test
    fun theLanguageGoesToAppCompatAndPhoneIsTheEmptyList() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertEquals(LanguageChoice.PHONE, viewModel.now().language)
        viewModel.onEvent(SettingsEvent.Language(LanguageChoice.ITALIAN))
        advanceUntilIdle()
        assertEquals(LanguageChoice.ITALIAN, viewModel.now().language)
        viewModel.onEvent(SettingsEvent.Language(LanguageChoice.ITALIAN))
        viewModel.onEvent(SettingsEvent.Language(LanguageChoice.PHONE))
        advanceUntilIdle()
        assertEquals(listOf(LanguageChoice.ITALIAN, LanguageChoice.PHONE), ports.languages)

        assertTrue(GraphSettingsPorts.localesOf(LanguageChoice.PHONE).isEmpty)
        assertEquals(LanguageChoice.PHONE, GraphSettingsPorts.languageOf(LocaleListCompat.getEmptyLocaleList()))
    }

    /** Each of the six app languages (D50, D50.1) is a choice of its own, set and read back by its tag. */
    @Test
    fun everyAppLanguageIsAChoiceWithItsTag() {
        val tags = mapOf(
            LanguageChoice.ENGLISH to "en",
            LanguageChoice.ITALIAN to "it",
            LanguageChoice.FRENCH to "fr",
            LanguageChoice.SPANISH to "es",
            LanguageChoice.PORTUGUESE_BRAZIL to "pt-BR",
            LanguageChoice.PORTUGUESE_PORTUGAL to "pt-PT",
        )
        assertEquals(LanguageChoice.offered - LanguageChoice.PHONE, tags.keys.toList())
        for ((choice, tag) in tags) {
            assertEquals(tag, GraphSettingsPorts.localesOf(choice).toLanguageTags())
            assertEquals(tag, choice, GraphSettingsPorts.languageOf(GraphSettingsPorts.localesOf(choice)))
        }
    }

    /** A regional variant gives its language; Portuguese falls back as D50.1 says. */
    @Test
    fun regionsGiveTheirLanguage() {
        val cases = mapOf(
            "it-IT" to LanguageChoice.ITALIAN,
            "en-GB" to LanguageChoice.ENGLISH,
            "fr-CA" to LanguageChoice.FRENCH,
            "es-MX" to LanguageChoice.SPANISH,
            "pt" to LanguageChoice.PORTUGUESE_BRAZIL,
            "pt-AO" to LanguageChoice.PORTUGUESE_PORTUGAL,
            "pt-MZ" to LanguageChoice.PORTUGUESE_PORTUGAL,
            "de" to LanguageChoice.OTHER,
        )
        for ((tag, choice) in cases) {
            assertEquals(tag, choice, GraphSettingsPorts.languageOf(LocaleListCompat.forLanguageTags(tag)))
        }
    }

    /** French is chosen in Settings like any other language, and Phone clears it. */
    @Test
    fun frenchIsChosenAndPhoneClearsIt() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onEvent(SettingsEvent.Language(LanguageChoice.FRENCH))
        advanceUntilIdle()
        assertEquals(LanguageChoice.FRENCH, viewModel.now().language)
        viewModel.onEvent(SettingsEvent.Language(LanguageChoice.PHONE))
        advanceUntilIdle()
        assertEquals(listOf(LanguageChoice.FRENCH, LanguageChoice.PHONE), ports.languages)
    }

    // A language that is not an app language (German, set with adb) is Other, not Phone: the sheet selects no choice
    // and Phone clears it.
    @Test fun anotherLanguageIsClearedByPhone() = runTest(dispatcher) { phoneClears("de") }

    private fun TestScope.phoneClears(tag: String) {
        assertEquals(tag, LanguageChoice.OTHER, GraphSettingsPorts.languageOf(LocaleListCompat.forLanguageTags(tag)))
        ports.current = LanguageChoice.OTHER
        val viewModel = viewModel()
        assertEquals(tag, LanguageChoice.OTHER, viewModel.now().language)
        viewModel.onEvent(SettingsEvent.Language(LanguageChoice.PHONE))
        advanceUntilIdle()
        assertEquals(tag, listOf(LanguageChoice.PHONE), ports.languages)
        assertEquals(tag, LanguageChoice.PHONE, viewModel.now().language)
        assertTrue(GraphSettingsPorts.localesOf(ports.languages.single()).isEmpty)
    }

    /** A language changed in the system settings while Settings was open shows when the screen resumes. */
    @Test
    fun resumingReadsTheLanguageAgain() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertEquals(LanguageChoice.PHONE, viewModel.now().language)
        ports.current = LanguageChoice.OTHER
        viewModel.onResume()
        advanceUntilIdle()
        assertEquals(LanguageChoice.OTHER, viewModel.now().language)
        assertEquals(emptyList<LanguageChoice>(), ports.languages)
    }

    @Test
    fun theRowsOpenTheirScreensAndTurnOnOpensTheNotificationSettings() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onEvent(SettingsEvent.OpenVoices)
        viewModel.onEvent(SettingsEvent.OpenTrash)
        viewModel.onEvent(SettingsEvent.OpenLicenses)
        viewModel.onEvent(SettingsEvent.TurnOnNotifications)
        viewModel.onEvent(SettingsEvent.Back)
        viewModel.onResume()
        advanceUntilIdle()
        assertEquals(
            listOf(
                SettingsEffect.Open(SavedVoicesKey),
                SettingsEffect.Open(TrashKey),
                SettingsEffect.Open(LicensesKey),
                SettingsEffect.OpenNotificationSettings,
                SettingsEffect.Close,
            ),
            effects,
        )
        assertEquals(1, ports.noticeRefreshes)
    }

    @Test fun backupChoicesWaitForPersistenceAndShowAFailedWriteWithoutChangingTheSwitch() = runTest(dispatcher) {
        ports.backup.value = BackupChoices()
        val viewModel = viewModel()
        assertEquals(true, viewModel.now().backup?.transfer)
        val gate = CompletableDeferred<Unit>()
        ports.backupWrite = gate
        viewModel.onEvent(SettingsEvent.Transfer(false))
        advanceUntilIdle()
        assertEquals(true, viewModel.now().backup?.saving)
        assertEquals(true, viewModel.now().backup?.transfer)
        gate.completeExceptionally(IOException("Synthetic storage full"))
        advanceUntilIdle()
        assertEquals(false, viewModel.now().backup?.saving)
        assertEquals(true, viewModel.now().backup?.error)
        assertEquals(true, viewModel.now().backup?.transfer)
        ports.backupWrite = null
        viewModel.onEvent(SettingsEvent.Transfer(false))
        advanceUntilIdle()
        assertEquals(false, viewModel.now().backup?.transfer)
        assertEquals(false, viewModel.now().backup?.error)
    }

    @Test fun turningOffTransferAcknowledgesTheNoticeWithoutChangingCloudConsent() = runTest(dispatcher) {
        ports.backup.value = BackupChoices(cloud = true)
        val viewModel = viewModel()
        viewModel.onEvent(SettingsEvent.Transfer(false))
        advanceUntilIdle()
        assertEquals(BackupChoices(transfer = false, cloud = true, noticeAcknowledged = true), ports.backup.value)
        assertEquals(false, viewModel.now().backup?.transfer)
    }

    @Test fun cloudAndSavedVoicesAreIndependentChoicesShownAsStored() = runTest(dispatcher) {
        ports.backup.value = BackupChoices(cloudQuotaExceeded = true)
        val viewModel = viewModel()
        advanceUntilIdle()
        assertEquals(true, viewModel.now().backup?.cloud)
        assertEquals(true, viewModel.now().backup?.voices)
        assertEquals(true, viewModel.now().backup?.cloudQuotaExceeded)
        viewModel.onEvent(SettingsEvent.IncludeVoices(false))
        advanceUntilIdle()
        viewModel.onEvent(SettingsEvent.Cloud(false))
        advanceUntilIdle()
        assertEquals(
            BackupChoices(cloud = false, voices = false, noticeAcknowledged = true, cloudQuotaExceeded = false),
            ports.backup.value,
        )
        assertEquals(false, viewModel.now().backup?.cloud)
        assertEquals(false, viewModel.now().backup?.voices)
        assertEquals(true, viewModel.now().backup?.transfer)
    }

    @Test fun anOldAndroidCannotPretendToSaveAnIndependentTransferChoice() = runTest(dispatcher) {
        ports.backup.value = BackupChoices()
        ports.transferAvailable = false
        val viewModel = viewModel()
        assertEquals(false, viewModel.now().backup?.transferAvailable)
        assertEquals(false, viewModel.now().backup?.cloudAvailable)
        viewModel.onEvent(SettingsEvent.Transfer(false))
        viewModel.onEvent(SettingsEvent.Cloud(false))
        viewModel.onEvent(SettingsEvent.IncludeVoices(false))
        advanceUntilIdle()
        assertEquals(BackupChoices(), ports.backup.value)
        assertEquals(0, ports.transferWrites)
    }

    @Test fun autoNameAndTranscribeRightAwayAreOnByDefault() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertTrue(viewModel.now().autoNameVoices)
        assertTrue(viewModel.now().transcribeRightAway)
        viewModel.onEvent(SettingsEvent.AutoNameVoices(false))
        viewModel.onEvent(SettingsEvent.TranscribeRightAway(false))
        advanceUntilIdle()
        assertFalse(viewModel.now().autoNameVoices)
        assertFalse(viewModel.now().transcribeRightAway)
    }

    @Test fun experimentalFeaturesStartLockedAndTheSwitchesReachThePorts() = runTest(dispatcher) {
        val vm = viewModel()
        assertFalse(vm.now().experimentalUnlocked)
        assertFalse(vm.now().voiceRecorderEnabled)

        vm.onEvent(SettingsEvent.UnlockExperimental)
        advanceUntilIdle()
        assertTrue(vm.now().experimentalUnlocked)
        assertFalse("Voice recorder stays off after the unlock", vm.now().voiceRecorderEnabled)

        vm.onEvent(SettingsEvent.VoiceRecorder(true))
        advanceUntilIdle()
        assertTrue(vm.now().voiceRecorderEnabled)

        vm.onEvent(SettingsEvent.ExperimentalFeatures(false))
        advanceUntilIdle()
        assertFalse(vm.now().experimentalUnlocked)
        assertFalse(vm.now().voiceRecorderEnabled)
        assertTrue(effects.isEmpty())
    }

    @Test fun aFailedExperimentalReadLeavesThemLocked() = runTest(dispatcher) {
        ports.experimentalFailure = true
        val vm = viewModel()
        assertFalse(vm.now().experimentalUnlocked)
        assertEquals("9.9.9", vm.now().version)
    }

    private class FakeSettingsPorts : SettingsPorts {
        val experimentalChoices = MutableStateFlow(ExperimentalChoices())
        var experimentalFailure = false
        override val experimental: Flow<ExperimentalChoices>
            get() = if (experimentalFailure) flow { throw IOException("read failed") } else experimentalChoices
        override suspend fun unlockExperimental() {
            experimentalChoices.value = experimentalChoices.value.copy(unlocked = true)
        }
        override suspend fun setExperimentalFeatures(enabled: Boolean) {
            experimentalChoices.value = ExperimentalChoices(unlocked = enabled, voiceRecorder = false)
        }
        override suspend fun setVoiceRecorder(enabled: Boolean) {
            val now = experimentalChoices.value
            experimentalChoices.value = now.copy(voiceRecorder = now.unlocked && enabled)
        }
        override val speakers = MutableStateFlow(SpeakerChoices())
        override val transcribeRightAway = MutableStateFlow(true)
        var speakerFailure = false
        override suspend fun setSpeakerChoice(part: ModelPart, enabled: Boolean) {
            if (speakerFailure) throw IOException("write failed")
            speakers.value = when (part) {
                ModelPart.SPEAKERS -> speakers.value.copy(tellApart = enabled)
                ModelPart.VOICES -> speakers.value.copy(recognise = enabled)
                else -> error("not optional")
            }
        }
        override suspend fun setAutoNameVoices(enabled: Boolean) {
            if (speakerFailure) throw IOException("write failed")
            speakers.value = speakers.value.copy(autoName = enabled)
        }
        override suspend fun setTranscribeRightAway(enabled: Boolean) {
            transcribeRightAway.value = enabled
        }
        val meetingCount = MutableStateFlow(0)
        val duration = MutableStateFlow(0L)
        override fun meetings(): Flow<Int> = meetingCount
        var durationPending = false
        override fun audioDuration(): Flow<Long> = if (durationPending) flow { awaitCancellation() } else duration

        override val backup = MutableStateFlow<BackupChoices?>(null)
        override var transferAvailable = true
        var backupWrite: CompletableDeferred<Unit>? = null
        var transferWrites = 0
        override suspend fun setTransfer(enabled: Boolean) {
            transferWrites++
            backupWrite?.await()
            backup.value = checkNotNull(backup.value).copy(transfer = enabled, noticeAcknowledged = true)
        }

        override suspend fun setCloud(enabled: Boolean) {
            transferWrites++
            backup.value = checkNotNull(backup.value)
                .copy(cloud = enabled, noticeAcknowledged = true, cloudQuotaExceeded = false)
        }

        override suspend fun setVoices(enabled: Boolean) {
            transferWrites++
            backup.value = checkNotNull(backup.value).copy(voices = enabled, noticeAcknowledged = true)
        }

        override fun dismissParakeetDefault() {
            notices.value = notices.value.copy(parakeetNowDefault = false)
        }
        override fun dismissParakeetSuggestion() {
            notices.value = notices.value.copy(parakeet = notices.value.parakeet.copy(visible = false))
        }
        val languages = mutableListOf<LanguageChoice>()
        var current = LanguageChoice.PHONE
        var refreshed = 0
        var noticeRefreshes = 0
        override val speech = MutableStateFlow(
            SpeechChoice(SpeechModel.PARAKEET, false),
        )
        var savedSpeech: SpeechModel? = null
            private set
        override suspend fun chooseSpeech(model: SpeechModel) {
            savedSpeech = model
            speech.value = speech.value.copy(selected = model)
        }
        override val models = MutableStateFlow<Map<ModelPart, ModelStatus>>(emptyMap())

        /** D117: each part's files on disk; [removeModel] deletes them as ModelRepository.remove does. */
        val modelFiles = mutableMapOf<ModelPart, java.io.File>()
        val removed = mutableListOf<ModelPart>()
        override val modelsInUse = MutableStateFlow(false)
        override suspend fun removeModel(part: ModelPart) {
            removed += part
            modelFiles[part]?.deleteRecursively()
            models.value = models.value + (part to Missing(false))
            // As SpeechSelection: SpeechModel.chosen with the part no longer ready.
            if (part == ModelPart.SPEECH) {
                val now = speech.value
                val selected = SpeechModel.chosen(null, now.includedAvailable, parakeetReady = false)
                speech.value = now.copy(selected = selected)
            }
        }
        override val cohereNano = MutableStateFlow<CohereNanoStatus>(CohereNanoStatus.Unavailable)
        override suspend fun removeCohereNano() = setCohereReady(false)

        fun setCohereReady(ready: Boolean) {
            cohereNano.value = if (ready) CohereNanoStatus.Ready else CohereNanoStatus.NotDownloaded
            val now = speech.value
            val parakeetReady = models.value[ModelPart.SPEECH] == ModelStatus.Ready
            speech.value = now.copy(selected = SpeechModel.chosen(savedSpeech, now.includedAvailable, parakeetReady, ready))
        }
        val voices = MutableStateFlow(0)
        val trash = MutableStateFlow(0)
        override val notices = MutableStateFlow(NoticeFacts())
        override val version: String = "9.9.9"

        override fun language(): LanguageChoice = current

        override fun setLanguage(language: LanguageChoice) {
            languages += language
            current = language
        }

        override suspend fun refreshModels() {
            refreshed++
        }

        override fun voices(): Flow<Int> = voices

        override fun trash(): Flow<Int> = trash

        override fun refreshNotices() {
            noticeRefreshes++
        }
    }
}
