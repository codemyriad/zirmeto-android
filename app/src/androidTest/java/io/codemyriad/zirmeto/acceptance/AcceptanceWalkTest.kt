package io.codemyriad.zirmeto.acceptance

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.view.View
import android.view.inspector.WindowInspector
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.os.LocaleListCompat
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.MainActivity
import io.codemyriad.zirmeto.ScriptedModels
import io.codemyriad.zirmeto.ScriptedModels.Step
import io.codemyriad.zirmeto.TestHooks
import io.codemyriad.zirmeto.ZirmetoTestRunner
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.flows.Flows
import io.codemyriad.zirmeto.flows.Flows.awaitUi
import io.codemyriad.zirmeto.flows.Flows.liveNodes
import io.codemyriad.zirmeto.flows.Flows.tapWord
import io.codemyriad.zirmeto.flows.Flows.text
import io.codemyriad.zirmeto.flows.Flows.waitForUi
import io.codemyriad.zirmeto.flows.Flows.waitGone
import io.codemyriad.zirmeto.flows.Flows.waitKeyboardClosed
import io.codemyriad.zirmeto.flows.Flows.waitShown
import io.codemyriad.zirmeto.flows.Flows.waitShownLive
import io.codemyriad.zirmeto.processing.StartOrigin
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.RecordingWarning
import io.codemyriad.zirmeto.recording.inProgress
import io.codemyriad.zirmeto.test.Manual
import io.codemyriad.zirmeto.ui.components.ActiveWordStart
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale
import io.codemyriad.zirmeto.ui.R as UiR

/**
 * The acceptance walk through every board on emulator-5554 (P12, docs/development.md "Acceptance walk"). Screenshots
 * require API 29+ and hardware-accelerated window roots. It saves a
 * screenshot of each board as `<scratch root>/acceptance/NN-board.png` and, when the test ends, copies them to
 * `files/acceptance-out/<label>/`, where `scripts/acceptance-walk.sh` collects them.
 *
 * - [realModels] runs with the installed models. It seeds notes through the real repositories and the coordinator:
 *   one transcription to Done, two saved voices from it, a second transcription that runs during the walk, a third
 *   one paused, one queued, one in the trash, one Audio only, and two document copies, one with an audio byte
 *   flipped (Not verified) and one with a damaged manifest (Can't read transcript). Then it drives [MainActivity]
 *   through the Library, Recording, Transcribing, Read & listen, Name a speaker, Note actions, Saved voices, Settings,
 *   Trash and the Paused, Not verified, Unreadable and Storage almost full banners.
 * - [downloadScreens] runs on an empty model root (`-e emptyModelRoot true`) with [ScriptedModels] as the fetcher, so
 *   nothing is downloaded: Model download, Downloading 46 %, Checking 80 %, No connection, Not enough storage and
 *   File check failed.
 *
 * Arguments: `-e acceptanceLabel NAME` names the output folder, and [realModels] skips without it;
 * `-e acceptanceLanguage TAG` switches the app language first and back to the phone language at the end, both through
 * the App language sheet of Settings (`it`, `fr`, `pt-BR`, …). The night mode is set by the script.
 */
