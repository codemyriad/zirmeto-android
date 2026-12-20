package io.codemyriad.zirmeto.settings

import android.Manifest
import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.GraphFactory
import io.codemyriad.zirmeto.MainActivity
import io.codemyriad.zirmeto.ZirmetoApplication
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.processing.ServiceStarter
import io.codemyriad.zirmeto.testing.MainDispatchEvents
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

/** Settings taps through navigation, consent and the real install owner, on a fresh model root for every test. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class SettingsModelDownloadTest {
    private val mainEvents = MainDispatchEvents()
    private val folder = TemporaryFolder()
    private val app: ZirmetoApplication = ApplicationProvider.getApplicationContext()
    private val fetched = CopyOnWriteArrayList<String>()

    @Volatile private var completeDownload = false

    private val graph: AppGraph get() = app.graph
    private val graphRule = object : ExternalResource() {
        override fun before() {
            val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
            ZirmetoApplication.graphFactory = GraphFactory { context, _ ->
                AppGraph(
                    context,
                    AppGraph.Config(
                        paths = paths,
                        fetcher = ModelFetcher { model, directory, progress ->
                            fetched += model.id
                            if (!completeDownload) throw IOException("Synthetic download failure")
                            writeArtifacts(model, directory)
                            progress(model.downloadBytes, true)
                        },
                        network = { true },
                        processing = AppGraph.ProcessingHooks(starter = { ServiceStarter { true } }),
                    ),
                )
            }
            shadowOf(app as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            runBlocking { withTimeout(TIMEOUT_MS) { graph.ready.await() } }
        }

        override fun after() {
            graph.close { shadowOf(Looper.getMainLooper()).idle() }
            ZirmetoApplication.graphFactory = null
        }
    }
    private val rule = createAndroidComposeRule<MainActivity>()

    @get:Rule val chain: RuleChain =
        RuleChain.outerRule(NoUncaughtCoroutines()).around(mainEvents).around(folder).around(graphRule).around(rule)

    @Test fun readingFromSettingsAndConsentPreservesTheSpeakerPlan() {
        openSettings()
        val before = graph.models.status.value
        tapRow("What can I download?")
        visitDetails()
        waitFor("ON-DEVICE MODELS")
        tapRow("Telling speakers apart")
        waitForDownload()
        rule.onNodeWithText("What can I download?").performFirstLinkClick()
        visitDetails()
        waitForDownload()
        rule.onNodeWithText("Telling speakers apart").assertExists()
        rule.onNodeWithText("Speech recognition").assertDoesNotExist()
        rule.onNodeWithText("Recognising saved voices").assertDoesNotExist()
        assertEquals(before, graph.models.status.value)
        assertTrue(fetched.isEmpty())
    }

    private fun visitDetails() {
        waitFor("Which model speaks my language?")
        rule.onNodeWithText("Model credits and file details").performScrollTo().performFirstLinkClick()
        waitFor("Source")
        rule.onNodeWithContentDescription("Back").performClick()
        waitFor("Which model speaks my language?")
        rule.onNodeWithContentDescription("Back").performClick()
    }

    @Test fun speakerRowDownloadsAndRetriesOnlyTheDiarizer() =
        downloadAndRetry(ModelPart.SPEAKERS, "Telling speakers apart")

    @Test fun semanticRowRetriesAndRemovesOnlyTheSearchBundle() {
        openSettings()
        tapRow("Semantic search")
        waitForDownload()
        downloadButton().performClick()
        waitFor("Couldn’t download the search model. Search by words still works.")
        completeDownload = true
        tapRow("Semantic search")
        waitForDownload()
        downloadButton().performClick()
        val model = ModelCatalog.SEMANTIC_SEARCH
        waitUntil("search bundle installed") {
            rule.onAllNodes(hasContentDescription("Options for Semantic search")).fetchSemanticsNodes().isNotEmpty()
        }
        val options = rule.onNodeWithContentDescription("Options for Semantic search")
        options.performScrollTo().performClick()
        rule.onNodeWithText("Remove…").performClick()
        assertTrue(model.ready(graph.paths.modelRoot))
        rule.onNodeWithText("Remove").performClick()
        waitUntil("search bundle removed") { !model.directory(graph.paths.modelRoot).exists() }
        assertEquals(listOf(model.id, model.id), fetched.toList())
    }

    @Test fun voicesRowDownloadsAndRetriesOnlyTheVoiceprintModel() =
        downloadAndRetry(ModelPart.VOICES, "Recognising saved voices")

    @Test fun parakeetRowDownloadsAndRetriesOnlyParakeet() = downloadAndRetry(ModelPart.SPEECH, "Parakeet Ultra")

    @Test fun completedVoiceDownloadUpdatesOnlyItsOwnRow() {
        completeDownload = true
        openSettings()
        tapRow("Recognising saved voices")
        waitForDownload()
        downloadButton().assertIsDisplayed().assertIsEnabled().performClick()
        waitUntil("voice model completion") {
            graph.models.status.value[ModelPart.VOICES] == ModelStatus.Ready && !graph.processing.state.value.downloading
        }
        rule.onNode(hasText("Recognising saved voices") and hasText("Ready")).performScrollTo().assertExists()
        rule.runOnIdle {
            assertEquals(listOf(ModelPart.VOICES.primary.id), fetched.toList())
            assertEquals(ModelStatus.Missing(false), graph.models.status.value[ModelPart.SPEECH])
            assertEquals(ModelStatus.Missing(false), graph.models.status.value[ModelPart.SPEAKERS])
        }
    }

    @Test fun theOtherOptionalRowStaysNotDownloadedWithParakeetReady() {
        completeDownload = true
        val speech = ModelPart.SPEECH.primary
        val directory = speech.directory(graph.paths.modelRoot).apply { mkdirs() }
        writeArtifacts(speech, directory)
        File(directory, speech.markerFile).writeText(speech.markerValue)
        runBlocking { withTimeout(TIMEOUT_MS) { graph.models.refresh() } }

        openSettings()
        tapRow("Telling speakers apart")
        waitForDownload()
        downloadButton().performClick()
        waitForReady(ModelPart.SPEAKERS)
        assertEquals(ModelStatus.Missing(false), graph.models.status.value[ModelPart.VOICES])
        rule.onNode(hasText("Recognising saved voices") and hasText("Not downloaded")).performScrollTo().performClick()
        waitForDownload()
        downloadButton().performClick()
        waitForReady(ModelPart.VOICES)
        assertEquals(listOf(ModelPart.SPEAKERS.primary.id, ModelPart.VOICES.primary.id), fetched.toList())
    }

    @Test fun recreatedConsentStillDownloadsOnlyTheTappedModel() {
        openSettings()
        tapRow("Telling speakers apart")
        waitForDownload()
        rule.activityRule.scenario.recreate()
        waitForDownload()
        downloadButton().performClick()
        waitUntil("recreated speaker download") {
            graph.models.status.value[ModelPart.SPEAKERS] is ModelStatus.Failed &&
                !graph.processing.state.value.downloading
        }
        assertEquals(listOf(ModelPart.SPEAKERS.primary.id), fetched.toList())
    }

    @Test fun closingOptionalConsentDoesNotStartAnyModel() {
        openSettings()
        tapRow("Telling speakers apart")
        waitForDownload()
        rule.onNodeWithContentDescription("Close").performClick()
        waitFor("ON-DEVICE MODELS")
        rule.runOnIdle { assertEquals(emptyList<String>(), fetched.toList()) }
    }

    private fun downloadAndRetry(part: ModelPart, title: String) {
        openSettings(part)
        repeat(2) { attempt ->
            tapRow(title)
            waitForDownload()
            for ((candidate, label) in PART_LABELS) {
                rule.onAllNodes(hasText(label)).assertCountEquals(if (candidate == part) 1 else 0)
            }
            downloadButton().assertIsDisplayed().assertIsEnabled().performClick()
            waitUntil("$part attempt ${attempt + 1}") {
                fetched.size == attempt + 1 && graph.models.status.value[part] is ModelStatus.Failed &&
                    !graph.processing.state.value.downloading
            }
            rule.runOnIdle {
                assertEquals(List(attempt + 1) { part.primary.id }, fetched.toList())
            }
        }
    }

    private fun waitForReady(part: ModelPart) = waitUntil("$part ready") {
        graph.models.status.value[part] == ModelStatus.Ready && !graph.processing.state.value.downloading
    }

    private fun writeArtifacts(model: ModelDescriptor, directory: File) {
        model.artifacts.forEach { artifact ->
            RandomAccessFile(File(directory, artifact.name), "rw").use { it.setLength(artifact.size) }
        }
    }

    private fun openSettings(part: ModelPart = ModelPart.SPEAKERS) {
        rule.onNodeWithContentDescription("Settings").performClick()
        val page = if (part == ModelPart.SPEECH) "Transcription" else "Speakers"
        waitFor(page)
        rule.onNodeWithText(page).performClick()
        waitFor(if (part == ModelPart.SPEECH) "FOR NEW MEETINGS" else "ON-DEVICE MODELS")
    }

    private fun tapRow(title: String) {
        waitFor(title)
        rule.onNodeWithText(title).performScrollTo().performClick()
    }

    private fun waitForDownload() = waitUntil("download button") {
        rule.onAllNodes(hasText("Download ", substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun downloadButton() = rule.onNode(hasText("Download ", substring = true))

    private fun waitFor(text: String) = waitUntil("text '$text'") {
        rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        try {
            mainEvents.await(TIMEOUT_MS, rule.mainClock.scheduler) {
                rule.mainClock.advanceTimeByFrame()
                rule.waitForIdle()
                condition()
            }
        } catch (error: TimeoutCancellationException) {
            throw AssertionError(
                "Waiting for $description: fetched=$fetched, models=${graph.models.status.value}, " +
                    "install=${graph.installOwner.state.value}, processing=${graph.processing.state.value}\n" +
                    rule.onRoot().printToString(),
                error,
            )
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        val PART_LABELS = mapOf(
            ModelPart.SPEECH to "Speech recognition",
            ModelPart.SPEAKERS to "Telling speakers apart",
            ModelPart.VOICES to "Recognising saved voices",
        )
    }
}
