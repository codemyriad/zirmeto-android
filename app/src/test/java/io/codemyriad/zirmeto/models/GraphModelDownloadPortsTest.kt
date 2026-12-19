package io.codemyriad.zirmeto.models

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.jobs.EnqueueRefusal
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.notes.ImportOutcome
import io.codemyriad.zirmeto.processing.ServiceStarter
import io.codemyriad.zirmeto.processing.TranscribeOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26]) // No Included recognizer, regardless of the build host's ABI.
class GraphModelDownloadPortsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun unreadyParakeetIsShownAndExplicitlyConsentedBeforeTheServiceStarts() = runBlocking {
        withNote {
            val plan = ports.plan()
            assertEquals(listOf(ModelPart.SPEECH, ModelPart.SPEAKERS), plan.parts)
            val speechBytes = ModelPart.SPEECH.models.sumOf { it.downloadBytes }
            assertEquals(listOf(speechBytes, ModelCatalog.speakerBytes), plan.missing.map { it.downloadBytes })
            assertFalse(graph.models.speechConsented())
            ports.recordConsent(setOf(ModelPart.SPEAKERS))
            assertFalse(graph.models.speechConsented())
            assertEquals(TranscribeOutcome.NeedsConsent, ports.transcribe(noteId))
            assertEquals(JobState.NEEDS_CONSENT, graph.awaitCatalogue().jobs.job(noteId)?.state)
            assertEquals(0, serviceStarts.get())

            ports.recordConsent(plan.parts.toSet())
            assertTrue(graph.models.consented(ModelPart.SPEECH))
            assertTrue(graph.models.consented(ModelPart.SPEAKERS))
            assertFalse(graph.models.consented(ModelPart.VOICES))
            assertQueued()
        }
    }

    @Test fun readingTheGuideKeepsTheQueuedNoteAndItsChoices() = runBlocking {
        withNote {
            assertEquals(TranscribeOutcome.NeedsConsent, ports.transcribe(noteId))
            val jobs = graph.awaitCatalogue().jobs
            val job = jobs.job(noteId)
            val switches = graph.settings.speakerChoices.first()
            val speech = graph.settings.speechModel.first()
            val before = ports.plan()
            val guide = graph.guide(pending = true).first()
            assertTrue(guide.pending)
            assertEquals(null, guide.title)
            assertEquals(null, guide.whistle)
            assertEquals(before.missing.first().remainingBytes, guide.parakeet.remaining)
            assertEquals(before, ports.plan())
            assertEquals(job, jobs.job(noteId))
            assertEquals(switches, graph.settings.speakerChoices.first())
            assertEquals(speech, graph.settings.speechModel.first())
            assertFalse(graph.models.speechConsented())
            assertEquals(0, serviceStarts.get())
        }
    }

    @Test fun readyParakeetNeedsOnlySpeakerConsentAndAnUnverifiedNoteCannotQueue() = runBlocking {
        withNote(parakeetReady = true) {
            val plan = ports.plan()
            assertEquals(listOf(ModelPart.SPEAKERS), plan.parts)
            assertEquals(ModelCatalog.speakerBytes, plan.totalBytes)
            assertFalse(graph.models.consented(ModelPart.SPEAKERS))
            ports.recordConsent(plan.parts.toSet())
            assertTrue(graph.models.consented(ModelPart.SPEAKERS))
            assertEquals(null, graph.settings.speechConsentAt.first())
            assertFalse(graph.models.consented(ModelPart.VOICES))
            assertQueued()

            val catalogue = graph.awaitCatalogue()
            val job = catalogue.jobs.job(noteId)
            val row = requireNotNull(catalogue.database.notes().note(noteId))
            catalogue.database.notes().update(row.copy(documentState = DocumentState.STALE_AUDIO))
            assertEquals(TranscribeOutcome.Refused(EnqueueRefusal.DOCUMENT_NOT_VERIFIED), ports.transcribe(noteId))
            assertEquals(job, catalogue.jobs.job(noteId))
            assertEquals(1, serviceStarts.get())
        }
    }

    private data class NoteFixture(
        val graph: AppGraph,
        val ports: GraphModelDownloadPorts,
        val noteId: String,
        val serviceStarts: AtomicInteger,
    ) {
        suspend fun assertQueued() {
            assertEquals(TranscribeOutcome.Queued(changed = true), ports.transcribe(noteId))
            val job = requireNotNull(graph.awaitCatalogue().jobs.job(noteId))
            assertEquals(noteId, job.noteId)
            assertEquals(JobKind.TRANSCRIBE_AGAIN, job.kind)
            assertEquals(JobState.QUEUED, job.state)
            assertEquals(SpeechModel.PARAKEET.identity, job.speechIdentity)
            assertEquals(1, serviceStarts.get())
        }
    }

    private suspend fun withNote(parakeetReady: Boolean = false, checkNote: suspend NoteFixture.() -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val paths = AppPaths(folder.newFolder(), folder.newFolder(), modelRoot = folder.newFolder())
        val serviceStarts = AtomicInteger()
        if (parakeetReady) {
            val model = ModelCatalog.PARAKEET
            val directory = model.directory(paths.modelRoot)
            check(directory.mkdirs())
            model.artifacts.forEach { artifact ->
                RandomAccessFile(File(directory, artifact.name), "rw").use { it.setLength(artifact.size) }
            }
            File(directory, model.markerFile).writeText(model.markerValue)
        }
        val graph = AppGraph(
            context,
            AppGraph.Config(
                paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> error("Opening or consenting never fetches a model") },
                processing = AppGraph.ProcessingHooks(starter = {
                    ServiceStarter {
                        serviceStarts.incrementAndGet()
                        true
                    }
                }),
            ),
        )
        try {
            withTimeout(10_000) { graph.ready.await() }
            val catalogue = graph.awaitCatalogue()
            val clip = File(checkNotNull(System.getProperty("zirmeto.fixtures")), "audio/fleurs-it-short.opus")
            val document = File(folder.root, "team-update.opus")
            ZirmetoDocument.create(
                clip,
                Transcript(listOf(Word("a", 0, 500, "Hello"))),
                "Team update",
                JSONObject().put("source", "test"),
                null,
                emptyMap(),
                document,
            )
            val imported = catalogue.imports.import(Uri.fromFile(document))
            assertTrue("the source is a verified document", imported is ImportOutcome.Created)
            val id = (imported as ImportOutcome.Created).noteId
            assertEquals(DocumentState.OK, catalogue.database.notes().note(id)?.documentState)
            assertEquals(null, catalogue.jobs.job(id))
            val ports = GraphModelDownloadPorts(graph, context, id, part = ModelPart.SPEAKERS)
            NoteFixture(graph, ports, id, serviceStarts).checkNote()
        } finally {
            graph.close()
        }
    }

    @Test fun decliningStandaloneSpeakerModelTurnsTheSwitchBackOff() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val graph = AppGraph(
            context,
            AppGraph.Config(paths = AppPaths(folder.root, folder.newFolder("models"))),
        )
        try {
            graph.awaitCatalogue()
            graph.settings.setSpeakerChoice(ModelPart.SPEAKERS, true)
            graph.settings.setSpeakerChoice(ModelPart.VOICES, true)
            GraphModelDownloadPorts(graph, context, noteId = null, part = ModelPart.SPEAKERS).recordDeclined()
            assertFalse(graph.settings.speakerChoices.first().tellApart)
            assertTrue(graph.settings.speakerChoices.first().recognise)
            GraphModelDownloadPorts(graph, context, noteId = null, part = ModelPart.VOICES).recordDeclined()
            assertFalse(graph.settings.speakerChoices.first().recognise)
        } finally {
            graph.close()
        }
    }

    @Test fun defaultSetupCoversCohereDiarizationAndCamppAndReusesVerifiedInstall() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelRoot = folder.newFolder("d1664-models")
        val paths = AppPaths(folder.newFolder("d1664-root"), folder.newFolder("d1664-cache"), modelRoot = modelRoot)
        val graph = AppGraph(
            context,
            AppGraph.Config(
                paths = paths,
                dispatchers = ZirmetoDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Unconfined),
                fetcher = ModelFetcher { _, _, _ -> error("No download before explicit consent") },
                cohereStore = {
                    object : io.codemyriad.zirmeto.processing.CohereNanoStore {
                        override val runtimeAvailable = true
                        override fun ready(
                            model: io.codemyriad.zirmeto.core.models.ModelDescriptor,
                        ) = model.ready(modelRoot)
                        override fun usableBytes() = Long.MAX_VALUE
                        override fun installBlocking(
                            model: io.codemyriad.zirmeto.core.models.ModelDescriptor,
                            progress: (Long, Boolean) -> Unit,
                        ) = error("No download before explicit consent")
                    }
                },
            ),
        )
        try {
            withTimeout(10_000) { graph.ready.await() }
            assertEquals(SpeechModel.COHERE_NANO, graph.speech.selected())
            val ports = GraphModelDownloadPorts(graph, context)
            val fresh = ports.plan()
            assertEquals(listOf(ModelPart.COHERE, ModelPart.SPEAKERS, ModelPart.VOICES), fresh.parts)
            assertEquals(392L, fresh.totalRemainingMegabytesCeil)
            ports.recordDeclined()
            assertFalse(graph.models.cohereConsented())
            checkOptOuts(graph, ports)
            assertFalse(graph.transcriptionConsented())

            // Simulate existing verified build 75 Cohere + VAD + Diarization + CAM++ on disk across an app update.
            for (model in listOf(
                ModelCatalog.COHERE_NANO,
                ModelCatalog.VAD,
                ModelCatalog.DIARIZATION,
                ModelCatalog.VOICEPRINT,
            )) {
                val directory = model.directory(modelRoot)
                check(directory.mkdirs() || directory.isDirectory)
                model.artifacts.forEach { artifact ->
                    RandomAccessFile(File(directory, artifact.name), "rw").use { it.setLength(artifact.size) }
                }
                File(directory, model.markerFile).writeText(model.markerValue)
            }
            graph.models.refresh()
            graph.cohere.refresh()
            assertTrue(ports.plan().isEmpty)
            assertTrue(graph.transcriptionConsented())
            val speakers = graph.settings.speakerChoices.first()
            assertTrue(speakers.tellApart && speakers.recognise && speakers.remember && speakers.autoName)
            // D-1662: combined setup and verified CAM++ retire the legacy second recognition opt-in.
            assertTrue(io.codemyriad.zirmeto.note.GraphNotePorts(graph, context).voicesQuestionAsked.first())
            ports.recordConsent(setOf(ModelPart.COHERE, ModelPart.SPEAKERS, ModelPart.VOICES))
            assertTrue(graph.settings.voicesQuestionAsked.first())
            graph.models.removeCohereNano()
            graph.cohere.refresh()
            assertFalse(graph.transcriptionConsented())
            assertEquals(listOf(ModelPart.COHERE), ports.plan().parts)
        } finally {
            graph.close()
        }
    }

    private suspend fun checkOptOuts(graph: AppGraph, ports: GraphModelDownloadPorts) {
        graph.settings.setSpeakerChoice(ModelPart.VOICES, false)
        assertEquals(listOf(ModelPart.COHERE, ModelPart.SPEAKERS), ports.plan().parts)
        graph.settings.setSpeakerChoice(ModelPart.SPEAKERS, false)
        assertEquals(listOf(ModelPart.COHERE), ports.plan().parts)
        graph.settings.setSpeakerChoice(ModelPart.SPEAKERS, true)
        graph.settings.setSpeakerChoice(ModelPart.VOICES, true)
    }
}