@Manual
class AcceptanceWalkTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private val graph get() = Flows.graph
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val label get() = arguments.getString(ARG_LABEL)?.takeIf { it.matches(LABEL) } ?: "run"
    private val language get() = arguments.getString(ARG_LANGUAGE)?.takeIf { it.matches(LANGUAGE_TAG) }
    private val shots get() = File(graph.paths.root, "acceptance")
    private var languageChanged = false

    @Before fun setUp() {
        Background.grant(Manifest.permission.RECORD_AUDIO)
        runBlocking {
            graph.ready.await()
            Background.reset()
            TestHooks.reset()
            graph.awaitCatalogue().voices.forgetEveryone()
        }
        shots.deleteRecursively()
        shots.mkdirs()
        // Activity/VM loading can outlive catalogue readiness; never press Back before the first Library frame.
        val import = rule.text(UiR.string.ui_library_import)
        rule.waitShown(hasText(import) or hasContentDescription(import))
    }

    @After fun tearDown() {
        try {
            runBlocking {
                val recording = graph.recording
                if (recording.state.value.inProgress) recording.finish()
                recording.state.await("The recording ends", FINISH_MS) { !it.inProgress }
                recording.dismissEnded()
                TestHooks.reset()
                // Reset clears the fake gate; release afterwards so a failed progress assertion can unwind.
                if (ZirmetoTestRunner.emptyModelRoot) ScriptedModels.release()
                Background.reset()
                graph.awaitCatalogue().voices.forgetEveryone()
            }
        } finally {
            if (languageChanged) {
                // The walk ends on the phone language through Settings; this is only for a walk that failed.
                rule.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList()) }
            }
            val out = File(Background.context.filesDir, "$OUT/$label")
            shots.listFiles().orEmpty().forEach { it.copyTo(File(out, it.name), overwrite = true) }
            Log.i(TAG, "Copied ${shots.listFiles().orEmpty().size} screenshots to $out")
        }
    }

    // Part A: the installed models. ---------------------------------------------------------------------------------

    @Test fun realModels() {
        // It skips without its script: it imports, transcribes, records and enrols voices with the installed models.
        assumeTrue("Run the real-model walk with -e $ARG_LABEL NAME", arguments.containsKey(ARG_LABEL))
        assumeFalse("Run the real-model walk without emptyModelRoot", ZirmetoTestRunner.emptyModelRoot)
        language?.let(::useLanguage)
        val notes = seed()

        // 00 All meetings: ongoing work stays in its row, without a separate progress/privacy card.
        library()
        see(WEEKLY)
        see(rule.text(UiR.string.ui_badge_queued))
        see(rule.text(UiR.string.ui_all_meetings))
        shot("00-library")

        recording()
        transcribing()
        readAndListen(notes.done)
        pausedAndNaming()
        trust(VERIFY_COPY, UiR.string.ui_banner_trust_not_verified_body, "10-states-not-verified")
        trust(DAMAGED_COPY, UiR.string.ui_banner_trust_unreadable_title, "10-states-unreadable")
        settingsVoicesAndTrash()

        // The recording made at the start ends now, from the Library.
        library()
        graph.recording.finish()
        runBlocking {
            graph.recording.state.await("The recording is saved", FINISH_MS) { it is RecordingState.Ended }
        }
        if (language != null) chooseLanguage(rule.text(UiR.string.ui_settings_language_phone), null)
    }

    /** The notes of the walk, oldest first, and the jobs that run, pause and wait in the queue. */
    private fun seed(): Seeded = runBlocking {
        val catalogue = graph.awaitCatalogue()
        suspend fun note(asset: String, title: String): String {
            val id = Background.import(Background.assetCopy(asset))
            catalogue.notes.rename(id, title)
            return id
        }
        // Imported documents keep the title inside them.
        Background.import(notVerifiedCopy())
        Background.import(damagedCopy())
        val trashed = note("generated/acceptance-x3.wav", TEST_RECORDING)
        note("fleurs-it-short.m4a", VOICE_MEMO)
        val paused = note("generated/acceptance-x8.wav", BOARD_REVIEW)
        val done = note("fleurs-it-short.wav", SUPPLIER_CALL)
        val queued = note("generated/acceptance-x2.wav", INTERVIEW)
        val running = note("generated/acceptance-x23.wav", WEEKLY)
        graph.processing.moveToTrash(trashed)

        // One transcription to Done, and its speaker saved twice with the same print: two voices that sound the
        // same, so that a later draft asks instead of naming automatically (the VoiceMatcher margin rule).
        graph.processing.transcribe(done, JobKind.TRANSCRIBE, StartOrigin.SCREEN)
        val sealed = awaitDocument(done)
        val variant = checkNotNull(sealed.defaultId)
        val speaker = sealed.selected(variant)!!.transcript!!.words.first().speaker
        catalogue.documents.relabel(done, mapOf(speaker to ANNA))
        // The last enrolment keeps the note's link, so Anna Ricci, the speaker's label, lists this note.
        val first = catalogue.voices.enrol(done, variant, speaker, null, PAOLO)
        assertNotNull("The first transcription has a print", first)
        assertNotNull(catalogue.voices.enrol(done, variant, speaker, null, ANNA))

        // A transcription paused after its first words.
        graph.processing.transcribe(paused, JobKind.TRANSCRIBE, StartOrigin.SCREEN)
        awaitDraftWords(paused, "The paused note has a completed draft window")
        assertTrue(graph.processing.stop(paused))
        catalogue.jobs.queue().await("The note is paused with a checkpoint") { rows ->
            rows.any {
                it.job.noteId == paused && it.job.state == JobState.PAUSED && it.job.doneMs > 0 && it.job.words > 0
            }
        }

        // The long note runs during the walk; the short one waits behind it.
        graph.processing.transcribe(running, JobKind.TRANSCRIBE, StartOrigin.SCREEN)
        graph.processing.transcribe(queued, JobKind.TRANSCRIBE, StartOrigin.SCREEN)
        awaitDraftWords(running, "The long note shows draft words")
        Seeded(done = done, paused = paused, running = running)
    }

    private suspend fun awaitDraftWords(noteId: String, message: String) {
        graph.processing.state.await(message) { state ->
            val phase = state.running?.takeIf { it.noteId == noteId }?.phase as? JobPhase.Transcribing
            phase != null && phase.progress.doneMs > 0 && phase.draft.words.isNotEmpty()
        }
    }

    private data class Seeded(val done: String, val paused: String, val running: String)

    /** 01 Recording for 8 s, then the Storage almost full banner, then back minimises; the recording goes on. */
    private fun recording() {
        rule.onNode(hasContentDescription(rule.text(UiR.string.ui_library_record_description))).performClick()
        // Mount the route and let its onEnter start capture before awaiting the recorder.
        see(rule.text(UiR.string.ui_recording_finish))
        runBlocking {
            graph.recording.state.await("The recording starts", START_MS) { it is RecordingState.Active }
            graph.recording.state.await("Eight seconds are captured", START_MS + CAPTURE_MS) {
                it is RecordingState.Active && it.elapsedMs >= CAPTURE_MS
            }
        }
        see(rule.text(UiR.string.ui_recording_hint), substring = true)
        shot("01-recording")

        // Storage almost full: the recording sees about 12 minutes of space at the rate its file grows.
        TestHooks.recordingFreeBytes = { directory ->
            val elapsed = (graph.recording.state.value as? RecordingState.Active)?.elapsedMs ?: 0
            val bytes = directory.listFiles().orEmpty().sumOf { it.length() }
            val rate = if (elapsed > 0) bytes * MS_PER_S / elapsed else 0
            Limits.MIN_RECORDING_FREE_BYTES + rate * LOW_SPACE_S
        }
        runBlocking {
            graph.recording.state.await("The recording warns about storage", START_MS) {
                (it as? RecordingState.Active)?.warning is RecordingWarning.StorageLow
            }
        }
        see(prefix(UiR.string.ui_banner_rec_storage_low_title))
        see(rule.text(UiR.string.ui_banner_rec_storage_low_body))
        shot("10-states-storage-low")
        TestHooks.recordingFreeBytes = null
        runBlocking {
            graph.recording.state.await("The warning ends", START_MS) {
                it is RecordingState.Active && it.warning == null
            }
        }

        Espresso.pressBack()
        see(rule.text(UiR.string.ui_library_recording_tap))
        assertTrue("Back minimises", graph.recording.state.value is RecordingState.Active)
    }

    /**
     * 02 Transcribing: the running note with its draft. Auto-follow keeps the end of the draft in view, so when the
     * draft is taller than the list, the transcript heading has scrolled away and is not composed.
     * The walk scrolls the list back to the header, as a reader does, which pauses auto-follow.
     */
    private fun transcribing() {
        openRow(WEEKLY)
        see(rule.text(UiR.string.ui_tx_stop_keep))
        val header = hasText(rule.text(UiR.string.ui_tx_transcript))
        val toHeader = { rule.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(header) }
        rule.waitForUi("Not shown: the draft header", SEE_MS) { runCatching { toHeader() }.isSuccess }
        see(rule.text(UiR.string.ui_tx_transcript))
        shot("02-transcribing")
        library()
    }

    /** 03 Read & listen with a word playing, then 06 Note actions. */
    private fun readAndListen(noteId: String) {
        openRow(SUPPLIER_CALL)
        val document = runBlocking { documentOf(noteId) }
        val words = document.selected(null)!!.transcript!!.words
        val word = words.first { it.text.filter(Char::isLetter).length >= WORD_LETTERS }
        val letters = word.text.filter(Char::isLetter)
        see(ANNA)
        rule.waitShown(hasText(letters, substring = true), unmerged = true)
        // The player opens when the screen does; a tap before it is ready seeks nothing.
        val playback = graph.playback.state
        runBlocking {
            playback.await("The player opens the note", PLAYER_MS) { it.noteId == noteId && it.durationMs > 0 }
            val playing = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                playback.await("The word tap starts playback from \"$letters\"", PLAYER_MS) {
                    it.noteId == noteId && it.playing
                }
            }
            rule.onAllNodes(hasText(letters, substring = true), useUnmergedTree = true).onFirst().tapWord(letters)
            playing.await()
        }
        // The screen shows it: the Pause button and a position past the start of the word. The player redraws every
        // frame while it plays, so these checks read the screen live instead of waiting for it to go idle.
        rule.waitShownLive(hasContentDescription(rule.text(UiR.string.ui_player_pause)))
        runBlocking {
            playback.await("The position passes \"$letters\"", PLAYER_MS) {
                it.noteId == noteId && it.playing && it.positionMs > word.startMs
            }
        }
        // The transcript shows it: one word is highlighted, from the tapped word on and not past the position.
        rule.waitForUi("A word from \"$letters\" on is highlighted: ${graph.playback.state.value}", PLAYER_MS) {
            val position = graph.playback.state.value.positionMs
            val highlighted = SemanticsMatcher("The active word starts in ${word.startMs}..$position ms") { node ->
                node.config.getOrNull(ActiveWordStart)?.let { it in word.startMs..position } == true
            }
            rule.liveNodes(unmerged = true).count(highlighted::matches) == 1
        }
        shot("03-read-and-listen", waitForIdle = false)
        val captured = graph.playback.state.value
        assertTrue("Playback is active in the Read & listen screenshot: $captured", captured.playing)
        Log.i(TAG, "Read & listen shot at $captured")
        rule.runOnUiThread { graph.playback.pause() }

        rule.onNode(hasContentDescription(rule.text(UiR.string.ui_note_more_actions))).performClick()
        see(rule.text(UiR.string.ui_actions_export))
        see(rule.text(UiR.string.ui_actions_document_info))
        shot("06-note-actions-and-export")
        Espresso.pressBack()
        rule.waitGone(hasText(rule.text(UiR.string.ui_actions_export)))
        library()
    }

    /** The Paused banner, then 04 Name a speaker on the paused draft: "Anna" asks about Anna Ricci. */
    private fun pausedAndNaming() {
        openRow(BOARD_REVIEW)
        // Loading the draft can scroll to its words. Wait for it before positioning the banner screenshot.
        val placeholder = rule.text(UiR.string.ui_speaker_label, NUMBER).substringBefore(NUMBER.toString())
        val speaker = hasContentDescription(placeholder, substring = true) and hasClickAction()
        rule.waitShown(speaker)
        val bannerBody = rule.text(UiR.string.ui_banner_tx_paused_body)
        val list = rule.onAllNodes(hasScrollToNodeAction()).onFirst()
        list.performScrollToNode(hasText(bannerBody))
        see(prefix(UiR.string.ui_banner_tx_paused_title))
        see(bannerBody)
        shot("10-states-paused")

        list.performScrollToNode(speaker)
        rule.onAllNodes(speaker).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        val save = hasText(rule.text(UiR.string.ui_sp_save)) and hasClickAction()
        rule.waitShown(save)
        see(rule.text(UiR.string.ui_sp_remember_title))
        rule.onAllNodes(hasSetTextAction()).onLast().performTextReplacement(FIRST_NAME)
        see(rule.text(UiR.string.ui_sp_duplicate_notice, ANNA))
        see(rule.text(UiR.string.ui_sp_same_person))
        // Board 04 shows the sheet without the keyboard.
        Espresso.closeSoftKeyboard()
        rule.waitKeyboardClosed(save)
        shot("04-name-a-speaker")
        val cancel = hasText(rule.text(UiR.string.ui_action_cancel)) and hasClickAction()
        rule.onAllNodes(cancel).onLast().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitGone(save)
        library()
    }

    /** A trust banner of a document copy: [expected] shows on its note. */
    private fun trust(title: String, expected: Int, name: String) {
        openRow(title)
        see(rule.text(expected))
        shot(name)
        library()
    }

    /** 08 Settings, 07 Saved voices, 09 Trash. */
    private fun settingsVoicesAndTrash() {
        rule.onNode(hasContentDescription(rule.text(UiR.string.ui_library_settings))).performClick()
        see(rule.text(UiR.string.ui_settings_models), ignoreCase = true)
        see(rule.text(UiR.string.ui_settings_model_ready))
        shot("08-settings")

        val voices = hasText(rule.text(UiR.string.ui_settings_voices)) and hasClickAction()
        rule.waitShown(voices)
        rule.onNode(voices).performScrollTo().performClick()
        see(ANNA)
        see(PAOLO)
        see(rule.text(UiR.string.ui_voices_footnote_made_on))
        shot("07-saved-voices")
        Espresso.pressBack()

        val trash = hasText(rule.text(UiR.string.ui_settings_trash)) and hasClickAction()
        rule.waitShown(trash)
        rule.onNode(trash).performScrollTo().performClick()
        see(TEST_RECORDING)
        see(rule.text(UiR.string.ui_trash_restore))
        see(rule.text(UiR.string.ui_trash_intro))
        shot("09-trash")
        Espresso.pressBack()
        library()
    }

    // Part B: the download screens on an empty model root. ----------------------------------------------------------

    @Test fun downloadScreens() {
        assumeTrue("Run the download walk with -e emptyModelRoot true", ZirmetoTestRunner.emptyModelRoot)
        language?.let(::useLanguage)
        runBlocking {
            val id = Background.import(Background.assetCopy("fleurs-it-short.wav"))
            graph.awaitCatalogue().notes.rename(id, SUPPLIER_CALL)
        }
        library()
        // Exercise the optional Parakeet download separately from the default setup.
        rule.onNode(hasContentDescription(rule.text(UiR.string.ui_library_settings))).performClick()
        val parakeet = hasText("Parakeet Ultra") and hasClickAction()
        rule.waitShown(parakeet)
        rule.onNode(parakeet).performClick()

        // 05 Model download: Settings requests only the missing speech model, with its pinned catalog size.
        see(rule.text(UiR.string.ui_models_title))
        val speech = ModelPlan.of { false }.missing.single { it.part == ModelPart.SPEECH }
        see(ModelCatalog.decimalMegabytesCeil(speech.downloadBytes).toString(), substring = true)
        see(rule.text(UiR.string.ui_part_speech))
        val unrelated = hasText(rule.text(UiR.string.ui_part_speakers)) or hasText(rule.text(UiR.string.ui_part_voices))
        assertTrue(
            "Optional speech download excludes speaker and voice models",
            rule.onAllNodes(unrelated).fetchSemanticsNodes().isEmpty(),
        )
        shot("05-model-download")

        ScriptedModels.script(
            Step.Progress(DOWNLOAD_PERCENT, verifying = false),
            Step.Progress(CHECK_PERCENT, verifying = true),
            Step.Fail(Failure.DOWNLOAD, online = false),
            Step.Fail(Failure.SPACE, online = true),
            Step.Fail(Failure.VERIFY, online = true),
        )
        val start = hasText(rule.text(UiR.string.ui_models_download), substring = true) and hasClickAction()
        rule.onNode(start).performClick()
        // Standalone consent returns to Settings; progress/error banners belong to Library.
        library()

        see(rule.text(UiR.string.ui_part_downloading_speech, DOWNLOAD_PERCENT), timeoutMs = Flows.JOB_MS)
        shot("10-states-downloading")
        ScriptedModels.release()
        see(rule.text(UiR.string.ui_banner_dl_checking_title, CHECK_PERCENT), timeoutMs = Flows.JOB_MS)
        rule.waitShown(hasContentDescription(rule.text(UiR.string.ui_library_record_description)))
        shot("10-states-checking")
        ScriptedModels.release()

        see(rule.text(UiR.string.ui_banner_dl_no_connection_title), timeoutMs = Flows.JOB_MS)
        see(rule.text(UiR.string.ui_banner_dl_no_connection_body))
        shot("10-states-no-connection")
        clickAction(UiR.string.ui_action_retry)
        see(rule.text(UiR.string.ui_banner_dl_no_space_title), timeoutMs = Flows.JOB_MS)
        see(prefix(UiR.string.ui_banner_dl_no_space_body))
        shot("10-states-no-space")
        clickAction(UiR.string.ui_action_retry)
        see(rule.text(UiR.string.ui_banner_dl_file_check_title), timeoutMs = Flows.JOB_MS)
        see(rule.text(UiR.string.ui_banner_dl_file_check_body))
        shot("10-states-file-check")
        // A real fetcher would leave .part files; a finished install would leave a marker.
        val modelRoot = graph.paths.modelRoot
        val written = modelRoot.walkTopDown().filter { it.isFile }.map { it.relativeTo(modelRoot).path }.toList()
        assertEquals("No file was written in the model root", emptyList<String>(), written)
        assertEquals("Every part is still missing", ModelPart.entries.toList(), ModelPlan.of(modelRoot).parts)
        library()
        if (language != null) chooseLanguage(rule.text(UiR.string.ui_settings_language_phone), null)
    }

    // Helpers. -------------------------------------------------------------------------------------------------------

    /** Waits until [text] shows, in a text or a content description (merged rows describe their children). */
    private fun see(text: String, substring: Boolean = true, ignoreCase: Boolean = false, timeoutMs: Long = SEE_MS) {
        val matcher = hasText(text, substring = substring, ignoreCase = ignoreCase) or
            hasContentDescription(text, substring = substring, ignoreCase = ignoreCase)
        Log.i(TAG, "Waiting for $text")
        rule.waitShown(matcher, timeoutMs = timeoutMs, unmerged = true)
    }

    /** The text of [id] before its first argument: "Paused at " of "Paused at %1$s of %2$s". */
    private fun prefix(id: Int): String = rule.text(id, MARK, MARK).substringBefore(MARK)

    /** Clicks the banner action [id] (the last one on screen: the banner's own, not a header button). */
    private fun clickAction(id: Int) {
        val action = hasText(rule.text(id)) and hasClickAction()
        rule.waitShown(action)
        rule.onAllNodes(action).onLast().performSemanticsAction(SemanticsActions.OnClick)
    }

    /**
     * Goes back until the Library shows, and scrolls it to the top. Its bottom bar (Import audio) is always on screen;
     * the search header stays pinned above the list.
     */
    private fun library() {
        toLibrary()
        val settings = hasContentDescription(rule.text(UiR.string.ui_library_settings))
        rule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(0)
        rule.waitShown(settings)
    }

    private fun toLibrary() {
        val import = rule.text(UiR.string.ui_library_import)
        val library = hasText(import) or hasContentDescription(import)
        val back = hasContentDescription(rule.text(UiR.string.ui_back_to_library)) or
            hasContentDescription(rule.text(UiR.string.ui_back_to_settings))
        repeat(BACK_TRIES) {
            var atLibrary = false
            // A slow Library frame must never be interpreted as permission to press Back out of the activity.
            rule.awaitUi(SEE_MS) {
                val nodes = rule.onAllNodes(library or back).fetchSemanticsNodes()
                atLibrary = nodes.any(library::matches)
                atLibrary || nodes.any(back::matches)
            }
            if (atLibrary) return
            rule.onNode(back).performSemanticsAction(SemanticsActions.OnClick)
        }
        rule.waitShown(library)
    }

    /**
     * Scrolls the Library to the row of [title] and opens it. A row has a long click (the actions sheet), which its
     * "· Resume" suffix and the progress banner do not have. The click is a semantics action: after the scroll the
     * row can sit under the bottom bar, where a touch would reach the Record button.
     */
    private fun openRow(title: String) {
        val row = hasContentDescription(title, substring = true) and hasClickAction() and
            SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        rule.waitShown(hasScrollToNodeAction())
        rule.waitForUi("The Library lays out $title") {
            runCatching { rule.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(row) }.isSuccess
        }
        rule.waitShown(row)
        rule.onAllNodes(row).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitShown(hasContentDescription(rule.text(UiR.string.ui_back_to_library)))
    }

    /** Switches the app to [tag] through the App language sheet of Settings, by the language's own name. */
    private fun useLanguage(tag: String) {
        val name = LANGUAGE_NAMES[tag] ?: error("$tag is not an app language")
        chooseLanguage(name, Locale.forLanguageTag(tag).language)
    }

    /**
     * Opens the App language sheet in Settings, picks [choice] and goes back to the Library. [language] is the app
     * language it gives (null: the phone's); the activity is created again with it.
     */
    private fun chooseLanguage(choice: String, language: String?) {
        library()
        rule.onNode(hasContentDescription(rule.text(UiR.string.ui_library_settings))).performClick()
        // The App language row names the current choice; it is the first button under the header.
        val names = LANGUAGE_NAMES.values + rule.text(UiR.string.ui_settings_language_phone)
        val row = hasClickAction() and !isSelectable() and names.map { hasText(it) }.reduce { a, b -> a or b }
        rule.waitShown(row)
        rule.onAllNodes(row).onFirst().performClick()
        val option = hasText(choice) and isSelectable()
        rule.waitShown(option)
        rule.onNode(option).performClick()
        languageChanged = language != null
        waitForLanguage(language)
        rule.waitShown(hasText(rule.text(UiR.string.ui_settings_language), ignoreCase = true))
        library()
    }

    /** Waits until the app locales and the activity have [language] (null: the phone's, no app locales). */
    private fun waitForLanguage(language: String?) {
        rule.waitForUi("The app language is ${language ?: "the phone's"}") {
            val locales = AppCompatDelegate.getApplicationLocales()
            val shown = runCatching { rule.activity.resources.configuration.locales[0].language }.getOrNull()
            if (language == null) locales.isEmpty else locales[0]?.language == language && shown == language
        }
    }

    /** Saves the screen after the visible windows submit a frame. Playback stays live for Read & listen. */
    private fun shot(name: String, waitForIdle: Boolean = true) {
        if (waitForIdle) rule.waitForIdle()
        awaitDrawnFrame(name)
        val bitmap = checkNotNull(Background.instrumentation.uiAutomation.takeScreenshot()) { "No screenshot" }
        File(shots, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it) }
        bitmap.recycle()
        Log.i(TAG, "Screenshot $name")
    }

    /** Includes dialog and sheet windows when collecting the roots to capture. */
    private fun awaitDrawnFrame(name: String) {
        val roots = rule.runOnUiThread {
            val activityRoot = rule.activity.window.decorView
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WindowInspector.getGlobalWindowViews()
                    .filter { it.isShown && it.windowVisibility == View.VISIBLE }
                    .ifEmpty { listOf(activityRoot) }
            } else {
                listOf(activityRoot)
            }
        }
        awaitDrawnFrames(roots, name, STILL_MS)
    }

    /** Waits for the note's job to end with a verified document, and returns it. */
    private suspend fun awaitDocument(noteId: String): ZirmetoDocument {
        graph.awaitCatalogue().notes.library().await("The job seals a verified document") { rows ->
            rows.any { it.id == noteId && it.jobState == null && it.documentState == DocumentState.OK }
        }
        return documentOf(noteId)
    }

    private suspend fun documentOf(noteId: String): ZirmetoDocument {
        val row = checkNotNull(graph.awaitCatalogue().notes.rowBlocking(noteId))
        return ZirmetoDocument.read(File(graph.paths.note(noteId), row.audioFile))
    }

    /** A document whose last audio byte is flipped: its Ogg page check fails, so the audio cannot be verified. */
    private fun notVerifiedCopy(): File {
        val file = Flows.meetingDocument(VERIFY_COPY)
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        check(ZirmetoDocument.read(file).documentState == DocumentState.UNVERIFIED) { "The copy is not unverified" }
        return file
    }

    /** A document whose manifest checksum is changed: the Zirmeto data cannot be read, the audio still plays. */
    private fun damagedCopy(): File {
        val file = Flows.meetingDocument(DAMAGED_COPY)
        val bytes = file.readBytes()
        val tag = MANIFEST_SHA.toByteArray(Charsets.US_ASCII)
        val at = (0..bytes.size - tag.size).first { start -> tag.indices.all { bytes[start + it] == tag[it] } }
        val digit = at + tag.size
        bytes[digit] = (if (bytes[digit] == '0'.code.toByte()) '1' else '0').code.toByte()
        file.writeBytes(bytes)
        val state = ZirmetoDocument.read(file).documentState
        check(state == DocumentState.INVALID_METADATA) { "The damaged copy reads as $state" }
        return file
    }

    private companion object {
        const val TAG = "AcceptanceWalk"
        const val ARG_LABEL = "acceptanceLabel"
        const val ARG_LANGUAGE = "acceptanceLanguage"
        const val OUT = "acceptance-out"
        val LABEL = Regex("[A-Za-z0-9-]{1,32}")

        const val WEEKLY = "Weekly product sync"
        const val INTERVIEW = "Interview — Marta"
        const val SUPPLIER_CALL = "Call with supplier"
        const val BOARD_REVIEW = "Board review prep"
        const val VOICE_MEMO = "Voice memo"
        const val TEST_RECORDING = "Test recording"
        const val VERIFY_COPY = "Contract call copy"
        const val DAMAGED_COPY = "Damaged export"
        const val ANNA = "Anna Ricci"
        const val PAOLO = "Paolo Ferri"
        const val FIRST_NAME = "Anna"

        /** The app languages by their own names, as the App language sheet shows them (never translated). */
        val LANGUAGE_NAMES = mapOf(
            "en" to "English",
            "it" to "Italiano",
            "fr" to "Français",
            "es" to "Español",
            "pt-BR" to "Português (Brasil)",
            "pt-PT" to "Português (Portugal)",
        )
        val LANGUAGE_TAG = Regex("[a-z]{2}(-[A-Z]{2})?")
        const val MANIFEST_SHA = "CASSINI_PAYLOAD_SHA256="
        const val MARK = "\u0000"
        const val NUMBER = 987

        const val DOWNLOAD_PERCENT = 46
        const val CHECK_PERCENT = 80
        const val WORD_LETTERS = 6
        const val START_MS = 20_000L
        const val CAPTURE_MS = 8_000L
        const val FINISH_MS = 30_000L
        const val SEE_MS = 20_000L
        const val PLAYER_MS = 60_000L
        const val STILL_MS = 10_000L
        const val BACK_TRIES = 3
        const val MS_PER_S = 1_000L
        const val LOW_SPACE_S = 12 * 60L
        const val PNG_QUALITY = 100
    }
}

private suspend fun <T : Any> Flow<T>.await(
    message: String,
    timeoutMs: Long = Background.WAIT_MS,
    matches: (T) -> Boolean,
) {
    withTimeoutOrNull(timeoutMs) { first(matches) }
        ?: throw AssertionError("$message (waited ${timeoutMs / 1_000} s)")
}
