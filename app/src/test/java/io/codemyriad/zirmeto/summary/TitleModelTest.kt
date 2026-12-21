package io.codemyriad.zirmeto.summary

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.llm.LlamaLaunch
import io.codemyriad.zirmeto.core.llm.LlmCompletion
import io.codemyriad.zirmeto.core.llm.LlmRequest
import io.codemyriad.zirmeto.core.llm.LocalLlmTiers
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.engine.llm.SummarySession
import io.codemyriad.zirmeto.models.PhoneMemory
import io.codemyriad.zirmeto.models.guide
import io.codemyriad.zirmeto.processing.AppVisibility
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.note.SummaryStatus
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** D-1535: the opt-in title model in a normal build, from its Settings row to a published title. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class TitleModelTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule(order = 0)
    val folder = TemporaryFolder()

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private lateinit var graph: AppGraph
    private val models get() = graph.summaries.models
    private val root get() = graph.paths.modelRoot
    private val fetched = CopyOnWriteArrayList<String>()
    private val session = RecordingSession()

    @Volatile
    private var failure: Failure? = null

    @Volatile
    private var digest = titleModel.sourceSha256

    @Volatile
    private var onFetch: (() -> Unit)? = null
    private val visibility = object : AppVisibility {
        override val visible = MutableStateFlow(false)
    }

    @Before fun setup() = runBlocking(Dispatchers.IO) {
        val config = AppGraph.Config(
            paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder()),
            dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
            fetcher = ModelFetcher { model, directory, progress ->
                fetched += model.id
                onFetch?.invoke()
                failure?.let { throw UserFacingException(it) }
                writeArtifact(model, directory)
                progress(model.downloadBytes, true)
            },
            network = { true },
            modelCheck = ModelCheck { digest },
            processing = AppGraph.ProcessingHooks(visibility = visibility),
        )
        // No -PsummaryPreview: this is what every normal build runs.
        assertFalse(config.summaryPreview)
        graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
        models.probe = { PhoneMemory(totalRamGib = 5.5, availRamGib = 2.0, freeDiskGib = 4.0) }
        graph.summaries.runtime = object : SummaryRuntime by PhoneRuntime(graph) {
            override fun session(model: String) = session.also { it.model = model }
        }
        val note = NoteEntity(
            "id", "Original", createdAt = 1, addedAt = 2, origin = Origin.RECORDED,
            audioFile = "file", audioKind = AudioKind.DOCUMENT, documentState = DocumentState.OK, updatedAt = 3,
        )
        val text = "We decided to start the Orion billing migration on Friday."
        val cache = NoteCache(
            note,
            listOf(VariantEntity("id", "v", 0, true, wordCount = 1)),
            listOf(SpeakerEntity("id", "v", "a", 0, "Alex", false)),
            listOf(WordEntity("id", "v", 0, 0, 100, "a", text)),
            text,
        )
        graph.ready.await().database.cache().replaceCache(cache)
    }

    @After fun close() = graph.close()

    private fun writeArtifact(model: ModelDescriptor, directory: File) {
        directory.mkdirs()
        val file = model.artifacts.single()
        RandomAccessFile(File(directory, file.name), "rw").use { it.setLength(file.size) }
    }

    private suspend fun install() {
        models.install(titleModel)
        withTimeout(TIMEOUT) { models.state.first { it.operation == null && titleModel.id in it.installed } }
    }

    @Test fun nothingIsDownloadedUntilAskedAndWithoutTheModelTitlesStay() = runBlocking(Dispatchers.IO) {
        visibility.visible.value = true
        graph.summaries.enqueue("id")
        models.refresh()
        val db = graph.ready.await().database
        assertTrue(db.summaries().pending().isEmpty())
        assertTrue(fetched.isEmpty())
        assertNull(session.model)
        assertEquals("Original", db.notes().noteBlocking("id")?.title)
    }

    @Test fun explicitDownloadRefinesTheTitleWithTheLocalRuntimeThenRemoves() = runBlocking(Dispatchers.IO) {
        install()
        assertEquals(listOf(titleModel.id), fetched.toList())
        graph.summaries.enqueue("id")
        val db = graph.ready.await().database
        assertEquals(listOf("id"), db.summaries().pending())
        visibility.visible.value = true
        withTimeout(TIMEOUT) { db.summaries().pendingIds().first { it.isEmpty() } }
        assertEquals("Orion billing migration", db.notes().noteBlocking("id")?.title)
        assertEquals("auto", db.summaries().saved("id")?.titleSource)
        assertNull(db.summaries().saved("id")?.body)
        assertEquals(titleModel.id, session.model)
        assertEquals(titleModel.path(root, "qwen3.5-0.8b-q4_k_m.gguf"), session.path)
        assertEquals(0, session.launch?.thinkingBudget)
        assertEquals(listOf(0), session.requests.map { it.thinkingBudget })

        models.remove(titleModel)
        withTimeout(TIMEOUT) { models.state.first { it.operation == null && titleModel.id !in it.partial } }
        assertFalse(titleModel.directory(root).exists())
        assertFalse(graph.summaries.runtime.installed())
    }

    @Test fun importedRestoredAndEditedTitlesNeverReachTheModel() = runBlocking(Dispatchers.IO) {
        install()
        val db = graph.ready.await().database
        db.summaries().protectImportedTitle("id")
        graph.summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) { db.summaries().pendingIds().first { it.isEmpty() } }
        assertNull(session.model)
        assertEquals("Original", db.notes().noteBlocking("id")?.title)
        assertEquals("user", db.summaries().saved("id")?.titleSource)
    }

    @Test fun memoryAndDiskGateTheTitleModel() {
        fun tiers(ram: Double?, disk: Double, installed: Boolean = false, titlesOnly: Boolean = true) = PhoneTiers(
            LocalLlmTiers.bundled(),
            PhoneMemory(5.5, ram, disk),
            if (installed) setOf(titleModel.id) else emptySet(),
            titlesOnly,
        )
        assertEquals(setOf(titleModel.id), tiers(2.0, 4.0).eligible)
        assertEquals(setOf(titleModel.id), tiers(2.0, 0.9).diskLimited)
        assertTrue(tiers(2.0, 0.9).eligible.isEmpty())
        assertTrue(tiers(0.5, 4.0).eligible.isEmpty())
        assertTrue(tiers(null, 4.0).eligible.isEmpty())
        // Installed weights need RAM on every run, but no second download.
        assertEquals(titleModel.id, tiers(2.0, 0.1, installed = true).select()?.modelId)
        assertNull(tiers(0.5, 4.0, installed = true).select())
        // Never a summary model, however much memory is free.
        assertNull(tiers(12.0, 40.0, installed = true, titlesOnly = false).select())
    }

    @Test fun anInterruptedDownloadNeedsOnlyTheRestOfItsSpace() = runBlocking(Dispatchers.IO) {
        models.probe = { PhoneMemory(5.5, 2.0, 0.9) }
        models.refresh()
        assertEquals(setOf(titleModel.id), models.state.value.diskLimited)
        val download = checkNotNull(titleModel.artifacts.single().download)
        val home = titleModel.directory(root).apply { mkdirs() }
        RandomAccessFile(File(home, "${download.name}.part"), "rw").use { it.setLength(download.size / 2) }
        models.refresh()
        assertEquals(setOf(titleModel.id), models.state.value.eligible)
        assertTrue(models.state.value.diskLimited.isEmpty())
        // The decompressed file still needs all of its own space.
        models.probe = { PhoneMemory(5.5, 2.0, 0.5) }
        models.refresh()
        assertEquals(setOf(titleModel.id), models.state.value.diskLimited)
    }

    @Test fun aWithdrawnModelAsksForAnUpdate() = runBlocking(Dispatchers.IO) {
        failure = Failure.MODEL_UNAVAILABLE
        models.install(titleModel)
        val error = withTimeout(TIMEOUT) { models.state.first { it.operation == null && it.error != null }.error }
        assertEquals(R.string.ui_banner_dl_model_unavailable_body, error)
    }

    @Test fun damagedWeightsAreOfferedForDownloadAgain() = runBlocking(Dispatchers.IO) {
        install()
        digest = "damaged"
        graph.summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) {
            graph.summaries.status.first { it["id"] == SummaryStatus.FAILED }
            models.state.first { titleModel.id !in it.installed }
        }
        assertEquals(setOf(titleModel.id), models.state.value.eligible)
        assertNull(session.model)
    }

    @Test fun anInstalledSummaryModelIsReusedButTheTitleModelWins() {
        val gemma = phoneModels.first().id
        val memory = PhoneMemory(16.0, 10.0, 40.0)
        fun select(vararg installed: String) =
            PhoneTiers(LocalLlmTiers.bundled(), memory, installed.toSet(), titlesOnly = true).select()
        assertEquals(gemma, select(gemma)?.modelId)
        assertEquals(titleModel.id, select(gemma, titleModel.id)?.modelId)
    }

    @Test fun settingsRowShowsSizesDownloadsAndRemoves() {
        rule.setContent {
            ZirmetoTheme(darkTheme = false) { SummarySettings(models, preview = false) { models.install(titleModel) } }
        }
        waitForText("Download")
        rule.onNodeWithText("Qwen3.5 0.8B").assertIsDisplayed()
        rule.onNodeWithText("520 MB download · 533 MB installed").assertIsDisplayed()
        rule.onAllNodesWithText("Import").assertCountEquals(0)
        rule.onAllNodesWithText("gemma", substring = true, ignoreCase = true).assertCountEquals(0)
        rule.onNodeWithText("Download").performClick()
        val options = "Options for Qwen3.5 0.8B"
        rule.waitUntil(TIMEOUT) { rule.onAllNodes(hasContentDescription(options)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Ready").assertIsDisplayed()
        rule.onNodeWithContentDescription(options).performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.onNodeWithText("(533 MB)", substring = true).assertIsDisplayed()
        assertTrue(titleModel.ready(root))
        rule.onNodeWithText("Remove").performClick()
        waitForText("Download")
        assertFalse(titleModel.directory(root).exists())
    }

    @Test fun settingsRowExplainsWhyThePhoneCannotDownload() {
        models.probe = { PhoneMemory(5.5, 2.0, 0.5) }
        rule.setContent {
            ZirmetoTheme(darkTheme = false) { SummarySettings(models, preview = false) { models.install(titleModel) } }
        }
        waitForText("Not enough storage space to download the title model.")
        rule.onAllNodesWithText("Download").assertCountEquals(0)
        models.probe = { PhoneMemory(3.5, 0.5, 4.0) }
        runBlocking { models.refresh() }
        waitForText("Not enough free memory to create titles right now.")
        rule.onAllNodesWithText("Download").assertCountEquals(0)
    }

    @Test fun leftoverSummaryFilesOfferOnlyRemoval() {
        val gemma = phoneModels.first()
        File(gemma.directory(root).apply { mkdirs() }, "import.part").writeText("partial")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val hidden = listOf(
            R.string.ui_summary_import,
            R.string.ui_action_import,
            R.string.ui_summary_limited,
            R.string.ui_summary_disk,
        ).map(context::getString)
        val name = gemma.artifacts.single().name
        rule.setContent {
            ZirmetoTheme(darkTheme = false) { SummarySettings(models, preview = false) { models.install(titleModel) } }
        }
        waitForText(name)
        // Too little memory, too little storage, then enough of both to import.
        for ((ram, disk) in listOf(2.0 to 40.0, 10.0 to 2.0, 10.0 to 40.0)) {
            models.probe = { PhoneMemory(16.0, ram, disk) }
            runBlocking { models.refresh() }
            waitForText("Download")
            hidden.forEach { rule.onAllNodesWithText(it).assertCountEquals(0) }
        }
        rule.onNodeWithContentDescription("Options for $name").performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.onNodeWithText("Remove").performClick()
        rule.waitUntil(TIMEOUT) { rule.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty() }
        assertFalse(gemma.directory(root).exists())
    }

    @Test fun lockedSettingsHidesFreshOfferAndLeftoverSummaryListsOnlyItself() {
        assertTrue(models.offered(ModelFiles(eligible = setOf(titleModel.id)), offer = false).isEmpty())
        assertEquals(listOf(titleModel), models.offered(ModelFiles(partial = setOf(titleModel.id)), offer = false))
        assertEquals(listOf(titleModel), models.offered(ModelFiles(operation = titleModel.id), offer = false))
        val gemma = phoneModels.first()
        assertEquals(listOf(gemma), models.offered(ModelFiles(partial = setOf(gemma.id)), offer = false))

        runBlocking(Dispatchers.IO) { models.refresh() }
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                SummarySettings(models, preview = false, offer = false) { models.install(titleModel) }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("Qwen3.5 0.8B").assertCountEquals(0)
        rule.onAllNodesWithText("Download").assertCountEquals(0)
        rule.onAllNodesWithText("Cancel").assertCountEquals(0)
    }

    @Test fun lockedSettingsKeepsRemoveForInstalledTitleModel() {
        runBlocking(Dispatchers.IO) { install() }
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                SummarySettings(models, preview = false, offer = false) { models.install(titleModel) }
            }
        }
        waitForText("Ready")
        rule.onNodeWithText("Qwen3.5 0.8B").assertIsDisplayed()
        rule.onAllNodesWithText("Download").assertCountEquals(0)
        val options = "Options for Qwen3.5 0.8B"
        rule.onNodeWithContentDescription(options).performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.onNodeWithText("Remove").performClick()
        rule.waitUntil(TIMEOUT) { rule.onAllNodesWithText("Qwen3.5 0.8B").fetchSemanticsNodes().isEmpty() }
        rule.onAllNodesWithText("Download").assertCountEquals(0)
        assertFalse(titleModel.directory(root).exists())
    }

    @Test fun lockedSettingsKeepsCancelWhileDownloadingAndRemoveForPartialFiles() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        onFetch = {
            started.countDown()
            release.await(TIMEOUT, TimeUnit.MILLISECONDS)
        }
        try {
            models.install(titleModel)
            assertTrue(started.await(TIMEOUT, TimeUnit.MILLISECONDS))
            rule.setContent {
                ZirmetoTheme(darkTheme = false) {
                    SummarySettings(models, preview = false, offer = false) { models.install(titleModel) }
                }
            }
            waitForText("Cancel")
            rule.onNodeWithText("Qwen3.5 0.8B").assertIsDisplayed()
            rule.onAllNodesWithText("Download").assertCountEquals(0)
            rule.onNodeWithText("Cancel").performClick()
            val options = "Options for Qwen3.5 0.8B"
            rule.waitUntil(TIMEOUT) {
                rule.onAllNodes(hasContentDescription(options)).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onAllNodesWithText("Download").assertCountEquals(0)
            rule.onAllNodesWithText("Cancel").assertCountEquals(0)

            models.probe = { PhoneMemory(5.5, 2.0, 0.5) }
            runBlocking(Dispatchers.IO) { models.refresh() }
            rule.waitForIdle()
            rule.onAllNodesWithText("Download").assertCountEquals(0)
            rule.onAllNodesWithText("Not enough storage space to download the title model.").assertCountEquals(0)

            rule.onNodeWithContentDescription(options).performClick()
            rule.onNodeWithText("Remove…").performClick()
            rule.onNodeWithText("Remove").performClick()
            rule.waitUntil(TIMEOUT) { rule.onAllNodesWithText("Qwen3.5 0.8B").fetchSemanticsNodes().isEmpty() }
            assertFalse(titleModel.directory(root).exists())
        } finally {
            release.countDown()
        }
    }

    @Test fun guideHidesUninstalledTitleWhileLockedButShowsUnlockedAndInstalled() = runBlocking(Dispatchers.IO) {
        assertNull(graph.guide(pending = false).first().title)
        graph.settings.unlockExperimental()
        assertEquals(ModelStatusUi.NotDownloaded, graph.guide(pending = false).first().title?.status)
        install()
        graph.settings.setExperimentalFeatures(false)
        assertEquals(ModelStatusUi.Ready, graph.guide(pending = false).first().title?.status)
    }

    private fun waitForText(text: String) =
        rule.waitUntil(TIMEOUT) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private class RecordingSession : SummarySession {
        var model: String? = null
        var path: String? = null
        var launch: LlamaLaunch? = null
        val requests = CopyOnWriteArrayList<LlmRequest>()

        override fun load(path: String, launch: LlamaLaunch) {
            this.path = path
            this.launch = launch
        }

        override fun complete(request: LlmRequest): LlmCompletion {
            requests += request
            return LlmCompletion("""{"candidates": ["Apollo launch"], "best_title": "Orion billing migration"}""")
        }

        override fun stop() = Unit
        override fun close() = Unit
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
