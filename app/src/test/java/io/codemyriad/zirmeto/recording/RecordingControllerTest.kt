package io.codemyriad.zirmeto.recording

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.RecordingPolicy
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.engine.capture.MicrophoneCapture
import io.codemyriad.zirmeto.processing.CohereNanoStore
import io.codemyriad.zirmeto.processing.ServiceStarter
import io.codemyriad.zirmeto.processing.TranscriptionJobFactory
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * RecordingController (architecture 5.8, features.md section 2) over the real AppGraph and Room on Robolectric, with
 * a fake capture, a fake platform (service, wake lock, free space, silence) and a fake hand-off. The controller runs
 * on its real single thread; the policy loop ticks every 10 ms, and the fake capture's clock is set by each test.
 */
@RunWith(RobolectricTestRunner::class)
class RecordingControllerTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val capture = FakeCaptureSource()
    private val platform = FakePlatform()
    private val consent = FakeConsent()
    private var queueRecording = false
    private val handoffs = CopyOnWriteArrayList<String>()
    private val renames = AtomicInteger()
    private lateinit var paths: AppPaths
    private lateinit var graph: AppGraph

    private val controller: RecordingController get() = graph.recording

    @Before fun setUp() {
        paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        val hooks = AppGraph.RecordingHooks(
            capture = capture,
            platform = platform,
            notes = { catalogue -> CountingNotes(RepositoryRecordingNotes(catalogue.notes, paths::note)) },
            handoff = {
                TranscriptionHandoff { noteId ->
                    handoffs += noteId
                    !queueRecording || ProcessingHandoff(
                        { graph.processing },
                        graph.settings,
                        ServiceStarter { false },
                        Dispatchers.Unconfined,
                    ).handOff(noteId)
                }
            },
            consent = consent,
            timing = RecordingController.Timing(
                tickMs = 10,
                serviceWaitMs = 2_000,
                wakeLockRenewMs = 50,
                silenceConfirmMs = 50,
            ),
        )
        val config = AppGraph.Config(
            paths = paths,
            dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
            fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
            network = { true },
            recording = hooks,
            cohereStore = { InstalledCohere },
        )
        graph = AppGraph(context, config)
        platform.controller = { graph.recording }
        runBlocking { withTimeout(TIMEOUT_MS) { graph.ready.await() } }
    }

    @After fun tearDown() = graph.close()

    // Finish and the title. ---------------------------------------------------------------------------------------

    private object InstalledCohere : CohereNanoStore {
        override val runtimeAvailable = true
        override fun ready(model: ModelDescriptor) = true
        override fun usableBytes() = Long.MAX_VALUE
        override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) = error("Installed")
    }

    @Test fun onlyStopUsesTheStyleFrozenBeforeCapture() = runBlocking {
        queueRecording = true
        graph.speech.choose(SpeechModel.COHERE_NANO)
        graph.settings.chooseStyle(TranscriptStyle.VERBATIM)
        capture.beforeStart = { runBlocking { graph.settings.chooseStyle(TranscriptStyle.CLEAN) } }
        val id = startRecording("Meeting").noteId
        controller.finish("Meeting")
        awaitEnded()
        assertEquals(listOf(id), handoffs.toList())
        val jobs = graph.awaitCatalogue().jobs
        assertEquals(TranscriptStyle.VERBATIM.jobIdentity, jobs.job(id)?.speechIdentity)
        for (kind in listOf(JobKind.TRANSCRIBE, JobKind.TRANSCRIBE_AGAIN)) {
            jobs.cancelAndRemove(id)
            graph.processing.transcribe(id, kind, startService = false)
            assertEquals(TranscriptStyle.CLEAN.jobIdentity, jobs.job(id)?.speechIdentity)
        }
    }

    @Test fun manualTranscribeAfterAudioOnlyStopReadsCurrentStyle() = runBlocking {
        graph.speech.choose(SpeechModel.COHERE_NANO)
        val id = startRecording("Meeting").noteId
        graph.settings.setTranscriptionMode(TranscriptionMode.RECORD_ONLY)
        controller.finish("Meeting")
        assertEquals(RecordingOutcome.Saved(AfterFinish.AUDIO_ONLY), awaitEnded().outcome)
        graph.settings.chooseStyle(TranscriptStyle.VERBATIM)
        graph.processing.transcribe(id, startService = false)
        val job = graph.awaitCatalogue().jobs.job(id)
        assertEquals(TranscriptStyle.VERBATIM.jobIdentity, job?.speechIdentity)
    }

    @Test fun legacyCohereJobsDecodeVerbatim() {
        assertEquals(TranscriptStyle.VERBATIM, TranscriptionJobFactory.styleFor(SpeechModel.COHERE_NANO.identity))
        assertEquals(TranscriptStyle.CLEAN, TranscriptionJobFactory.styleFor(TranscriptStyle.CLEAN.jobIdentity))
    }

    @Test fun finishNeverRunsOnTheMainThread() = runBlocking {
        val main = Looper.getMainLooper().thread
        assertEquals("Robolectric runs the test on the main thread", main, Thread.currentThread())
        val active = startRecording("Meeting")
        assertEquals(CaptureFormat.OPUS, active.format)
        assertEquals(48_000, active.sampleRateHz)
        assertTrue("the wake lock is held", platform.wakeLocks.get() >= 1)
        val mic = capture.latest
        mic.gate = CountDownLatch(1)
        mic.elapsedMs = 61_000

        try {
            controller.finish("Monday meeting")
            withTimeout(TIMEOUT_MS) { mic.stopStarted.await() }
            assertEquals("finish returned while capture stop is held", 1L, mic.gate?.count)
            assertNotEquals(main, mic.stopThread)
            assertTrue("the capture is still stopping", controller.state.value is RecordingState.Finishing)
        } finally {
            mic.gate?.countDown()
        }

        val ended = awaitEnded()
        assertNotEquals(main, mic.stopThread)
        // Coroutines debug mode (on in CI) appends " @coroutine#N" to thread names.
        assertEquals("zirmeto-recorder", mic.stopThread?.name?.substringBefore(" @coroutine#"))
        assertEquals(RecordingState.Ended(active.noteId, RecordingOutcome.Saved(AfterFinish.TRANSCRIBE)), ended)
        val row = row(active.noteId)
        assertEquals(AudioKind.PLAIN, row?.audioKind)
        assertEquals(61_000L, row?.durationMs)
        assertEquals("Monday meeting", row?.title)
        assertEquals(listOf(active.noteId), handoffs)
        assertNull(controller.activeNoteId.value)
        assertFalse(platform.wakeLockHeld)
        assertTrue(platform.watch.closed)
    }

    @Test fun titleEditsAreDebouncedAndKept() = runBlocking {
        val active = startRecording("Nota")
        assertEquals("Nota", row(active.noteId)?.title)

        // Queue all edits before the recorder can run them; host scheduling cannot separate the edits.
        val hold = FakePlatform.Hold()
        platform.hold = hold
        try {
            assertTrue(
                "the recorder reached the held policy tick",
                hold.entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
            )
            controller.setTitle("Test")
            controller.setTitle("Choir")
            controller.setTitle("Choir rehearsal ")
        } finally {
            hold.release.countDown()
        }
        withTimeout(TIMEOUT_MS) {
            graph.awaitCatalogue().database.notes().noteFlow(active.noteId).first {
                it?.note?.title == "Choir rehearsal"
            }
        }
        assertEquals("Choir rehearsal", row(active.noteId)?.title)
        assertEquals("one write after the last change", 1, renames.get())
        assertEquals("the state keeps the text as typed", "Choir rehearsal ", activeState().title)

        controller.finish()
        awaitEnded()
        assertEquals("Choir rehearsal", row(active.noteId)?.title)
    }

    @Test fun prefilledTitleStaysAutomaticThroughDebounceAndStop() = runBlocking(Dispatchers.IO) {
        val active = startRecording("")
        val dao = graph.awaitCatalogue().database.summaries()
        controller.setTitle(active.defaultTitle)
        withTimeout(TIMEOUT_MS) { defaultWritten.await() }
        assertNull(dao.saved(active.noteId))
        controller.finish(active.defaultTitle)
        awaitEnded()
        assertEquals(active.defaultTitle, row(active.noteId)?.title)
        assertNull(dao.saved(active.noteId))
    }

    @Test fun aBlankTitleBecomesTheDefault() = runBlocking {
        val active = startRecording("")
        assertTrue(row(active.noteId)?.title.orEmpty().startsWith("Meeting "))
        assertEquals(row(active.noteId)?.title, active.defaultTitle)
        assertEquals(
            "the notification shows the row title",
            active.defaultTitle,
            RecordingNotifications(context).content(active).text,
        )

        controller.finish("   ")
        awaitEnded()
        assertTrue(row(active.noteId)?.title.orEmpty().startsWith("Meeting "))
    }

    // The policy loop. ----------------------------------------------------------------------------------------------

    @Test fun storageLowAtFifteenMinutesThenStopAtTheFloor() = runBlocking {
        val bytesPerSecond = RecordingPolicy.OPUS_BYTES_PER_SECOND
        platform.usable = Limits.MIN_RECORDING_FREE_BYTES + 16 * 60 * bytesPerSecond
        val active = startRecording("Spazio")
        capture.latest.elapsedMs = 5_000
        awaitActiveState { it.elapsedMs == 5_000L }
        assertNull(activeState().warning)

        platform.usable = Limits.MIN_RECORDING_FREE_BYTES + 15 * 60 * bytesPerSecond
        awaitActiveState { it.warning != null }
        assertEquals(RecordingWarning.StorageLow(15), activeState().warning)
        assertEquals(15 * 60_000L, activeState().space.spaceMs)

        platform.usable = Limits.MIN_RECORDING_FREE_BYTES - 1
        val ended = awaitEnded()
        assertEquals(RecordingState.Ended(active.noteId, RecordingOutcome.StoppedForSpace), ended)
        assertEquals(AudioKind.PLAIN, row(active.noteId)?.audioKind)
        assertTrue("a storage stop never enqueues", handoffs.isEmpty())
    }

    @Test fun aRecordingHasNoTimeLimitAndRenewsItsWakeLock() = runBlocking {
        val active = startRecording("Lunga")
        assertTrue("the wake lock is held", platform.wakeLocks.get() >= 1)
        // Past the old 2 h cap, and far past it: the recording goes on, with no warning.
        for (hours in listOf(2L, 3L, 100L)) {
            capture.latest.elapsedMs = hours * HOUR_MS
            awaitActiveState { it.elapsedMs == hours * HOUR_MS }
            assertNull(activeState().warning)
        }
        // The policy loop renews the wake lock (each 50 ms in this test, each minute in the app).
        withTimeout(TIMEOUT_MS) { platform.wakeLockCounts.first { it >= 3 } }
        assertTrue(platform.wakeLockHeld)
        // A paused recording does not advance its clock, and the lock is still renewed.
        controller.pause()
        awaitActiveState { it.pause != null }
        val paused = platform.wakeLocks.get()
        withTimeout(TIMEOUT_MS) { platform.wakeLockCounts.first { it >= paused + 2 } }
        controller.resume()
        awaitActiveState { it.pause == null }
        // The hint is the space only: 64 GiB at 6000 B/s.
        val spare = (64L shl 30) - Limits.MIN_RECORDING_FREE_BYTES
        assertEquals(spare * 1000 / RecordingPolicy.OPUS_BYTES_PER_SECOND, activeState().space.spaceMs)

        controller.finish(null)
        val ended = awaitEnded()
        // More than one transcription takes: saved as Audio only and never queued.
        assertEquals(RecordingState.Ended(active.noteId, RecordingOutcome.Saved(AfterFinish.AUDIO_ONLY)), ended)
        assertEquals(100 * HOUR_MS, row(active.noteId)?.durationMs)
        assertTrue("too long to transcribe: no hand-off", handoffs.isEmpty())
        assertFalse(platform.wakeLockHeld)
    }

    @Test fun anAacFileStopsAtItsSizeLimitAndSavesTheAudio() = runBlocking {
        capture.format = CaptureFormat.M4A
        val active = startRecording("Old phone")
        assertEquals(CaptureFormat.M4A, active.format)
        val file = capture.latest.file
        // 10 minutes of room left in the file: the hint counts the file, not the free space.
        RandomAccessFile(file, "rw").use { it.setLength(RecordingPolicy.AAC_MAX_FILE_BYTES - 600 * 4000L) }
        capture.latest.elapsedMs = 70 * HOUR_MS
        awaitActiveState { it.elapsedMs == 70 * HOUR_MS }
        assertTrue(activeState().space.spaceMs <= 10 * 60_000L)
        awaitActiveState { it.warning != null }
        assertTrue("the file limit warns first", activeState().warning is RecordingWarning.FileLimitNear)

        RandomAccessFile(file, "rw").use { it.setLength(RecordingPolicy.AAC_MAX_FILE_BYTES) }
        val ended = awaitEnded()
        assertEquals(RecordingState.Ended(active.noteId, RecordingOutcome.StoppedAtFileLimit), ended)
        assertEquals(AudioKind.PLAIN, row(active.noteId)?.audioKind)
        assertTrue("a file-limit stop never enqueues", handoffs.isEmpty())
        assertTrue("the audio is kept", file.length() > 0)
    }

    @Test fun microphoneFailureSavesTheAudioAndNeverEnqueues() = runBlocking {
        val active = startRecording("Guasto")
        capture.latest.fail()
        val ended = awaitEnded()
        assertEquals(RecordingState.Ended(active.noteId, RecordingOutcome.MicrophoneFailed), ended)
        assertEquals(AudioKind.PLAIN, row(active.noteId)?.audioKind)
        assertTrue(handoffs.isEmpty())
    }

    @Test fun withoutConsentTheDownloadIsAskedOrTheNoteStaysAudioOnly() = runBlocking {
        consent.consented = false
        val asked = startRecording("Before")
        controller.finish()
        assertEquals(RecordingOutcome.Saved(AfterFinish.ASK_CONSENT), awaitEnded().outcome)

        consent.declined = true
        controller.dismissEnded()
        startRecording("Seconda")
        controller.finish()
        assertEquals(RecordingOutcome.Saved(AfterFinish.AUDIO_ONLY), awaitEnded().outcome)
        assertTrue(handoffs.isEmpty())
        assertEquals(AudioKind.PLAIN, row(asked.noteId)?.audioKind)
    }

    @Test fun transcribeRightAwayOffKeepsAudioWithoutHandingOffOrAskingConsent() = runBlocking {
        graph.settings.setTranscribeRightAway(false)
        val recorded = startRecording("Saved only")
        controller.finish()
        assertEquals(RecordingOutcome.Saved(AfterFinish.AUDIO_ONLY), awaitEnded().outcome)
        assertTrue(handoffs.isEmpty())
        assertEquals(AudioKind.PLAIN, row(recorded.noteId)?.audioKind)
    }

    @Test fun recordOnlyModeLeavesStoppedNoteUnqueuedAudioOnly() = runBlocking {
        graph.settings.setTranscriptionMode(TranscriptionMode.RECORD_ONLY)
        val recorded = startRecording("Battery saving")
        controller.finish()
        assertEquals(RecordingOutcome.Saved(AfterFinish.AUDIO_ONLY), awaitEnded().outcome)
        assertTrue(handoffs.isEmpty())
        assertEquals(AudioKind.PLAIN, row(recorded.noteId)?.audioKind)
    }

    // Pauses. -----------------------------------------------------------------------------------------------------

    @Test fun aSilencedCaptureStaysPausedUntilTheUserResumes() = runBlocking {
        startRecording("Phone call")
        val mic = capture.latest

        platform.watch.silence(true)
        awaitActiveState { it.pause == RecordingPause.OTHER_APP }
        assertTrue(mic.paused)

        platform.watch.silence(false)
        controller.awaitPosted()
        assertEquals(RecordingPause.OTHER_APP, activeState().pause)
        assertTrue("the end of the silence does not resume", mic.paused)

        controller.resume()
        awaitActiveState { it.pause == null }
        assertFalse(mic.paused)
        assertEquals(1, platform.watch.resumed.get())

        controller.pause()
        awaitActiveState { it.pause == RecordingPause.USER }
        platform.watch.silence(true)
        controller.awaitPosted()
        assertEquals("a user pause stays a user pause", RecordingPause.USER, activeState().pause)
    }

    @Test fun oneResumeAfterACallKeepsRecording() = runBlocking {
        // The pre-release gate of 0.4.0 (API 35): after the call, the first Resume restarted the capture, Android's
        // first configuration of it still said silenced, and an update 1 ms later said it was not.
        startRecording("After the phone call")
        val mic = capture.latest
        platform.watch.silence(true)
        awaitActiveState { it.pause == RecordingPause.OTHER_APP }
        platform.watch.silence(false)
        controller.resume()
        awaitActiveState { it.pause == null }

        // Both reports wait behind a held policy tick, so they reach the recorder thread together, as from Android.
        val hold = FakePlatform.Hold()
        platform.hold = hold
        assertTrue("a policy tick holds the recorder thread", hold.entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        platform.watch.silence(true)
        platform.watch.silence(false)
        hold.release.countDown()
        controller.awaitPosted()
        controller.awaitSilenceCheck()
        assertNull("a silence withdrawn at once does not pause", activeState().pause)
        assertFalse(mic.paused)
    }

    // Failed starts. ------------------------------------------------------------------------------------------------

    @Test fun couldNotStartRemovesTheRow() = runBlocking {
        capture.refuse = true
        assertTrue(controller.start("Microfono occupato"))
        assertEquals(RecordingState.Ended(null, RecordingOutcome.CouldNotStart), awaitEnded())
        assertTrue(rows().isEmpty())
        assertTrue(paths.notes.listFiles().orEmpty().isEmpty())
        assertFalse(platform.wakeLockHeld)
        assertNull(controller.activeNoteId.value)

        capture.refuse = false
        platform.refuse = true
        controller.dismissEnded()
        assertTrue(controller.start("Servizio rifiutato"))
        assertEquals(RecordingOutcome.CouldNotStart, awaitEnded().outcome)
        assertTrue(rows().isEmpty())
        assertTrue(paths.notes.listFiles().orEmpty().isEmpty())
    }

    @Test fun oneRecordingAtATime() = runBlocking {
        startRecording("Uno")
        assertFalse(controller.start("Due"))
        controller.finish()
        awaitEnded()
        assertTrue(controller.start("Tre"))
        awaitActive()
        controller.finish()
        awaitEnded()
        assertEquals(2, rows().size)
    }

    // Levels. -----------------------------------------------------------------------------------------------------

    @Test fun levelsArePooledIntoBarsThatFollowTheCapturedTime() = runBlocking {
        startRecording("Livelli")
        val mic = capture.latest
        mic.elapsedMs = 1_000
        mic.amplitude = 16_384
        val loud = withTimeout(TIMEOUT_MS) { controller.levels.first { it.bars.last() > 0.49f } }
        assertEquals(WaveformLevels.BARS, loud.bars.size)
        assertEquals("the time of the newest sample", 1_000L, loud.capturedMs)

        mic.amplitude = 0
        mic.elapsedMs = 1_000 + 3 * WaveformLevels.BAR_MS
        val shifted = withTimeout(TIMEOUT_MS) { controller.levels.first { it.bars[WaveformLevels.BARS - 4] > 0.49f } }
        assertEquals(0f, shifted.bars.last())
        assertEquals(1_000 + 3 * WaveformLevels.BAR_MS, shifted.capturedMs)
    }

    @Test fun levelsInTheSameBarKeepTheLoudestSampleAndTheNewestTime() = runBlocking {
        startRecording("Livelli")
        val mic = capture.latest
        mic.elapsedMs = 2_000
        mic.amplitude = 32_767
        withTimeout(TIMEOUT_MS) { controller.levels.first { it.capturedMs == 2_000L && it.bars.last() == 1f } }

        // A quieter sample later in the same 125 ms bar: the bar keeps its maximum, and the time moves on.
        mic.amplitude = 8_192
        mic.elapsedMs = 2_100
        val later = withTimeout(TIMEOUT_MS) { controller.levels.first { it.capturedMs == 2_100L } }
        assertEquals(1f, later.bars.last())
        assertEquals(0f, later.bars[WaveformLevels.BARS - 2])
    }

    // Helpers. ----------------------------------------------------------------------------------------------------

    private suspend fun startRecording(title: String): RecordingState.Active {
        assertTrue(controller.start(title))
        return awaitActive()
    }

    private suspend fun awaitActive(): RecordingState.Active = withTimeout(TIMEOUT_MS) {
        controller.state.first { it is RecordingState.Active || it is RecordingState.Ended } as? RecordingState.Active
            ?: error("The recording did not start: ${controller.state.value}")
    }

    private suspend fun awaitEnded(): RecordingState.Ended =
        withTimeout(TIMEOUT_MS) { controller.state.first { it is RecordingState.Ended } as RecordingState.Ended }

    private fun activeState(): RecordingState.Active =
        controller.state.value as? RecordingState.Active ?: error("Not recording: ${controller.state.value}")

    private suspend fun row(noteId: String): NoteEntity? = graph.awaitCatalogue().database.notes().note(noteId)

    private suspend fun rows(): List<NoteEntity> = graph.awaitCatalogue().database.notes().all()

    /** Observes published states, then waits for recorder work that follows publication (such as resumed()). */
    private suspend fun awaitActiveState(condition: (RecordingState.Active) -> Boolean) = withTimeout(TIMEOUT_MS) {
        controller.state.first { state ->
            condition(state as? RecordingState.Active ?: error("Not recording: $state"))
        }
        controller.awaitPosted()
    }

    private val defaultWritten = CompletableDeferred<Unit>()

    private inner class CountingNotes(private val inner: RecordingNotes) : RecordingNotes by inner {
        override suspend fun defaultName(noteId: String, title: String) {
            inner.defaultName(noteId, title)
            defaultWritten.complete(Unit)
        }

        override suspend fun rename(noteId: String, title: String) {
            renames.incrementAndGet()
            inner.rename(noteId, title)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val HOUR_MS = 3_600_000L
    }
}

/** A capture whose clock, amplitude and failures the test sets. Writes a few bytes, so the file is not empty. */
class FakeCapture(override val file: File, private val onError: () -> Unit) : MicrophoneCapture {
    @Volatile override var elapsedMs = 0L

    @Volatile override var amplitude = 0

    @Volatile override var paused = false
        private set
    override val opus = true

    /** When set, [stop] waits for it. */
    @Volatile var gate: CountDownLatch? = null

    @Volatile var stopThread: Thread? = null

    val stopStarted = CompletableDeferred<Unit>()

    init {
        file.writeBytes(ByteArray(CAPTURED_BYTES))
    }

    override fun togglePause() {
        paused = !paused
    }

    override suspend fun stop(): File {
        stopThread = Thread.currentThread()
        stopStarted.complete(Unit)
        check(gate?.await(GATE_SECONDS, TimeUnit.SECONDS) != false) { "The test never released capture stop" }
        return file
    }

    override fun release() = Unit

    /** The capture thread failed. */
    fun fail() = onError()

    private companion object {
        const val CAPTURED_BYTES = 100
        const val GATE_SECONDS = 10L
    }
}

class FakeCaptureSource : CaptureSource {
    @Volatile var refuse = false

    @Volatile var format = CaptureFormat.OPUS

    @Volatile lateinit var latest: FakeCapture

    override suspend fun format(): CaptureFormat = format

    var beforeStart: () -> Unit = {}

    override fun start(file: File, onError: () -> Unit): MicrophoneCapture {
        beforeStart()
        check(!refuse) { "Microphone unavailable" }
        return FakeCapture(file, onError).also { latest = it }
    }
}

class FakeSilenceWatch(private val onSilenced: (Boolean) -> Unit) : SilenceWatch {
    val resumed = AtomicInteger()

    @Volatile var closed = false

    fun silence(silenced: Boolean) = onSilenced(silenced)

    override fun resumed() {
        resumed.incrementAndGet()
    }

    override fun close() {
        closed = true
    }
}

/** By default the service start reports the foreground at once, as RecordingService does after startForeground. */
class FakePlatform : RecordingPlatform {
    lateinit var controller: () -> RecordingController

    @Volatile var refuse = false

    @Volatile var usable = 64L shl 30

    @Volatile var wakeLockHeld = false
    val wakeLocks = AtomicInteger()
    val wakeLockCounts = MutableStateFlow(0)

    @Volatile lateinit var watch: FakeSilenceWatch

    /** When set, the next [usableBytes] (on the recorder thread) signals [Hold.entered] and waits for [Hold.release]. */
    @Volatile var hold: Hold? = null

    class Hold {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    /** False: the test runs RecordingService itself, which reports the foreground. */
    @Volatile var reportForeground = true
    val starts = AtomicInteger()

    override fun startService(): Boolean {
        if (refuse) return false
        starts.incrementAndGet()
        if (reportForeground) controller().onServiceForeground()
        return true
    }

    override fun acquireWakeLock() {
        val count = wakeLocks.incrementAndGet()
        wakeLockHeld = true
        wakeLockCounts.update { maxOf(it, count) }
    }

    override fun releaseWakeLock() {
        wakeLockHeld = false
    }

    /** When set, invoked synchronously inside [usableBytes] on the recorder thread (deterministic test hook). */
    @Volatile var onUsableBytes: (() -> Unit)? = null

    override fun usableBytes(directory: File): Long {
        onUsableBytes?.invoke()
        hold?.let {
            hold = null
            it.entered.countDown()
            it.release.await(HOLD_SECONDS, TimeUnit.SECONDS)
        }
        return usable
    }

    private companion object {
        const val HOLD_SECONDS = 10L
    }

    override fun watchSilence(capture: MicrophoneCapture, onSilenced: (Boolean) -> Unit): SilenceWatch =
        FakeSilenceWatch(onSilenced).also { watch = it }
}

class FakeConsent : RecordingConsent {
    @Volatile var consented = true

    @Volatile var declined = false

    override suspend fun consented(): Boolean = consented

    override suspend fun declined(): Boolean = declined
}
