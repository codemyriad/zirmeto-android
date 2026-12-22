package io.codemyriad.zirmeto.note

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.data.checkpoint.DraftTranscript
import io.codemyriad.zirmeto.data.db.NoteMomentEntity
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.notes.TranscriptFormat
import io.codemyriad.zirmeto.data.voices.SavedVoice
import io.codemyriad.zirmeto.data.voices.SavedVoices
import io.codemyriad.zirmeto.data.voices.UnenrolOutcome
import io.codemyriad.zirmeto.data.voices.UnenrolRollback
import io.codemyriad.zirmeto.data.voices.VoiceBinding
import io.codemyriad.zirmeto.data.voices.VoiceProblem
import io.codemyriad.zirmeto.engine.job.BatteryLine
import io.codemyriad.zirmeto.engine.job.DraftState
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.engine.job.RunningProgress
import io.codemyriad.zirmeto.engine.job.Step
import io.codemyriad.zirmeto.engine.job.TimeLeft
import io.codemyriad.zirmeto.library.CLOCK
import io.codemyriad.zirmeto.nav.ModelDownloadKey
import io.codemyriad.zirmeto.nav.NoteKey
import io.codemyriad.zirmeto.nav.NoteStart
import io.codemyriad.zirmeto.notices.TrashedNote
import io.codemyriad.zirmeto.playback.PlaybackState
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.components.SnackbarKind
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.format.ProgressHeadline
import io.codemyriad.zirmeto.ui.note.DocumentKindUi
import io.codemyriad.zirmeto.ui.note.ExportKind
import io.codemyriad.zirmeto.ui.note.MergeEvent
import io.codemyriad.zirmeto.ui.note.NameSheetEvent
import io.codemyriad.zirmeto.ui.note.NoteAction
import io.codemyriad.zirmeto.ui.note.NoteDialog
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteSheet
import io.codemyriad.zirmeto.ui.note.NoteSubtitleUi
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.note.PlaybackAnchor
import io.codemyriad.zirmeto.ui.note.ReadOnlyReason
import io.codemyriad.zirmeto.ui.note.RememberReason
import io.codemyriad.zirmeto.ui.note.SaveState
import io.codemyriad.zirmeto.ui.note.TranscribeRowUi
import io.codemyriad.zirmeto.ui.note.TrustUi
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import io.codemyriad.zirmeto.engine.job.ProgressHeadline as EngineHeadline

