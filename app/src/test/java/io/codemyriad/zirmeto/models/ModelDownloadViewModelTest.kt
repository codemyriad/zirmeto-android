package io.codemyriad.zirmeto.models

import androidx.lifecycle.SavedStateHandle
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.data.jobs.EnqueueRefusal
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.models.ModelDownloadEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Model download ViewModel over fake ports (features.md section 5). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ModelDownloadViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val ports = FakeModelDownloadPorts()
    private val effects = mutableListOf<ModelDownloadEffect>()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val saved = SavedStateHandle()

    private fun TestScope.viewModel(noteId: String? = NOTE): ModelDownloadViewModel {
        val viewModel = ModelDownloadViewModel(noteId, ports, saved)
        backgroundScope.launch { viewModel.state.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.effects.collect { effects += it } }
        advanceUntilIdle()
        return viewModel
    }

    @Test
    fun showsTheMissingPartsWithTheirSizesAndTheSpaceTheInstallNeeds() = runTest(dispatcher) {
        val state = viewModel().state.value!!
        assertEquals(listOf(ModelPartUi.SPEECH, ModelPartUi.SPEAKERS, ModelPartUi.VOICES), state.parts.map { it.part })
        assertEquals(FRESH.missing.map { it.downloadBytes }, state.parts.map { it.bytes })
        assertEquals(FRESH.requiredFreeBytes, state.requiredFreeBytes)
        assertTrue(state.withNote)
        assertNull(state.banner)
        assertFalse(viewModel(noteId = null).state.value!!.withNote)
    }

    @Test
    fun aStaleEntryQueuesItsNoteAndPopsItself() = runTest(dispatcher) {
        ports.plan = ModelPlan(emptyList())
        val viewModel = viewModel()
        assertNull(viewModel.state.value)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
        assertEquals(0, ports.consents)
    }

    @Test
    fun aStaleEntryWithoutANoteOnlyPops() = runTest(dispatcher) {
        ports.plan = ModelPlan(emptyList())
        viewModel(noteId = null)
        assertTrue(ports.transcribed.isEmpty())
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
    }

    @Test
    fun downloadAndTranscribeRecordsConsentQueuesTheNoteAndGoesBack() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(1, ports.consents)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertTrue(ports.downloads.isEmpty())
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
    }

    @Test fun speakerConsentAutomaticallyQueuesTheSameNoteWithoutSpeechOrVoiceprintConsent() = runTest(dispatcher) {
        ports.plan = ModelPlan(FRESH.missing.filter { it.part == ModelPart.SPEAKERS })
        val viewModel = viewModel()
        val shown = viewModel.state.value!!
        assertTrue(shown.withNote)
        assertEquals(listOf(ModelPartUi.SPEAKERS), shown.parts.map { it.part })
        assertEquals(ports.plan.missing.map { it.downloadBytes }, shown.parts.map { it.bytes })
        assertTrue(ports.transcribed.isEmpty())
        assertEquals(0, ports.consents)
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(listOf(setOf(ModelPart.SPEAKERS)), ports.consentParts)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertTrue(ports.downloads.isEmpty())
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
    }

    @Test fun newSpeechRequirementMustBeShownAndApprovedAfterNotificationPermission() = runTest(dispatcher) {
        ports.plan = ModelPlan(FRESH.missing.filter { it.part == ModelPart.SPEAKERS })
        ports.askNotifications = true
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        ports.plan = ModelPlan(FRESH.missing.filterNot { it.part == ModelPart.VOICES })
        viewModel.onNotificationsAnswered()
        advanceUntilIdle()
        assertEquals(listOf(ModelPartUi.SPEECH, ModelPartUi.SPEAKERS), viewModel.state.value!!.parts.map { it.part })
        assertEquals(ports.plan.missing.map { it.downloadBytes }, viewModel.state.value!!.parts.map { it.bytes })
        assertEquals(0, ports.consents)
        assertTrue(ports.transcribed.isEmpty())
        assertFalse(viewModel.state.value!!.busy)
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.RequestNotifications), effects)

        ports.askNotifications = false
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(listOf(setOf(ModelPart.SPEECH, ModelPart.SPEAKERS)), ports.consentParts)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertEquals(ModelDownloadEffect.Close, effects.last())
    }

    @Test fun needsConsentKeepsTheDialogOpenAndDisplaysTheNewPrerequisite() = runTest(dispatcher) {
        val speakerPlan = ModelPlan(FRESH.missing.filter { it.part == ModelPart.SPEAKERS })
        val required = ModelPlan(FRESH.missing.filterNot { it.part == ModelPart.VOICES })
        ports.plan = speakerPlan
        ports.enqueue = {
            ports.plan = required
            TranscribeOutcome.NeedsConsent
        }
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(listOf(setOf(ModelPart.SPEAKERS)), ports.consentParts)
        assertEquals(listOf(ModelPartUi.SPEECH, ModelPartUi.SPEAKERS), viewModel.state.value!!.parts.map { it.part })
        assertFalse(viewModel.state.value!!.busy)
        assertTrue(effects.isEmpty())
    }

    @Test fun stalePlanWithRefusedEnqueueShowsTheFailureAndStaysOpen() = runTest(dispatcher) {
        ports.plan = ModelPlan(emptyList())
        ports.enqueue = { TranscribeOutcome.Refused(EnqueueRefusal.DOCUMENT_NOT_VERIFIED) }
        val viewModel = viewModel()
        val failed = viewModel.state.value!!
        assertEquals(BannerKind.TX_FAILED, failed.banner?.kind)
        assertTrue(failed.parts.isEmpty())
        assertFalse(failed.busy)
        assertTrue(effects.isEmpty())
        assertEquals(0, ports.consents)
    }

    @Test
    fun downloadWithoutANoteStartsTheStandaloneDownloadOfTheMissingParts() = runTest(dispatcher) {
        ports.plan = ModelPlan(FRESH.missing.drop(1))
        val viewModel = viewModel(noteId = null)
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(1, ports.consents)
        assertEquals(listOf(setOf(ModelPart.SPEAKERS, ModelPart.VOICES)), ports.downloads)
        assertEquals(ports.downloads, ports.consentParts)
        assertTrue(ports.transcribed.isEmpty())
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
    }

    @Test fun consentUsesTheShownSpeechOnlyPlanEvenIfReadinessChangesBeforeTheClick() = runTest(dispatcher) {
        ports.plan = ModelPlan(FRESH.missing.filter { it.part == ModelPart.SPEECH })
        val viewModel = viewModel(noteId = null)
        ports.plan = FRESH
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        val shown = listOf(setOf(ModelPart.SPEECH))
        assertEquals(shown, ports.consentParts)
        assertEquals(shown, ports.downloads)
    }

    @Test fun notificationRecreationKeepsTheOriginalSpeechOnlyPermission() = runTest(dispatcher) {
        ports.plan = ModelPlan(FRESH.missing.filter { it.part == ModelPart.SPEECH })
        ports.askNotifications = true
        val first = viewModel(noteId = null)
        first.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        ports.plan = FRESH
        val recreated = viewModel(noteId = null)
        recreated.onNotificationsAnswered()
        advanceUntilIdle()
        val shown = listOf(setOf(ModelPart.SPEECH))
        assertEquals(shown, ports.consentParts)
        assertEquals(shown, ports.downloads)
        first.onNotificationsAnswered()
        advanceUntilIdle()
        assertEquals(1, ports.consents)
    }

    @Test
    fun notEnoughSpaceShowsTheBannerAndRecordsNoConsentUntilRetryFits() = runTest(dispatcher) {
        ports.usable = FRESH.requiredFreeBytes - 1
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        val banner = viewModel.state.value!!.banner!!
        assertEquals(BannerKind.DL_NO_SPACE, banner.kind)
        assertEquals(FRESH.requiredFreeBytes, banner.args.bytes)
        assertEquals(listOf(BannerAction.RETRY), banner.actions)
        assertFalse(viewModel.state.value!!.busy)
        assertEquals(0, ports.consents)
        assertTrue(effects.isEmpty())

        ports.usable = FRESH.requiredFreeBytes
        viewModel.onEvent(ModelDownloadEvent.BannerAction(banner.id, BannerAction.RETRY))
        advanceUntilIdle()
        assertEquals(1, ports.consents)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
    }

    @Test
    fun theDownloadStartsAfterTheAnswerInANewProcess() = runTest(dispatcher) {
        ports.askNotifications = true
        viewModel().onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(0, ports.consents)

        // Process death while the system dialog is open: a new ViewModel over the saved state gets the answer.
        val restored = viewModel()
        assertTrue(restored.state.value!!.busy)
        restored.onNotificationsAnswered()
        advanceUntilIdle()
        assertEquals(1, ports.consents)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertEquals(ModelDownloadEffect.Close, effects.last())
    }

    @Test
    fun asksForNotificationsOnceBeforeTheFirstDownload() = runTest(dispatcher) {
        ports.askNotifications = true
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.Download)
        advanceUntilIdle()
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.RequestNotifications), effects)
        assertTrue(ports.notificationsMarked)
        assertEquals(0, ports.consents)
        assertTrue(viewModel.state.value!!.busy)

        viewModel.onNotificationsAnswered()
        advanceUntilIdle()
        assertEquals(1, ports.consents)
        assertEquals(listOf(NOTE), ports.transcribed)
        assertEquals(ModelDownloadEffect.Close, effects.last())
        // A second answer (a recreated route) starts nothing again.
        viewModel.onNotificationsAnswered()
        advanceUntilIdle()
        assertEquals(1, ports.consents)
    }

    @Test
    fun notNowRecordsTheRefusalAndGoesBackWithoutConsent() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.NotNow)
        advanceUntilIdle()
        assertEquals(1, ports.declines)
        assertEquals(0, ports.consents)
        assertTrue(ports.transcribed.isEmpty())
        assertEquals(listOf<ModelDownloadEffect>(ModelDownloadEffect.Close), effects)
    }

    @Test
    fun closeOnlyPopsAndSourcesOpenLicenses() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onEvent(ModelDownloadEvent.OpenGuide)
        viewModel.onEvent(ModelDownloadEvent.OpenSources)
        viewModel.onEvent(ModelDownloadEvent.Close)
        advanceUntilIdle()
        val expected = listOf(
            ModelDownloadEffect.OpenGuide,
            ModelDownloadEffect.OpenLicenses,
            ModelDownloadEffect.Close,
        )
        assertEquals(expected, effects)
        assertEquals(0, ports.declines)
        assertEquals(0, ports.consents)
    }

    private class FakeModelDownloadPorts : ModelDownloadPorts {
        var plan: ModelPlan = FRESH
        var enqueue: () -> TranscribeOutcome = { TranscribeOutcome.Queued(changed = true) }
        var usable: Long = Long.MAX_VALUE
        var askNotifications = false
        var notificationsMarked = false
        var consents = 0
        val consentParts = mutableListOf<Set<ModelPart>>()
        var declines = 0
        val transcribed = mutableListOf<String>()
        val downloads = mutableListOf<Set<ModelPart>>()

        override suspend fun plan(): ModelPlan = plan

        override suspend fun usableBytes(): Long = usable

        override suspend fun recordConsent(parts: Set<ModelPart>) {
            consents++
            consentParts += parts
        }

        override suspend fun recordDeclined() {
            declines++
        }

        override suspend fun transcribe(noteId: String): TranscribeOutcome {
            transcribed += noteId
            return enqueue()
        }

        override fun downloadModels(parts: Set<ModelPart>) {
            downloads += parts
        }

        override suspend fun shouldAskNotifications(): Boolean = askNotifications && !notificationsMarked

        override suspend fun markNotificationsAsked() {
            notificationsMarked = true
        }
    }

    private companion object {
        const val NOTE = "note-1"
        val FRESH = ModelPlan.forSpeech(io.codemyriad.zirmeto.core.models.SpeechModel.PARAKEET) { false }
    }
}
