package io.codemyriad.zirmeto.data.models

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.offMain
import io.codemyriad.zirmeto.data.settings.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch

/**
 * ModelRepository (architecture 4.6 and 5.6) over a scratch model root: statuses from fake marker files, consent,
 * and installs through a fake fetcher. No real model file is read or written.
 */
@RunWith(RobolectricTestRunner::class)
class ModelRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var paths: AppPaths
    private lateinit var settingsJob: Job
    private lateinit var settings: SettingsRepository
    private val dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined)
    private val fetched: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before fun setUp() {
        paths = AppPaths(folder.newFolder("root"), folder.newFolder("cache"), modelRoot = folder.newFolder("models"))
        settingsJob = Job()
        settings = SettingsRepository.create(paths, CoroutineScope(Dispatchers.IO + settingsJob))
    }

    @After fun tearDown() = runTest { settingsJob.cancelAndJoin() }

    private fun repository(fetcher: ModelFetcher = FakeFetcher()) =
        ModelRepository(paths, settings, dispatchers, fetcher) { 42 }

    /** Sparse files of [model]'s pinned sizes in [directory]: real lengths, no disk use. */
    private fun sparse(model: ModelDescriptor, directory: File) = model.artifacts.forEach {
        RandomAccessFile(File(directory, it.name), "rw").use { file -> file.setLength(it.size) }
    }

    /** Sparse files of the pinned sizes and the marker, as a finished install leaves them. */
    private fun install(model: ModelDescriptor, marker: String = model.markerValue) {
        val directory = model.directory(paths.modelRoot).apply { mkdirs() }
        sparse(model, directory)
        File(directory, model.markerFile).writeText(marker)
    }

    /** Writes each artifact as a sparse file and reports download and check progress, or fails for [failing]. */
    private inner class FakeFetcher(private val failing: Map<ModelDescriptor, Failure> = emptyMap()) : ModelFetcher {
        override fun fetch(model: ModelDescriptor, directory: File, progress: (Long, Boolean) -> Unit) {
            fetched += model.directory + "/" + model.markerFile
            failing[model]?.let { throw UserFacingException(it) }
            progress(model.downloadBytes / 2, false)
            progress(model.downloadBytes, false)
            progress(model.downloadBytes / 2, true)
            sparse(model, directory)
        }
    }

    private fun previousParakeet(): File =
        File(paths.modelRoot, "models/${ModelCatalog.LEGACY_PARAKEET_DIST_ID}/previous/encoder.onnx").apply {
            parentFile!!.mkdirs()
            writeText("previous model")
        }

    @Test fun thePreviousModelStaysUntilTheReplacementMarkerCommits() = runTest {
        val previous = previousParakeet()
        val unrelated = File(paths.modelRoot, "models/other/keep").apply {
            parentFile!!.mkdirs()
            writeText("keep")
        }
        val repo = repository(
            ModelFetcher { model, directory, _ ->
                assertTrue(previous.isFile)
                assertFalse(ModelCatalog.PARAKEET.ready(paths.modelRoot))
                sparse(model, directory)
            },
        )
        offMain { repo.installModelBlocking(ModelCatalog.PARAKEET) { _, _ -> } }
        assertTrue(ModelCatalog.PARAKEET.ready(paths.modelRoot))
        assertFalse(previous.parentFile!!.parentFile!!.exists())
        assertEquals("keep", unrelated.readText())
    }

    @Test fun aFailedReplacementKeepsThePreviousModel() = runTest {
        val previous = previousParakeet()
        val repo = repository(
            FakeFetcher(mapOf(ModelCatalog.PARAKEET to Failure.VERIFY)),
        )
        val error = runCatching {
            offMain { repo.installModelBlocking(ModelCatalog.PARAKEET) { _, _ -> } }
        }.exceptionOrNull()
        assertEquals(Failure.VERIFY, ((error?.cause ?: error) as UserFacingException).failure)
        assertTrue(previous.isFile)
        assertFalse(ModelCatalog.PARAKEET.ready(paths.modelRoot))
    }

    @Test fun aFailedReplacementMarkerKeepsThePreviousModel() = runTest {
        val previous = previousParakeet()
        val directory = ModelCatalog.PARAKEET.directory(paths.modelRoot).apply { mkdirs() }
        File(directory, "verified.tmp").mkdir()
        val error = runCatching {
            offMain { repository().installModelBlocking(ModelCatalog.PARAKEET) { _, _ -> } }
        }.exceptionOrNull()
        assertEquals(Failure.INSTALL, ((error?.cause ?: error) as UserFacingException).failure)
        assertTrue(previous.isFile)
        assertFalse(ModelCatalog.PARAKEET.ready(paths.modelRoot))
    }

    @Test fun refreshRetiresAnOldInstallLeftAfterACommittedReplacementWithoutFollowingLinks() = runTest {
        val previous = previousParakeet()
        val outside = folder.newFile("outside").apply { writeText("keep") }
        Files.createSymbolicLink(File(previous.parentFile, "link").toPath(), outside.toPath())
        install(ModelCatalog.PARAKEET)
        repository().refresh()
        assertFalse(previous.parentFile!!.parentFile!!.exists())
        assertEquals("keep", outside.readText())
        assertTrue(ModelCatalog.PARAKEET.ready(paths.modelRoot))
    }

    @Test fun theV4DetectorIsRetiredOnlyAfterTheV63DetectorVerifies() = runTest {
        val legacy = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
        val retired = "models/${ModelCatalog.LEGACY_VAD_DIST_ID}/$legacy/silero_vad.onnx"
        val previous = File(paths.modelRoot, retired).apply {
            parentFile!!.mkdirs()
            writeText("v4 detector")
        }
        assertEquals("models/silero-vad-6.3/${ModelCatalog.sileroVad.sha256}", ModelCatalog.VAD.directory)
        repository().refresh()
        assertTrue(previous.isFile)
        val repo = repository(
            ModelFetcher { model, directory, _ ->
                assertTrue(previous.isFile)
                sparse(model, directory)
            },
        )
        offMain { repo.installModelBlocking(ModelCatalog.VAD) { _, _ -> } }
        assertTrue(ModelCatalog.VAD.ready(paths.modelRoot))
        assertFalse(previous.parentFile!!.parentFile!!.exists())
    }

    @Test fun optionalModelsDoNotRetireAnOldSpeechInstall() = runTest {
        val previous = previousParakeet()
        offMain { repository().installModelBlocking(ModelCatalog.VAD) { _, _ -> } }
        repository().refresh()
        assertTrue(previous.isFile)
    }

    @Test fun nothingInstalledAndNoConsent() = runTest {
        val repo = repository()
        assertTrue("unknown until the first refresh", repo.status.value.isEmpty())

        val status = repo.refresh()

        assertEquals(ModelPart.entries.associateWith { ModelStatus.Missing(consented = false) }, status)
        assertEquals(status, repo.status.value)
        assertFalse(repo.consented())
        assertEquals(ModelPart.entries, repo.plan().parts)
        assertEquals(828L, repo.plan().totalMebibytes)
    }

    @Test fun markerFilesDecideReadiness() = runTest {
        install(ModelCatalog.PARAKEET)
        install(ModelCatalog.DIARIZATION, marker = "another sha")
        install(ModelCatalog.VOICEPRINT)
        // A file of the wrong size is not ready, even with the right marker.
        val voiceprint = File(ModelCatalog.VOICEPRINT.directory(paths.modelRoot), ModelCatalog.voiceprintModel.name)
        RandomAccessFile(voiceprint, "rw").use { it.setLength(10) }

        val status = repository().refresh()

        assertEquals(ModelStatus.Ready, status[ModelPart.SPEECH])
        // Installed Parakeet authorizes speech, without consenting to optional downloads.
        assertEquals(ModelStatus.Missing(consented = false), status[ModelPart.SPEAKERS])
        assertEquals(ModelStatus.Missing(consented = false), status[ModelPart.VOICES])
        assertFalse(repository().consented())
        assertTrue(repository().speechConsented())
        assertEquals(listOf(ModelPart.COHERE, ModelPart.SPEAKERS, ModelPart.VOICES), repository().plan().parts)
        assertTrue("the speech detector is best effort", offMain { repository().readyBlocking(ModelPart.SPEECH) })
    }

    @Test fun singlePartConsentDoesNotChangeOtherRowsAndSurvivesRepositoryRecreation() = runTest {
        val repo = repository()
        repo.recordConsent(setOf(ModelPart.VOICES))
        val recreated = repository()
        recreated.refresh()
        assertEquals(ModelStatus.Missing(false), recreated.status.value[ModelPart.SPEECH])
        assertEquals(ModelStatus.Missing(false), recreated.status.value[ModelPart.SPEAKERS])
        assertEquals(ModelStatus.Missing(true), recreated.status.value[ModelPart.VOICES])
        assertTrue(recreated.consented(ModelPart.VOICES))
        assertFalse(recreated.consented(ModelPart.SPEAKERS))
        assertFalse(recreated.consented(ModelPart.SPEECH))
        assertTrue(recreated.optionalDownloadsConsented(ModelPart.VOICES))
        assertFalse(recreated.optionalDownloadsConsented(ModelPart.SPEAKERS))
    }

    @Test fun explicitConsentAuthorizesSpeechAndOptionalParts() = runTest {
        val repo = repository()
        repo.refresh()
        repo.recordDeclined()
        assertFalse(repo.consented())

        repo.recordConsent()

        assertTrue(repo.consented())
        assertEquals(42L, settings.snapshot().consentAt)
        assertEquals(42L, settings.snapshot().declinedAt)
        assertEquals(ModelStatus.Missing(consented = true), repo.status.value[ModelPart.SPEECH])
    }

    @Test fun optionalConsentNeverMarksSpeechConsented() = runTest {
        val repo = repository()
        repo.recordConsent(includeSpeech = false)
        assertEquals(ModelStatus.Missing(false), repo.status.value[ModelPart.SPEECH])
        assertEquals(ModelStatus.Missing(true), repo.status.value[ModelPart.SPEAKERS])
        assertEquals(ModelStatus.Missing(true), repo.status.value[ModelPart.VOICES])
        assertFalse(repo.speechConsented())
        assertTrue(repo.consented())
    }

    @Test fun speakerConsentSurvivesRefreshWithoutAuthorisingSpeechOrSavedVoices() = runTest {
        val repo = repository()
        repo.recordConsent(setOf(ModelPart.SPEAKERS))
        val reopened = repository()
        reopened.refresh()
        assertEquals(ModelStatus.Missing(false), reopened.status.value[ModelPart.SPEECH])
        assertEquals(ModelStatus.Missing(true), reopened.status.value[ModelPart.SPEAKERS])
        assertEquals(ModelStatus.Missing(false), reopened.status.value[ModelPart.VOICES])
        assertTrue(reopened.consented(ModelPart.SPEAKERS))
        assertTrue(reopened.optionalDownloadsConsented(ModelPart.SPEAKERS))
        assertFalse(reopened.consented(ModelPart.SPEECH))
        assertFalse(reopened.consented(ModelPart.VOICES))
        assertFalse(reopened.optionalDownloadsConsented(ModelPart.VOICES))
        assertFalse(reopened.consented())
        assertTrue("consent alone installs nothing", fetched.isEmpty())
    }

    @Test fun aVoiceOnlyGrantNeverAuthorisesSpeakerOrSpeechDownloads() = runTest {
        val repo = repository()
        repo.recordConsent(setOf(ModelPart.VOICES))
        val reopened = repository()
        reopened.refresh()
        assertFalse(reopened.consented())
        assertTrue(reopened.consented(ModelPart.VOICES))
        assertTrue(reopened.optionalDownloadsConsented(ModelPart.VOICES))
        assertFalse(reopened.consented(ModelPart.SPEAKERS))
        assertFalse(reopened.optionalDownloadsConsented(ModelPart.SPEAKERS))
        assertFalse(reopened.consented(ModelPart.SPEECH))
        assertEquals(ModelStatus.Missing(false), reopened.status.value[ModelPart.SPEAKERS])
        assertEquals(ModelStatus.Missing(true), reopened.status.value[ModelPart.VOICES])
        assertTrue(fetched.isEmpty())
    }

    @Test fun anInstallReportsProgressAndEndsReady() = runTest {
        val repo = repository()
        repo.refresh()
        val seen = Collections.synchronizedList(mutableListOf<ModelStatus>())

        val result = offMain { repo.installBlocking(ModelPart.SPEAKERS) { seen += it } }

        assertTrue(result.skipped.isEmpty())
        assertEquals(ModelStatus.Ready, repo.status.value[ModelPart.SPEAKERS])
        assertEquals(ModelStatus.Missing(consented = false), repo.status.value[ModelPart.VOICES])
        val total = ModelCatalog.DIARIZATION.downloadBytes
        assertEquals(ModelStatus.Downloading(50, total / 2, total), seen[0])
        assertEquals(ModelStatus.Downloading(100, total, total), seen[1])
        assertEquals(ModelStatus.Verifying(50), seen[2])
        assertEquals(ModelStatus.Ready, seen.last())
        assertTrue(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
        assertEquals("the voiceprint marker is separate", false, ModelCatalog.VOICEPRINT.ready(paths.modelRoot))
    }

    @Test fun aFailedExtraIsSkippedAndAFailedPrimaryFailsThePart() = runTest {
        val repo = repository(FakeFetcher(mapOf(ModelCatalog.VAD to Failure.DOWNLOAD)))
        repo.refresh()

        val speech = offMain { repo.installBlocking(ModelPart.SPEECH) }

        assertEquals(listOf(ModelCatalog.VAD), speech.skipped)
        assertEquals(ModelStatus.Ready, repo.status.value[ModelPart.SPEECH])
        assertFalse(ModelCatalog.VAD.ready(paths.modelRoot))

        val failing = repository(FakeFetcher(mapOf(ModelCatalog.VOICEPRINT to Failure.VERIFY)))
        failing.refresh()
        val error = runCatching { offMain { failing.installBlocking(ModelPart.VOICES) } }.exceptionOrNull()
        assertEquals(Failure.VERIFY, ((error?.cause ?: error) as UserFacingException).failure)
        assertEquals(ModelStatus.Failed(Failure.VERIFY, "VERIFY"), failing.status.value[ModelPart.VOICES])
        assertFalse(File(ModelCatalog.VOICEPRINT.directory(paths.modelRoot), "verified").exists())
        // The failure stays until the part is installed.
        assertEquals(ModelStatus.Failed(Failure.VERIFY, "VERIFY"), failing.refresh()[ModelPart.VOICES])
        install(ModelCatalog.VOICEPRINT)
        assertEquals(ModelStatus.Ready, failing.refresh()[ModelPart.VOICES])
    }

    @Test fun aCancelledInstallShowsTheReadinessAgain() = runTest {
        val repo = repository(FakeFetcher(mapOf(ModelCatalog.PARAKEET to Failure.CANCELLED)))
        repo.refresh()

        val _ = runCatching { offMain { repo.installBlocking(ModelPart.SPEECH) } }

        assertEquals(ModelStatus.Missing(consented = false), repo.status.value[ModelPart.SPEECH])
        val parakeet = "${ModelCatalog.PARAKEET.directory}/verified"
        assertEquals("no detector after a cancelled Parakeet", listOf(parakeet), fetched)
    }

    @Test fun aFullDiskAfterTheBytesArriveIsSpaceAndRemainsRetryable() = runTest {
        var full = true
        val repo = repository(
            ModelFetcher { model, directory, progress ->
                progress(model.downloadBytes, false)
                if (full) throw IOException("write failed: ENOSPC (No space left on device)")
                sparse(model, directory)
            },
        )
        repo.refresh()
        val error = runCatching { offMain { repo.installBlocking(ModelPart.VOICES) } }.exceptionOrNull()
        assertEquals(Failure.SPACE, ((error?.cause ?: error) as UserFacingException).failure)
        assertEquals(Failure.SPACE, (repo.status.value[ModelPart.VOICES] as ModelStatus.Failed).failure)
        assertFalse(ModelCatalog.VOICEPRINT.ready(paths.modelRoot))

        full = false
        offMain { repo.installBlocking(ModelPart.VOICES) }
        assertTrue(ModelCatalog.VOICEPRINT.ready(paths.modelRoot))
        assertEquals(ModelStatus.Ready, repo.status.value[ModelPart.VOICES])
    }

    @Test fun aBlockedModelDirectoryFailsLocallyBeforeCallingTheFetcher() = runTest {
        var called = false
        val repo = repository(ModelFetcher { _, _, _ -> called = true })
        repo.refresh()
        val blocker = File(paths.modelRoot, "models").apply { writeText("Keep this") }
        val error = runCatching {
            offMain { repo.installModelBlocking(ModelCatalog.VOICEPRINT) { _, _ -> } }
        }.exceptionOrNull()
        assertEquals(Failure.INSTALL, ((error?.cause ?: error) as UserFacingException).failure)
        assertFalse(called)
        assertEquals("Keep this", blocker.readText())
        assertFalse(ModelCatalog.VOICEPRINT.ready(paths.modelRoot))
    }

    @Test fun aLinkedParentCannotRedirectModelDirectoryCreation() = runTest {
        val outside = folder.newFolder("outside")
        val link = File(paths.modelRoot, ModelDescriptor.MODELS_DIRECTORY)
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        val error = runCatching {
            offMain { repository().installModelBlocking(ModelCatalog.COHERE_NANO) { _, _ -> } }
        }.exceptionOrNull()
        assertEquals(Failure.INSTALL, ((error?.cause ?: error) as UserFacingException).failure)
        assertTrue(fetched.isEmpty())
        assertTrue(outside.listFiles()!!.isEmpty())
    }

    @Test fun aLinkedRootCannotSupplyOrReplaceTheMarker() = runTest {
        val model = ModelCatalog.PARAKEET
        install(model)
        val marker = File(model.directory(paths.modelRoot), model.markerFile)
        val link = File(folder.root, "linked-root")
        Files.createSymbolicLink(link.toPath(), paths.modelRoot.toPath())
        paths = AppPaths(paths.root, paths.cache, modelRoot = link)
        assertFalse(model.ready(link))
        val error = runCatching {
            offMain { repository().installModelBlocking(model) { _, _ -> } }
        }.exceptionOrNull()
        assertEquals(Failure.INSTALL, ((error?.cause ?: error) as UserFacingException).failure)
        assertTrue(fetched.isEmpty())
        assertEquals(model.markerValue, marker.readText())
    }

    @Test fun anInterruptedSocketErrorIsCancellationWithoutAFailedStatus() = runTest {
        val repo = repository(
            ModelFetcher { _, _, _ ->
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted")
            },
        )
        repo.refresh()
        val error = offMain {
            try {
                runCatching { repo.installBlocking(ModelPart.SPEECH) }.exceptionOrNull()
            } finally {
                Thread.interrupted()
            }
        }
        assertEquals(Failure.CANCELLED, (error as UserFacingException).failure)
        assertEquals(ModelStatus.Missing(consented = false), repo.status.value[ModelPart.SPEECH])
    }

    @Test fun aMarkerFailureAfterVerificationNeverReportsReadyAndCanRetry() = runTest {
        val model = ModelCatalog.VOICEPRINT
        val repo = repository(
            ModelFetcher { current, directory, progress ->
                sparse(current, directory)
                progress(current.downloadBytes, true)
            },
        )
        val directory = model.directory(paths.modelRoot).apply { mkdirs() }
        val obstruction = File(directory, "${model.markerFile}.tmp").apply { mkdir() }
        repo.refresh()
        val error = runCatching { offMain { repo.installBlocking(ModelPart.VOICES) } }.exceptionOrNull()
        assertEquals(Failure.INSTALL, ((error?.cause ?: error) as UserFacingException).failure)
        assertFalse(model.ready(paths.modelRoot))
        assertFalse(File(directory, model.markerFile).exists())

        obstruction.delete()
        offMain { repo.installBlocking(ModelPart.VOICES) }
        assertTrue(model.ready(paths.modelRoot))
        assertEquals(ModelStatus.Ready, repo.status.value[ModelPart.VOICES])
    }

    @Test fun anInstallSkipsReadyModelsAndKeepsMarkersUntilVerified() = runTest {
        install(ModelCatalog.PARAKEET)
        val repo = repository()
        repo.refresh()

        offMain { repo.installBlocking(ModelPart.SPEECH) }

        assertEquals(listOf("${ModelCatalog.VAD.directory}/verified"), fetched)
        assertTrue(ModelCatalog.VAD.ready(paths.modelRoot))
    }

    @Test fun theInstallOwnerPushesProgress() = runTest {
        val repo = repository()
        repo.refresh()

        repo.publishProgress(ModelPart.SPEECH, ModelStatus.Downloading(46, 46, 100))
        assertEquals(ModelStatus.Downloading(46, 46, 100), repo.status.value[ModelPart.SPEECH])
        repo.publishProgress(ModelPart.SPEECH, ModelStatus.Verifying(80))
        assertEquals(ModelStatus.Verifying(80), repo.status.value[ModelPart.SPEECH])
        repo.clearProgress(ModelPart.SPEECH)
        assertEquals(ModelStatus.Missing(consented = false), repo.status.value[ModelPart.SPEECH])
        assertTrue(runCatching { repo.publishProgress(ModelPart.SPEECH, ModelStatus.Ready) }.isFailure)
    }

    @Test fun removingADownloadedSpeechModelDeletesItsFilesAndItsConsentOnly() = runTest {
        // D117 step 2: Parakeet and its speech detector go when Cohere is not installed; speaker models stay.
        listOf(ModelPart.SPEECH, ModelPart.SPEAKERS, ModelPart.VOICES).flatMap { it.models }.forEach { install(it) }
        val unrelated = File(paths.modelRoot, "models/other/keep").apply {
            parentFile!!.mkdirs()
            writeText("keep")
        }
        val repo = repository()
        repo.recordConsent()
        repo.refresh()
        assertEquals(ModelStatus.Ready, repo.status.value[ModelPart.SPEECH])

        val status = repo.remove(ModelPart.SPEECH)

        ModelPart.SPEECH.models.forEach { assertFalse(it.directory(paths.modelRoot).exists()) }
        assertTrue(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
        assertTrue(ModelCatalog.VOICEPRINT.ready(paths.modelRoot))
        assertEquals("keep", unrelated.readText())
        // No transcription downloads it again on its own: the row offers the download instead.
        assertEquals(ModelStatus.Missing(consented = false), status[ModelPart.SPEECH])
        assertFalse(repo.speechConsented())
        assertEquals(ModelStatus.Ready, status[ModelPart.SPEAKERS])
        assertTrue(repo.consented(ModelPart.SPEAKERS))
    }

    @Test fun removingOneSpeakerModelUnderTheLegacyGroupConsentKeepsTheOther() = runTest {
        install(ModelCatalog.DIARIZATION)
        install(ModelCatalog.VOICEPRINT)
        settings.recordConsent(7, includeSpeech = false, includeOptional = true)
        val repo = repository()
        repo.refresh()

        val status = repo.remove(ModelPart.VOICES)

        assertFalse(ModelCatalog.VOICEPRINT.directory(paths.modelRoot).exists())
        assertTrue(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
        assertEquals(ModelStatus.Missing(consented = false), status[ModelPart.VOICES])
        assertEquals(ModelStatus.Ready, status[ModelPart.SPEAKERS])
        assertTrue(repo.consented(ModelPart.SPEAKERS))
        assertFalse(repo.consented(ModelPart.VOICES))
    }

    @Test fun aPartBeingDownloadedIsNeverRemoved() = runTest {
        install(ModelCatalog.DIARIZATION)
        val repo = repository()
        repo.refresh()
        repo.publishProgress(ModelPart.SPEAKERS, ModelStatus.Downloading(10, 1, 10))

        assertTrue(runCatching { repo.remove(ModelPart.SPEAKERS) }.exceptionOrNull() is IllegalStateException)
        assertTrue(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
    }

    @Test fun removalBetweenWindowsOfARunningJobIsRefusedAndTheJobFinishes() = runTest {
        // D117 review: Parakeet opens the speech detector again for every window. A removal asked between two
        // windows must not delete it under the job; the job reads it again and finishes.
        ModelPart.SPEECH.models.forEach { install(it) }
        val repo = repository()
        repo.recordConsent()
        val vad = File(ModelCatalog.VAD.directory(paths.modelRoot), ModelCatalog.VAD.artifacts.single().name)
        val betweenWindows = CompletableDeferred<Unit>()
        val removalAsked = CompletableDeferred<Unit>()
        val job = async(Dispatchers.IO) {
            repo.withModels {
                assertTrue(vad.exists()) // window 1
                betweenWindows.complete(Unit)
                removalAsked.await()
                assertTrue(vad.exists()) // window 2 opens the detector again
                ModelCatalog.VAD.ready(paths.modelRoot)
            }
        }
        betweenWindows.await()
        assertTrue(repo.inUse.value)

        val refused = runCatching { repo.remove(ModelPart.SPEECH) }.exceptionOrNull()
        removalAsked.complete(Unit)

        assertTrue(refused is ModelsInUseException)
        assertTrue(job.await())
        assertFalse(repo.inUse.value)
        // Nothing changed: files, marker and consent all stay.
        ModelPart.SPEECH.models.forEach { assertTrue(it.ready(paths.modelRoot)) }
        assertTrue(repo.speechConsented())

        // Once the job released the models, the confirmed removal goes through.
        repo.remove(ModelPart.SPEECH)
        ModelPart.SPEECH.models.forEach { assertFalse(it.directory(paths.modelRoot).exists()) }
    }

    @Test fun everyUseMustBeClosedBeforeRemovalAndClosingTwiceCountsOnce() = runTest {
        install(ModelCatalog.DIARIZATION)
        val repo = repository()
        repo.refresh()
        val first = repo.use()
        val second = repo.use()
        first.close()
        first.close()
        assertTrue(repo.inUse.value)
        assertTrue(runCatching { repo.remove(ModelPart.SPEAKERS) }.exceptionOrNull() is ModelsInUseException)
        assertTrue(ModelCatalog.DIARIZATION.ready(paths.modelRoot))

        second.close()
        assertFalse(repo.inUse.value)
        repo.remove(ModelPart.SPEAKERS)
        assertFalse(ModelCatalog.DIARIZATION.ready(paths.modelRoot))
    }

    @Test fun removingCoherePreservesParakeetAndItsDetectorAndRefusesAnOpenUse() = runTest {
        val repo = repository()
        ModelPart.SPEECH.models.forEach { install(it) }
        install(ModelCatalog.COHERE_NANO)
        val held = repo.use()
        assertTrue(runCatching { repo.removeCohereNano() }.exceptionOrNull() is ModelsInUseException)
        assertTrue(ModelCatalog.COHERE_NANO.ready(paths.modelRoot))
        held.close()
        repo.removeCohereNano()
        assertFalse(ModelCatalog.COHERE_NANO.directory(paths.modelRoot).exists())
        assertTrue(ModelCatalog.PARAKEET.ready(paths.modelRoot))
        assertTrue(ModelCatalog.VAD.ready(paths.modelRoot))
    }

    @Test fun removingParakeetWhileCohereDownloadsKeepsTheDetector() = runTest {
        checkRemovalDuringDownload(ModelCatalog.COHERE_NANO)
    }

    @Test fun removingCohereWhileParakeetVerifiesKeepsTheDetector() = runTest {
        checkRemovalDuringDownload(ModelCatalog.PARAKEET)
    }

    private suspend fun CoroutineScope.checkRemovalDuringDownload(installing: ModelDescriptor) {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = repository(
            ModelFetcher { model, directory, _ ->
                started.complete(Unit)
                release.await()
                sparse(model, directory)
            },
        )
        val installingCohere = installing == ModelCatalog.COHERE_NANO
        val removing = if (installingCohere) ModelCatalog.PARAKEET else ModelCatalog.COHERE_NANO
        install(removing)
        install(ModelCatalog.VAD)
        val download = async(Dispatchers.IO) {
            repo.installSession(installing) { repo.installModelBlocking(installing) { _, _ -> } }
        }
        try {
            started.await()
            if (installingCohere) {
                assertTrue(runCatching { repo.removeCohereNano() }.exceptionOrNull() is IllegalStateException)
                repo.remove(ModelPart.SPEECH)
            } else {
                repo.publishProgress(ModelPart.SPEECH, ModelStatus.Verifying(50))
                repo.removeCohereNano()
            }
            assertFalse(removing.directory(paths.modelRoot).exists())
            assertTrue(ModelCatalog.VAD.ready(paths.modelRoot))
        } finally {
            release.countDown()
        }
        download.await()
        assertTrue(installing.ready(paths.modelRoot))
    }

    @Test fun removingCohereAloneAlsoRemovesItsDetector() = runTest {
        install(ModelCatalog.VAD)
        install(ModelCatalog.COHERE_NANO)
        repository().removeCohereNano()
        assertFalse(ModelCatalog.COHERE_NANO.directory(paths.modelRoot).exists())
        assertFalse(ModelCatalog.VAD.directory(paths.modelRoot).exists())
    }

    @Test fun removingParakeetPreservesSileroVadWhenCohereNanoIsInstalled() = runTest {
        ModelPart.SPEECH.models.forEach { install(it) }
        install(ModelCatalog.COHERE_NANO)
        val repo = repository()
        repo.recordConsent()

        repo.remove(ModelPart.SPEECH)

        assertFalse(ModelCatalog.PARAKEET.ready(paths.modelRoot))
        assertTrue(
            "Silero VAD must stay installed while Cohere Nano is installed",
            ModelCatalog.VAD.ready(paths.modelRoot),
        )
        assertTrue(ModelCatalog.COHERE_NANO.ready(paths.modelRoot))
    }
}
