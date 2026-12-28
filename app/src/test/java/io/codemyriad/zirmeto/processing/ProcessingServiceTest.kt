package io.codemyriad.zirmeto.processing

import android.Manifest
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.GraphFactory
import io.codemyriad.zirmeto.ZirmetoApplication
import io.codemyriad.zirmeto.core.asr.TranscriptionProgress
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.PauseReason
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.settings.QueueHold
import io.codemyriad.zirmeto.engine.job.InstallOutcome
import io.codemyriad.zirmeto.engine.job.JobEvent
import io.codemyriad.zirmeto.engine.job.JobOutcome
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.engine.job.Step
import io.codemyriad.zirmeto.testing.MainDispatchEvents
import io.codemyriad.zirmeto.testing.NoUncaughtCoroutines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPowerManager
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The foreground lifetime of architecture 5.7 on Robolectric (SDK 35), over a graph with fake jobs. */
@RunWith(RobolectricTestRunner::class)
class ProcessingServiceTest {
    @get:Rule(order = Int.MIN_VALUE)
    val uncaught = NoUncaughtCoroutines()

    @get:Rule val folder = TemporaryFolder()

    @get:Rule val mainDispatches = MainDispatchEvents()

    private val app: ZirmetoApplication = ApplicationProvider.getApplicationContext()
    private val created = CopyOnWriteArrayList<FakeJob>()
    private val createdCount = MutableStateFlow(0)
    private val notices = RecordingNotices()
    private val fixture = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")
    private lateinit var paths: AppPaths
    private var fetcher = ModelFetcher { _, _, _ -> fail("No model is fetched in this test") }

    private val graph: AppGraph get() = app.graph

    @Before fun setUp() {
        paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        ZirmetoApplication.graphFactory = GraphFactory { context, _ ->
            val hooks = AppGraph.ProcessingHooks(
                jobs = { g ->
                    ProcessingJobFactory { id ->
                        FakeJob(id, g).also { job ->
                            created += job
                            createdCount.update { count -> maxOf(count, created.size) }
                        }
                    }
                },
                // The test starts the service itself.
                starter = { ServiceStarter { true } },
                notices = notices,
                visibility = FakeVisibility(),
            )
            AppGraph(
                context,
                AppGraph.Config(
                    paths = paths,
                    dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                    fetcher = fetcher,
                    network = { true },
                    processing = hooks,
                ),
            )
        }
        shadowOf(app as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun tearDown() {
        graph.close()
        ZirmetoApplication.graphFactory = null
    }

    @Test fun checkingAtHundredPercentKeepsTheServiceUntilTheMarkerIsWritten() {
        val checking = CountDownLatch(1)
        val finishChecking = CountDownLatch(1)
        fetcher = ModelFetcher { model, directory, progress ->
            model.artifacts.forEach { artifact ->
                RandomAccessFile(File(directory, artifact.name), "rw").use { it.setLength(artifact.size) }
            }
            progress(model.downloadBytes, false)
            progress(model.downloadBytes, true)
            checking.countDown()
            check(finishChecking.await(5, TimeUnit.SECONDS))
        }
        runBlocking {
            graph.ready.await()
            graph.models.recordConsent()
        }
        val download = graph.processing.downloadModels(setOf(ModelPart.SPEAKERS))
        try {
            assertTrue(checking.await(5, TimeUnit.SECONDS))
            val service = Robolectric.buildService(ProcessingService::class.java).create().get()
            service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ModelStatus.Verifying(100), graph.models.status.value[ModelPart.SPEAKERS])
            assertTrue(graph.installOwner.state.value is InstallState.Installing)
            assertTrue(download.isActive)
            assertFalse(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertFalse(shadowOf(service).isForegroundStopped)

            finishChecking.countDown()
            runBlocking {
                withTimeout(5_000) {
                    download.join()
                    graph.processing.awaitIdle()
                }
            }
            until { shadowOf(service).isStoppedBySelf }
            assertTrue(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
            assertEquals(ModelStatus.Ready, graph.models.status.value[ModelPart.SPEAKERS])
            assertEquals(InstallOutcome.Installed(), graph.installOwner.lastOutcome.value)
            assertEquals(InstallState.Idle, graph.installOwner.state.value)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isForegroundStopped)
        } finally {
            finishChecking.countDown()
        }
    }

    @Test fun theServiceRunsInTheForegroundUntilTheDrainJoins() {
        val id = queuedNote()
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()

        val result = service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
        assertEquals(Service.START_REDELIVER_INTENT, result)
        val shadow = shadowOf(service)
        assertEquals(ProcessingNotifications.PROCESSING_ID, shadow.lastForegroundNotificationId)
        // The state is a stateIn of the coordinator scope: it follows the foreground flag a moment later.
        awaitProcessingState { it.serviceForeground }
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, ProcessingService.typeOf(ForegroundNeed.DATA_SYNC))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
            ProcessingService.typeOf(ForegroundNeed.MEDIA_PROCESSING),
        )

        val job = awaitJob()
        assertEquals(id, job.noteId)
        assertFalse("the service waits for the job", shadow.isStoppedBySelf)
        job.finish(JobOutcome.Done)
        until { shadow.isStoppedBySelf }
        assertTrue(shadow.isForegroundStopped)
        awaitProcessingState { !it.serviceForeground }
    }

