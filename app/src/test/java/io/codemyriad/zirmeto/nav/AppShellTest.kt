package io.codemyriad.zirmeto.nav

import android.Manifest
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.BackEventCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.GraphFactory
import io.codemyriad.zirmeto.MainActivity
import io.codemyriad.zirmeto.ZirmetoApplication
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.notes.ImportOutcome
import io.codemyriad.zirmeto.playback.FakePlayer
import io.codemyriad.zirmeto.recording.FakeCaptureSource
import io.codemyriad.zirmeto.recording.FakeConsent
import io.codemyriad.zirmeto.recording.FakePlatform
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.testing.MainDispatchEvents
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * The whole app on Robolectric: [MainActivity] over an [AppGraph] on a scratch root, with fakes for the microphone
 * and the audio player, and no model download (docs/design/ui.md sections 9 and 11, docs/architecture.md section 6). It checks back
 * (a sheet, then the search, then the screen), the minimised recording, the predictive back callback, the
 * edge-to-edge insets, the system bars of each screen and the TalkBack semantics of the Note screen.
 *
 * The Accessibility Test Framework checks do not run under Robolectric (P2); the device test
 * `flows/AccessibilityChecksTest` runs them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class AppShellTest {
    private val folder = TemporaryFolder()
    private val app: ZirmetoApplication = ApplicationProvider.getApplicationContext()
    private val platform = FakePlatform()

    /** Installs the scratch graph before the activity starts and closes it after the test. */
    private val graphRule = object : ExternalResource() {
        override fun before() {
            val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
            ZirmetoApplication.graphFactory = GraphFactory { context, _ ->
                AppGraph(
                    context,
                    AppGraph.Config(
                        paths = paths,
                        fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                        network = { false },
                        audioPlayer = { FakePlayer(clock = { 0L }, durationMs = PLAYER_DURATION_MS) },
                        recording = AppGraph.RecordingHooks(
                            capture = FakeCaptureSource(),
                            platform = platform,
                            consent = FakeConsent(),
                        ),
                    ),
                )
            }
            platform.controller = { app.graph.recording }
            shadowOf(app as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            runBlocking {
                withTimeout(TIMEOUT_MS) { app.graph.ready.await() }
                // The voices question (D103) is covered by NoteViewModelTest; here it would sit over every meeting.
                app.graph.settings.answerVoicesQuestion(null)
            }
        }

        override fun after() {
            // Runs the main looper while it waits: the player's work ends on the main thread.
            app.graph.close { shadowOf(Looper.getMainLooper()).idle() }
            ZirmetoApplication.graphFactory = null
        }
    }

    private val mainEvents = MainDispatchEvents()
    private val rule = createAndroidComposeRule<MainActivity>()

    @get:Rule val chain: RuleChain =
        RuleChain.outerRule(NoUncaughtCoroutines()).around(folder).around(mainEvents).around(graphRule).around(rule)

    @Test fun backupExportUsesTheExistingSelectionAndSurvivesRecreation() {
        importDocument()
        rule.onNodeWithContentDescription("Settings").performClick()
        waitFor(hasText("Backup"))
        rule.onNodeWithText("Backup").performClick()
        waitFor(hasText("Export All as ZIP…"))
        rule.onNodeWithText("Export All as ZIP…").performScrollTo().performClick()
        val selected = app.getString(io.codemyriad.zirmeto.R.string.export_zip_selected)
        waitFor(hasText(selected))
        waitFor(hasText(TITLE))
        rule.onNodeWithText(TITLE).assertExists()
        rule.activityRule.scenario.recreate()
        waitFor(hasText(selected))
        waitFor(hasText(TITLE))
        rule.onNodeWithText(TITLE).assertExists()
        rule.onNodeWithText("Cancel").performClick()
        waitGone(hasText(selected))
        rule.onNodeWithText("Backup").assertExists()
    }

    @Test fun backClosesTheSheetThenTheSearchThenLeavesTheNote() {
        importDocument()
        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        // The Note state is built off the main thread, so each step waits for the state that the one before makes.
        rule.onNodeWithContentDescription("Search in transcript").performClick()
        waitFor(hasSetTextAction())
        rule.onNode(hasSetTextAction()).performTextInput("so")
        waitFor(SPEAKER_2)
        rule.onNode(SPEAKER_2).performClick()
        waitFor(hasText("Save"))

        Espresso.pressBack()
        waitGone(hasText("Save"))
        rule.onNodeWithContentDescription("Close search").assertExists()

        Espresso.pressBack()
        waitGone(hasContentDescription("Close search"))
        waitFor(FIND_BUTTON)

        Espresso.pressBack()
        waitGone(FIND_BUTTON)
        rule.onNodeWithContentDescription("Settings").assertExists()
        rule.onNodeWithText(TITLE).assertExists()
    }

    @Test fun recordingLinkWhileIdleShowsLibraryWithoutStartingTheMicrophone() {
        shadowOf(app as Application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        rule.onNodeWithContentDescription("Settings").performClick()
        waitFor(hasText("Backup"))

        openRecordingLink()

        rule.onNodeWithContentDescription(RECORD).assertExists()
        assertEquals(RecordingState.Idle, app.graph.recording.state.value)
    }

    @Test fun recordingLinkReturnsToTheSameActiveRecording() {
        val started = startRecording()
        Espresso.pressBack()
        waitFor(hasText("Tap to return"))

        openRecordingLink()

        waitFor(hasText("Stop"))
        assertEquals(started.noteId, (app.graph.recording.state.value as RecordingState.Active).noteId)
    }

    @Test fun allMeetingsFromRecordingNotificationReturnsToLibraryPastSettings() {
        startRecording()
        Espresso.pressBack()
        waitFor(hasText("Tap to return"))
        rule.onNodeWithContentDescription("Settings").performClick()
        waitFor(hasText("Backup"))

        openRecordingLink()
        waitFor(hasText("Stop"))

        rule.onNodeWithText("All meetings").performClick()
        waitFor(hasText("Tap to return"))
        rule.onNodeWithText("Backup").assertDoesNotExist()
    }

    private fun openRecordingLink() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("zirmeto://recording"))
        rule.activityRule.scenario.onActivity { activity ->
            // MainActivity replaces its intent. ActivityScenario tracks teardown by the original launch intent.
            val launchIntent = activity.intent
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
            activity.intent = launchIntent
        }
        rule.waitForIdle()
    }

    private fun startRecording(): RecordingState.Active {
        shadowOf(app as Application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        // The Library state is built off the main thread: wait for the loaded Library.
        waitFor(hasContentDescription(RECORD))
        rule.onNodeWithContentDescription(RECORD).performClick()
        // Mount RecordingRoute and run its onEnter before blocking the test thread for the controller event.
        rule.waitForIdle()
        val started = runBlocking {
            withTimeout(TIMEOUT_MS) {
                app.graph.recording.state.first { it is RecordingState.Active || it is RecordingState.Ended }
            }
        }
        assertTrue("the recording starts: $started", started is RecordingState.Active)
        waitFor(hasText("Stop"))
        return started as RecordingState.Active
    }

    @Test fun backOnRecordingMinimisesItAndTheLibraryShowsTheCard() {
        startRecording()
        Espresso.pressBack()
        waitGone(hasText("Stop"))
        rule.onNodeWithText("Tap to return").assertExists()
        assertTrue("the recording continues", app.graph.recording.state.value is RecordingState.Active)

        rule.onNodeWithText("Tap to return").performClick()
        waitFor(hasText("Stop"))
    }

    @Test fun anEmptySearchDoesNotSurviveAMeetingRoundTrip() {
        importDocument()
        rule.onNode(hasSetTextAction()).performClick()
        rule.onNodeWithContentDescription("Close search").assertExists()
        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        Espresso.pressBack()
        waitFor(hasContentDescription("Settings"))
        rule.onNode(hasSetTextAction()).assertIsNotFocused()
        rule.onNodeWithContentDescription("Settings").assertIsDisplayed()
        rule.onNodeWithContentDescription("Close search").assertDoesNotExist()
    }

    @Test fun theAppUsesPredictiveBackAndTheLibraryLeavesBackToTheSystem() {
        // Robolectric does not set the ApplicationInfo flag, so the merged manifest it runs with is read instead.
        val attribute = "enableOnBackInvokedCallback"
        assertEquals("android:$attribute", "true", mergedManifestApplication(attribute))
        val dispatcher = rule.activity.onBackPressedDispatcher
        // The root takes no back, so the system animates back to home.
        rule.runOnIdle { assertFalse(dispatcher.hasEnabledCallbacks()) }
        // Navigation3 entering the Library must not focus Search (the empty Library has none once it has loaded, QA
        // 25 Nov) or hide Settings.
        rule.onAllNodes(hasSetTextAction() and isFocused()).assertCountEquals(0)
        rule.onNodeWithContentDescription("Settings").assertIsDisplayed().performClick()
        rule.onNode(hasText("Language", ignoreCase = true)).assertExists()
        rule.runOnIdle { assertTrue("NavDisplay takes back above the root", dispatcher.hasEnabledCallbacks()) }
        Espresso.pressBack()
        rule.onNode(hasText("Language", ignoreCase = true)).assertDoesNotExist()
        rule.runOnIdle { assertFalse(dispatcher.hasEnabledCallbacks()) }
    }

    @Test fun theScreensDrawEdgeToEdgeAndPadForTheSystemBars() {
        val content = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_PX, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAVIGATION_PX))
            .build()
        rule.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(content, insets) }
        rule.waitForIdle()

        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val record = rule.onNodeWithContentDescription("Record a new meeting").fetchSemanticsNode().boundsInRoot.bottom
        val settings = rule.onNodeWithContentDescription("Settings").fetchSemanticsNode().boundsInRoot
        val density = rule.activity.resources.displayMetrics.density
        // The board puts Record 24 dp above the bottom; the navigation bar adds its height.
        val gap = root.bottom - record
        assertTrue("Record sits ${gap}px above the bottom", abs(gap - (NAVIGATION_PX + BOTTOM_DP * density)) < 2f)
        assertTrue("the header starts below the status bar", settings.top >= STATUS_PX)
    }

    @Test fun eachScreenSetsItsSystemBarIcons() {
        assertEquals(true, darkIcons())
        rule.onNodeWithContentDescription("Settings").performClick()
        rule.onNode(hasText("Language", ignoreCase = true)).assertExists()
        assertEquals(true, darkIcons())
        Espresso.pressBack()

        shadowOf(app as Application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        rule.onNodeWithContentDescription(RECORD).performClick()
        waitFor(hasText("Stop"))
        assertEquals("Recording follows the light app theme (D130)", true, darkIcons())
        Espresso.pressBack()
        waitFor(hasText("Tap to return"))
        assertEquals(true, darkIcons())
    }

    @Config(qualifiers = "+night")
    @Test
    fun theDarkThemeHasLightBarIcons() {
        rule.onNodeWithContentDescription("Settings").assertExists()
        assertEquals(false, darkIcons())
    }

    @Test fun transcriptWordsAreNotLinksAndSpeakerLabelsAreSpokenButtons() {
        importDocument()
        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        waitFor(SPEAKER_2)
        // Both the inline metadata control and the turn control expose the same full spoken action.
        for (name in listOf("Speaker 2", "Ada")) {
            val speakers = rule.onAllNodes(hasContentDescription(name, substring = true))
            speakers.assertCountEquals(2)
            val descriptions = mutableSetOf<String>()
            for (index in 0 until 2) {
                val speaker = speakers[index]
                speaker.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                val config = speaker.fetchSemanticsNode().config
                assertEquals("Name this speaker", config.getOrNull(SemanticsActions.OnClick)?.label)
                val description = config[SemanticsProperties.ContentDescription].single()
                descriptions += description
                assertTrue("the label says when speech starts: $description", description.contains("$name, at "))
            }
            val turnDescription = descriptions.single { it.startsWith("$name, at ") }
            assertEquals(setOf(turnDescription, "Name this speaker · $turnDescription"), descriptions)
        }

        // The words are not links: the paragraph maps a tap position to a word, with no child node per word.
        val paragraph = rule.onNode(hasText(SECOND_TURN), useUnmergedTree = true).fetchSemanticsNode()
        val links = paragraph.children.count { it.config.contains(SemanticsProperties.LinkTestMarker) }
        assertEquals(0, links)
    }

    /** An attribute of `<application>` in the merged manifest of this test run (AGP's test_config.properties). */
    private fun mergedManifestApplication(attribute: String): String {
        val config = Properties()
        javaClass.classLoader!!.getResourceAsStream("com/android/tools/test_config.properties").use(config::load)
        val manifest = File(config.getProperty("android_merged_manifest"))
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val application = factory.newDocumentBuilder().parse(manifest).getElementsByTagName("application").item(0)
        return (application as Element).getAttributeNS(ANDROID_NS, attribute)
    }

    private fun waitFor(matcher: SemanticsMatcher) = waitUntilNodes(matcher) { it.isNotEmpty() }

    private fun waitGone(matcher: SemanticsMatcher) = waitUntilNodes(matcher) { it.isEmpty() }

    /**
     * Waits until the nodes of [matcher] meet [condition], waking on main coroutine posts and Compose snapshot
     * applications. The synchronized semantics query drains pending composition and layout work.
     */
    private fun waitUntilNodes(matcher: SemanticsMatcher, condition: (List<SemanticsNode>) -> Boolean) {
        try {
            mainEvents.await(TIMEOUT_MS, rule.mainClock.scheduler) {
                rule.mainClock.advanceTimeByFrame()
                condition(rule.onAllNodes(matcher).fetchSemanticsNodes())
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Timed out checking nodes matching $matcher", timeout)
        }
    }

    private fun darkIcons(): Boolean {
        rule.waitForIdle()
        val window = rule.activity.window
        return WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars
    }

    @Test fun aViewedFileOpensItsNoteInTheRecreatedActivity() {
        val uri = Uri.fromFile(writeDocument()).toString()
        app.graph.viewedImports.start(uri)
        // A rotation or a language change while the file imports: the new activity opens the note.
        rule.activityRule.scenario.recreate()
        waitFor(FIND_BUTTON)
        runBlocking {
            withTimeout(TIMEOUT_MS) { app.graph.viewedImports.ready.first { it.isEmpty() } }
        }
    }

    @Test fun aConfigurationChangeKeepsTheNotePlayer() {
        importDocument()
        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        val playback = app.graph.playback
        // The player opens after the first turns draw. Main dispatches deliver the Note ViewModel's work.
        rule.waitForIdle()
        mainEvents.await(TIMEOUT_MS) { playback.state.value.noteId != null }
        assertFalse("The note is prepared", playback.state.value.failed)
        val noteId = checkNotNull(playback.state.value.noteId)
        val seen = CopyOnWriteArrayList<String?>()
        val watch = app.graph.appScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            playback.state.collect { seen += it.noteId }
        }

        try {
            rule.activityRule.scenario.recreate()
            waitFor(FIND_BUTTON)
            rule.waitForIdle()
            assertEquals(noteId, playback.state.value.noteId)
            assertTrue("the player was not left: $seen", seen.all { it == noteId })
        } finally {
            watch.cancel()
        }
    }

    @Test fun openingAndClosingANoteKeepsTheLibraryVisibleWhileMorphing() {
        importDocument()
        rule.waitForIdle()

        rule.mainClock.autoAdvance = false
        rule.onNodeWithText(TITLE).performClick()
        rule.mainClock.advanceTimeBy(100)
        shadowOf(Looper.getMainLooper()).idle()
        // Both Library ("Settings") and Note are in the composition while the container morphs open.
        rule.onNodeWithContentDescription("Settings").assertExists()

        rule.mainClock.autoAdvance = true
        waitFor(FIND_BUTTON)
        rule.onNodeWithContentDescription("Settings").assertDoesNotExist()

        rule.mainClock.autoAdvance = false
        Espresso.pressBack()
        rule.mainClock.advanceTimeBy(100)
        shadowOf(Looper.getMainLooper()).idle()
        // Both Library ("Settings") and Note ("Search in transcript") stay visible while morphing back into the row.
        rule.onNodeWithContentDescription("Settings").assertExists()
        rule.onNodeWithContentDescription("Search in transcript").assertExists()

        rule.mainClock.autoAdvance = true
        waitGone(FIND_BUTTON)
        rule.onNodeWithContentDescription("Settings").assertExists()
        rule.onNodeWithText(TITLE).assertExists()
    }

    /**
     * QA 25 Nov, unfolded (a foldable's inner screen): the Library stays on the left and what it opens shows in the
     * right pane: the meeting (also while it transcribes: Transcribing is a mode of the same screen), then Settings in
     * its place. Back from Settings leaves the Library alone, not the meeting under it.
     */
    @Config(qualifiers = "w841dp-h701dp-xhdpi")
    @Test
    fun aWideWindowShowsTheLibraryBesideWhatItOpens() {
        importDocument()
        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        rule.onNodeWithTag("list-pane").assertExists()
        rule.onNodeWithTag("detail-pane").assertExists()
        rule.onNodeWithTag("meeting-title").assertExists()
        // The Library is still there, placed and usable, beside the meeting.
        rule.onNodeWithContentDescription("Record a new meeting").assertExists()
        rule.onNodeWithContentDescription("Settings").performClick()
        waitGone(FIND_BUTTON)
        waitFor(hasText("Export all meetings"))
        rule.onNodeWithContentDescription("Record a new meeting").assertExists()

        Espresso.pressBack()
        waitGone(hasText("Export all meetings"))
        rule.onNodeWithTag("meeting-title").assertDoesNotExist()
        rule.onNodeWithContentDescription("Record a new meeting").assertExists()
    }

    /** D130: active recording opens in the tablet detail pane alongside the Library sidebar. */
    @Config(qualifiers = "w841dp-h701dp-xhdpi")
    @Test
    fun aWideWindowShowsActiveRecordingInDetailPaneBesideLibrary() {
        startRecording()
        rule.onNodeWithTag("list-pane").assertExists()
        rule.onNodeWithTag("detail-pane").assertExists()
        rule.onNodeWithTag("recording-status-strip").assertExists()
        rule.onNodeWithTag("meeting-title").assertExists()
        rule.onNodeWithContentDescription("Settings").assertExists()
    }

    @Test fun closingANoteMovesTheLibraryBackInsteadOfComposingItAgain() {
        importDocument()
        rule.waitForIdle()
        val settings = libraryNodeId()

        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        // Under a settled note the Library is composed but not placed: no node of it is reachable.
        rule.onNodeWithContentDescription("Settings").assertDoesNotExist()
        rule.onNodeWithContentDescription("Record a new meeting").assertDoesNotExist()

        Espresso.pressBack()
        waitGone(FIND_BUTTON)
        rule.waitForIdle()
        // The same layout node: the Library moved between scenes, it was not disposed and composed again.
        assertEquals(settings, libraryNodeId())
    }

    @Test fun aCancelledPredictiveBackKeepsTheNoteAndACommittedOneMovesTheLibraryBack() {
        importDocument()
        rule.waitForIdle()
        val settings = libraryNodeId()
        rule.onNodeWithText(TITLE).performClick()
        waitFor(FIND_BUTTON)
        val dispatcher = rule.activity.onBackPressedDispatcher

        rule.runOnIdle {
            dispatcher.dispatchOnBackStarted(backEvent(0f))
            dispatcher.dispatchOnBackProgressed(backEvent(HALF))
        }
        rule.waitForIdle()
        // Mid-gesture the Library shows under the shrinking note.
        rule.onNodeWithContentDescription("Settings").assertExists()
        rule.onNodeWithContentDescription("Search in transcript").assertExists()
        rule.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        waitGone(hasContentDescription("Settings"))
        rule.onNodeWithContentDescription("Search in transcript").assertExists()

        rule.runOnIdle {
            dispatcher.dispatchOnBackStarted(backEvent(0f))
            dispatcher.dispatchOnBackProgressed(backEvent(HALF))
            dispatcher.onBackPressed()
        }
        waitGone(FIND_BUTTON)
        rule.waitForIdle()
        assertEquals(settings, libraryNodeId())
    }

    @Test fun backLeavesANoteOpenedFromSearchResultsAndKeepsTheQuery() {
        importDocument()
        rule.onNode(hasSetTextAction()).performTextInput(QUERY)
        waitFor(hasText(TITLE))
        rule.onNodeWithText(TITLE).performClick()
        // A result opens its note with the query in the note's own search, beyond the retained Library bar.
        val field = hasContentDescription("Search in transcript") and hasSetTextAction()
        waitFor(field)
        rule.onNode(field).assert(hasText(QUERY))
        rule.waitForIdle()

        // The Library's own back handler (it clears the query) is off while the note covers it: back closes the
        // note's search, then the note.
        Espresso.pressBack()
        waitFor(FIND_BUTTON)
        Espresso.pressBack()
        waitGone(FIND_BUTTON)
        rule.onNode(hasSetTextAction()).assert(hasText(QUERY))
    }

    /** The node id of the Library's Settings button, which is the same while its layout node lives. */
    private fun libraryNodeId(): Int = rule.onNodeWithContentDescription("Settings").fetchSemanticsNode().id

    private fun backEvent(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    /** A sealed two-speaker document over the FLEURS clip, imported as ACTION_VIEW does; Library shows its row. */
    private fun importDocument() {
        val uri = Uri.fromFile(writeDocument()).toString()
        val outcome = runBlocking { withTimeout(TIMEOUT_MS) { app.graph.notices.imports.start(uri).await() } }
        assertTrue("imported: $outcome", outcome is ImportOutcome.Created)
        waitFor(hasText(TITLE))
    }

    /** The document of [importDocument], written to a scratch folder. */
    private fun writeDocument(): File {
        val fixture = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")
        val document = File(folder.newFolder(), "meeting.opus")
        val words = listOf(
            Word("S1", 0, 400, "hello"),
            Word("S1", 450, 900, "to"),
            Word("S1", 950, 1_400, "everyone"),
            Word("S2", 2_000, 2_400, "so"),
            Word("S2", 2_450, 2_900, "start"),
            Word("S2", 2_950, 3_400, "now"),
        )
        ZirmetoDocument.create(
            fixture,
            Transcript(words, language = "it"),
            TITLE,
            JSONObject().put("engine", "test"),
            null,
            mapOf("S1" to "Ada"),
            document,
        )
        return document
    }

    private companion object {
        /** The label of the second speaker as its own node (merged tree). */
        val SPEAKER_2 = hasContentDescription("Speaker 2", substring = true)

        // The Find text field has the same spoken label; only the button acknowledges that Find has closed.
        val FIND_BUTTON = hasContentDescription("Search in transcript") and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val TITLE = "Meeting"
        const val QUERY = "Meet"
        const val HALF = 0.5f
        const val SECOND_TURN = "so start now"
        const val TIMEOUT_MS = 10_000L

        // The bottom bar Record button (its label is merged into this description); the empty Library has no banner Record.
        const val RECORD = "Record a new meeting"
        const val PLAYER_DURATION_MS = 60_000L
        const val STATUS_PX = 60
        const val NAVIGATION_PX = 96
        const val BOTTOM_DP = 24
    }
}
