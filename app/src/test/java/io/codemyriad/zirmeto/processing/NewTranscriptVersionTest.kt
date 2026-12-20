package io.codemyriad.zirmeto.processing

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.notes.ImportOutcome
import io.codemyriad.zirmeto.engine.job.JobFailure
import io.codemyriad.zirmeto.engine.job.JobOutcome
import io.codemyriad.zirmeto.library.LibraryMapping
import io.codemyriad.zirmeto.note.GraphNotePorts
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import io.codemyriad.zirmeto.ui.note.TranscribeRowUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.time.Instant
import java.time.ZoneOffset

/** Real queue, consent and document storage. A controlled worker exposes the job Room actually claimed. */
@RunWith(RobolectricTestRunner::class)
class NewTranscriptVersionTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val started = Channel<FakeJob>(Channel.UNLIMITED)
    private lateinit var graph: AppGraph
    private lateinit var ports: GraphNotePorts
    private val paths get() = graph.paths

    @Before fun setUp() = runBlocking {
        val hooks = AppGraph.ProcessingHooks(
            jobs = { app -> ProcessingJobFactory { id -> FakeJob(id, app).also { started.trySend(it) } } },
            starter = { app ->
                ServiceStarter {
                    app.processing.drain()
                    true
                }
            },
            notices = RecordingNotices(),
            visibility = FakeVisibility(),
        )
        graph = AppGraph(
            context,
            AppGraph.Config(
                paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder()),
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") },
                network = { false },
                processing = hooks,
                cohereStore = { cohere },
            ),
        )
        withTimeout(TIMEOUT_MS) { graph.ready.await() }
        graph.speech.choose(SpeechModel.COHERE_NANO)
        ports = GraphNotePorts(graph, context)
    }

    @After fun tearDown() = graph.close()

    private suspend fun nextJob(): FakeJob = withTimeout(TIMEOUT_MS) {
        started.receive().also { it.started.await() }
    }

    private val cohere = object : CohereNanoStore {
        @Volatile override var runtimeAvailable = true
        override fun ready(model: ModelDescriptor) = true
        override fun usableBytes() = Long.MAX_VALUE
        override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) = error("Installed")
    }

    private suspend fun document(): String {
        val fixture = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")
        val source = folder.newFile("Styled.opus")
        val words = Transcript(listOf(Word("S1", 0, 400, "Earlier")))
        val provenance = JSONObject().put("engine", "Existing")
        source.writeBytes(ZirmetoDocument.create(fixture.readBytes(), words, "Styled", provenance))
        return (graph.awaitCatalogue().imports.import(Uri.fromFile(source)) as ImportOutcome.Created).noteId
    }

    private suspend fun recording(): String {
        val notes = graph.awaitCatalogue().notes
        val id = notes.createRecording("Recording", 1_000, "opus")
        val fixture = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")
        fixture.copyTo(File(paths.note(id), "capture.opus"))
        assertTrue(notes.finishRecording(id, 1_000))
        assertEquals(AudioKind.PLAIN, ports.note(id).first()?.note?.audioKind)
        return id
    }

    @Test fun explicitTranscribeCanLeaveAnUnwantedDownloadBeforeTheFirstVersion() = runBlocking {
        val id = recording()
        // With neither engine available, an explicit Parakeet request needs consent.
        cohere.runtimeAvailable = false
        graph.speech.choose(SpeechModel.PARAKEET)
        val plain = checkNotNull(ports.note(id).first())
        assertEquals(TranscribeOutcome.NeedsConsent, ports.transcribe(id, JobKind.TRANSCRIBE, newVersionOf = plain))
        val waiting = checkNotNull(ports.note(id).first())
        assertEquals(JobState.NEEDS_CONSENT, waiting.job?.state)
        assertEquals(SpeechModel.PARAKEET.identity, waiting.job?.speechIdentity)
        assertNull(started.tryReceive().getOrNull())

        cohere.runtimeAvailable = true
        graph.speech.choose(SpeechModel.COHERE_NANO)
        graph.settings.chooseStyle(TranscriptStyle.VERBATIM)
        ports.transcribe(id, JobKind.TRANSCRIBE, newVersionOf = waiting)
        val fresh = nextJob()
        val claimed = graph.awaitCatalogue().jobs.job(id)
        assertEquals(JobKind.TRANSCRIBE, claimed?.kind)
        assertEquals(TranscriptStyle.VERBATIM.jobIdentity, claimed?.speechIdentity)
        fresh.finish(JobOutcome.Done)
        graph.processing.awaitIdle()
    }

    @Test fun aFailedFirstTranscriptionRetriesCleanOrStartsFreshWithVerbatim() = runBlocking {
        val id = recording()
        val failure = JobOutcome.Failed(JobFailure.Processing(Failure.SPACE))
        val jobs = graph.awaitCatalogue().jobs
        ports.transcribe(id, JobKind.TRANSCRIBE)
        nextJob().finish(failure)
        graph.processing.awaitIdle()
        val partial = File(paths.work(id), "cohere-segments/partial")
        partial.parentFile!!.mkdirs()
        partial.writeText("first")
        graph.settings.chooseStyle(TranscriptStyle.VERBATIM)
        ports.transcribe(id, JobKind.TRANSCRIBE)
        val retry = nextJob()
        assertEquals(TranscriptStyle.CLEAN.jobIdentity, jobs.job(id)?.speechIdentity)
        assertEquals("first", partial.readText())
        retry.finish(failure)
        graph.processing.awaitIdle()

        val failed = checkNotNull(ports.note(id).first())
        val stale = failed.copy(note = failed.note.copy(audioFile = "earlier.opus"))
        assertTrue(ports.transcribe(id, JobKind.TRANSCRIBE, newVersionOf = stale) is TranscribeOutcome.Refused)
        assertTrue(ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = failed) is TranscribeOutcome.Refused)
        assertEquals(failed.job, jobs.job(id))
        assertEquals("first", partial.readText())
        ports.transcribe(id, JobKind.TRANSCRIBE, newVersionOf = failed)
        val fresh = nextJob()
        assertEquals(JobKind.TRANSCRIBE, jobs.job(id)?.kind)
        assertEquals(TranscriptStyle.VERBATIM.jobIdentity, jobs.job(id)?.speechIdentity)
        assertFalse(partial.exists())
        fresh.finish(JobOutcome.Done)
        graph.processing.awaitIdle()
    }

    @Test fun transcribeAgainOnAFailedVersionUsesCurrentStyleWhileRetryKeepsItsOwn() = runBlocking {
        val id = document()
        val failure = JobOutcome.Failed(JobFailure.Processing(Failure.SPACE))
        val jobs = graph.awaitCatalogue().jobs

        // The implicit Clean setting belongs to this attempt even after the setting changes.
        ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN)
        val first = nextJob()
        assertEquals(TranscriptStyle.CLEAN.jobIdentity, jobs.job(id)?.speechIdentity)
        val cache = File(paths.work(id), "cohere-segments/partial")
        cache.parentFile!!.mkdirs()
        cache.writeText("partial")
        first.finish(failure)
        graph.processing.awaitIdle()
        graph.settings.chooseStyle(TranscriptStyle.VERBATIM)
        graph.speech.choose(SpeechModel.PARAKEET)
        ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN)
        val retry = nextJob()
        assertEquals(TranscriptStyle.CLEAN.jobIdentity, jobs.job(id)?.speechIdentity)
        assertEquals("partial", cache.readText())
        retry.finish(failure)
        graph.processing.awaitIdle()

        graph.speech.choose(SpeechModel.COHERE_NANO)
        val details = checkNotNull(ports.note(id).first())
        val actions = LibraryMapping.actions(details, null, Instant.EPOCH, ZoneOffset.UTC, voiceModelReady = false)
        assertTrue(actions.transcribeRow is TranscribeRowUi.TranscribeAgain)
        ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = details)
        val next = nextJob()
        assertEquals(TranscriptStyle.VERBATIM.jobIdentity, jobs.job(id)?.speechIdentity)
        assertFalse(cache.exists())
        next.finish(JobOutcome.Done)
        graph.processing.awaitIdle()
    }

    @Test fun aNewVersionChecksTheNewModelsConsentAndRejectsLateRequests() = runBlocking {
        val id = document()
        ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN)
        nextJob().finish(JobOutcome.Failed(JobFailure.Processing(Failure.SPACE)))
        graph.processing.awaitIdle()
        val failed = checkNotNull(ports.note(id).first())

        cohere.runtimeAvailable = false
        graph.speech.choose(SpeechModel.PARAKEET)
        val result = ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = failed)
        assertEquals(TranscribeOutcome.NeedsConsent, result)
        val waiting = checkNotNull(ports.note(id).first())
        assertEquals(SpeechModel.PARAKEET.identity, waiting.job?.speechIdentity)
        assertEquals(JobState.NEEDS_CONSENT, waiting.job?.state)
        assertNull(started.tryReceive().getOrNull())

        cohere.runtimeAvailable = true
        graph.speech.choose(SpeechModel.COHERE_NANO)
        graph.settings.chooseStyle(TranscriptStyle.VERBATIM)
        val pending = paths.pendingPrints(id)
        pending.parentFile!!.mkdirs()
        pending.writeText("pending")
        assertTrue(ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = failed) is TranscribeOutcome.Refused)
        assertEquals(waiting.job, graph.awaitCatalogue().jobs.job(id))
        assertTrue(pending.exists())
        ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = waiting)
        val fresh = nextJob()
        assertEquals(TranscriptStyle.VERBATIM.jobIdentity, graph.awaitCatalogue().jobs.job(id)?.speechIdentity)
        assertFalse(pending.exists())
        fresh.finish(JobOutcome.Done)
        graph.processing.awaitIdle()
    }

    @Test fun aPendingAdoptionOrFailedCleanupCannotStartANewVersionOverOldWork() = runBlocking {
        val id = document()
        ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN)
        nextJob().finish(JobOutcome.Failed(JobFailure.Processing(Failure.SPACE)))
        graph.processing.awaitIdle()
        val failed = checkNotNull(ports.note(id).first())
        val work = paths.work(id).apply { mkdirs() }
        val marker = File(work, "sealed").apply { writeText("pending adoption") }
        val progress = File(work, "checkpoint.json").apply { writeText("previous") }
        val pending = paths.pendingPrints(id)
        pending.parentFile!!.mkdirs()
        pending.writeText("previous prints")
        assertTrue(ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = failed) is TranscribeOutcome.Refused)
        assertTrue(marker.isFile && pending.isFile)

        // A nonempty directory at the pending file path cannot be deleted with File.delete().
        assertTrue(marker.delete() && pending.delete() && pending.mkdir())
        File(pending, "blocked").writeText("blocked")
        assertTrue(ports.transcribe(id, JobKind.TRANSCRIBE_AGAIN, newVersionOf = failed) is TranscribeOutcome.Refused)
        assertEquals("previous", progress.readText())
        assertEquals(failed.job, graph.awaitCatalogue().jobs.job(id))
        assertNull(started.tryReceive().getOrNull())
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}