    /**
     * API 35: inference changes the type to mediaProcessing, and Android gets that type. `ServiceCompat` masked it to
     * 0 ("type none"), which Android refused, so the service stayed dataSync.
     */
    @Test fun inferenceRunsAsMediaProcessingOnApi35() {
        queuedNote()
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()
        service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
        val job = awaitJob()
        until { service.foregroundServiceType != 0 }
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)

        job.send(JobEvent.Started(4_000, restored = null, speakers = false, prints = false, lowMemory = false))
        runBlocking {
            withTimeout(TIMEOUT_MS) {
                graph.processing.foregroundNeed.first { it == ForegroundNeed.MEDIA_PROCESSING }
            }
        }
        until { service.foregroundServiceType == ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING }
        assertEquals(ProcessingNotifications.PROCESSING_ID, shadowOf(service).lastForegroundNotificationId)
        assertFalse(shadowOf(service).isForegroundStopped)

        job.finish(JobOutcome.Paused(PauseReason.USER))
        until { shadowOf(service).isStoppedBySelf }
    }

    @Test fun readingAudioRenewsTheWakeLockBeforeTheFirstWindowCompletes() {
        queuedNote()
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()
        service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
        val job = awaitJob()
        job.send(JobEvent.Started(4_300_000, restored = null, speakers = false, prints = false, lowMemory = false))
        until { ShadowPowerManager.getLatestWakeLock()?.isHeld == true }
        val lock = checkNotNull(ShadowPowerManager.getLatestWakeLock())
        assertEquals("Zirmeto:processing", shadowOf(lock).tag)
        val acquisitions = shadowOf(lock).timesHeld

        // Cohere scans the recording for speech before reporting any completed words.
        job.send(JobEvent.Reading(3_000_000, 4_300_000))
        until { shadowOf(lock).timesHeld > acquisitions }

        job.finish(JobOutcome.Paused(PauseReason.USER))
        until { shadowOf(service).isStoppedBySelf }
        assertFalse(lock.isHeld)
    }

    @Test fun finalizationStepsRenewTheWakeLockWhenDoneMsIsFixed() {
        queuedNote()
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()
        service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
        val job = awaitJob()
        job.send(JobEvent.Started(4_300_000, restored = null, speakers = true, prints = true, lowMemory = false))
        until { ShadowPowerManager.getLatestWakeLock()?.isHeld == true }
        val lock = checkNotNull(ShadowPowerManager.getLatestWakeLock())
        val atStart = shadowOf(lock).timesHeld

        job.send(JobEvent.StageChanged(TranscriptionProgress.Stage.WORDS, 0, 4_300_000))
        job.send(JobEvent.WindowDone(4_300_000, 4_300_000, emptyList()))
        awaitProcessingState {
            val phase = it.running?.phase as? JobPhase.Transcribing
            phase?.progress?.step == Step.WORDS_AND_VOICES && phase.progress.doneMs == 4_300_000L
        }
        until { shadowOf(lock).timesHeld > atStart }
        val atWords = shadowOf(lock).timesHeld

        // Finalization keeps doneMs fixed at durationMs; each step transition still renews the lease.
        job.send(JobEvent.StageChanged(TranscriptionProgress.Stage.MATCHING, 0, 0))
        awaitProcessingState { (it.running?.phase as? JobPhase.Transcribing)?.progress?.step == Step.MATCHING }
        until { shadowOf(lock).timesHeld > atWords }
        val atMatching = shadowOf(lock).timesHeld

        job.send(JobEvent.StageChanged(TranscriptionProgress.Stage.SAVING, 0, 0))
        awaitProcessingState { (it.running?.phase as? JobPhase.Transcribing)?.progress?.step == Step.SAVING }
        until { shadowOf(lock).timesHeld > atMatching }
        val atSaving = shadowOf(lock).timesHeld

        // A repeated identical position within the same step does not renew the lock.
        job.send(JobEvent.StageChanged(TranscriptionProgress.Stage.SAVING, 0, 0))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(atSaving, shadowOf(lock).timesHeld)

        job.finish(JobOutcome.Paused(PauseReason.USER))
        until { shadowOf(service).isStoppedBySelf }
        assertFalse(lock.isHeld)
    }

    @Test fun aRefusedFirstStartLeavesTheQueueAndPostsReadyToTranscribe() {
        val id = queuedNote()
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()
        shadowOf(service).setThrowInStartForeground(ForegroundServiceStartNotAllowedException("background start"))

        val result = service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(shadowOf(service).isStoppedBySelf)
        runBlocking { notices.awaitNotice(TIMEOUT_MS) { notices.ready.isNotEmpty() } }
        assertEquals(listOf(id), notices.ready.toList())
        assertTrue(created.isEmpty())
        assertEquals(JobState.QUEUED, row(id)?.state)
    }

    @Test fun onTimeoutPausesBySystemAndStopsAtOnce() {
        val id = queuedNote()
        val other = queuedNote()
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()
        service.onStartCommand(ProcessingService.drainIntent(app), 0, 1)
        val job = awaitJob()
        job.pauseOnStop = false
        awaitProcessingState { it.running != null }

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        val shadow = shadowOf(service)
        assertTrue("the service stops without waiting for the job", shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        assertTrue(
            posted.any { it.extras.getCharSequence(Notification.EXTRA_TITLE) == "Transcription paused by Android" },
        )
        runBlocking {
            graph.awaitCatalogue().jobs.awaitJobState(id, JobState.PAUSED, TIMEOUT_MS)
        }
        assertEquals(PauseReason.SYSTEM, job.stopReason.get())
        assertEquals(PauseReason.SYSTEM, row(id)?.pauseReason)
        assertEquals(QueueHold.SYSTEM, runBlocking { graph.settings.snapshot().queueHold })

        job.finish(JobOutcome.Paused(PauseReason.SYSTEM))
        awaitProcessingState { !it.draining && it.running == null }
        assertEquals(JobState.QUEUED, row(other)?.state)
        assertEquals(1, created.size)
    }

    @Test fun aRedeliveredResumeOrStopOnlyDrains() {
        val id = queuedNote()
        runBlocking {
            val jobs = graph.awaitCatalogue().jobs
            assertTrue(jobs.markPaused(id, PauseReason.INTERRUPTED, doneMs = 0, totalMs = 4_000, words = 0))
        }
        val attempts = row(id)?.attempts
        val service = Robolectric.buildService(ProcessingService::class.java).create().get()

        // After process death Android sends both commands again, with START_FLAG_REDELIVERY.
        service.onStartCommand(ProcessingService.resumeIntent(app, id), Service.START_FLAG_REDELIVERY, 1)
        val stopAll = processingIntent(app, ProcessingService.ACTION_STOP_ALL)
        service.onStartCommand(stopAll, Service.START_FLAG_REDELIVERY, 2)
        until { shadowOf(service).isStoppedBySelf }

        assertEquals("PAUSED jobs never resume on their own", JobState.PAUSED, row(id)?.state)
        assertEquals(PauseReason.INTERRUPTED, row(id)?.pauseReason)
        assertEquals(attempts, row(id)?.attempts)
        assertEquals(null, runBlocking { graph.settings.snapshot().queueHold })
        assertTrue(created.isEmpty())
    }

    private fun queuedNote(): String = runBlocking {
        graph.ready.await()
        graph.models.recordConsent()
        val catalogue = graph.awaitCatalogue()
        val id = catalogue.notes.createRecording("Meeting", 1_000, "opus")
        withContext(Dispatchers.IO) { fixture.copyTo(File(paths.note(id), "capture.opus")) }
        catalogue.notes.finishRecording(id, 4_000)
        catalogue.jobs.enqueue(id, io.codemyriad.zirmeto.core.library.JobKind.TRANSCRIBE)
        id
    }

    private fun row(id: String) = runBlocking { graph.awaitCatalogue().jobs.job(id) }

    private fun awaitJob(): FakeJob = runBlocking {
        withTimeout(TIMEOUT_MS) {
            createdCount.first { it > 0 }
            created[0].also { it.started.await() }
        }
    }

    /** These facts are produced by the coordinator scope; Android main-loop work has separate waits below. */
    private fun awaitProcessingState(condition: (ProcessingState) -> Boolean) {
        runBlocking {
            withTimeout(TIMEOUT_MS) { graph.processing.state.first { condition(it) } }
        }
    }

    /** Waits for the service's actual main-queue deliveries, without polling. */
    private fun until(condition: () -> Boolean) = mainDispatches.await(TIMEOUT_MS, condition)

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}
