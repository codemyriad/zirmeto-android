package io.codemyriad.zirmeto.processing

import android.app.ActivityManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.checkpoint.EncoderState
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.settings.QueueHold
import io.codemyriad.zirmeto.engine.job.JobEngines
import io.codemyriad.zirmeto.engine.job.JobOutcome
import io.codemyriad.zirmeto.engine.job.NativeBudget
import io.codemyriad.zirmeto.engine.job.OpusSink
import io.codemyriad.zirmeto.engine.job.OpusSinkFactory
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.RecognizerFactory
import io.codemyriad.zirmeto.recording.FakeCaptureSource
import io.codemyriad.zirmeto.recording.FakePlatform
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.RandomAccessFile

/** Early transcription over the real AppGraph while a note waits in a held queue. The engines and the jobs are fakes. */
@RunWith(RobolectricTestRunner::class)
class HeldQueueHeadStartTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fixture = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")

    /** Completes when an early worker asks for its engines, and when it holds the native budget. */
    private val enginesAsked = CompletableDeferred<Unit>()
    private val budgetTaken = CompletableDeferred<Unit>()
    private val claimed = CompletableDeferred<FakeJob>()
    private lateinit var paths: AppPaths
    private lateinit var graph: AppGraph

    @Before fun setUp() {
        val memory = ActivityManager.MemoryInfo().apply {
            totalMem = MEMORY_BYTES
            availMem = MEMORY_BYTES
        }
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(memory)
        paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
    }

    @After fun tearDown() = graph.close()

    @Test fun aPhoneRecordingStartsEarlyTranscription() = runBlocking {
        openGraph()
        holdANote()

        assertTrue(graph.recording.start("Meeting"))
        withTimeout(TIMEOUT_MS) { enginesAsked.await() }
    }

    @Test fun continueStopsARecorderWorkerThatWaitsForAudio() = runBlocking {
        installParakeet()
        openGraph()
        val waiting = holdANote()
        val part = folder.newFile("REC_0001.wav.part")
        val session = checkNotNull(withTimeout(TIMEOUT_MS) { graph.openRecorderLivePrecompute(part) })
        withTimeout(TIMEOUT_MS) { budgetTaken.await() }

        graph.processing.continueQueue()
        // No more bytes arrive. The job starts only after the worker has given back the native budget.
        val job = withTimeout(TIMEOUT_MS) { claimed.await().also { it.started.await() } }
        assertEquals(waiting, job.noteId)
        assertFalse(session.isActive)
    }

    private suspend fun openGraph() {
        val platform = FakePlatform()
        val visibility = FakeVisibility().apply { state.value = true }
        val hooks = AppGraph.ProcessingHooks(
            jobs = { app ->
                ProcessingJobFactory { id ->
                    val job = FakeJob(id, app)
                    claimed.complete(job)
                    BudgetedJob(job)
                }
            },
            starter = { app ->
                ServiceStarter {
                    app.processing.drain()
                    true
                }
            },
            notices = RecordingNotices(),
            visibility = visibility,
            thermal = ThermalMonitor.NONE,
            engines = { _, installed, _ -> idleEngines(installed) },
        )
        val config = AppGraph.Config(
            paths = paths,
            dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
            fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
            network = { false },
            processing = hooks,
            recording = AppGraph.RecordingHooks(platform = platform, capture = FakeCaptureSource()),
        )
        graph = AppGraph(context, config)
        platform.controller = { graph.recording }
        withTimeout(TIMEOUT_MS) { graph.ready.await() }
        graph.models.recordConsent()
        graph.speech.choose(SpeechModel.PARAKEET)
        graph.settings.setTranscriptionMode(TranscriptionMode.TRANSCRIBE_WHILE_RECORDING)
    }

    /** Holds the queue as Stop in the notification does, then queues a finished recording. Returns its note. */
    private suspend fun holdANote(): String {
        val coordinator = graph.processing
        coordinator.stopAll()
        withTimeout(TIMEOUT_MS) { coordinator.state.first { it.hold == QueueHold.USER } }
        val notes = graph.awaitCatalogue().notes
        val id = notes.createRecording("Waiting", 1_000, "opus")
        fixture.copyTo(File(paths.note(id), "capture.opus"))
        assertTrue(notes.finishRecording(id, DURATION_MS))
        val outcome = coordinator.transcribe(id, origin = StartOrigin.AUTOMATIC)
        assertEquals(TranscribeOutcome.Queued(changed = true), outcome)
        withTimeout(TIMEOUT_MS) { coordinator.hasForegroundWork.first { it } }
        return id
    }

    /** Sparse files of the pinned sizes: the fake engines never read them. */
    private fun installParakeet() {
        val model = ModelCatalog.PARAKEET
        val home = model.directory(paths.modelRoot)
        assertTrue(home.mkdirs())
        model.artifacts.forEach { artifact ->
            RandomAccessFile(File(home, artifact.name), "rw").use { it.setLength(artifact.size) }
        }
        File(home, model.markerFile).writeText(model.markerValue)
    }

    private fun idleEngines(installed: JobEngines): JobEngines {
        enginesAsked.complete(Unit)
        return JobEngines(
            recognizers = RecognizerFactory { _, _ -> IdleRecognizer().also { budgetTaken.complete(Unit) } },
            diarizers = installed.diarizers,
            prints = installed.prints,
            audio = installed.audio,
            encoders = OpusSinkFactory { _, _ -> IdleSink() },
        )
    }

    /** Needs the native budget, as a real transcription does. */
    private class BudgetedJob(private val job: FakeJob) : ProcessingJob by job {
        override suspend fun run(): JobOutcome = NativeBudget.withBudget { job.run() }
    }

    private class IdleRecognizer : Recognizer {
        override var totalMs = 0L
        override val inferenceMs = 0L
        override val positionSamples = 0L
        override val doneMs = 0L
        override val segmentation = "none"
        override val language = Transcript.UNDETERMINED

        override fun accept(samples: FloatArray, count: Int): Unit = error(NO_AUDIO)

        override fun finish(durationMs: Long): Transcript = error(NO_AUDIO)

        override fun checkpoint(): RecognitionState = error(NO_AUDIO)

        override fun close() = Unit
    }

    private class IdleSink : OpusSink {
        override fun accept(samples: FloatArray, count: Int): Unit = error(NO_AUDIO)

        override fun checkpoint(): EncoderState = error(NO_AUDIO)

        override fun finish(): Unit = error(NO_AUDIO)

        override fun close() = Unit
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val DURATION_MS = 4_000L
        const val MEMORY_BYTES = 8L shl 30
        const val NO_AUDIO = "No audio arrives in this test"
    }
}