/** The Note ViewModel over fake ports (features.md sections 3, 4 and 6; ui.md section 7). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Suppress("LargeClass") // one test per Note screen behaviour
class NoteViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val ports = FakeNotePorts()
    private val saved = SavedStateHandle()
    private val effects = mutableListOf<NoteEffect>()
    private val recentWords = RecentWords()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.viewModel(
        query: String? = null,
        visible: Boolean = true,
        start: NoteStart? = null,
        notePorts: NotePorts = ports,
        handle: SavedStateHandle = saved,
    ): NoteViewModel {
        val viewModel = NoteViewModel(handle, NoteKey(NOTE, query, start), notePorts, CLOCK, dispatcher, recentWords)
        backgroundScope.launch { viewModel.state.collect {} }
        // Unconfined: advanceUntilIdle does not wait for background work, so the effects are taken at once.
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.effects.collect { effects += it } }
        viewModel.onVisible(visible)
        advanceUntilIdle()
        return viewModel
    }

    private fun NoteViewModel.now(): NoteUiState = state.value

    private fun TestScope.send(viewModel: NoteViewModel, vararg events: NoteEvent) {
        for (event in events) {
            viewModel.onEvent(event)
            advanceUntilIdle()
        }
    }

    @Test fun missingSpeakerModelOffersItsSizedDownloadWithoutRetranscribing() = runTest(dispatcher) {
        val initial = documentNote()
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(speakerCount = 1, speakersToldApart = false) },
            speakers = initial.speakers.take(1),
        )
        ports.wordRows.value = WORDS.map { it.copy(speaker = "a") }
        ports.voiceModelReady.value = false
        ports.notices.value = ports.notices.value.copy(
            speakerModel = ModelStatus.Missing(consented = false),
        )
        val viewModel = viewModel()
        val banner = viewModel.now().banners.single { it.kind == BannerKind.TX_SPEAKERS_MISSING }
        assertEquals(listOf(BannerAction.DOWNLOAD), banner.actions)
        assertEquals(ModelCatalog.speakerBytes, banner.args.bytes)
        assertTrue(ports.calls.none { it.startsWith("transcribe:") })
        send(viewModel, NoteEvent.BannerAction(banner.id, BannerAction.DOWNLOAD))
        assertEquals(
            NoteEffect.OpenModelDownload(ModelDownloadKey(NOTE, part = ModelPart.SPEAKERS)),
            effects.last(),
        )
        assertTrue("opening consent does not queue or download", ports.calls.none { it.startsWith("transcribe:") })
    }

    @Test fun speakerOptOutHidesFailureAndDownloadOffersUntilReenabled() = runTest(dispatcher) {
        val initial = documentNote()
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(speakerCount = 1, speakersToldApart = false) },
            speakers = initial.speakers.take(1),
        )
        ports.wordRows.value = WORDS.map { it.copy(speaker = "a") }
        ports.notices.value = ports.notices.value.copy(speakerSeparationEnabled = false)
        val vm = viewModel()
        for (model in listOf(ModelStatus.Ready, ModelStatus.Missing(false))) {
            ports.notices.value = ports.notices.value.copy(speakerModel = model)
            advanceUntilIdle()
            assertTrue(
                vm.now().banners.none {
                    it.kind == BannerKind.TX_ONE_VOICE || it.kind == BannerKind.TX_SPEAKERS_MISSING
                },
            )
        }
        ports.notices.value = ports.notices.value.copy(speakerSeparationEnabled = true)
        advanceUntilIdle()
        assertEquals(BannerKind.TX_SPEAKERS_MISSING, vm.now().banners.single().kind)
    }

    @Test fun aSuccessfulSingleSpeakerPassDoesNotOfferAModelOrRetry() = runTest(dispatcher) {
        val initial = documentNote()
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(speakerCount = 1) },
            speakers = initial.speakers.take(1),
        )
        ports.wordRows.value = WORDS.map { it.copy(speaker = "a") }
        ports.notices.value = ports.notices.value.copy(
            speakerModel = ModelStatus.Ready,
        )
        assertTrue(viewModel().now().banners.isEmpty())
    }

    @Test fun theNoteReplacesItsOneVoiceOfferWithSpeakerModelProgress() = runTest(dispatcher) {
        val initial = documentNote()
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(speakerCount = 1, speakersToldApart = false) },
            speakers = initial.speakers.take(1),
        )
        ports.wordRows.value = WORDS.map { it.copy(speaker = "a") }
        ports.notices.value = ports.notices.value.copy(speakerModel = ModelStatus.Missing(false))
        val viewModel = viewModel()
        assertEquals(BannerKind.TX_SPEAKERS_MISSING, viewModel.now().banners.single().kind)

        ports.notices.value = ports.notices.value.copy(speakerModel = ModelStatus.Downloading(25, 160, 640))
        advanceUntilIdle()
        val downloading = viewModel.now().banners.single()
        assertEquals(BannerKind.DL_DOWNLOADING, downloading.kind)
        assertEquals(25, downloading.args.percent)
        assertEquals(160L, downloading.args.bytes)
        assertEquals(640L, downloading.args.bytes2)
        assertTrue(downloading.actions.isEmpty())

        ports.notices.value = ports.notices.value.copy(speakerModel = ModelStatus.Verifying(75))
        advanceUntilIdle()
        val checking = viewModel.now().banners.single()
        assertEquals(BannerKind.DL_CHECKING, checking.kind)
        assertEquals(75, checking.args.percent)
        assertTrue(checking.actions.isEmpty())
        assertTrue(ports.calls.none { it.startsWith("transcribe:") })
    }

    @Test fun changedAudioCannotUseTheAutomaticSpeakerDownloadPass() = runTest(dispatcher) {
        val initial = documentNote(DocumentState.STALE_AUDIO)
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(speakerCount = 1, speakersToldApart = false) },
            speakers = initial.speakers.take(1),
        )
        ports.notices.value = ports.notices.value.copy(speakerModel = ModelStatus.Missing(false))
        val viewModel = viewModel()
        val offer = viewModel.now().banners.single { it.kind == BannerKind.TX_SPEAKERS_MISSING }
        assertTrue(offer.actions.isEmpty())
        send(viewModel, NoteEvent.BannerAction(offer.id, BannerAction.DOWNLOAD))
        assertTrue(effects.none { it is NoteEffect.OpenModelDownload })
        assertTrue(ports.calls.none { it.startsWith("transcribe:") })
    }

    @Test fun noWordsNeverOffersTheSpeakerModel() = runTest(dispatcher) {
        val initial = documentNote()
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(wordCount = 0, speakerCount = 1, speakersToldApart = false) },
        )
        ports.wordRows.value = emptyList()
        ports.notices.value = ports.notices.value.copy(speakerModel = ModelStatus.Missing(false))
        assertTrue(
            viewModel().now().banners.none {
                it.kind == BannerKind.TX_SPEAKERS_MISSING || it.kind == BannerKind.TX_ONE_VOICE
            },
        )
    }

    // Opening. --------------------------------------------------------------------------------------------------

    @Test
    fun aDocumentOpensFromTheCacheWithoutReadingTheFile() = runTest(dispatcher) {
        val viewModel = viewModel()
        val state = viewModel.now()
        assertEquals(NoteMode.Reading, state.mode)
        assertEquals("Weekly sync", state.title)
        assertEquals(
            "The scrolling header uses cached recording metadata",
            NoteSubtitleUi(DayLabel.Today, java.time.LocalTime.of(9, 0), 4_000),
            state.subtitle,
        )
        assertEquals(TrustUi.VERIFIED, state.chips?.trust)
        assertEquals(3, state.chips?.speakers)
        assertNull("one variant: no version chip", state.chips?.version)
        assertEquals(listOf("w0", "w2", "w3", "w5"), state.turns.map { it.id })
        assertEquals(SpeakerNameUi.Placeholder(2, "Speaker 2"), state.turns[1].name)
        assertEquals(setOf("refreshIfStale", "words:0", "openPlayer:document.opus"), ports.calls.toSet())
        assertEquals("one page of words is enough for six words", 1, ports.calls.count { it.startsWith("words") })
        assertFalse("Document info reads the file only when asked", "documentFacts" in ports.calls)
        assertEquals(4_000L, state.playback?.durationMs)
    }

    /** "No speech" on the Note screen (docs/ui-fidelity.md, device follow-up 5) only for a loaded version of 0 words. */
    @Test
    fun aDocumentWithNoWordsSaysSoOnlyWhenItsTranscriptHasLoaded() = runTest(dispatcher) {
        assertFalse("A document with words", viewModel().now().noWords)
        ports.wordRows.value = emptyList()
        ports.details.value = documentNote().let { d -> d.copy(variants = d.variants.map { it.copy(wordCount = 0) }) }
        advanceUntilIdle()
        val state = viewModel().now()
        assertEquals(NoteMode.Reading, state.mode)
        assertTrue(state.turns.isEmpty())
        assertTrue("A document with no words", state.noWords)
        ports.details.value = documentNote(state = DocumentState.UNREADABLE)
            .let { d -> d.copy(variants = d.variants.map { it.copy(wordCount = 0, readable = false) }) }
        advanceUntilIdle()
        assertFalse("A transcript that cannot be read", viewModel().now().noWords)
    }

    @Test
    fun anEmptyPlaceholderKeepsTheVersionPickerAndWaitsForExplicitTranscription() = runTest(dispatcher) {
        ports.wordRows.value = emptyList()
        val note = documentNote()
        val pending = note.variants.first().copy(kind = VariantKind.PLACEHOLDER, wordCount = 0, speakerCount = 0)
        val done = pending.copy(variantId = "v2", ordinal = 1, isDefault = false, kind = VariantKind.NO_SPEECH)
        ports.details.value = note.copy(variants = listOf(pending, done))
        val viewModel = viewModel()
        val state = viewModel.now()
        assertEquals(NoteMode.Reading, state.mode)
        assertEquals(2, state.chips?.version?.count)
        assertFalse(state.noWords)
        assertTrue(ports.calls.none { it.startsWith("transcribe:") })
        val banner = state.banners.single { it.kind == BannerKind.PLAIN_AUDIO }
        assertEquals(listOf(BannerAction.TRANSCRIBE_AGAIN), banner.actions)
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_TEXT))
        viewModel.onExportTarget("content://picked/placeholder")
        advanceUntilIdle()
        assertEquals("No transcript yet", ports.exports.single().emptyText)
        send(viewModel, NoteEvent.BannerAction(banner.id, BannerAction.TRANSCRIBE_AGAIN))
        assertTrue("transcribe:TRANSCRIBE_AGAIN" in ports.calls)
    }

    @Test
    fun theRestOfALongTranscriptLoadsAfterTheFirstTurnsAreShown() = runTest(dispatcher) {
        ports.wordRows.value = List(NoteViewModel.FIRST_PAGE + 50) { i ->
            WordEntity(NOTE, "v1", i, i * 100L, i * 100L + 80, if (i / 30 % 2 == 0) "a" else "c", "w$i")
        }
        val viewModel = NoteViewModel(saved, NoteKey(NOTE), ports, CLOCK, dispatcher, recentWords)
        backgroundScope.launch { viewModel.state.collect {} }
        viewModel.onVisible(true)
        runCurrent()
        assertEquals("the first page only", 1, ports.calls.count { it.startsWith("words") })
        assertFalse("the player waits for the first turns", ports.calls.any { it.startsWith("openPlayer") })
        val firstWords = viewModel.now().turns.sumOf { it.words.size }
        assertEquals(NoteViewModel.FIRST_PAGE, firstWords)

        viewModel.onTurnsShown()
        runCurrent()
        assertEquals(2, ports.calls.count { it.startsWith("words") })
        assertEquals(NoteViewModel.FIRST_PAGE + 50, viewModel.now().turns.sumOf { it.words.size })
        assertTrue(ports.calls.any { it.startsWith("openPlayer") })
    }

    @Test
    fun aLaterOpenOfTheSameVersionReadsNoWords() = runTest(dispatcher) {
        val first = viewModel()
        assertEquals(1, ports.calls.count { it.startsWith("words") })
        val turns = first.now().turns.map { it.id }
        ports.calls.clear()

        val later = viewModel()
        assertEquals(turns, later.now().turns.map { it.id })
        assertFalse("the words come from the process memory", ports.calls.any { it.startsWith("words") })

        // A changed document (a new signature) reads its words again.
        ports.details.value = ports.details.value?.let { it.copy(note = it.note.copy(documentSignature = "1:3:def")) }
        advanceUntilIdle()
        assertTrue(ports.calls.any { it.startsWith("words") })
    }

    @Test
    fun leavingTheScreenLeavesThePlayer() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.onVisible(false)
        advanceUntilIdle()
        assertEquals("leavePlayer", ports.calls.last())
        viewModel.onVisible(true)
        advanceUntilIdle()
        assertEquals("openPlayer:document.opus", ports.calls.last())
    }

    @Test
    fun aScreenLeftBeforeItsFirstTurnsDoesNotOpenThePlayer() = runTest(dispatcher) {
        val viewModel = viewModel(visible = false)
        ports.calls.clear()
        viewModel.onVisible(true)
        runCurrent()
        assertFalse("the player waits for the first turns", ports.calls.any { it.startsWith("openPlayer") })

        viewModel.onVisible(false)
        advanceUntilIdle()
        assertFalse("the left screen does not open the player", ports.calls.any { it.startsWith("openPlayer") })
        assertFalse("no player was open, so none is left", "leavePlayer" in ports.calls)

        viewModel.onVisible(true)
        viewModel.onTurnsShown()
        advanceUntilIdle()
        assertEquals(1, ports.calls.count { it.startsWith("openPlayer") })
    }

    @Test
    fun aScreenClearedWhileThePlayerPreparesLeavesThePlayer() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        ports.openGate = gate
        val store = ViewModelStore()
        val created = NoteViewModel(saved, NoteKey(NOTE), ports, CLOCK, dispatcher, recentWords)
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = checkNotNull(modelClass.cast(created))
        }
        val viewModel = ViewModelProvider(store, factory)[NoteViewModel::class.java]
        backgroundScope.launch { viewModel.state.collect {} }
        viewModel.onVisible(true)
        viewModel.onTurnsShown()
        runCurrent()
        assertEquals(1, ports.calls.count { it.startsWith("openPlayer") })

        // Back during the prepare: the ViewModel is cleared, and onCleared finds no player yet.
        viewModel.onVisible(false)
        store.clear()
        runCurrent()
        ports.calls.clear()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("the open that ends after the clear leaves the player", listOf("leavePlayer"), ports.calls)
    }

    // Modes. ----------------------------------------------------------------------------------------------------

    @Test
    fun theModeFollowsTheJobAndTheDocument() = runTest(dispatcher) {
        val viewModel = viewModel()
        ports.setJob(job(JobState.QUEUED, JobKind.TRANSCRIBE_AGAIN), ahead = 2)
        advanceUntilIdle()
        assertEquals(NoteMode.Queued(2, overDocument = true), viewModel.now().mode)
        assertEquals("the sealed transcript stays under the Queued card", 4, viewModel.now().turns.size)
        assertNotNull(viewModel.now().subtitle)

        val draft = DraftState(
            words = listOf(Word("s1", 0, 400, "Before"), Word("s2", 500, 900, "draft")),
            labels = emptyMap(),
            automatic = emptySet(),
            suggestions = emptyList(),
            tentativeFromMs = 600,
            namingOpen = true,
        )
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft))
        advanceUntilIdle()
        val running = viewModel.now()
        val mode = running.mode as NoteMode.Processing
        assertEquals(ProgressHeadline.FINDING_WORDS, mode.card.headline)
        assertEquals(40, mode.card.percent)
        val texts = running.turns.flatMap { turn -> turn.words.map { it.text } }
        assertEquals("the draft replaces the sealed transcript", listOf("Before", "draft"), texts)
        assertEquals("the second word ends after tentativeFromMs", 0, running.turns[1].unsettledFrom)
        assertNull("Transcribing has no player", running.playback)
        assertNull(running.chips)
        assertEquals("leavePlayer", ports.calls.last())
        assertFalse(mode.stopBusy)
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Stopping())
        advanceUntilIdle()
        assertTrue((viewModel.now().mode as NoteMode.Processing).stopBusy)

        ports.draft = DraftTranscript(listOf(Word("s1", 0, 400, "Fermato")), emptyMap(), ports.names.value, 400, 4_000)
        ports.setJob(job(JobState.PAUSED, doneMs = 400))
        advanceUntilIdle()
        assertEquals(NoteMode.Paused(400, 4_000, hasCheckpoint = true), viewModel.now().mode)
        assertEquals("Fermato", viewModel.now().turns.single().words.single().text)
        assertNotNull("Paused has the player", viewModel.now().playback)
        ports.playback.value = PlaybackState(noteId = NOTE, durationMs = 4_000, positionMs = 100, playing = true)
        advanceUntilIdle()
        assertTrue(viewModel.now().playback!!.playing)
        assertNull("a draft has no frame clock", viewModel.now().playback!!.anchor)
        ports.playback.value = PlaybackState()
        advanceUntilIdle()
        assertTrue(viewModel.now().banners.any { it.kind == BannerKind.TX_PAUSED })

        ports.setJob(null)
        advanceUntilIdle()
        assertEquals(NoteMode.Reading, viewModel.now().mode)
        assertEquals(4, viewModel.now().turns.size)
    }

    @Test
    fun aPlainNoteIsAudioOnlyAndAnUnplayableOneHasNoPlayer() = runTest(dispatcher) {
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        val viewModel = viewModel()
        assertEquals(NoteMode.AudioOnly, viewModel.now().mode)
        assertEquals(listOf(BannerKind.PLAIN_AUDIO), viewModel.now().banners.map { it.kind })
        assertTrue(viewModel.now().turns.isEmpty())
        assertFalse("a plain note has no word cache", ports.calls.any { it.startsWith("words") })

        ports.details.value = documentNote(audioKind = AudioKind.UNPLAYABLE)
        advanceUntilIdle()
        assertEquals(NoteMode.Unplayable, viewModel.now().mode)
        assertNull(viewModel.now().playback)
        assertEquals(listOf(BannerKind.UNPLAYABLE), viewModel.now().banners.map { it.kind })
    }

    // Playback. -------------------------------------------------------------------------------------------------

    @Test
    fun theActiveWordFollowsThePlayerPosition() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertEquals(WordRef("w0", 0), viewModel.now().activeWord)
        ports.playback.value = PlaybackState(noteId = NOTE, durationMs = 4_000, positionMs = 1_100, playing = true)
        advanceUntilIdle()
        assertEquals(WordRef("w2", 0), viewModel.now().activeWord)
        ports.playback.value = ports.playback.value.copy(positionMs = 2_500)
        advanceUntilIdle()
        assertEquals("between words the last started word stays active", WordRef("w3", 1), viewModel.now().activeWord)
        assertTrue(viewModel.now().playback!!.playing)
        assertEquals(
            "the screen extrapolates the position between ticks from its anchor",
            PlaybackAnchor(2_500, 0, playing = true, durationMs = 4_000),
            viewModel.now().playback!!.anchor,
        )
        send(viewModel, NoteEvent.Seek(3_000))
        assertNull("no anchor while a seek is dragged", viewModel.now().playback!!.anchor)
        ports.playback.value = ports.playback.value.copy(positionMs = 3_000, sampledAtNanos = 7, epoch = 1)
        send(viewModel, NoteEvent.SeekFinished)
        assertEquals(
            "the anchor returns after the drag, of the seek's epoch",
            PlaybackAnchor(3_000, 7, playing = true, epoch = 1, durationMs = 4_000),
            viewModel.now().playback!!.anchor,
        )
        ports.playback.value = ports.playback.value.copy(playing = false)
        advanceUntilIdle()
        assertNull("no anchor while paused", viewModel.now().playback!!.anchor)

        ports.playback.value = PlaybackState(noteId = "another note", positionMs = 3_500)
        advanceUntilIdle()
        assertNull("another note's player marks nothing", viewModel.now().activeWord)
    }

    @Test
    fun aWordTapSeeksAndPlaysAndFollowModeResumes() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.PauseFollowing)
        assertFalse(viewModel.now().playback!!.following)
        send(viewModel, NoteEvent.WordTap(WordRef("w3", 1)))
        assertEquals(listOf("seek:2400", "play"), ports.calls.takeLast(2))
        assertTrue(viewModel.now().playback!!.following)
        assertEquals(WordRef("w3", 1), viewModel.now().activeWord)

        send(viewModel, NoteEvent.Seek(3_200))
        assertEquals("the slider shows the drag", 3_200, viewModel.now().playback!!.positionMs)
        send(viewModel, NoteEvent.SeekFinished, NoteEvent.Skip(forward = false))
        assertEquals(listOf("seek:3200", "skip:-10000"), ports.calls.takeLast(2))

        // D53: the speed button goes to the next speed, and the player shows it.
        send(viewModel, NoteEvent.NextSpeed)
        assertEquals("speed:1.25", ports.calls.last())
        assertEquals(1.25f, viewModel.now().playback!!.speed)
        send(viewModel, NoteEvent.NextSpeed, NoteEvent.NextSpeed, NoteEvent.NextSpeed, NoteEvent.NextSpeed)
        assertEquals("from 2× back to 0.75×", "speed:0.75", ports.calls.last())
    }

    /** Review of #40: after the player fails, the screen says so and Play opens it again instead of doing nothing. */
    @Test
    fun aFailedPlayerShowsCantPlayAndPlayOpensItAgain() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        val opens = ports.calls.count { it.startsWith("openPlayer:") }

        // An error stopped the player while it played.
        ports.playback.value = PlaybackState(noteId = NOTE, failed = true)
        advanceUntilIdle()
        assertEquals(SnackbarKind.PLAYBACK_FAILED, viewModel.now().snackbar?.kind)
        assertFalse(viewModel.now().playback!!.playing)

        send(viewModel, NoteEvent.PlayPause)
        assertEquals("Play opens the player again", opens + 1, ports.calls.count { it.startsWith("openPlayer:") })
        assertEquals("play", ports.calls.last())
        assertFalse("not a toggle of a released player", ports.calls.contains("toggle"))
        assertFalse(ports.playback.value.failed)

        // A word tap after another failure opens it again at the word.
        ports.playback.value = PlaybackState(noteId = NOTE, failed = true)
        advanceUntilIdle()
        send(viewModel, NoteEvent.WordTap(WordRef("w3", 1)))
        assertEquals(opens + 2, ports.calls.count { it.startsWith("openPlayer:") })
        assertEquals(2_400L, ports.playback.value.positionMs)
        assertEquals("play", ports.calls.last())
    }

    // Search. ---------------------------------------------------------------------------------------------------

    @Test
    fun searchFromTheLibraryIsPrefilledAndStepsThroughMatches() = runTest(dispatcher) {
        val viewModel = viewModel(query = " cafe ")
        val search = viewModel.now().search!!
        assertEquals("cafe", search.query)
        assertEquals("café and cafe", listOf("w0", "w3"), search.matches.map { it.turnId })
        assertEquals(0, search.current)
        send(viewModel, NoteEvent.NextMatch)
        assertEquals(1, viewModel.now().search!!.current)
        send(viewModel, NoteEvent.NextMatch)
        assertEquals("it wraps around", 0, viewModel.now().search!!.current)
        send(viewModel, NoteEvent.PreviousMatch)
        assertEquals(1, viewModel.now().search!!.current)

        send(viewModel, NoteEvent.SearchQuery("MORNING"))
        assertEquals(listOf("w2"), viewModel.now().search!!.matches.map { it.turnId })
        send(viewModel, NoteEvent.SearchQuery("tomorrow"))
        assertEquals(0, viewModel.now().search!!.total)
        send(viewModel, NoteEvent.CloseSearch)
        assertNull(viewModel.now().search)
    }

    @Test
    fun inMeetingSearchMatchesPartialDraftTurnsWhileTranscribingAndUpdatesLive() = runTest(dispatcher) {
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        val initialWords = listOf(
            Word("s1", 0, 400, "Before"),
            Word("s1", 400, 800, "café"),
            Word("s2", 1_000, 1_400, "draft"),
        )
        val draft = DraftState(initialWords, emptyMap(), emptySet(), emptyList(), 1_000, true)
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft))
        val viewModel = viewModel()
        assertTrue(viewModel.now().mode is NoteMode.Processing)

        send(viewModel, NoteEvent.OpenSearch, NoteEvent.SearchQuery("cafe"))
        assertEquals(1, viewModel.now().search!!.total)

        val moreWords = initialWords + Word("s2", 1_500, 1_900, "cafe")
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft.copy(words = moreWords)))
        advanceUntilIdle()
        assertEquals(2, viewModel.now().search!!.total)
        send(viewModel, NoteEvent.NextMatch)
        assertEquals(1, viewModel.now().search!!.current)
        send(viewModel, NoteEvent.CloseSearch)
        assertNull(viewModel.now().search)

        // Tap-to-rename works during Processing, while playback moment seek is ignored without a player.
        send(viewModel, NoteEvent.SheetAction(NoteAction.RENAME))
        assertEquals(NoteDialog.Rename("Weekly sync"), viewModel.now().dialog)
        send(viewModel, NoteEvent.DismissDialog, NoteEvent.SeekToMoment(1_000L))
        assertTrue(ports.calls.none { it.startsWith("seek:") || it == "play" })
    }

    // Exports. --------------------------------------------------------------------------------------------------

    @Test
    fun exportHeadersUseTheMetadataRefreshedAfterThePickerReturns() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_MARKDOWN))
        val time = "2026-11-09T10:31:48+02:00"
        ports.onRefresh = {
            val old = ports.details.value!!
            ports.details.value = old.copy(note = old.note.copy(recordedAt = "recordedAtLocal=$time"))
        }
        viewModel.onExportTarget("content://picked/markdown")
        advanceUntilIdle()
        assertEquals(time, ports.markdownTime?.label)
        assertNull(ports.markdownTime?.instant)
        assertEquals(1, ports.exports.size)
    }

    @Test
    fun markdownSavesAndSharesTheSelectedVariantThroughTheRealExportRoute() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_MARKDOWN))
        assertEquals(NoteEffect.CreateFile("text/markdown", "Weekly sync.md"), effects.last())
        viewModel.onExportTarget("content://picked/markdown")
        advanceUntilIdle()
        val request = ports.exports.single()
        assertEquals(TranscriptFormat.MARKDOWN, request.format)
        assertEquals("v1", request.variantId)
        assertEquals("Thursday 8 October 2026, 15:10", request.markdown!!.dateLine)
        assertEquals(mapOf("a" to "Giulia", "b" to "Speaker 2", "c" to "Paolo"), request.labels)
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SHARE_MARKDOWN))
        val shared = effects.last() as NoteEffect.Share
        assertEquals("text/markdown", shared.mime)
        assertEquals(TranscriptFormat.MARKDOWN, ports.exports.last().format)
    }

    @Test
    fun transcriptExportsUseTheDisplayLabelsOfTheSelectedVersion() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_TEXT))
        assertEquals(NoteEffect.CreateFile("text/plain", "Weekly sync.txt"), effects.last())
        viewModel.onExportTarget("content://picked/1")
        advanceUntilIdle()
        val request = ports.exports.single()
        assertEquals(TranscriptFormat.TXT, request.format)
        assertEquals("v1", request.variantId)
        assertEquals(mapOf("a" to "Giulia", "b" to "Speaker 2", "c" to "Paolo"), request.labels)
        assertEquals("8 Oct 2026 · 3", request.subtitle)
        assertEquals("No words", request.emptyText)
        val snackbar = viewModel.now().snackbar!!
        assertEquals(SnackbarKind.SAVED_FILE, snackbar.kind)
        assertEquals("Weekly sync (1).txt", snackbar.text)
        assertNull("the sheet closes after the export", viewModel.now().sheet)

        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_VTT))
        assertEquals(NoteEffect.CreateFile("text/vtt", "Weekly sync.vtt"), effects.last())
        viewModel.onExportTarget(null)
        advanceUntilIdle()
        assertEquals("a cancelled picker writes nothing", 1, ports.exports.size)

        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_DOCUMENT))
        assertEquals(NoteEffect.CreateFile("audio/ogg", "Weekly sync.opus"), effects.last())
        viewModel.onExportTarget("content://picked/2")
        advanceUntilIdle()
        assertEquals("exportCopy:content://picked/2", ports.calls.last())
    }

    /** Share (D53): the same export, written to a share file, then handed to the chooser; no picker. */
    @Test
    fun shareWritesTheExportAndHandsItToTheChooser() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SHARE_TEXT))
        val text = NoteEffect.Share(
            "content://io.codemyriad.zirmeto.share/share/0/Weekly sync.txt",
            "text/plain",
            "Weekly sync.txt",
            "Weekly sync",
        )
        assertEquals(text, effects.last())
        assertTrue(effects.none { it is NoteEffect.CreateFile })
        val request = ports.exports.single()
        assertEquals(TranscriptFormat.TXT, request.format)
        assertEquals(mapOf("a" to "Giulia", "b" to "Speaker 2", "c" to "Paolo"), request.labels)
        assertNull("the sheet closes", viewModel.now().sheet)
        assertNull("no snackbar for a share", viewModel.now().snackbar)

        // Each subtitle format has its own Share button (L-11), with no chooser in between.
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SHARE_SRT))
        assertEquals("application/x-subrip", (effects.last() as NoteEffect.Share).mime)
        assertEquals(TranscriptFormat.SRT, ports.exports.last().format)
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SHARE_VTT))
        assertEquals("text/vtt", (effects.last() as NoteEffect.Share).mime)
        assertEquals(TranscriptFormat.VTT, ports.exports.last().format)

        // The SRT row itself saves.
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SAVE_SRT))
        assertEquals(NoteEffect.CreateFile("application/x-subrip", "Weekly sync.srt"), effects.last())

        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SHARE_DOCUMENT))
        assertEquals("exportCopy:file:///share/3/Weekly sync.opus", ports.calls.last { it.startsWith("exportCopy") })
        assertEquals("audio/ogg", (effects.last() as NoteEffect.Share).mime)
    }

    @Test
    fun shareDuringFirstTranscriptionRetriesWithDocumentWhenTranscriptionCompletes() = runTest(dispatcher) {
        val plain = documentNote(audioKind = AudioKind.PLAIN).let { d ->
            d.copy(
                note = d.note.copy(audioFile = "interview.mp3", origin = Origin.IMPORTED_AUDIO),
                job = job(JobState.RUNNING),
            )
        }
        ports.details.value = plain
        ports.setJob(
            job(JobState.RUNNING),
            phase = JobPhase.Transcribing(
                progress(),
                DraftState(emptyList(), emptyMap(), emptySet(), emptyList(), Long.MAX_VALUE, true),
            ),
        )
        val viewModel = viewModel()
        assertEquals(DocumentKindUi.Plain("mp3", imported = true), viewModel.now().documentKind)

        // Transcription completes between shareTarget("Weekly sync.mp3") and exportCopy:
        // must retry with .opus + audio/ogg.
        var completed = false
        ports.beforeExportCopy = {
            if (!completed) {
                completed = true
                ports.setJob(null, phase = null)
                ports.details.value = documentNote(audioKind = AudioKind.DOCUMENT)
            }
        }
        send(viewModel, NoteEvent.SheetAction(NoteAction.SHARE_DOCUMENT))
        assertTrue(ports.calls.contains("exportCopy:changed:file:///share/0/Weekly sync.mp3"))
        assertEquals("exportCopy:file:///share/1/Weekly sync.opus", ports.calls.last { it.startsWith("exportCopy") })
        val shared = effects.last() as NoteEffect.Share
        assertEquals("audio/ogg", shared.mime)
        assertEquals("Weekly sync.opus", shared.name)
        assertEquals("content://io.codemyriad.zirmeto.share/share/1/Weekly sync.opus", shared.uri)
    }

    @Test
    fun draftMomentsSuppressGeneratedPreviewsBeyondFrontierUntilTranscriptionAdvances() = runTest(dispatcher) {
        val moments = listOf(
            NoteMomentEntity(NOTE, "m1", 1_500L),
            NoteMomentEntity(NOTE, "m2", 8_000L, label = "Key decision"),
            NoteMomentEntity(NOTE, "m3", 15_000L),
        )
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN).copy(
            job = job(JobState.RUNNING),
            moments = moments,
        )
        val firstDraft = listOf(Word(speaker = "a", startMs = 500L, endMs = 3_000L, text = "Opening"))
        ports.setJob(
            job(JobState.RUNNING),
            phase = JobPhase.Transcribing(
                progress(),
                DraftState(firstDraft, emptyMap(), emptySet(), emptyList(), Long.MAX_VALUE, true),
            ),
        )
        val viewModel = viewModel()
        val initial = viewModel.now().moments
        assertEquals(3, initial.size)
        assertEquals("Speaker 1", initial[0].speakerLabel)
        assertEquals("Opening", initial[0].previewText)
        assertEquals("Key decision", initial[1].label)
        assertNull("future moment must not borrow last transcribed speaker", initial[1].speakerLabel)
        assertNull("future moment must not borrow last transcribed words", initial[1].previewText)
        assertNull(initial[2].label)
        assertNull(initial[2].speakerLabel)
        assertNull(initial[2].previewText)

        // Advance transcription past m2 (8_000ms) while m3 (15_000ms) stays beyond the frontier.
        val secondDraft = firstDraft + Word(speaker = "b", startMs = 7_000L, endMs = 10_000L, text = "Ship it")
        ports.setJob(
            job(JobState.RUNNING),
            phase = JobPhase.Transcribing(
                progress(),
                DraftState(secondDraft, emptyMap(), emptySet(), emptyList(), Long.MAX_VALUE, true),
            ),
        )
        advanceUntilIdle()
        val mid = viewModel.now().moments
        assertEquals("Key decision", mid[1].label)
        assertEquals("Speaker 2", mid[1].speakerLabel)
        assertEquals("Ship it", mid[1].previewText)
        assertNull(mid[2].speakerLabel)
        assertNull(mid[2].previewText)

        // Advance transcription past m3 (15_000ms).
        val thirdDraft = secondDraft + Word(speaker = "a", startMs = 14_000L, endMs = 18_000L, text = "Wrap up")
        ports.setJob(
            job(JobState.RUNNING),
            phase = JobPhase.Transcribing(
                progress(),
                DraftState(thirdDraft, emptyMap(), emptySet(), emptyList(), Long.MAX_VALUE, true),
            ),
        )
        advanceUntilIdle()
        val finalDraft = viewModel.now().moments
        assertEquals("Speaker 1", finalDraft[2].speakerLabel)
        assertEquals("Wrap up", finalDraft[2].previewText)
    }

    @Test
    fun aShareThatCannotBeWrittenSaysSo() = runTest(dispatcher) {
        ports.shareRoot = null
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SHARE_DOCUMENT))
        assertTrue(effects.none { it is NoteEffect.Share })
        assertEquals(SnackbarKind.SHARE_FAILED, viewModel.now().snackbar!!.kind)
    }

    @Test
    fun aShareStartedFromTheLibraryRuns() = runTest(dispatcher) {
        viewModel(start = NoteStart.SHARE_TEXT)
        assertEquals("text/plain", (effects.single() as NoteEffect.Share).mime)
    }

    @Test
    fun aPlainNoteSavesItsAudioAndHasNoTextExports() = runTest(dispatcher) {
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More)
        val actions = (viewModel.now().sheet as NoteSheet.Actions).ui
        assertFalse(actions.textExportEnabled)
        assertEquals(TranscribeRowUi.Transcribe, actions.transcribeRow)
        send(viewModel, NoteEvent.SheetAction(NoteAction.SAVE_TEXT))
        send(viewModel, NoteEvent.SheetAction(NoteAction.SHARE_TEXT))
        assertTrue(effects.none { it is NoteEffect.CreateFile || it is NoteEffect.Share })
        send(viewModel, NoteEvent.SheetAction(NoteAction.SAVE_DOCUMENT))
        assertEquals(NoteEffect.CreateFile("audio/ogg", "Weekly sync.opus"), effects.last())
    }

    @Test
    fun theExportAfterProcessDeathStillRuns() = runTest(dispatcher) {
        saved["export"] = ExportKind.SRT.name
        val viewModel = viewModel()
        viewModel.onExportTarget("content://picked/3")
        advanceUntilIdle()
        assertEquals(TranscriptFormat.SRT, ports.exports.single().format)
    }

    @Test
    fun aRowStartedFromTheLibraryRunsOnceOnly() = runTest(dispatcher) {
        viewModel(start = NoteStart.SAVE_SRT)
        assertEquals(listOf<NoteEffect>(NoteEffect.CreateFile("application/x-subrip", "Weekly sync.srt")), effects)
        assertEquals(true, saved.get<Boolean>("started"))
        effects.clear()
        viewModel(start = NoteStart.SAVE_SRT)
        assertTrue("a restored screen does not ask again", effects.isEmpty())
    }

    @Test
    fun documentInfoCanStartFromTheLibrary() = runTest(dispatcher) {
        val viewModel = viewModel(start = NoteStart.DOCUMENT_INFO)
        assertTrue(viewModel.now().sheet is NoteSheet.Info)
        assertTrue("documentFacts" in ports.calls)
    }

    @Test
    fun stopAndResumeKeepTheLastProgressAndCheckpointDraftThroughPreludePhases() = runTest(dispatcher) {
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        val words = listOf(Word("s1", 0, 400, "Before"), Word("s2", 500, 900, "draft"))
        val draft = DraftState(words, emptyMap(), emptySet(), emptyList(), Long.MAX_VALUE, true)
        val running = JobPhase.Transcribing(progress(), draft)
        ports.setJob(job(JobState.RUNNING), phase = running)
        val vm = viewModel()
        val original = (vm.now().mode as NoteMode.Processing).card
        fun assertDraft() = assertEquals(words.map { it.text }, vm.now().turns.flatMap { it.words }.map { it.text })
        assertDraft()
        send(vm, NoteEvent.Stop)
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Stopping(running))
        advanceUntilIdle()
        assertTrue((vm.now().mode as NoteMode.Processing).stopBusy)
        assertEquals(original, (vm.now().mode as NoteMode.Processing).card)
        assertEquals(ReadOnlyReason.SAVING, vm.now().readOnlyReason)
        send(vm, NoteEvent.SpeakerTap("s1"))
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.SAVING), vm.now().dialog)
        send(vm, NoteEvent.DismissDialog)
        assertDraft()
        ports.draft = DraftTranscript(words, emptyMap(), ports.names.value, 900, 4_000)
        ports.setJob(job(JobState.PAUSED, doneMs = 900))
        advanceUntilIdle()
        assertDraft()
        ports.setJob(job(JobState.QUEUED, doneMs = 900))
        advanceUntilIdle()
        assertTrue(vm.now().mode is NoteMode.Queued)
        assertDraft()
        for (phase in listOf(JobPhase.Starting, JobPhase.Downloading(null), JobPhase.WaitingForPrevious, running)) {
            ports.setJob(job(JobState.RUNNING, doneMs = 900), phase = phase)
            advanceUntilIdle()
            assertDraft()
        }
    }

    // Starring (L-34). -----------------------------------------------------------------------------------------

    @Test
    fun theActionsSheetStarsAndUnstarsTheNoteOnThisDevice() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More)
        assertFalse((viewModel.now().sheet as NoteSheet.Actions).ui.starred)
        send(viewModel, NoteEvent.SheetAction(NoteAction.STAR))
        assertEquals("starred:true", ports.calls.last())
        assertNull(viewModel.now().sheet)
        ports.details.value = ports.details.value!!.copy(star = io.codemyriad.zirmeto.data.db.NoteStarEntity(NOTE, 1))
        advanceUntilIdle()
        send(viewModel, NoteEvent.More)
        assertTrue((viewModel.now().sheet as NoteSheet.Actions).ui.starred)
        send(viewModel, NoteEvent.SheetAction(NoteAction.UNSTAR))
        assertEquals("starred:false", ports.calls.last())
    }

    // Set date and time (D112, L-87). ----------------------------------------------------------------------------

    @Test
    fun theActionsSheetSetsTheDateAndTimeAndTheSheetSurvivesProcessDeath() = runTest(dispatcher) {
        val first = viewModel()
        send(first, NoteEvent.More, NoteEvent.SheetAction(NoteAction.SET_DATE_TIME))
        val expected = io.codemyriad.zirmeto.ui.note.SetDateTimeUi(
            NOTE,
            java.time.LocalDate.of(2026, 10, 8),
            java.time.LocalTime.of(9, 0),
        )
        assertNull(first.now().sheet)
        assertEquals("the meeting's start is the prefill", NoteDialog.SetDateTime(expected), first.now().dialog)
        assertEquals(NoteDialog.SetDateTime(expected), viewModel().now().dialog)

        send(first, NoteEvent.DateTimeConfirmed(java.time.LocalDate.of(2026, 10, 6), java.time.LocalTime.of(18, 30)))
        assertNull(first.now().dialog)
        assertEquals("startedAt:2026-10-06T18:30:00+02:00", ports.calls.last())
    }

    // Trash. ----------------------------------------------------------------------------------------------------

    @Test
    fun moveToTrashGoesBackToTheLibraryWithUndo() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.MOVE_TO_TRASH))
        assertTrue("moveToTrash" in ports.calls)
        assertEquals(listOf(TrashedNote(NOTE, "Weekly sync")), ports.undo)
        assertEquals("one navigation only", listOf(NoteEffect.CloseToLibrary), effects)
        assertTrue("leavePlayer" in ports.calls)
    }

    @Test
    fun aRunningJobAsksBeforeMoveToTrash() = runTest(dispatcher) {
        val viewModel = viewModel()
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Starting)
        advanceUntilIdle()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.MOVE_TO_TRASH))
        assertEquals(NoteDialog.StopAndTrash, viewModel.now().dialog)
        assertFalse("moveToTrash" in ports.calls)
        send(viewModel, NoteEvent.ConfirmDialog)
        assertTrue("moveToTrash" in ports.calls)
        assertEquals(listOf(NoteEffect.CloseToLibrary), effects)
    }

    @Test
    fun aNoteTrashedElsewhereClosesTheScreen() = runTest(dispatcher) {
        viewModel()
        ports.details.value = ports.details.value!!.let { it.copy(note = it.note.copy(trashedAt = 9)) }
        advanceUntilIdle()
        assertEquals(listOf(NoteEffect.Close), effects)
    }

    // Edits during a job. ---------------------------------------------------------------------------------------

    @Test
    fun aJobRowMakesTheSealedTranscriptReadOnly() = runTest(dispatcher) {
        ports.details.value = documentNote(variants = 2)
        val viewModel = viewModel()
        ports.setJob(job(JobState.QUEUED, JobKind.TRANSCRIBE_AGAIN))
        advanceUntilIdle()
        assertEquals(ReadOnlyReason.JOB_PENDING, viewModel.now().readOnlyReason)

        send(viewModel, NoteEvent.SpeakerTap("b"))
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.JOB_PENDING), viewModel.now().dialog)
        assertNull("no Name sheet", viewModel.now().sheet)
        send(viewModel, NoteEvent.DismissDialog, NoteEvent.OpenVersions)
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.JOB_PENDING), viewModel.now().dialog)
        send(viewModel, NoteEvent.DismissDialog, NoteEvent.AcceptSuggestion("b", "anna"))
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.JOB_PENDING), viewModel.now().dialog)
        assertTrue("nothing was written", ports.relabels.isEmpty())
        assertFalse(ports.calls.any { it.startsWith("enrol") || it.startsWith("merge") || it.startsWith("select") })

        send(viewModel, NoteEvent.DismissDialog, NoteEvent.More)
        val actions = (viewModel.now().sheet as NoteSheet.Actions).ui
        assertEquals("no Transcribe again while queued", TranscribeRowUi.RemoveFromQueue, actions.transcribeRow)

        send(viewModel, NoteEvent.DismissSheet, NoteEvent.More, NoteEvent.SheetAction(NoteAction.RENAME))
        assertEquals("the title can always be renamed", NoteDialog.Rename("Weekly sync"), viewModel.now().dialog)
        send(viewModel, NoteEvent.RenameConfirmed("Sync"))
        assertEquals("rename:Sync", ports.calls.last())
    }

    @Test
    fun aDocumentThatIsNotOkCannotBeRenamedAndTranscribesFresh() = runTest(dispatcher) {
        ports.details.value = documentNote(state = DocumentState.STALE_AUDIO)
        val viewModel = viewModel()
        assertEquals(ReadOnlyReason.TRUST, viewModel.now().readOnlyReason)
        assertEquals(listOf(BannerKind.TRUST_AUDIO_CHANGED), viewModel.now().banners.map { it.kind })
        send(viewModel, NoteEvent.SpeakerTap("a"))
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.TRUST), viewModel.now().dialog)

        val transcribeAgain = NoteEvent.BannerAction("TRUST_AUDIO_CHANGED", BannerAction.TRANSCRIBE_AGAIN)
        send(viewModel, NoteEvent.DismissDialog, transcribeAgain)
        assertEquals(NoteDialog.TranscribeFresh, viewModel.now().dialog)
        send(viewModel, NoteEvent.ConfirmDialog)
        assertEquals("transcribe:TRANSCRIBE_AGAIN", ports.calls.last())
    }

    @Test
    fun theTrustChipTogglesTheBannerAndPlayAnywayAcknowledges() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertTrue(viewModel.now().banners.isEmpty())
        send(viewModel, NoteEvent.TrustChip)
        assertEquals(listOf(BannerKind.TRUST_VERIFIED), viewModel.now().banners.map { it.kind })
        send(viewModel, NoteEvent.TrustChip)
        assertTrue(viewModel.now().banners.isEmpty())

        ports.details.value = documentNote(state = DocumentState.UNVERIFIED)
        advanceUntilIdle()
        assertEquals(listOf(BannerKind.TRUST_NOT_VERIFIED), viewModel.now().banners.map { it.kind })
        send(viewModel, NoteEvent.BannerAction("TRUST_NOT_VERIFIED", BannerAction.PLAY_ANYWAY))
        assertEquals(listOf("acknowledge", "play"), ports.calls.takeLast(2))
    }

    // The voices question (D103, L-60). ----------------------------------------------------------------------------

    @Test fun theVoicesQuestionOpensOnceOverTheFirstMeetingWithTwoSpeakers() = runTest(dispatcher) {
        ports.voicesQuestionAsked.value = false
        val viewModel = viewModel()
        assertEquals(NoteSheet.VoicesQuestion(), viewModel.now().sheet)
        send(viewModel, NoteEvent.VoicesAnswer(false))
        assertNull(viewModel.now().sheet)
        assertEquals("answerVoicesQuestion:false", ports.calls.last())
        assertFalse(ports.rememberVoices.value)
        // "Not now" is the default of Remember this voice from now on.
        send(viewModel, NoteEvent.SpeakerTap("b"))
        assertFalse((viewModel.now().sheet as NoteSheet.NameSpeaker).ui.remember)

        val again = viewModel()
        assertFalse(again.now().sheet is NoteSheet.VoicesQuestion)
    }

    @Test fun voicesAnswerWaitsForStorageAndCoalescesRepeatedEvents() = runTest(dispatcher) {
        ports.voicesQuestionAsked.value = false
        val stored = CompletableDeferred<Unit>()
        ports.beforeVoicesAnswer = { stored.await() }
        val vm = viewModel()
        send(vm, NoteEvent.VoicesAnswer(false), NoteEvent.VoicesAnswer(true), NoteEvent.DismissSheet)
        assertEquals(NoteSheet.VoicesQuestion(saving = true), vm.now().sheet)
        assertFalse(ports.voicesQuestionAsked.value)
        assertEquals(listOf("answerVoicesQuestion:false"), ports.calls.filter { it.startsWith("answerVoicesQuestion") })
        stored.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.now().sheet)
        assertFalse(ports.rememberVoices.value)
        assertTrue(ports.voicesQuestionAsked.value)
    }

    @Test fun aFailedVoicesAnswerStaysOpenAndCanBeRetried() = runTest(dispatcher) {
        ports.voicesQuestionAsked.value = false
        ports.beforeVoicesAnswer = { throw java.io.IOException("disk unavailable") }
        val vm = viewModel()
        send(vm, NoteEvent.VoicesAnswer(false))
        assertEquals(NoteSheet.VoicesQuestion(error = true), vm.now().sheet)
        assertFalse(ports.voicesQuestionAsked.value)
        assertTrue(ports.rememberVoices.value)
        ports.beforeVoicesAnswer = {}
        send(vm, NoteEvent.VoicesAnswer(false))
        assertNull(vm.now().sheet)
        assertFalse(ports.rememberVoices.value)
        assertTrue(ports.voicesQuestionAsked.value)
    }

    @Test fun closingTheVoicesQuestionKeepsTheDefaultAndDoesNotAskAgain() = runTest(dispatcher) {
        ports.voicesQuestionAsked.value = false
        val viewModel = viewModel()
        send(viewModel, NoteEvent.DismissSheet)
        assertNull(viewModel.now().sheet)
        assertEquals("answerVoicesQuestion:null", ports.calls.last())
        assertTrue(ports.rememberVoices.value)
        assertTrue(ports.voicesQuestionAsked.value)
    }

    @Test fun theVoicesQuestionWaitsForASecondSpeakerAndAVisibleScreen() = runTest(dispatcher) {
        ports.voicesQuestionAsked.value = false
        val initial = documentNote()
        ports.details.value = initial.copy(
            variants = initial.variants.map { it.copy(speakerCount = 1) },
            speakers = initial.speakers.take(1),
        )
        ports.wordRows.value = WORDS.map { it.copy(speaker = "a") }
        val viewModel = viewModel(visible = false)
        assertNull(viewModel.now().sheet)
        viewModel.onVisible(true)
        advanceUntilIdle()
        assertNull(viewModel.now().sheet)
        assertTrue(ports.calls.none { it.startsWith("answerVoicesQuestion") })
    }

    @Test fun theVoicesQuestionIsNotAskedWhileSavedVoicesCannotChange() = runTest(dispatcher) {
        ports.voicesQuestionAsked.value = false
        ports.saved.value = SavedVoices(emptyList(), VoiceProblem.NEWER)
        val viewModel = viewModel()
        assertNull(viewModel.now().sheet)
    }

    // Naming. ---------------------------------------------------------------------------------------------------

    /** QA 25 Nov: the Settings link under Remember this voice opens Settings and keeps the sheet for the return. */
    @Test
    fun theNameSheetSettingsLinkOpensSettingsAndKeepsTheSheet() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.OpenSettings))
        assertEquals(NoteEffect.OpenSettings, effects.last())
        assertTrue(viewModel.now().sheet is NoteSheet.NameSpeaker)
    }

    @Test fun downloadingTheVoiceModelInSettingsRefreshesEveryEditedSpeaker() = runTest(dispatcher) {
        ports.voiceModelReady.value = false
        val vm = viewModel()
        fun sheet() = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        send(
            vm,
            NoteEvent.SpeakerTap("b"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marta")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.OpenSettings),
        )
        assertEquals(NoteEffect.OpenSettings, effects.last())
        assertEquals(RememberReason.NO_MODEL, sheet().rememberReason)
        vm.onVisible(false)
        advanceUntilIdle()
        ports.voiceModelReady.value = true
        vm.onVisible(true)
        vm.onResume()
        advanceUntilIdle()

        // Speaker c has no voiceprint. Installing the model cannot create one for a finished transcript.
        assertEquals("Luca", sheet().name)
        assertEquals(RememberReason.NO_PRINT, sheet().rememberReason)
        assertFalse(sheet().rememberEnabled)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")))
        assertEquals("Marta", sheet().name)
        assertTrue(sheet().rememberEnabled)
        assertFalse("The download alone must not opt in", sheet().remember)
        assertTrue(ports.voiceOps.isEmpty())
        send(vm, NoteEvent.NameSheet(NameSheetEvent.RememberChanged(true)), NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Marta", "c" to "Luca")), ports.relabels)
        assertEquals(listOf("enrol:v1:b:null:Marta"), ports.voiceOps)
    }

    @Test fun aDraftKeepsItsNameWhenTheVoiceModelFinishesDownloadingAfterBack() = runTest(dispatcher) {
        ports.voiceModelReady.value = false
        val draft = namingDraft()
        val running = job(JobState.RUNNING)
        ports.setJob(running, phase = JobPhase.Transcribing(progress().copy(matchingSkipped = true), draft))
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("s1"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.OpenSettings),
        )
        vm.onResume()
        advanceUntilIdle()
        assertEquals(RememberReason.NO_MODEL, (vm.now().sheet as NoteSheet.NameSpeaker).ui.rememberReason)
        ports.voiceModelReady.value = true
        advanceUntilIdle()
        // A running job that skipped voice matching cannot start collecting voice clips halfway through.
        val skipped = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals(RememberReason.NOT_THIS_RUN, skipped.rememberReason)
        assertFalse(skipped.rememberEnabled)
        // Once the job resumes with the model, it can collect clips.
        ports.setJob(job(JobState.PAUSED))
        advanceUntilIdle()
        ports.setJob(running, phase = JobPhase.Transcribing(progress(), draft))
        advanceUntilIdle()
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals("Luca", sheet.name)
        assertTrue(sheet.rememberEnabled)
        assertFalse(sheet.remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.RememberChanged(true)), NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals("Luca", ports.names.value.labels["s1"])
        assertEquals("", ports.names.value.remembered["s1"])
    }

    @Test fun aDraftSealedWhileInSettingsKeepsTheUnsavedNameOnBack() = runTest(dispatcher) {
        ports.voiceModelReady.value = false
        // The sealed transcript also has a speaker "b", but for a different turn ("Morning").
        val draft = namingDraft().copy(words = listOf(Word("b", 0, 5_000, "One"), Word("s2", 5_000, 6_000, "Two")))
        val skipped = progress().copy(matchingSkipped = true)
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(skipped, draft))
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("b"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.OpenSettings),
        )
        assertEquals(NoteEffect.OpenSettings, effects.last())
        assertTrue((vm.now().sheet as NoteSheet.NameSpeaker).ui.draft)
        vm.onVisible(false)
        advanceUntilIdle()
        ports.voiceModelReady.value = true
        ports.setJob(null)
        advanceUntilIdle()
        vm.onVisible(true)
        vm.onResume()
        advanceUntilIdle()
        assertEquals(NoteMode.Reading, vm.now().mode)
        assertRefusedDraftNameStaysEditable(vm)
        assertTrue(ports.calls.none { it.startsWith("draft.") })
    }

    @Test fun aRefusedDraftRenameKeepsTheUnsavedNameAndStopsBeforeRemember() = runTest(dispatcher) {
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), namingDraft()))
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("s1"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")))
        // The naming gate can close before the UI receives the next job phase.
        ports.beforeDraftSave = { false }
        assertRefusedDraftNameStaysEditable(vm)
        assertEquals(listOf("draft.save:1"), ports.calls.filter { it.startsWith("draft.") })
        assertTrue(ports.names.value.labels.isEmpty())
        assertTrue(ports.names.value.remembered.isEmpty())
        ports.beforeDraftSave = { true }
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertNull(vm.now().sheet)
        assertEquals("Luca Rossi", ports.names.value.labels["s1"])
    }

    @Test fun replacementDraftWithTheSameSpeakerIdCannotInheritEdits() = runTest(dispatcher) {
        val phase = JobPhase.Transcribing(progress(), namingDraft())
        ports.setJob(job(JobState.RUNNING), phase = phase)
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("s1"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")))
        ports.setJob(job(JobState.RUNNING).copy(enqueuedAt = 2), phase = phase)
        advanceUntilIdle()
        assertRefusedDraftNameStaysEditable(vm)
        assertTrue(ports.calls.none { it.startsWith("draft.") })
    }

    @Test fun restoredTextCanBeSavedAfterProcessDeathOnTheSamePausedDraft() = runTest(dispatcher) {
        val (vm, after) = restorePausedNaming(sameWork = true)
        assertEquals("Luca", (vm.now().sheet as NoteSheet.NameSpeaker).ui.name)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals("Luca", after.names.value.labels["s1"])
        assertNull(vm.now().dialog)
        assertNull(vm.now().sheet)
    }

    @Test fun restoredTextSurvivesButCannotSaveToReplacementWorkForTheSameJob() = runTest(dispatcher) {
        val (vm, after) = restorePausedNaming(sameWork = false)
        assertRefusedDraftNameStaysEditable(vm)
        assertTrue(after.names.value.labels.isEmpty())
        assertTrue(after.calls.none { it.startsWith("draft.") })
        assertTrue(after.voiceOps.isEmpty())
    }

    private fun TestScope.restorePausedNaming(sameWork: Boolean): Pair<NoteViewModel, FakeNotePorts> {
        fun FakeNotePorts.pause() {
            details.value = documentNote(audioKind = AudioKind.PLAIN)
            draft = DraftTranscript(namingDraft().words, emptyMap(), names.value, 6_000, 10_000)
            setJob(job(JobState.PAUSED, doneMs = 6_000))
        }
        ports.pause()
        val original = viewModel()
        send(original, NoteEvent.SpeakerTap("s1"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")))
        val snapshot = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        val after = FakeNotePorts()
        if (!sameWork) after.workGeneration.value = "replacement"
        after.pause()
        return viewModel(notePorts = after, handle = snapshot) to after
    }

    @Test fun aRestartOfTheSameJobInvalidatesNamesFromTheOldCheckpoint() = runTest(dispatcher) {
        val phase = JobPhase.Transcribing(progress(), namingDraft())
        ports.setJob(job(JobState.RUNNING), phase = phase)
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("s1"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")))
        ports.workGeneration.value = "replacement"
        advanceUntilIdle()
        assertRefusedDraftNameStaysEditable(vm)
        assertTrue(ports.calls.none { it.startsWith("draft.") })
    }

    @Test fun modelRefreshDuringAnAcceptedDraftSaveIsNotANewerEdit() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        ports.beforeDraftSave = {
            gate.await()
            true
        }
        ports.voiceModelReady.value = false
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), namingDraft()))
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("s1"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        ports.voiceModelReady.value = true
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("Luca", ports.names.value.labels["s1"])
        assertNull(vm.now().sheet)
    }

    @Test fun anAcceptedDraftSaveKeepsTheNextSpeakersFormOpen() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        ports.beforeDraftSave = {
            gate.await()
            true
        }
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), namingDraft()))
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("s1"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.Save),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("s2")),
        )
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("Luca", ports.names.value.labels["s1"])
        assertEquals("s2", (vm.now().sheet as NoteSheet.NameSpeaker).ui.speakerId)
    }

    @Test fun savingOnceDoesNotDismissANewerEdit() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        ports.beforeDraftSave = {
            gate.await()
            true
        }
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), namingDraft()))
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("s1"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.Save),
            NoteEvent.NameSheet(NameSheetEvent.Save),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca Rossi")),
        )
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("draft.save:1"), ports.calls.filter { it.startsWith("draft.") })
        assertEquals("Luca", ports.names.value.labels["s1"])
        assertEquals("Luca Rossi", (vm.now().sheet as NoteSheet.NameSpeaker).ui.name)
    }

    @Test fun anOlderSaveCannotOverwriteANewerSaveAfterReopening() = runTest(dispatcher) {
        val first = CompletableDeferred<Unit>()
        var calls = 0
        ports.beforeDraftSave = {
            if (++calls == 1) first.await()
            true
        }
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), namingDraft()))
        val vm = viewModel()
        fun save(name: String, remember: Boolean) = send(
            vm,
            NoteEvent.SpeakerTap("s1"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged(name)),
            NoteEvent.NameSheet(NameSheetEvent.RememberChanged(remember)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        save("Luca", true)
        send(vm, NoteEvent.DismissSheet)
        save("Marta", false)
        first.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals("Marta", ports.names.value.labels["s1"])
        assertNull(ports.names.value.remembered["s1"])
        assertNull(vm.now().sheet)
    }

    private fun TestScope.assertRefusedDraftNameStaysEditable(vm: NoteViewModel) {
        fun name() = (vm.now().sheet as? NoteSheet.NameSpeaker)?.ui?.name
        assertEquals("Luca", name())
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals("A refused Save must keep the typed name", "Luca", name())
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.DRAFT_CHANGED), vm.now().dialog)
        send(vm, NoteEvent.DismissDialog, NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca Rossi")))
        assertNull(vm.now().dialog)
        assertEquals("Luca Rossi", name())
        assertTrue(ports.relabels.isEmpty())
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test fun aDraftOpenedAfterASkippedMatchCanStillSaveTheName() = runTest(dispatcher) {
        val draft = namingDraft()
        val phase = JobPhase.Transcribing(progress().copy(matchingSkipped = true), draft)
        ports.setJob(job(JobState.RUNNING), phase = phase)
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("s1"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Ada")))
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals(RememberReason.NOT_THIS_RUN, sheet.rememberReason)
        assertFalse(sheet.rememberEnabled)
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Stopping(phase))
        advanceUntilIdle()
        assertEquals(RememberReason.NOT_THIS_RUN, (vm.now().sheet as NoteSheet.NameSpeaker).ui.rememberReason)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals("Ada", ports.names.value.labels["s1"])
        assertNull(ports.names.value.remembered["s1"])
    }

    @Test fun stoppingKeepsTheExplicitRememberChoiceWhenSavingTheName() = runTest(dispatcher) {
        ports.rememberVoices.value = false
        val phase = JobPhase.Transcribing(progress(), namingDraft())
        val running = job(JobState.RUNNING)
        ports.setJob(running, phase = phase)
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("s1"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Ada")),
            NoteEvent.NameSheet(NameSheetEvent.RememberChanged(true)),
        )
        ports.setJob(running, phase = JobPhase.Stopping(phase))
        advanceUntilIdle()
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertTrue(sheet.remember)
        assertNull(sheet.rememberReason)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals("Ada", ports.names.value.labels["s1"])
        assertEquals("", ports.names.value.remembered["s1"])
    }

    private fun namingDraft() = DraftState(
        words = listOf(Word("s1", 0, 5_000, "One"), Word("s2", 5_000, 6_000, "Two")),
        labels = emptyMap(),
        automatic = emptySet(),
        suggestions = emptyList(),
        tentativeFromMs = 6_000,
        namingOpen = true,
    )

    @Test fun changingModelAvailabilityKeepsAnExplicitOptOutAndCannotEnrolOnSave() = runTest(dispatcher) {
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("b"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marta")),
            NoteEvent.NameSheet(NameSheetEvent.RememberChanged(false)),
        )
        ports.voiceModelReady.value = false
        advanceUntilIdle()
        assertEquals(RememberReason.NO_MODEL, (vm.now().sheet as NoteSheet.NameSpeaker).ui.rememberReason)
        ports.voiceModelReady.value = true
        advanceUntilIdle()
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertTrue(sheet.rememberEnabled)
        assertFalse(sheet.remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Marta")), ports.relabels)
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test fun anUnvisitedDocumentSpeakerCannotPickAVoiceForgottenInSettings() = runTest(dispatcher) {
        forgetBeforeSelectingAnotherSpeaker(first = "c", next = "b")
    }

    @Test fun anUnvisitedDraftSpeakerCannotPickAVoiceForgottenInSettings() = runTest(dispatcher) {
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), namingDraft()))
        forgetBeforeSelectingAnotherSpeaker(first = "s2", next = "s1")
    }

    private fun TestScope.forgetBeforeSelectingAnotherSpeaker(first: String, next: String) {
        val vm = NoteViewModel(saved, NoteKey(NOTE), ports, CLOCK, dispatcher)
        fun sheet() = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        val route = backgroundScope.launch { vm.state.collect {} }
        vm.onVisible(true)
        runCurrent()
        send(
            vm,
            NoteEvent.SpeakerTap(first),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.OpenSettings),
        )
        assertEquals("Anna Ricci", sheet().voices.single().name)
        vm.onVisible(false)
        route.cancel()
        // The route, then its cached transcript, stop collecting after five seconds each.
        advanceTimeBy(11_000)
        ports.saved.value = SavedVoices(emptyList(), null)
        runCurrent()

        vm.onVisible(true)
        vm.onResume()
        backgroundScope.launch { vm.state.collect {} }
        // Select from the retained sheet before the transcript has rebuilt on the compute dispatcher.
        send(vm, NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker(next)))
        val selected = sheet()
        assertEquals(next, selected.speakerId)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.PickVoice("anna")))
        assertEquals(selected.name, sheet().name)
        assertTrue(selected.voices.isEmpty())
        send(vm, NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker(first)))
        assertEquals("Luca", sheet().name)
        assertTrue(sheet().voices.isEmpty())
    }

    @Test fun forgettingEveryoneInSettingsRemovesSavedVoicesAndPrintsFromEveryOpenForm() = runTest(dispatcher) {
        ports.voiceModelReady.value = false
        ports.printRows.value += "c" to ports.printRows.value.getValue("b")
        val vm = viewModel()
        fun sheet() = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        send(
            vm,
            NoteEvent.SpeakerTap("c"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marta")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.OpenSettings),
        )
        assertEquals(NoteEffect.OpenSettings, effects.last())
        assertEquals(RememberReason.NO_MODEL, sheet().rememberReason)
        assertEquals("Anna Ricci", sheet().voices.single().name)
        vm.onVisible(false)
        advanceUntilIdle()
        // Forget everyone removes the note prints before publishing the empty saved voices list.
        ports.printRows.value = emptyMap()
        ports.saved.value = SavedVoices(emptyList(), null)
        ports.voiceModelReady.value = true
        vm.onVisible(true)
        vm.onResume()
        advanceUntilIdle()

        assertEquals("Luca", sheet().name)
        assertTrue(sheet().voices.isEmpty())
        assertFalse(sheet().rememberEnabled)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")))
        assertEquals("Marta", sheet().name)
        assertEquals(RememberReason.NO_PRINT, sheet().rememberReason)
        assertFalse(sheet().rememberEnabled)
        assertTrue(sheet().voices.isEmpty())
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Luca", "c" to "Marta")), ports.relabels)
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test fun forgettingAPickedVoiceDoesNotTurnItsConsentIntoANewEnrolment() = runTest(dispatcher) {
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val source = object : NotePorts by ports {
            override suspend fun prints(id: String, variantId: String): Map<String, SpeakerPrint> {
                if (ports.saved.value.voices.isEmpty()) {
                    reading.complete(Unit)
                    resume.await()
                }
                return ports.printRows.value
            }
        }
        val vm = viewModel(notePorts = source)
        fun sheet() = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        send(vm, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.PickVoice("anna")))
        assertTrue(sheet().remember)
        // Forgetting a single person leaves the speaker's own print intact.
        ports.saved.value = SavedVoices(emptyList(), null)
        advanceUntilIdle()

        assertTrue(reading.isCompleted)
        assertEquals("Anna Ricci", sheet().name)
        assertFalse(sheet().remember)
        assertTrue(sheet().voices.isEmpty())
        send(vm, NoteEvent.NameSheet(NameSheetEvent.NameChanged("Anna R.")))
        resume.complete(Unit)
        advanceUntilIdle()
        assertEquals("Anna R.", sheet().name)
        assertTrue(sheet().rememberEnabled)
        assertFalse(sheet().remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Anna R.")), ports.relabels)
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test fun forgettingThePersonInAnUnansweredQuestionDoesNotChooseSomeoneElse() = runTest(dispatcher) {
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Anna")))
        assertEquals("Anna Ricci", (vm.now().sheet as NoteSheet.NameSpeaker).ui.samePerson)
        ports.saved.value = SavedVoices(emptyList(), null)
        advanceUntilIdle()
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertNull(sheet.samePerson)
        assertFalse(sheet.remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Anna")), ports.relabels)
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test fun forgettingAConfirmedVoiceInSettingsClearsItsRenameQuestionButKeepsTheName() = runTest(dispatcher) {
        ports.voiceModelReady.value = false
        val print = ports.printRows.value.getValue("b")
        ports.printRows.value = mapOf("b" to print.copy(match = Match("anna", 0.9f, Match.State.CONFIRMED)))
        val vm = viewModel()
        fun sheet() = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        send(vm, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")))
        assertEquals("Anna Ricci", sheet().renameSaved)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.OpenSettings))
        vm.onVisible(false)
        advanceUntilIdle()
        ports.printRows.value = mapOf("b" to print)
        ports.saved.value = SavedVoices(emptyList(), null)
        ports.voiceModelReady.value = true
        vm.onVisible(true)
        vm.onResume()
        advanceUntilIdle()

        assertEquals("Luca", sheet().name)
        assertNull(sheet().renameSaved)
        assertNull(sheet().notName)
        assertTrue(sheet().rememberEnabled)
        assertFalse(sheet().remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Luca")), ports.relabels)
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test fun forgettingAnUnrelatedPersonKeepsThePickedVoiceAndItsConsent() = runTest(dispatcher) {
        val anna = ports.saved.value
        ports.saved.value = SavedVoices(anna.voices + SavedVoice(voice("other", "Other"), 1, false), null)
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.PickVoice("anna")))
        ports.saved.value = anna
        advanceUntilIdle()

        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals("anna", sheet.voices.single().id)
        assertTrue(sheet.remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf("enrol:v1:b:anna:Anna Ricci"), ports.voiceOps)
    }

    @Test fun removingTheVoiceModelBeforeSavePreventsEnrolmentButStillSavesTheName() = runTest(dispatcher) {
        val vm = viewModel()
        send(vm, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marta")))
        assertTrue((vm.now().sheet as NoteSheet.NameSpeaker).ui.remember)
        ports.voiceModelReady.value = false
        advanceUntilIdle()
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertFalse(sheet.rememberEnabled)
        assertFalse(sheet.remember)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertEquals(listOf(mapOf("b" to "Marta")), ports.relabels)
        assertTrue(ports.voiceOps.isEmpty())
    }

    @Test
    fun theNameSheetAsksAboutTheSamePersonThenEnrolsANewVoice() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.SpeakerTap("b"))
        val open = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals(SpeakerNameUi.Placeholder(2, "Speaker 2"), open.label)
        assertEquals("", open.name)
        assertEquals(WORDS.filter { it.speaker == "b" }.first().text, open.quote)
        assertTrue(open.remember)

        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.NameChanged("Anna")))
        val asking = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals("Anna Ricci", asking.samePerson)
        assertEquals(SaveState.BLOCKED_BY_QUESTION, asking.save)
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.SaveBlocked))
        assertTrue("Save with the question open saves nothing", ports.relabels.isEmpty())
        assertNotNull(viewModel.now().sheet)

        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.SomeoneElse), NoteEvent.NameSheet(NameSheetEvent.Save))
        assertNull(viewModel.now().sheet)
        assertEquals(listOf(mapOf("b" to "Anna")), ports.relabels)
        assertTrue("enrol:b:null:Anna" in ports.calls)
    }

    /** D112 / L-86: move to another speaker without closing, switch it to background, Save once, then Undo. */
    @Test
    fun theSpeakerRowSwitchesSpeakersAndOneSaveWithUndoCoversTheBackgroundVoice() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.SpeakerTap("b"))
        val open = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals(listOf("a", "b", "c"), open.speakers.map { it.speakerId })
        assertTrue(open.canBackground)
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marta")))
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")))
        val third = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals("c", third.speakerId)
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.BackgroundChanged(true)))
        val switched = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertTrue(switched.speakers.first { it.speakerId == "c" }.background)
        // Back to b: the typed name is still there.
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")))
        assertEquals("Marta", (viewModel.now().sheet as NoteSheet.NameSpeaker).ui.name)
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.RememberChanged(false)))
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.Save))
        assertNull(viewModel.now().sheet)
        assertEquals(listOf(mapOf("b" to "Marta")), ports.relabels)
        assertEquals(listOf(mapOf("c" to true)), ports.backgrounds)
        val snackbar = checkNotNull(viewModel.now().snackbar)
        assertEquals(SnackbarKind.NAMED_AND_BACKGROUND, snackbar.kind)
        assertEquals("Marta", snackbar.text)
        assertEquals(1, snackbar.count)
        assertTrue(snackbar.undo)

        send(viewModel, NoteEvent.SnackbarUndo)
        assertNull(viewModel.now().snackbar)
        assertEquals(mapOf("c" to false), ports.backgrounds.last())
        assertEquals("Speaker 2", ports.relabels.last()["b"])
    }

    /** D-1613: tapping Pause or switching speakers mid-sample silences audio and keeps the icon in sync. */
    @Test
    fun nameSheetPauseStopsSampleAndSwitchingSpeakersSilencesPreviousSample() = runTest(dispatcher) {
        val s1 = SpeakerEntity(
            NOTE, "v1", "s1", 0, "Speaker 1", isPlaceholder = true, placeholderNumber = 1,
            speakingMs = 6_000, wordCount = 2, sampleStartMs = 1_000, sampleEndMs = 6_000,
        )
        val s2 = SpeakerEntity(
            NOTE, "v1", "s2", 1, "Speaker 2", isPlaceholder = true, placeholderNumber = 2,
            speakingMs = 6_000, wordCount = 2, sampleStartMs = 10_000, sampleEndMs = 16_000,
        )
        ports.details.value = documentNote().copy(speakers = listOf(s1, s2))
        ports.wordRows.value = listOf(
            WordEntity(NOTE, "v1", 0, 1_000, 1_500, "s1", "hello"),
            WordEntity(NOTE, "v1", 1, 10_000, 10_500, "s2", "world"),
        )
        val viewModel = viewModel()

        // Open sheet on Speaker 2 and start its sample.
        send(viewModel, NoteEvent.SpeakerTap("s2"), NoteEvent.NameSheet(NameSheetEvent.PlaySample))
        assertTrue((viewModel.now().sheet as NoteSheet.NameSpeaker).ui.sampling)
        assertTrue(ports.playback.value.playing)
        assertEquals("playRange:10000-16000", ports.calls.last())

        // Tapping Pause silences the sample, restores Play icon, and keeps the meeting player silent.
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.StopSample))
        assertFalse((viewModel.now().sheet as NoteSheet.NameSpeaker).ui.sampling)
        assertFalse(ports.playback.value.playing)
        assertFalse(ports.playback.value.sample)
        assertEquals("stopSample", ports.calls.last())

        // A second PlaySample while already sampling also stops instead of restarting.
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.PlaySample), NoteEvent.NameSheet(NameSheetEvent.PlaySample))
        assertFalse((viewModel.now().sheet as NoteSheet.NameSpeaker).ui.sampling)
        assertFalse(ports.playback.value.playing)
        assertEquals("stopSample", ports.calls.last())

        // Play Speaker 2 again without closing the sheet, then switch to Speaker 1 mid-sample.
        send(
            viewModel,
            NoteEvent.NameSheet(NameSheetEvent.PlaySample),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("s1")),
        )
        val s1Sheet = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals("s1", s1Sheet.speakerId)
        assertFalse(s1Sheet.sampling)
        assertFalse(ports.playback.value.playing)
        assertFalse(ports.playback.value.sample)

        // Playing Speaker 1 starts Speaker 1's sample cleanly; Cancel stops it.
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.PlaySample))
        assertTrue((viewModel.now().sheet as NoteSheet.NameSpeaker).ui.sampling)
        assertEquals("playRange:1000-6000", ports.calls.last())
        send(viewModel, NoteEvent.NameSheet(NameSheetEvent.Cancel))
        assertNull(viewModel.now().sheet)
        assertFalse(ports.playback.value.playing)
        assertFalse(ports.playback.value.sample)
    }

    /** Round-1 review #3: Undo restores a sole-enrolment voice through the dedicated rollback operation. */
    @Test
    fun undoRestoresAnUnenrolledSoleEnrolmentVoiceViaItsCapturedRollback() = runTest(dispatcher) {
        val annaVoice = voice("anna", "Anna Ricci").copy(colourIndex = 2)
        val confirmed = Match("anna", 0.9f, Match.State.CONFIRMED)
        ports.saved.value = SavedVoices(listOf(SavedVoice(annaVoice, 2, false)), null)
        ports.details.value = documentNote().copy(
            speakers = SPEAKERS.map { if (it.speakerId == "a") it.copy(label = "Anna Ricci") else it },
        )
        ports.printRows.value = mapOf(
            "a" to SpeakerPrint(FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[0] = 1f }, 12.0, confirmed),
        )
        val rollback = UnenrolRollback(
            noteId = NOTE,
            variantId = "v1",
            speakerId = "a",
            voice = annaVoice,
            forgotten = true,
            match = confirmed,
            scrubbedNotes = mapOf("other-note" to mapOf("v1/s1" to Match("anna", 0.8f, Match.State.AUTO))),
        )
        ports.nextUnenrolRollback = rollback

        val viewModel = viewModel()
        send(
            viewModel,
            NoteEvent.SpeakerTap("a"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Annette")),
            NoteEvent.NameSheet(NameSheetEvent.SomeoneElse),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.BackgroundChanged(true)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertTrue("unenrolWithRollback:v1:a" in ports.voiceOps)
        assertNotNull(viewModel.now().snackbar)
        ports.voiceOps.clear()

        send(viewModel, NoteEvent.SnackbarUndo)
        assertEquals(listOf(rollback), ports.restoredRollbacks)
        assertEquals(listOf("unenrol:v1:a", "restoreUnenrol:v1:a:anna"), ports.voiceOps)
    }

    /**
     * Round-2 review: A (Alice, count 1) -> Bob, B (Bob, count 1) -> new Carol, C -> background; Save then Undo.
     * Replaying inverse voice ops in strict reverse order never temporarily deletes Bob, keeps Bob's final count at 1,
     * removes Carol, restores Alice, clears C's background flag, and leaves Bob's matches in another note intact.
     */
    @Test
    fun undoReplaysVoiceOpsInStrictReverseOrderAcrossMultiSpeakerSave() = runTest(dispatcher) {
        val alice = voice("alice", "Alice").copy(count = 1, colourIndex = 0)
        val bob = voice("bob", "Bob").copy(count = 1, colourIndex = 1)
        val bobInOtherNote = Match("bob", 0.85f, Match.State.AUTO)
        val stateful = StatefulVoicePorts(listOf(alice, bob), mutableMapOf("v1/s1" to bobInOtherNote))
        stateful.details.value = documentNote().copy(
            speakers = SPEAKERS.map {
                when (it.speakerId) {
                    "a" -> it.copy(label = "Alice")
                    "b" -> it.copy(label = "Bob")
                    else -> it
                }
            },
        )
        fun unitPrint(axis: Int, match: Match? = null) =
            SpeakerPrint(FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[axis] = 1f }, 12.0, match)
        stateful.printRows.value = mapOf(
            "a" to unitPrint(0, Match("alice", 0.9f, Match.State.CONFIRMED)),
            "b" to unitPrint(1, Match("bob", 0.9f, Match.State.CONFIRMED)),
            "c" to unitPrint(2),
        )

        val viewModel = viewModel(notePorts = stateful)
        send(
            viewModel,
            NoteEvent.SpeakerTap("a"),
            NoteEvent.NameSheet(NameSheetEvent.PickVoice("bob")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Carol")),
            NoteEvent.NameSheet(NameSheetEvent.SomeoneElse),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.BackgroundChanged(true)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertNotNull(viewModel.now().snackbar)
        assertNull(stateful.voices["alice"])
        assertEquals(1, stateful.voices["bob"]?.count)
        assertEquals(1, stateful.voices.values.single { it.name == "Carol" }.count)
        stateful.voiceOps.clear()

        send(viewModel, NoteEvent.SnackbarUndo)
        assertEquals(
            listOf("unenrol:v1:b", "moveEnrolments:v1", "restoreUnenrol:v1:a:alice"),
            stateful.voiceOps,
        )
        assertEquals(1, stateful.voices["alice"]?.count)
        assertEquals(1, stateful.voices["bob"]?.count)
        assertTrue(stateful.voices.values.none { it.name == "Carol" })
        assertEquals(Match("alice", 0.9f, Match.State.CONFIRMED), stateful.printRows.value["a"]?.match)
        assertEquals(Match("bob", 0.9f, Match.State.CONFIRMED), stateful.printRows.value["b"]?.match)
        assertEquals(mapOf("c" to false), stateful.backgrounds.last())
        assertEquals(bobInOtherNote, stateful.otherNoteMatches["v1/s1"])
    }

    @Test fun transferringASolePrintKeepsThePersonAndUndoInEitherRowOrder() = runTest(dispatcher) {
        checkRebinding("a", "b", swap = false)
        checkRebinding("b", "a", swap = false)
    }

    @Test fun swappingTwoConfirmedSpeakersKeepsBothPeopleAndUndoInEitherRowOrder() = runTest(dispatcher) {
        checkRebinding("a", "b", swap = true)
        checkRebinding("b", "a", swap = true)
    }

    private fun bindingStore(b: Match?, c: Match?): StatefulVoicePorts {
        val luca = voice("luca", "Luca")
        val anna = voice("anna", "Anna")
        val store = StatefulVoicePorts(listOf(luca, anna), mutableMapOf())
        val matches = mapOf("a" to Match(luca.id, 0.9f, Match.State.CONFIRMED), "b" to b, "c" to c)
        store.details.value = documentNote().copy(
            speakers = SPEAKERS.map { row ->
                val owner = matches[row.speakerId]?.voiceId?.let(store.voices::get)
                if (owner == null) row else row.copy(label = owner.name, isPlaceholder = false)
            } + SpeakerEntity(NOTE, "v1", "d", 3, "Tina", isPlaceholder = false, speakingMs = 4_000, wordCount = 2),
        )
        store.printRows.value = matches.mapValues { (id, match) ->
            val unit = FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[id.single() - 'a'] = 1f }
            SpeakerPrint(unit, 12.0, match)
        }
        return store
    }

    /** A background change makes the combined Save offer Undo. */
    private fun TestScope.saveWithUndo(vm: NoteViewModel) {
        send(
            vm,
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("d")),
            NoteEvent.NameSheet(NameSheetEvent.BackgroundChanged(true)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertNotNull(vm.now().snackbar)
    }

    @Test fun aRemovalScrubbingTheTransferRecipientDoesNotBreakSaveOrUndo() = runTest(dispatcher) {
        val store = bindingStore(Match("anna", 0.8f, Match.State.AUTO), Match("anna", 0.9f, Match.State.CONFIRMED))
        val before = store.printRows.value
        val vm = viewModel(notePorts = store)
        send(
            vm,
            NoteEvent.SpeakerTap("a"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marco")),
            NoteEvent.NameSheet(NameSheetEvent.SomeoneElse),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")),
            NoteEvent.NameSheet(NameSheetEvent.PickVoice("luca")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Chiara")),
            NoteEvent.NameSheet(NameSheetEvent.SomeoneElse),
        )
        saveWithUndo(vm)
        assertTrue("unenrolWithRollback:v1:c" in store.voiceOps)
        assertEquals("luca", store.printRows.value["b"]?.match?.voiceId)
        assertEquals(setOf("Luca", "Marco", "Chiara"), store.voices.values.map { it.name }.toSet())
        send(vm, NoteEvent.SnackbarUndo)
        assertEquals(before, store.printRows.value)
        assertEquals(setOf("luca", "anna"), store.voices.keys)
    }

    @Test fun forgettingTheMovedVoiceStillSavesANewPersonAndAnUnrelatedChoice() = runTest(dispatcher) {
        val store = bindingStore(null, null)
        store.forgetBeforeMove = "luca"
        val vm = viewModel(notePorts = store)
        send(
            vm,
            NoteEvent.SpeakerTap("a"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marco")),
            NoteEvent.NameSheet(NameSheetEvent.SomeoneElse),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")),
            NoteEvent.NameSheet(NameSheetEvent.PickVoice("luca")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.PickVoice("anna")),
        )
        saveWithUndo(vm)
        assertTrue("moveEnrolments:v1" in store.voiceOps)
        assertEquals(setOf("Marco", "Anna"), store.voices.values.map { it.name }.toSet())
        assertNull(store.printRows.value["b"]?.match)
        assertEquals("anna", store.printRows.value["c"]?.match?.voiceId)
        store.voiceOps.clear()
        send(vm, NoteEvent.SnackbarUndo)
        assertEquals(setOf("anna"), store.voices.keys)
        assertTrue(store.printRows.value.values.all { it.match == null })
        assertFalse(store.voiceOps.any { it.startsWith("setMatch:") || it.startsWith("moveEnrolments:") })
    }

    @Test fun aSwapAfterForgettingOnePersonMovesOnlyTheSurvivorInBothDirections() = runTest(dispatcher) {
        val anna = Match("anna", 0.9f, Match.State.CONFIRMED)
        val store = bindingStore(anna, null)
        store.forgetBeforeMove = "luca"
        val vm = viewModel(notePorts = store)
        send(
            vm,
            NoteEvent.SpeakerTap("a"),
            NoteEvent.NameSheet(NameSheetEvent.PickVoice("anna")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("b")),
            NoteEvent.NameSheet(NameSheetEvent.PickVoice("luca")),
        )
        saveWithUndo(vm)
        assertTrue("moveEnrolments:v1" in store.voiceOps)
        assertEquals("anna", store.printRows.value["a"]?.match?.voiceId)
        assertNull(store.printRows.value["b"]?.match)
        send(vm, NoteEvent.SnackbarUndo)
        assertNull(store.printRows.value["a"]?.match)
        assertEquals(anna, store.printRows.value["b"]?.match)
        assertEquals(setOf("anna"), store.voices.keys)
    }

    private fun TestScope.checkRebinding(source: String, receiver: String, swap: Boolean) {
        val luca = voice("luca", "Luca").copy(colourIndex = 1, seconds = 12.0)
        val anna = voice("anna", "Anna").copy(
            colourIndex = 2,
            seconds = 12.0,
            mean = FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[1] = 1f },
        )
        val originals = if (swap) listOf(luca, anna) else listOf(luca)
        val other = originals.associate { it.id to Match(it.id, 0.85f, Match.State.AUTO) }
        val store = StatefulVoicePorts(originals, other.toMutableMap())
        val owners = mapOf(source to luca, receiver to anna.takeIf { swap })
        store.details.value = documentNote().copy(
            speakers = SPEAKERS.map { row ->
                owners[row.speakerId]?.let { row.copy(label = it.name, isPlaceholder = false) } ?: row
            },
        )
        val prints = owners.mapValues { (id, person) ->
            val unit = FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[if (id == source) 0 else 1] = 1f }
            SpeakerPrint(unit, 12.0, person?.let { Match(it.id, 0.9f, Match.State.CONFIRMED) })
        }
        store.printRows.value = prints
        val vm = viewModel(notePorts = store)
        send(vm, NoteEvent.SpeakerTap(source))
        if (swap) {
            send(vm, NoteEvent.NameSheet(NameSheetEvent.PickVoice("anna")))
        } else {
            send(
                vm,
                NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marco")),
                NoteEvent.NameSheet(NameSheetEvent.SomeoneElse),
            )
        }
        send(
            vm,
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker(receiver)),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.SamePerson),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.BackgroundChanged(true)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertNotNull(vm.now().snackbar)
        assertEquals(1, store.voices["luca"]?.count)
        assertEquals("luca", store.printRows.value[receiver]?.match?.voiceId)
        val target = if (swap) "anna" else store.voices.values.single { it.name == "Marco" }.id
        assertEquals(1, store.voices[target]?.count)
        assertEquals(target, store.printRows.value[source]?.match?.voiceId)
        assertTrue(store.printRows.value.values.all { it.match?.state == Match.State.CONFIRMED })
        assertEquals(other, store.otherNoteMatches)
        send(vm, NoteEvent.SnackbarUndo)
        store.assertRestored(originals)
        assertEquals(prints, store.printRows.value)
        assertEquals(other, store.otherNoteMatches)
        assertEquals(mapOf("c" to false), store.backgrounds.last())
    }

    /** Round-1 review #4: Save -> switch transcript version -> Undo still rolls back the edited variant. */
    @Test
    fun undoTargetsTheEditedVariantEvenAfterSwitchingTranscriptVersions() = runTest(dispatcher) {
        ports.details.value = documentNote(variants = 2)
        val earlier = Match("anna", 0.45f, Match.State.SUGGESTED)
        ports.printRows.value = mapOf(
            "b" to SpeakerPrint(FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[0] = 1f }, 8.0, earlier),
        )
        val viewModel = viewModel()
        send(
            viewModel,
            NoteEvent.SpeakerTap("b"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Marta")),
            NoteEvent.NameSheet(NameSheetEvent.SelectSpeaker("c")),
            NoteEvent.NameSheet(NameSheetEvent.BackgroundChanged(true)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertNotNull(viewModel.now().snackbar)
        assertTrue("enrol:v1:b:null:Marta" in ports.voiceOps)
        ports.voiceOps.clear()

        // Switch the selected transcript version to v2 while the Undo snackbar is still available.
        send(viewModel, NoteEvent.PickVersion(1))
        ports.details.value = ports.details.value!!.let { it.copy(note = it.note.copy(selectedVariant = "v2")) }
        advanceUntilIdle()

        send(viewModel, NoteEvent.SnackbarUndo)
        assertEquals(listOf("unenrol:v1:b", "setMatch:v1:b:SUGGESTED"), ports.voiceOps)
    }

    @Test
    fun aSealedMergeAddsAVersionAndCarriesThePrints() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.SpeakerTap("b"), NoteEvent.NameSheet(NameSheetEvent.MergeInto))
        val merge = (viewModel.now().sheet as NoteSheet.Merge).ui
        assertEquals(listOf("a", "c"), merge.targets.map { it.speakerId })
        send(viewModel, NoteEvent.Merge(MergeEvent.PickTarget("a")))
        assertEquals("a", (viewModel.now().sheet as NoteSheet.Merge).ui.confirm?.speakerId)
        send(viewModel, NoteEvent.Merge(MergeEvent.Confirm))
        assertTrue("merge:b>a" in ports.calls)
        assertTrue("copyPrints:v1>v2-b" in ports.calls)
        assertNull(viewModel.now().sheet)
    }

    @Test
    fun aDraftSpeakerIsNamedThroughTheDraftNames() = runTest(dispatcher) {
        val viewModel = viewModel()
        val draft = DraftState(
            words = listOf(Word("s1", 0, 5_000, "Lunga"), Word("s2", 5_000, 6_000, "phrase")),
            labels = emptyMap(),
            automatic = emptySet(),
            suggestions = emptyList(),
            tentativeFromMs = 6_000,
            namingOpen = true,
        )
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft))
        advanceUntilIdle()
        send(viewModel, NoteEvent.SpeakerTap("s1"))
        val sheet = (viewModel.now().sheet as NoteSheet.NameSpeaker).ui
        assertTrue(sheet.draft)
        assertEquals("Lunga", sheet.quote)
        assertFalse("Transcribing has no player for the sample", sheet.canSample)
        send(
            viewModel,
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertEquals("Luca", ports.names.value.labels["s1"])
        assertEquals("", ports.names.value.remembered["s1"])
        assertTrue("a draft never rewrites the document", ports.relabels.isEmpty())

        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft.copy(namingOpen = false)))
        advanceUntilIdle()
        assertEquals(ReadOnlyReason.SAVING, viewModel.now().readOnlyReason)
        send(viewModel, NoteEvent.SpeakerTap("s1"))
        assertEquals(NoteDialog.ReadOnly(ReadOnlyReason.SAVING), viewModel.now().dialog)
    }

    @Test fun anExplicitDraftEnrollmentSurvivesReopeningAndCorrectingTheName() = runTest(dispatcher) {
        ports.rememberVoices.value = false
        val draft = DraftState(
            words = listOf(Word("s1", 0, 5_000, "One"), Word("s2", 5_000, 12_000, "Two")),
            labels = emptyMap(),
            automatic = emptySet(),
            suggestions = emptyList(),
            tentativeFromMs = 12_000,
            namingOpen = true,
        )
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft))
        val vm = viewModel()
        send(
            vm,
            NoteEvent.SpeakerTap("s2"),
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca")),
            NoteEvent.NameSheet(NameSheetEvent.RememberChanged(true)),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertEquals("Luca", ports.names.value.labels["s2"])
        assertEquals("", ports.names.value.remembered["s2"])
        // Publish the stored draft, as the checkpoint observer and processing tracker do after these writes.
        ports.names.value = CheckpointNames(mapOf("s2" to "Luca"), emptyMap(), remembered = mapOf("s2" to ""))
        val named = draft.copy(labels = mapOf("s2" to "Luca"))
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), named))
        advanceUntilIdle()
        send(vm, NoteEvent.SpeakerTap("s2"))
        assertTrue((vm.now().sheet as NoteSheet.NameSpeaker).ui.remember)
        send(
            vm,
            NoteEvent.NameSheet(NameSheetEvent.NameChanged("Luca Bianchi")),
            NoteEvent.NameSheet(NameSheetEvent.Save),
        )
        assertEquals("Luca Bianchi", ports.names.value.labels["s2"])
        assertEquals("", ports.names.value.remembered["s2"])
    }

    @Test fun anInlineOnlyDraftSpeakerCanBeNamedAndChosenAsAMergeTarget() = runTest(dispatcher) {
        val words = interjectionWords()
        val draft = DraftState(
            words,
            mapOf("ada" to "Ada", "ben" to "Ben"),
            emptySet(),
            emptyList(),
            8500,
            namingOpen = true,
        )
        ports.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draft))
        val vm = viewModel()
        assertEquals(listOf("ada"), vm.now().turns.map { it.speakerId })
        send(vm, NoteEvent.SpeakerTap("ben"))
        val sheet = (vm.now().sheet as NoteSheet.NameSpeaker).ui
        assertEquals(SpeakerNameUi.Named("Ben"), sheet.label)
        assertEquals(SpeakerTone.Two, sheet.tone)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Cancel))
        send(vm, NoteEvent.SpeakerTap("ada"), NoteEvent.NameSheet(NameSheetEvent.MergeInto))
        val targets = (vm.now().sheet as NoteSheet.Merge).ui.targets
        assertEquals(listOf("ben"), targets.map { it.speakerId })
        assertEquals(SpeakerTone.Two, targets.single().tone)
    }

    @Test fun anInlineOnlySealedSpeakerKeepsTheAssignedToneInNamingAndMergeTargets() = runTest(dispatcher) {
        ports.wordRows.value = interjectionWords().mapIndexed { index, word ->
            WordEntity(NOTE, "v1", index, word.startMs, word.endMs, word.speaker, word.text)
        }
        ports.details.value = documentNote().copy(
            speakers = listOf(
                SpeakerEntity(NOTE, "v1", "ada", 0, "Ada", isPlaceholder = false, wordCount = 17),
                SpeakerEntity(NOTE, "v1", "ben", 1, "Ben", isPlaceholder = false, wordCount = 2),
            ),
        )
        val vm = viewModel()
        assertEquals(listOf("ada"), vm.now().turns.map { it.speakerId })
        send(vm, NoteEvent.SpeakerTap("ben"))
        assertEquals(SpeakerTone.Two, (vm.now().sheet as NoteSheet.NameSpeaker).ui.tone)
        send(vm, NoteEvent.NameSheet(NameSheetEvent.Cancel))
        send(vm, NoteEvent.SpeakerTap("ada"), NoteEvent.NameSheet(NameSheetEvent.MergeInto))
        assertEquals(SpeakerTone.Two, (vm.now().sheet as NoteSheet.Merge).ui.targets.single().tone)
    }

    private fun interjectionWords(): List<Word> = Transcript.fromJson(
        java.io.File(checkNotNull(System.getProperty("zirmeto.interjections")), "acknowledgment.words.json").readText(),
    ).words

    // Queue actions. --------------------------------------------------------------------------------------------

    @Test
    fun theFirstTranscribeAsksForNotificationsOnce() = runTest(dispatcher) {
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        ports.askNotifications = true
        val viewModel = viewModel()
        send(viewModel, NoteEvent.BannerAction("PLAIN_AUDIO", BannerAction.TRANSCRIBE))
        assertEquals(listOf<NoteEffect>(NoteEffect.RequestNotifications), effects)
        assertEquals(listOf("markAsked", "transcribe:TRANSCRIBE"), ports.calls.takeLast(2))
        send(viewModel, NoteEvent.BannerAction("PLAIN_AUDIO", BannerAction.TRANSCRIBE))
        assertEquals("asked once", 1, effects.count { it == NoteEffect.RequestNotifications })

        ports.transcribeOutcome = TranscribeOutcome.NeedsConsent
        send(viewModel, NoteEvent.BannerAction("PLAIN_AUDIO", BannerAction.TRANSCRIBE))
        assertEquals(NoteEffect.OpenModelDownload(ModelDownloadKey(NOTE)), effects.last())
    }

    @Test
    fun sheetsAndDialogsComeBackAfterProcessDeath() = runTest(dispatcher) {
        val first = viewModel()
        send(first, NoteEvent.More)
        assertTrue(first.now().sheet is NoteSheet.Actions)
        assertTrue("a new ViewModel over the same saved state", viewModel().now().sheet is NoteSheet.Actions)

        send(first, NoteEvent.SheetAction(NoteAction.RENAME))
        assertEquals(NoteDialog.Rename("Weekly sync"), first.now().dialog)
        val restored = viewModel()
        assertEquals(NoteDialog.Rename("Weekly sync"), restored.now().dialog)
        assertNull(restored.now().sheet)
    }

    @Test
    fun thePlainAudioBannerAndSheetRequestANewAttemptWhileRetryKeepsTheOldPin() = runTest(dispatcher) {
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        val waiting = job(JobState.NEEDS_CONSENT)
        ports.setJob(waiting)
        val vm = viewModel()
        send(vm, NoteEvent.BannerAction("PLAIN_AUDIO", BannerAction.TRANSCRIBE))
        assertEquals(waiting, ports.newVersionOf?.job)
        val failed = job(JobState.FAILED, failure = "SPACE")
        ports.setJob(failed)
        send(vm, NoteEvent.More, NoteEvent.SheetAction(NoteAction.TRANSCRIBE))
        assertEquals(failed, ports.newVersionOf?.job)
        send(vm, NoteEvent.BannerAction(BannerKind.TX_FAILED.name, BannerAction.TRY_AGAIN))
        assertEquals(3, ports.calls.count { it == "transcribe:TRANSCRIBE" })
        assertNull(ports.newVersionOf)
    }

    @Test
    fun aFailedVersionOffersSeparateTranscribeAgainAndTryAgainActions() = runTest(dispatcher) {
        val failed = job(JobState.FAILED, JobKind.TRANSCRIBE_AGAIN, failure = "SPACE")
        ports.setJob(failed)
        val vm = viewModel()
        send(vm, NoteEvent.More, NoteEvent.SheetAction(NoteAction.TRANSCRIBE_AGAIN))
        assertEquals(failed, ports.newVersionOf?.job)
        send(vm, NoteEvent.BannerAction(BannerKind.TX_FAILED.name, BannerAction.TRY_AGAIN))
        assertEquals(2, ports.calls.count { it == "transcribe:TRANSCRIBE_AGAIN" })
        assertNull(ports.newVersionOf)
    }

    @Test
    fun anUnverifiedDocumentOffersNoTranscribeAgainAndItsFailureClears() = runTest(dispatcher) {
        ports.details.value = documentNote(DocumentState.UNVERIFIED)
        val viewModel = viewModel()
        ports.setJob(job(JobState.FAILED, JobKind.TRANSCRIBE_AGAIN, failure = "DOCUMENT_UNVERIFIED"))
        advanceUntilIdle()
        send(viewModel, NoteEvent.More)
        val row = (viewModel.now().sheet as NoteSheet.Actions).ui.transcribeRow
        assertEquals(TranscribeRowUi.TranscribeAgainUnavailable, row)
        send(viewModel, NoteEvent.SheetAction(NoteAction.TRANSCRIBE_AGAIN))
        assertFalse(ports.calls.any { it.startsWith("transcribe") })

        val failed = viewModel.now().banners.single { it.kind == BannerKind.TX_FAILED }
        assertEquals("failed: DOCUMENT_UNVERIFIED", failed.args.text)
        assertTrue("no Try again: it fails the same way", failed.actions.isEmpty())
        send(viewModel, NoteEvent.DismissBanner(failed.id))
        assertEquals("clearFailed", ports.calls.last())
    }

    @Test
    fun pausedRowsResumeOrStartOverWithConfirmation() = runTest(dispatcher) {
        val viewModel = viewModel()
        ports.setJob(job(JobState.PAUSED, JobKind.TRANSCRIBE_AGAIN, doneMs = 1_000))
        advanceUntilIdle()
        send(viewModel, NoteEvent.More)
        assertEquals(TranscribeRowUi.ResumeOrStartOver, (viewModel.now().sheet as NoteSheet.Actions).ui.transcribeRow)
        send(viewModel, NoteEvent.SheetAction(NoteAction.RESUME))
        assertEquals("transcribe:TRANSCRIBE_AGAIN", ports.calls.last())
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.START_OVER))
        assertEquals(NoteDialog.StartOver, viewModel.now().dialog)
        assertFalse("startOver" in ports.calls)
        send(viewModel, NoteEvent.ConfirmDialog)
        assertEquals("startOver", ports.calls.last())

        ports.setJob(job(JobState.QUEUED))
        advanceUntilIdle()
        send(viewModel, NoteEvent.RemoveFromQueue)
        assertEquals("dequeue", ports.calls.last())
    }

    @Test
    fun documentInfoReadsTheDocumentFactsWhenOpened() = runTest(dispatcher) {
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More, NoteEvent.SheetAction(NoteAction.DOCUMENT_INFO))
        val info = (viewModel.now().sheet as NoteSheet.Info).ui
        assertEquals(1_234, info.fileBytes)
        assertEquals("Parakeet", info.model)
        assertEquals(3, info.speakers)
        assertEquals(10.0, info.realtimeFactor!!, 0.001)
    }

    @Test
    fun documentInfoFollowsTheAdoptedVersionAndTheFileOnDisk() = runTest(dispatcher) {
        val source = object : FakeNotePorts() {
            override suspend fun documentFacts(id: String, variantId: String?): DocumentFacts = when {
                variantId == "v1" -> DocumentFacts(1, "Cohere", style = TranscriptStyle.VERBATIM)
                details.value?.note?.documentSignature == "other" -> DocumentFacts(2, "Parakeet")
                else -> DocumentFacts(3, "Cohere", style = TranscriptStyle.CLEAN)
            }
        }
        val vm = viewModel(start = NoteStart.DOCUMENT_INFO, notePorts = source)
        fun info() = (vm.now().sheet as NoteSheet.Info).ui
        assertEquals(true, info().verbatim)

        // A re-transcription finishes while the previous version's info is open. The new one found no speech.
        val both = documentNote(variants = 2)
        val done = both.copy(
            note = both.note.copy(selectedVariant = "v2", documentSignature = "new"),
            variants = both.variants.map { if (it.variantId == "v2") it.copy(wordCount = 0, speakerCount = 0) else it },
        )
        source.details.value = done
        advanceUntilIdle()
        assertEquals(0, info().speakers)
        assertEquals(false, info().verbatim)

        // A file refresh can keep the same variant ID while replacing the decoder and payload.
        source.details.value = done.copy(note = done.note.copy(documentSignature = "other"))
        advanceUntilIdle()
        assertEquals("Parakeet", info().model)
        assertNull(info().verbatim)
    }

    @Test
    fun dismissedDocumentInfoCannotSupplyTheStyleForAReopenedVersion() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val source = object : FakeNotePorts() {
            override suspend fun documentFacts(id: String, variantId: String?): DocumentFacts {
                if (variantId == "v1") {
                    gate.await()
                    return DocumentFacts(1, "Cohere", style = TranscriptStyle.CLEAN)
                }
                return DocumentFacts(2, "Parakeet")
            }
        }
        val both = documentNote(variants = 2)
        source.details.value = both
        val vm = viewModel(start = NoteStart.DOCUMENT_INFO, notePorts = source)
        send(vm, NoteEvent.DismissSheet)
        source.details.value = both.copy(note = both.note.copy(selectedVariant = "v2"))
        send(vm, NoteEvent.More, NoteEvent.SheetAction(NoteAction.DOCUMENT_INFO))
        gate.complete(Unit)
        advanceUntilIdle()
        val info = (vm.now().sheet as NoteSheet.Info).ui
        assertEquals("Parakeet", info.model)
        assertNull(info.verbatim)
    }

    @Test
    fun actionsSheetLoadsDocumentBytesForDocumentNotesAndRefreshesOnReopen() = runTest(dispatcher) {
        ports.documentBytesValue = 12L * 1024 * 1024
        val viewModel = viewModel()
        send(viewModel, NoteEvent.More)
        assertEquals(12L * 1024 * 1024, (viewModel.now().sheet as NoteSheet.Actions).ui.documentBytes)

        send(viewModel, NoteEvent.DismissSheet)
        ports.documentBytesValue = 18L * 1024 * 1024
        send(viewModel, NoteEvent.More)
        assertEquals(18L * 1024 * 1024, (viewModel.now().sheet as NoteSheet.Actions).ui.documentBytes)

        send(viewModel, NoteEvent.DismissSheet)
        ports.details.value = documentNote(audioKind = AudioKind.PLAIN)
        advanceUntilIdle()
        send(viewModel, NoteEvent.More)
        assertNull((viewModel.now().sheet as NoteSheet.Actions).ui.documentBytes)
    }

    @Test
    fun actionsSheetLoadsDocumentBytesOnPickerCancelRestoredSheetAndCancelsStaleReads() = runTest(dispatcher) {
        ports.documentBytesValue = 12L * 1024 * 1024

        // Library long-press -> export -> cancel picker leaves Actions open with documentBytes loaded.
        val fromLibrary = viewModel(start = NoteStart.SAVE_DOCUMENT)
        assertTrue(effects.last() is NoteEffect.CreateFile)
        fromLibrary.onExportTarget(null)
        advanceUntilIdle()
        assertEquals(12L * 1024 * 1024, (fromLibrary.now().sheet as NoteSheet.Actions).ui.documentBytes)

        // Restoring an open Actions sheet after process death also loads documentBytes.
        ports.documentBytesValue = 15L * 1024 * 1024
        val restored = viewModel()
        assertEquals(15L * 1024 * 1024, (restored.now().sheet as NoteSheet.Actions).ui.documentBytes)

        // Dismissing cancels an in-flight read so it cannot overwrite a reopened sheet.
        send(restored, NoteEvent.DismissSheet)
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Long?>()
        val secondGate = CompletableDeferred<Long?>()
        var firstCancelled = false
        var calls = 0
        ports.readDocumentBytes = {
            if (++calls == 1) {
                firstStarted.complete(Unit)
                try {
                    firstGate.await()
                } catch (cancelled: CancellationException) {
                    firstCancelled = true
                    throw cancelled
                }
            } else {
                secondGate.await()
            }
        }

        restored.onEvent(NoteEvent.More)
        runCurrent()
        assertTrue(firstStarted.isCompleted)
        assertNull((restored.now().sheet as NoteSheet.Actions).ui.documentBytes)

        restored.onEvent(NoteEvent.DismissSheet)
        runCurrent()
        assertTrue("dismissing cancels the pending size read", firstCancelled)

        restored.onEvent(NoteEvent.More)
        runCurrent()
        assertNull((restored.now().sheet as NoteSheet.Actions).ui.documentBytes)

        secondGate.complete(22L * 1024 * 1024)
        advanceUntilIdle()
        assertEquals(22L * 1024 * 1024, (restored.now().sheet as NoteSheet.Actions).ui.documentBytes)
    }

    @Test fun transcribeAgainHidesPreviousVariantTurnsUntilNewVariantLoads() = runTest(dispatcher) {
        val v2FirstPageGate = CompletableDeferred<List<WordEntity>>()
        val v2FullGate = CompletableDeferred<List<WordEntity>>()
        val v2Words = List(450) { i ->
            WordEntity(NOTE, "v2", i, i * 100L, i * 100L + 80L, "a", "new$i")
        }
        val gatedPorts = object : FakeNotePorts() {
            override suspend fun words(id: String, variantId: String, from: Int, limit: Int): List<WordEntity> = when {
                variantId == "v1" -> WORDS.drop(from).take(limit)
                limit < Int.MAX_VALUE -> v2FirstPageGate.await()
                else -> v2FullGate.await()
            }
        }
        gatedPorts.details.value = documentNote(variants = 1)
        val vm = viewModel(notePorts = gatedPorts)
        advanceUntilIdle()
        assertEquals(NoteMode.Reading, vm.now().mode)
        assertTrue("v1 turns loaded", vm.now().turns.isNotEmpty())

        val draftWords = listOf(Word("a", 0, 400, "draft"))
        val draftState = DraftState(draftWords, emptyMap(), emptySet(), emptyList(), Long.MAX_VALUE, true)
        gatedPorts.setJob(job(JobState.RUNNING), phase = JobPhase.Transcribing(progress(), draftState))
        advanceUntilIdle()
        assertTrue(vm.now().mode is NoteMode.Processing)

        val v2Speaker = SpeakerEntity(
            NOTE,
            "v2",
            "a",
            0,
            "Giulia",
            isPlaceholder = false,
            speakingMs = 1_000,
            wordCount = v2Words.size,
        )
        val v2Details = documentNote(variants = 2).let { d ->
            d.copy(
                note = d.note.copy(selectedVariant = "v2", documentSignature = "2:2:def"),
                variants = d.variants.map { v -> if (v.variantId == "v2") v.copy(wordCount = v2Words.size) else v },
                speakers = d.speakers + v2Speaker,
            )
        }
        gatedPorts.setJob(null, phase = null)
        gatedPorts.details.value = v2Details
        runCurrent()
        assertEquals(NoteMode.Reading, vm.now().mode)
        assertTrue("stale v1 turns must not leak while v2 loads", vm.now().turns.isEmpty())

        v2FirstPageGate.complete(v2Words.take(400))
        runCurrent()
        assertEquals(400, vm.now().turns.sumOf { it.words.size })

        v2FullGate.complete(v2Words)
        advanceUntilIdle()
        assertEquals(450, vm.now().turns.sumOf { it.words.size })
    }

    @Test fun sameVariantMetadataEditKeepsTurnsPopulatedWhileReloading() = runTest(dispatcher) {
        val fullReloadGate = CompletableDeferred<List<WordEntity>>()
        val words = List(450) { i -> WordEntity(NOTE, "v1", i, i * 100L, i * 100L + 80L, "a", "word$i") }
        var fullLoads = 0
        val gatedPorts = object : FakeNotePorts() {
            override suspend fun words(id: String, variantId: String, from: Int, limit: Int): List<WordEntity> {
                if (limit < Int.MAX_VALUE) return words.drop(from).take(limit)
                fullLoads++
                return if (fullLoads == 1) words else fullReloadGate.await()
            }
        }
        val initial = documentNote(variants = 1).let { d ->
            d.copy(variants = d.variants.map { it.copy(wordCount = words.size) })
        }
        gatedPorts.details.value = initial
        val vm = viewModel(notePorts = gatedPorts)
        advanceUntilIdle()
        assertEquals(450, vm.now().turns.sumOf { it.words.size })

        // A metadata edit rewrites documentSignature on the same variant and word count.
        // Even if a first-page read would resolve immediately, the full 450-word transcript must stay visible
        // (never shrinking to 400 words) until the full replacement arrives.
        gatedPorts.details.value = initial.copy(note = initial.note.copy(documentSignature = "1:2:edited"))
        runCurrent()
        assertEquals("same-variant reload must keep full transcript", 450, vm.now().turns.sumOf { it.words.size })

        fullReloadGate.complete(words)
        advanceUntilIdle()
        assertEquals(450, vm.now().turns.sumOf { it.words.size })
    }

    @Test fun delayedSecondVariantVoiceprintsDoNotAttachPreviousVariantSuggestions() = runTest(dispatcher) {
        val v2PrintsGate = CompletableDeferred<Map<String, SpeakerPrint>>()
        val alice = voice("voice-alice", "Alice")
        val v1Print = SpeakerPrint(
            embedding = FloatArray(ModelCatalog.VOICEPRINT_DIM).also { it[0] = 1f },
            seconds = 5.0,
            match = Match(alice.id, 0.9f, Match.State.SUGGESTED),
        )
        val v2Speaker = SpeakerEntity(NOTE, "v2", "a", 0, "Speaker 1", isPlaceholder = true, placeholderNumber = 1)
        val v2Words = listOf(WordEntity(NOTE, "v2", 0, 0, 500, "a", "Fresh"))
        val gatedPorts = object : FakeNotePorts() {
            override suspend fun words(id: String, variantId: String, from: Int, limit: Int): List<WordEntity> =
                (if (variantId == "v1") WORDS else v2Words).drop(from).take(limit)

            override suspend fun prints(id: String, variantId: String): Map<String, SpeakerPrint> =
                if (variantId == "v1") mapOf("a" to v1Print) else v2PrintsGate.await()
        }
        gatedPorts.saved.value = SavedVoices(listOf(SavedVoice(alice, 1, false)), null)
        gatedPorts.details.value = documentNote(variants = 1).let { d ->
            d.copy(
                speakers = d.speakers.map { s ->
                    if (s.speakerId == "a") {
                        s.copy(label = "Speaker 1", isPlaceholder = true, placeholderNumber = 1)
                    } else {
                        s
                    }
                },
            )
        }
        val vm = viewModel(notePorts = gatedPorts)
        advanceUntilIdle()
        assertNotNull("v1 suggestion shown", vm.now().turns.first().suggestion)

        // Switch to v2 while v2's voiceprints are still loading -> v1's suggestion must NOT attach to v2's speaker "a".
        gatedPorts.details.value = documentNote(variants = 2).let { d ->
            d.copy(
                note = d.note.copy(selectedVariant = "v2", documentSignature = "2:2:def"),
                variants = d.variants.map { v -> if (v.variantId == "v2") v.copy(wordCount = v2Words.size) else v },
                speakers = d.speakers + v2Speaker,
            )
        }
        runCurrent()
        assertEquals("Fresh", vm.now().turns.single().words.single().text)
        assertNull("stale v1 voiceprint must not attach to v2", vm.now().turns.single().suggestion)

        v2PrintsGate.complete(emptyMap())
        advanceUntilIdle()
        assertNull(vm.now().turns.single().suggestion)
    }

    private fun progress() = RunningProgress(
        headline = EngineHeadline.FINDING_WORDS,
        rangeStartMs = 0,
        rangeEndMs = 1_000,
        percent = 40,
        step = Step.WORDS_AND_VOICES,
        matchingSkipped = false,
        timeLeft = TimeLeft.Calculating,
        doneMs = 1_600,
        totalMs = 4_000,
        battery = BatteryLine.Unavailable,
        words = 2,
        lowMemory = false,
    )

    /**
     * Stateful voice-store fake matching [io.codemyriad.zirmeto.data.voices.VoiceRepository] count, forget-scrub and
     * [UnenrolRollback] semantics so multi-speaker Save/Undo ordering bugs surface directly in ViewModel tests.
     */
    private class StatefulVoicePorts(
        initialVoices: List<Voice>,
        val otherNoteMatches: MutableMap<String, Match>,
    ) : FakeNotePorts() {
        val voices = initialVoices.associateByTo(LinkedHashMap()) { it.id }
        private var nextId = 1
        var forgetBeforeMove: String? = null

        init {
            publishSaved()
        }

        private fun publishSaved() {
            saved.value = SavedVoices(voices.values.map { SavedVoice(it, 1, false) }, null)
        }

        fun assertRestored(originals: List<Voice>) {
            assertEquals(originals.map { it.id }.toSet(), voices.keys)
            for (original in originals) {
                val restored = voices.getValue(original.id)
                assertTrue(original.mean.contentEquals(restored.mean))
                assertEquals(original, restored.copy(mean = original.mean, updatedAt = original.updatedAt))
            }
        }

        private fun scrubPrints(voiceId: String): Map<String, Match> {
            val removed = printRows.value.mapNotNull { (key, print) ->
                print.match?.takeIf { it.voiceId == voiceId }?.let { key to it }
            }.toMap()
            printRows.value = printRows.value.mapValues { (key, print) ->
                if (key in removed) print.copy(match = null) else print
            }
            return removed
        }

        override suspend fun moveEnrolments(
            id: String,
            variantId: String,
            bindings: List<VoiceBinding>,
        ): List<VoiceBinding>? {
            forgetBeforeMove?.let {
                forgetBeforeMove = null
                voices.remove(it)
                scrubPrints(it)
                publishSaved()
            }
            val applied = super.moveEnrolments(id, variantId, bindings) ?: return null
            saved.value.voices.forEach { voices[it.id] = it.voice }
            return applied
        }

        override suspend fun enrol(id: String, variantId: String, speakerId: String, voiceId: String?, name: String): Voice? {
            calls += "enrol:$speakerId:$voiceId:$name"
            voiceOps += "enrol:$variantId:$speakerId:$voiceId:$name"
            val target = voiceId?.let(voices::get)
            val print = printRows.value[speakerId]
            if (print == null || (voiceId != null && target == null)) return null
            val updated = if (target != null) {
                target.copy(count = target.count + 1)
            } else {
                voice("new-${nextId++}", name).copy(count = 1)
            }
            voices[updated.id] = updated
            printRows.value = printRows.value + (speakerId to print.copy(match = Match(updated.id, 1f, Match.State.CONFIRMED)))
            publishSaved()
            return updated
        }

        override suspend fun unenrol(id: String, variantId: String, speakerId: String): UnenrolOutcome {
            calls += "unenrol:$speakerId"
            voiceOps += "unenrol:$variantId:$speakerId"
            return doUnenrol(id, variantId, speakerId).first
        }

        override suspend fun unenrolWithRollback(
            id: String,
            variantId: String,
            speakerId: String,
        ): Pair<UnenrolOutcome, UnenrolRollback?> {
            calls += "unenrol:$speakerId"
            voiceOps += "unenrolWithRollback:$variantId:$speakerId"
            return doUnenrol(id, variantId, speakerId)
        }

        private fun doUnenrol(id: String, variantId: String, speakerId: String): Pair<UnenrolOutcome, UnenrolRollback?> {
            val print = printRows.value[speakerId]
            val match = print?.match?.takeIf { it.state == Match.State.CONFIRMED }
            if (print == null || match == null) return UnenrolOutcome.NothingToUndo to null
            val current = voices[match.voiceId]
            printRows.value = printRows.value + (speakerId to print.copy(match = null))
            val result = if (current == null || current.count <= 1) {
                voices.remove(match.voiceId)
                val local = scrubPrints(match.voiceId)
                val scrubbed = otherNoteMatches.filterValues { it.voiceId == match.voiceId }
                scrubbed.keys.forEach(otherNoteMatches::remove)
                val rollback = UnenrolRollback(
                    noteId = id,
                    variantId = variantId,
                    speakerId = speakerId,
                    voice = current,
                    forgotten = true,
                    match = match,
                    scrubbedNotes = mapOf(id to local, "other-note" to scrubbed).filterValues { it.isNotEmpty() },
                )
                UnenrolOutcome.Forgotten to rollback
            } else {
                voices[current.id] = current.copy(count = current.count - 1)
                val rollback = UnenrolRollback(
                    noteId = id,
                    variantId = variantId,
                    speakerId = speakerId,
                    voice = current,
                    forgotten = false,
                    match = match,
                )
                UnenrolOutcome.Unenrolled to rollback
            }
            publishSaved()
            return result
        }

        override suspend fun restoreUnenrol(rollback: UnenrolRollback): Boolean {
            voiceOps += "restoreUnenrol:${rollback.variantId}:${rollback.speakerId}:${rollback.voice?.id}"
            restoredRollbacks += rollback
            val v = rollback.voice
            if (v != null) {
                val existing = voices[v.id]
                voices[v.id] = existing?.copy(count = existing.count + 1) ?: v
            }
            rollback.scrubbedNotes["other-note"]?.forEach { (key, m) -> otherNoteMatches.putIfAbsent(key, m) }
            val local = rollback.scrubbedNotes[rollback.noteId].orEmpty()
            printRows.value = printRows.value.mapValues { (key, print) ->
                if (print.match == null && key in local) print.copy(match = local[key]) else print
            }
            printRows.value[rollback.speakerId]?.let { print ->
                printRows.value = printRows.value + (rollback.speakerId to print.copy(match = rollback.match))
            }
            publishSaved()
            return true
        }
    }
}
