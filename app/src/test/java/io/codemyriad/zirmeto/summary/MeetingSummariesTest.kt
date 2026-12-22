package io.codemyriad.zirmeto.summary

import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.llm.LlamaLaunch
import io.codemyriad.zirmeto.core.llm.LlmCompletion
import io.codemyriad.zirmeto.core.llm.LlmRequest
import io.codemyriad.zirmeto.core.llm.LocalLlmTiers
import io.codemyriad.zirmeto.core.llm.PhoneTierPolicy
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.NoteCache
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.NoteSummary
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.data.db.SummaryMatch
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.data.db.WordEntity
import io.codemyriad.zirmeto.engine.llm.SummarySession
import io.codemyriad.zirmeto.models.PhoneMemory
import io.codemyriad.zirmeto.processing.AppVisibility
import io.codemyriad.zirmeto.recording.FakeCaptureSource
import io.codemyriad.zirmeto.recording.FakePlatform
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import io.codemyriad.zirmeto.ui.note.SummaryStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class MeetingSummariesTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()
    private lateinit var graph: AppGraph
    private val summaries get() = graph.summaries
    private val visibility = object : AppVisibility {
        override val visible = MutableStateFlow(false)
    }
    private val session = BlockingSession()
    private val delays = Channel<Pair<Long, Job>>()
    private val retry = Channel<Unit>()

    @Before fun setup() = runBlocking(Dispatchers.IO) {
        val platform = FakePlatform()
        val config = AppGraph.Config(
            paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder()),
            dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
            summaryPreview = true,
            summaryDelay = {
                delays.send(it to currentCoroutineContext().job)
                retry.receive()
            },
            modelCheck = ModelCheck { phoneModels.first().sourceSha256 },
            processing = AppGraph.ProcessingHooks(visibility = visibility),
            recording = AppGraph.RecordingHooks(platform = platform, capture = FakeCaptureSource()),
        )
        graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
        platform.controller = { graph.recording }
        summaries.runtime = session
        seed("Alex")
    }

    private suspend fun seed(name: String, id: String = "id") {
        val note = NoteEntity(
            id, "Original", createdAt = 1, addedAt = 2, origin = Origin.RECORDED,
            audioFile = "file", audioKind = AudioKind.DOCUMENT, documentState = DocumentState.OK, updatedAt = 3,
        )
        val variant = VariantEntity(id, "v", 0, true, wordCount = 1)
        val speaker = SpeakerEntity(id, "v", "a", 0, name, false)
        val text = "We decided to start the Orion billing migration on Friday."
        val word = WordEntity(id, "v", 0, 0, 100, "a", text)
        val cache = NoteCache(note, listOf(variant), listOf(speaker), listOf(word), text)
        graph.ready.await().database.cache().replaceCache(cache)
    }

    @After fun close() = graph.close()

    @Test fun startupAdoptsSealedTranscriptAndQueuesSummaryBeforeReady() = runBlocking(Dispatchers.IO) {
        reopenWithSealedTranscript(preview = true)
        Unit
    }

    @Test fun installedModelRefinesAutomaticallyWithPreviewOff() = runBlocking(Dispatchers.IO) {
        val id = reopenWithSealedTranscript(preview = false)
        val db = graph.ready.await().database
        assertEquals("Orion billing", db.notes().noteBlocking(id)?.title)
        session.reply = "Orion billing migration"
        visibility.visible.value = true
        withTimeout(TIMEOUT) { db.summaries().pendingIds().first { it.isEmpty() } }
        assertEquals(1, session.opens.get())
        assertEquals("Orion billing migration", db.notes().noteBlocking(id)?.title)
        assertNull(db.summaries().saved(id)?.body)
    }

    private suspend fun reopenWithSealedTranscript(preview: Boolean): String {
        val catalogue = graph.ready.await()
        val id = catalogue.notes.createRecording("Meeting", 1_000, "opus")
        val audio = File(graph.paths.note(id), "capture.opus")
        File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus").copyTo(audio)
        assertTrue(catalogue.notes.finishRecording(id, 4_000))
        catalogue.jobs.enqueue(id, JobKind.TRANSCRIBE)
        catalogue.jobs.claimNext()
        val storage = catalogue.jobStorage
        storage.workFiles(id)
        val words = "Orion billing. Orion billing migration.".split(' ').mapIndexed { index, text ->
            Word("S1", index * 300L, index * 300L + 240L, text)
        }
        val document = ZirmetoDocument.create(
            audio,
            Transcript(words, language = "en"),
            "Meeting",
            JSONObject().put("engine", "test"),
            null,
            emptyMap(),
            storage.sealTarget(id),
        )
        storage.markSealedBlocking(id, document)
        val installed = CountDownLatch(1)
        val config = graph.config.copy(
            summaryPreview = preview,
            onStartupStep = { if (it == AppGraph.STEP_DATABASE) installed.await() },
        )
        graph.close()
        graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
        summaries.runtime = session
        installed.countDown()
        val reopened = withTimeout(TIMEOUT) { graph.ready.await() }
        assertEquals(listOf(id), graph.startupReport.value?.reconcile?.adopted)
        assertEquals(listOf(id), reopened.database.summaries().pending())
        return id
    }

    @Test fun speakerRenameKeepsThePreviousSummaryWithAWarning() = runBlocking(Dispatchers.IO) {
        val dao = graph.ready.await().database.summaries()
        val digest = requireNotNull(dao.input("id", graph::speakerLabel)).digest
        val result = NoteSummary("id", digest = digest, body = "Saved")
        assertEquals(SummaryMatch.CURRENT, dao.publish(result, null, graph::speakerLabel, 1))
        assertEquals(SavedSummary("Saved", false), summaries.saved("id").first())
        seed("Morgan")
        assertEquals(SavedSummary("Saved", true), summaries.saved("id").first())
    }

    @Test fun settingsCanInspectFilesAndCancelRemovalDuringDecode() = runBlocking(Dispatchers.IO) {
        start()
        val models = summaries.models
        withTimeout(TIMEOUT) {
            models.refresh()
            assertTrue(models.state.value.eligible != null)
            val model = phoneModels.first()
            models.remove(model)
            models.state.first { it.operation == model.id }
            models.cancel()
            models.state.first { it.operation == null }
        }
        assertTrue(summaries.busy)
        summaries.cancel("id")
        assertStopped()
    }

    @Test fun recordingWaitsForLoadToStop() = runBlocking(Dispatchers.IO) {
        session.blockLoad = true
        start()
        assertTrue(graph.recording.start(""))
        withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Active } }
        assertInterrupted()
        graph.recording.finish()
        withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Ended } }
        Unit
    }

    @Test fun speechWaitsForDecodeToStop() = runBlocking(Dispatchers.IO) {
        start()
        graph.withSpeechModels { assertInterrupted() }
    }

    @Test fun pressureStopsDecodeAndOffersRetry() = runBlocking(Dispatchers.IO) {
        start()
        summaries.pressure()
        assertInterrupted()
    }

    @Test fun cancelWinsWhileInterruptedDecodeIsUnwinding() = runBlocking(Dispatchers.IO) {
        val gate = CountDownLatch(1)
        session.decodeExit = gate
        try {
            start()
            summaries.interrupt()
            assertEquals(0L, session.stopped.count)
            summaries.cancel("id")
        } finally {
            gate.countDown()
        }
        assertStopped()
        assertEquals(0, graph.ready.await().database.summaries().saved("id")?.attempts)
    }

    @Test fun cancelWithdrawsInterruptedRetryAfterDecodeHasStopped() = runBlocking(Dispatchers.IO) {
        start()
        summaries.interrupt()
        assertInterrupted()
        summaries.cancel("id")
        assertStopped()
        visibility.visible.value = true
        summaries.resumePending()
        assertEquals(1, session.opens.get())
    }

    @Test fun noteWithoutTranscriptClearsPreparationWithoutRetry() = runBlocking(Dispatchers.IO) {
        val catalogue = graph.ready.await()
        val id = catalogue.notes.createRecording("Meeting", 1_000, "opus")
        assertTrue(catalogue.notes.finishRecording(id, 4_000))
        summaries.start(id)
        withTimeout(TIMEOUT) { summaries.status.first { id !in it } }
        assertFalse(requireNotNull(catalogue.database.summaries().saved(id)).pending)
        assertEquals(0, session.opens.get())
    }

    private suspend fun assertInterrupted() {
        withTimeout(TIMEOUT) { summaries.status.first { it["id"] == SummaryStatus.INTERRUPTED } }
        val saved = requireNotNull(graph.ready.await().database.summaries().saved("id"))
        assertTrue(saved.pending)
        assertEquals(0, saved.attempts)
        assertFalse(summaries.busy)
        assertTrue(session.closed)
        assertEquals(0L, session.stopped.count)
    }

    @Test fun manualRequestCanBeCancelledBehindTheQueue() = runBlocking(Dispatchers.IO) {
        val catalogue = graph.ready.await()
        val queued = catalogue.notes.createRecording("Meeting", 1_000, "opus")
        assertTrue(catalogue.notes.finishRecording(queued, 4_000))
        catalogue.jobs.enqueue(queued, JobKind.TRANSCRIBE)
        withTimeout(TIMEOUT) {
            graph.processing.state.first { it.queue.any { note -> note.noteId == queued } }
            graph.processing.blocksSummaries.first { it }
            summaries.enqueue("id")
            summaries.start("id")
            assertEquals(SummaryStatus.PREPARING, summaries.status.value["id"])
            summaries.cancel("id")
            summaries.status.first { "id" !in it }
        }
        assertTrue(catalogue.database.summaries().pending().isEmpty())
        assertEquals(0, session.verifications.get())
    }

    @Test fun manualTapDuringRecordingWaitsWithoutReportingLowMemory() = runBlocking(Dispatchers.IO) {
        assertTrue(graph.recording.start(""))
        withTimeout(TIMEOUT) {
            graph.recording.state.first { it is RecordingState.Active }
            summaries.start("id")
            awaitDelay(5_000L)
            assertEquals(SummaryStatus.PREPARING, summaries.status.value["id"])
            assertEquals(0, session.verifications.get())
            graph.recording.finish()
            graph.recording.state.first { it is RecordingState.Ended }
            retry.send(Unit)
            session.entered.await()
            summaries.cancel("id")
            awaitCleanup()
        }
    }

    @Test fun manualShortagePreservesAutomaticWork() = runBlocking(Dispatchers.IO) {
        session.available = false
        summaries.enqueue("id")
        summaries.start("id")
        withTimeout(TIMEOUT) { summaries.status.first { it["id"] == SummaryStatus.LIMITED } }
        summaries.models.lock.withLock {
            assertEquals(listOf("id"), graph.ready.await().database.summaries().pending())
        }
    }

    @Test fun twoUnfinishedAttemptsAcrossReopensStopAutomaticLoading() = runBlocking(Dispatchers.IO) {
        summaries.enqueue("id")
        repeat(2) { previous ->
            val dao = graph.ready.await().database.summaries()
            assertEquals(previous, dao.saved("id")?.attempts)
            assertEquals(1, dao.beginAttempt("id"))
            val config = graph.config
            graph.close()
            graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
            summaries.runtime = session
        }
        val dao = graph.ready.await().database.summaries()
        assertTrue(dao.pending().isEmpty())
        assertEquals(SummaryStatus.FAILED, summaries.status.value["id"])
        visibility.visible.value = true
        summaries.resumePending()
        assertEquals(0, session.opens.get())
        // The synthetic note has no backing Opus file. Restore its transcript after startup reconciliation.
        seed("Alex")
        start()
        assertEquals(1, dao.saved("id")?.attempts)
        summaries.cancel("id")
        assertStopped()
        assertEquals(0, dao.saved("id")?.attempts)
    }

    @Test fun joiningAutomaticVerificationReportsMemoryShortage() = runBlocking(Dispatchers.IO) {
        val gate = CompletableDeferred<Unit>()
        session.verificationGate = gate
        summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) {
            session.verifying.await()
            summaries.start("id")
            assertEquals(SummaryStatus.PREPARING, summaries.status.value["id"])
            session.available = false
            gate.complete(Unit)
            summaries.status.first { it["id"] == SummaryStatus.LIMITED }
        }
        assertEquals(listOf("id"), graph.ready.await().database.summaries().pending())
        assertEquals(0, session.opens.get())
    }

    @Test fun automaticPressureBacksOffAcrossReloads() = runBlocking(Dispatchers.IO) {
        session.verificationGate = CompletableDeferred()
        summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) {
            var current = session
            for (interval in listOf(5_000L, 15_000L, 60_000L)) {
                pressureAfterReload(current, interval)
                current = BlockingSession().apply { verificationGate = CompletableDeferred() }
                summaries.runtime = current
                summaries.resumePending()
                assertFalse(summaries.busy)
                assertTrue(summaries.cooling.value)
                retry.send(Unit)
            }
            pressureAfterReload(current)
            assertTrue(summaries.cooling.value)
            assertEquals(listOf("id"), graph.ready.await().database.summaries().pending())
        }
    }

    private suspend fun pressureAfterReload(current: BlockingSession, cooldown: Long? = null) {
        // The foreground probe and the first pressure cooldown both wait five seconds.
        // Enter the model only after the probe starts. Keep RUNNING stable until the
        // observer has cancelled the probe and left the shared retry channel.
        val probe = awaitDelay(5_000L)
        current.verifying.await()
        requireNotNull(current.verificationGate).complete(Unit)
        current.entered.await()
        probe.join()
        assertTrue(probe.isCancelled)
        summaries.pressure()
        summaries.status.first { it.isEmpty() }
        assertTrue(current.closed)
        if (cooldown != null) awaitDelay(cooldown)
    }

    private suspend fun awaitDelay(expected: Long): Job {
        val (interval, timer) = delays.receive()
        assertEquals(expected, interval)
        return timer
    }

    @Test fun backgroundWorkSurvivesPressureUntilVisibleAndCancelClearsPending() = runBlocking(Dispatchers.IO) {
        val dao = graph.ready.await().database.summaries()
        summaries.enqueue("id")
        summaries.pressure()
        assertEquals(listOf("id"), dao.pending())
        assertFalse(summaries.busy)
        visibility.visible.value = true
        withTimeout(TIMEOUT) { session.entered.await() }
        summaries.cancel("id")
        awaitCleanup()
        assertTrue(dao.pending().isEmpty())
        assertNull(dao.saved("id")?.body)
    }

    @Test fun speechPreemptsBothActiveAndWaitingSummaries() = runBlocking(Dispatchers.IO) {
        seed("Alex", "second")
        val dao = graph.ready.await().database.summaries()
        summaries.enqueue("id")
        summaries.enqueue("second")
        visibility.visible.value = true
        withTimeout(TIMEOUT) {
            session.entered.await()
            assertEquals(1, summaries.status.value.size)
            graph.withSpeechModels {
                summaries.status.first { it.isEmpty() }
                assertTrue(session.closed)
                assertEquals(1, session.opens.get())
                assertEquals(setOf("id", "second"), dao.pending().toSet())
            }
        }
    }

    @Test fun foregroundDuringRecordingKeepsPending() = runBlocking(Dispatchers.IO) {
        assertTrue(graph.recording.start(""))
        withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Active } }
        try {
            assertDeferred()
        } finally {
            graph.recording.finish()
            withTimeout(TIMEOUT) { graph.recording.state.first { it is RecordingState.Ended } }
        }
    }

    @Test fun temporaryTierShortageRetriesWhileStillVisible() = runBlocking(Dispatchers.IO) {
        session.available = false
        assertDeferred()
        withTimeout(TIMEOUT) {
            retry.send(Unit)
            awaitDelay(15_000L)
            assertEquals(0, session.verifications.get())
            session.available = true
            retry.send(Unit)
            session.entered.await()
        }
        summaries.cancel("id")
        awaitCleanup()
        assertTrue(graph.ready.await().database.summaries().pending().isEmpty())
    }

    private suspend fun assertDeferred() {
        summaries.enqueue("id")
        withTimeout(TIMEOUT) {
            visibility.visible.value = true
            awaitDelay(5_000L)
        }
        assertNull(summaries.status.value["id"])
        assertEquals(0, session.opens.get())
        assertEquals(listOf("id"), graph.ready.await().database.summaries().pending())
    }

    @Test fun installedTierNeedsRamButNoSecondDownload() = runBlocking(Dispatchers.IO) {
        val runtime = PhoneRuntime(graph)
        val model = phoneModels.first()
        val home = model.directory(graph.paths.modelRoot)
        assertTrue(home.mkdirs())
        val artifact = model.artifacts.single()
        RandomAccessFile(File(home, artifact.name), "rw").use { it.setLength(artifact.size) }
        File(home, model.markerFile).writeText(model.markerValue)
        val models = summaries.models
        models.probe = { PhoneMemory(16.0, 10.0, 0.1) }
        graph.processing.blocksSummaries.first { !it }
        assertEquals(model.id, runtime.verifiedTier()?.modelId)
        models.refresh()
        assertEquals(setOf(model.id), models.state.value.eligible)
        assertEquals(setOf(phoneModels.last().id), models.state.value.diskLimited)
        assertNull(models.state.value.problem())
        models.probe = { PhoneMemory(16.0, 0.5, 10.0) }
        assertNull(runtime.verifiedTier())
        models.refresh()
        assertEquals(SummaryStatus.LIMITED, models.state.value.problem())
    }

    @Test fun noInstallAndDisabledPreviewLeaveTitlesAlone() = runBlocking(Dispatchers.IO) {
        session.installed = false
        val config = graph.config.copy(summaryPreview = false)
        graph.close()
        graph = AppGraph(ApplicationProvider.getApplicationContext(), config)
        summaries.runtime = session
        val dao = graph.ready.await().database.summaries()
        summaries.enqueue("id")
        assertTrue(dao.pending().isEmpty())
        visibility.visible.value = true
        summaries.resumePending()
        summaries.start("id")
        assertTrue(dao.pending().isEmpty())
        assertNull(dao.saved("id")?.body)
        assertTrue(summaries.status.value.isEmpty())
        assertEquals(0, session.opens.get())
    }

    @Test fun unsupportedInstalledModelIsTerminal() = runBlocking(Dispatchers.IO) {
        session.available = false
        session.supported = false
        summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) { summaries.status.first { it["id"] == SummaryStatus.LIMITED } }
        summaries.models.lock.withLock {
            assertTrue(graph.ready.await().database.summaries().pending().isEmpty())
        }
    }

    @Test fun failedDecodeDoesNotRetryOnForeground() = assertTerminalFailure(IllegalStateException())

    @Test fun missingNativeSymbolDoesNotRetryOnForeground() = assertTerminalFailure(UnsatisfiedLinkError())

    private fun assertTerminalFailure(failure: Throwable) = runBlocking(Dispatchers.IO) {
        val dao = graph.ready.await().database.summaries()
        session.failure = failure
        summaries.enqueue("id")
        visibility.visible.value = true
        withTimeout(TIMEOUT) { summaries.status.first { it["id"] == SummaryStatus.FAILED } }
        assertTrue(session.closed)
        assertTrue(dao.pending().isEmpty())
        assertNull(dao.saved("id")?.body)

        visibility.visible.value = false
        visibility.visible.value = true
        summaries.resumePending()
        assertEquals(1, session.opens.get())
        assertEquals(SummaryStatus.FAILED, summaries.status.value["id"])
    }

    private suspend fun start() {
        summaries.start("id")
        withTimeout(TIMEOUT) { session.entered.await() }
        assertTrue(summaries.busy)
    }

    private suspend fun assertStopped() {
        awaitCleanup()
        assertFalse(requireNotNull(graph.ready.await().database.summaries().saved("id")).pending)
    }

    private suspend fun awaitCleanup() {
        withTimeout(TIMEOUT) { summaries.status.first { "id" !in it } }
        assertFalse(summaries.busy)
        assertTrue(session.closed)
        assertEquals(0L, session.stopped.count)
    }

    private class BlockingSession : SummaryRuntime, SummarySession {
        val entered = CompletableDeferred<Unit>()
        val stopped = CountDownLatch(1)
        var decodeExit: CountDownLatch? = null
        val opens = AtomicInteger()
        var failure: Throwable? = null
        var blockLoad = false
        var closed = false

        @Volatile
        var available = true
        var supported = true
        override suspend fun hasSupportedModel() = supported
        var reply: String? = null
        var installed = true
        override fun installed() = installed
        override fun session(model: String) = apply { opens.incrementAndGet() }
        val verifying = CompletableDeferred<Unit>()
        var verificationGate: CompletableDeferred<Unit>? = null
        val verifications = AtomicInteger()
        override suspend fun verifiedTier(): TierSelection.Local? {
            verifications.incrementAndGet()
            verifying.complete(Unit)
            verificationGate?.await()
            return select()
        }

        override suspend fun select() = if (available) {
            PhoneTierPolicy.select(LocalLlmTiers.bundled(), 8.0, 5.0, 12.0) as TierSelection.Local
        } else {
            null
        }

        override fun load(path: String, launch: LlamaLaunch) {
            if (blockLoad) block()
        }

        override fun complete(request: LlmRequest): LlmCompletion {
            reply?.let { return LlmCompletion(it) }
            failure?.let { throw it }
            block()
            error("Native decode aborted")
        }

        private fun block() {
            entered.complete(Unit)
            stopped.await()
            decodeExit?.await()
        }

        override fun stop() = stopped.countDown()
        override fun close() {
            closed = true
        }
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
