package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.core.asr.FileCohereRawCache
import io.codemyriad.zirmeto.core.asr.IncrementalState
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.checkpoint.WhistleResume
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.engine.job.CohereRecognizers
import io.codemyriad.zirmeto.engine.job.JobProvenance
import io.codemyriad.zirmeto.engine.job.Recognizer
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.sin

/**
 * Cohere Transcribe 2 Nano through the job's recognizer seam (D-1341): the same incremental windows as Parakeet, with
 * [FakeTranscribe] standing in for transcribe.cpp, so the words land on the recording clock without a native library.
 */
class CohereRecognizersTest {
    @get:Rule val folder = TemporaryFolder()

    private val chunks = mutableListOf<Long>()
    private val callbacks = Recognizer.Callbacks(
        { _, start, transcript ->
            chunks += start
            transcript
        },
        { _, _, _ -> },
        { },
    )

    private fun preview(worker: Job) = Recognizer.Callbacks(
        callbacks.onChunk,
        callbacks.onStage,
        callbacks.onProgress,
        recordingJob = worker,
    )

    private fun voiced(seconds: Int) = FloatArray(seconds * RATE) { (0.3 * sin(2 * PI * 220 * it / RATE)).toFloat() }

    private fun alwaysSpeechVad(): FrameProbabilityVad = object : FrameProbabilityVad {
        override fun probability(frame512: FloatArray): Float = 0.9f
        override fun reset() = Unit
        override fun close() = Unit
    }

    @Test fun aTruncatedInstallCannotReachTheDelayedDecoder() {
        val runtime = FakeTranscribe()
        val model = ModelCatalog.COHERE_NANO
        val home = model.directory(folder.root).apply { mkdirs() }
        val weights = File(home, ModelCatalog.COHERE_NANO_FILE)
        RandomAccessFile(weights, "rw").use { it.setLength(model.artifactBytes) }
        File(home, model.markerFile).writeText(model.markerValue)
        val sizes = ModelCheck { error("The installer already verified these weights") }
        val factory = CohereRecognizers(
            model = {
                sizes.require(model, folder.root)
                weights.absolutePath
            },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        factory.open(null, callbacks).use { recognizer ->
            val audio = voiced(3)
            recognizer.accept(audio, audio.size)
            weights.writeText("truncated")
            val failure = assertThrows(UserFacingException::class.java) { recognizer.finish(3_000) }
            assertEquals(Failure.VERIFY, failure.failure)
            assertNull(runtime.opened)
        }
    }

    @Test fun aLongRecordingIsDecodedSpanBySpanOnTheRecordingClock() {
        val runtime = FakeTranscribe()
        val model = folder.newFile("cohere.gguf").absolutePath
        val factory = CohereRecognizers(
            style = TranscriptStyle.VERBATIM,
            model = { model },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val transcript = factory.open(null, callbacks).use { recognizer ->
            assertNull(runtime.opened) // The model loads at finalization.
            val audio = voiced(40)
            var offset = 0
            while (offset < audio.size) {
                val count = minOf(4_000, audio.size - offset)
                recognizer.accept(audio.copyOfRange(offset, offset + count), count)
                offset += count
            }
            assertTrue(CohereFinalProfile.DEFAULT.id in recognizer.segmentation)
            recognizer.finish(40_000).also { assertEquals(Transcript.UNDETERMINED, recognizer.language) }
        }
        assertTrue(runtime.verbatimRuns.all { it })
        assertEquals(model, runtime.opened!!.first)
        assertTrue(runtime.opened!!.second in 1..4)
        assertEquals(1, runtime.closes)
        assertTrue("multiple SpeechGate spans: $chunks", chunks.size >= 2)
        val starts = transcript.words.map { it.startMs }
        assertTrue(transcript.words.isNotEmpty())
        assertEquals(starts.sorted(), starts)
        assertTrue("words reach past the first 15 s span: ${starts.last()}", starts.last() > 15_000)
        assertTrue(starts.last() < 40_000)
        assertEquals(Transcript.UNDETERMINED, transcript.language)
    }

    @Test fun batchKeepsEverySampleAcrossTheSingleReadBoundary() {
        val model = folder.newFile("batch.gguf").absolutePath
        for (size in listOf(8 * RATE - 1, 8 * RATE, 8 * RATE + 1)) {
            val runtime = FakeTranscribe()
            val factory = CohereRecognizers(
                model = { model },
                detector = { "fake-vad" },
                runtime = runtime,
                expectedModelSha256 = null,
                openVad = { alwaysSpeechVad() },
            )
            val audio = FloatArray(size) { (it % 397) / 512f }
            factory.open(null, callbacks).use { recognizer ->
                recognizer.accept(audio, size)
                recognizer.finish(size * 1_000L / RATE)
            }
            assertTrue("PCM differs for $size samples", audio.contentEquals(runtime.runs.single()))
        }
    }

    @Test fun stoppingDuringSpeakerLabellingLeavesThePreviousCheckpointIntact() {
        for (ahead in listOf(false, true)) {
            var stopped = false
            val factory = CohereRecognizers(
                model = { folder.newFile().absolutePath },
                detector = { "fake-vad" },
                runtime = FakeTranscribe(),
                expectedModelSha256 = null,
                accelerated = if (ahead) ({ true }) else null,
                openVad = { alwaysSpeechVad() },
            )
            val pause = IllegalStateException("stop")
            val sink = Recognizer.Callbacks(
                onChunk = { _, _, transcript ->
                    stopped = true
                    transcript
                },
                onStage = { _, _, _ -> },
                checkReplayActive = { if (stopped) throw pause },
                onProgress = { error("Unfinished speaker window published") },
                onCheckpoint = { error("Unfinished speaker window saved") },
            )
            factory.open(null, sink).use { rec ->
                val audio = voiced(23)
                rec.accept(audio, audio.size)
                assertEquals(pause, assertThrows(IllegalStateException::class.java) { rec.finish(23_000) })
                assertEquals(0L, rec.doneMs)
            }
        }
    }

    @Test fun finalEncoderOpensOnlyAfterLiveCaptureAndOnlyWhenThereIsSpeech() {
        val standard = FakeTranscribe()
        val final = FakeTranscribe()
        val model = folder.newFile("cohere.gguf").absolutePath
        val factory = CohereRecognizers(
            model = { model },
            detector = { "fake-vad" },
            runtime = standard,
            finalRuntime = { final },
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val audio = voiced(20)
        factory.open(null, preview(Job())).use { it.accept(audio, audio.size) }
        assertEquals(model, standard.opened?.first)
        assertEquals(1, standard.closes)
        assertNull(final.opened)

        factory.open(null, callbacks).use { it.finish(0L) }
        assertNull(final.opened)
        factory.open(null, callbacks).use {
            it.accept(audio, audio.size)
            it.finish(20_000)
        }
        assertEquals(model, final.opened?.first)
        assertEquals(1, final.closes)
        assertEquals(1, standard.closes)
    }

    @Test fun theFinalChoiceCountsSpeechOnceAndIgnoresTheContainerDuration() {
        val cpu = FakeTranscribe()
        val gpu = FakeTranscribe()
        val choices = mutableListOf<Long>()
        val path = folder.newFile().absolutePath
        val factory = CohereRecognizers(
            model = { path },
            detector = { "fake-vad" },
            runtime = cpu,
            finalRuntime = { samples ->
                choices.add(samples)
                gpu.takeIf { samples >= 25L * RATE }
            },
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        for (seconds in listOf(20, 32)) {
            val speech = voiced(seconds)
            factory.open(null, callbacks).use {
                it.accept(speech, speech.size)
                it.finish(1_800_000L)
            }
        }
        assertEquals(1, cpu.closes)
        assertEquals(1, gpu.closes)
        assertEquals(listOf(cpu, gpu).map { run -> run.runs.sumOf { it.size.toLong() } }, choices)
    }

    @Test fun aCpuRecordingCacheAvoidsAcceleratorStartupAndSkipsVerifiedAudio() {
        val cpu = FakeTranscribe()
        val path = folder.newFile().absolutePath
        val dir = folder.newFolder()
        val factory = CohereRecognizers(
            model = { path },
            detector = { "fake-vad" },
            runtime = cpu,
            cache = { recording -> FileCohereRawCache(dir, recording) },
            finalRuntime = { error("Accelerator must not replace the recording cache") },
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val audio = voiced(20)
        factory.open(null, preview(Job())).use { it.accept(audio, audio.size) }
        assertEquals(1, cpu.runs.size)
        val saved = cpu.runs.single().size
        factory.open(null, callbacks).use { rec ->
            rec.accept(audio, audio.size)
            assertTrue(rec.finish(20_000L).words.isNotEmpty())
        }
        assertEquals(2, cpu.runs.size)
        assertTrue("Only the tail needs the CPU after capture", cpu.runs.last().size < saved)
        assertEquals(2, cpu.closes)
    }

    @Test fun liveProgressKeepsEarlierSnapshotsStableAcrossSeveralClosedSpans() {
        val owner = Thread.currentThread()
        val snapshots = mutableListOf<List<Word>>()
        val preview = Recognizer.Callbacks(
            callbacks.onChunk,
            callbacks.onStage,
            { snapshots.add(it.words) },
            recordingJob = Job(),
        )
        val factory = CohereRecognizers(
            model = { folder.newFile().absolutePath },
            detector = { "fake-vad" },
            accelerated = { error("Live capture must not query the accelerator") },
            runtime = FakeTranscribe(onRun = { assertEquals(owner, Thread.currentThread()) }),
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val audio = voiced(46)
        factory.open(null, preview).use { it.accept(audio, audio.size) }
        assertEquals(listOf(15, 30, 45), snapshots.map { it.size })
        assertEquals(snapshots.first(), snapshots.last().take(15))
        assertTrue(snapshots.all { it is ImmutableList<*> })
    }

    @Test fun aRestartedPreviewContinuesAfterTheCheckpointedSpans() {
        val runtime = FakeTranscribe()
        val factory = CohereRecognizers(
            model = { folder.newFile().absolutePath },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val audio = voiced(46)
        val whole = factory.open(null, preview(Job())).use {
            it.accept(audio, audio.size)
            it.checkpoint()
        }
        assertEquals(3, runtime.runs.size)
        val first = factory.open(null, preview(Job())).use {
            it.accept(audio, 20 * RATE)
            it.checkpoint()
        }
        assertEquals(1, first.cohere!!.completedGroups)
        assertEquals(4, runtime.runs.size)
        val resumed = factory.open(first, preview(Job())).use {
            it.accept(audio, 20 * RATE)
            assertEquals("The checkpointed span is skipped", 4, runtime.runs.size)
            it.accept(audio.copyOfRange(20 * RATE, audio.size), audio.size - 20 * RATE)
            it.checkpoint()
        }
        assertEquals(6, runtime.runs.size)
        assertEquals(whole.cohere, resumed.cohere)
        assertEquals(whole.chunks.end, resumed.chunks.end)
        assertEquals(whole.chunks.words, resumed.chunks.words)
    }

    @Test fun truncatedSpanDoesNotBlockLaterSpans() = checkPartialSpan(CohereWords.STATUS_OUTPUT_TRUNCATED)

    @Test fun repeatingSpanDoesNotBlockLaterSpans() = checkPartialSpan(CohereWords.STATUS_OUTPUT_REPETITION)

    private fun checkPartialSpan(status: Int) {
        val runtime = FakeTranscribe(statusForPcm = { if (it.first() == 0f) status else CohereWords.STATUS_OK })
        val model = folder.newFile("live.gguf").absolutePath
        val dir = folder.newFolder("segments")
        val factory = CohereRecognizers(
            model = { model },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            cache = { recording -> FileCohereRawCache(dir, recording) },
            openVad = { alwaysSpeechVad() },
        )
        val preview = preview(Job())
        val audio = FloatArray(31 * RATE) { (it % 397) / 512f }
        factory.open(null, preview).use { it.accept(audio, audio.size) }
        assertEquals(2, runtime.runs.size)
        val span = runtime.runs.first().size
        assertTrue(audio.copyOfRange(0, span).contentEquals(runtime.runs.first()))
        assertTrue(audio.copyOfRange(span, span * 2).contentEquals(runtime.runs.last()))
        assertEquals(2, chunks.size)
        assertTrue(chunks.last() > chunks.first())
        assertEquals(1, dir.list()!!.size)

        factory.open(null, preview).use { it.accept(audio, audio.size) }
        assertEquals("Only the persistent partial span misses", 3, runtime.runs.size)
        assertTrue(runtime.runs.first().contentEquals(runtime.runs.last()))
        assertEquals(4, chunks.size)
        audio[0] = 0.9f
        factory.open(null, preview).use { it.accept(audio, audio.size) }
        assertEquals("Only the changed PCM misses", 4, runtime.runs.size)
        assertTrue(audio.copyOfRange(0, span).contentEquals(runtime.runs.last()))
        dir.listFiles()!!.forEach { file ->
            val bytes = file.readBytes()
            bytes[bytes.lastIndex] = (bytes.last() + 1).toByte()
            file.writeBytes(bytes)
        }
        factory.open(null, preview).use { it.accept(audio, audio.size) }
        assertEquals("Corrupt records miss independently", 6, runtime.runs.size)
    }

    @Test fun preemptionAbortsNativeInferenceAndDropsItsResult() {
        val worker = Job()
        val runtime = FakeTranscribe(onRun = { worker.cancel() })
        val dir = folder.newFolder("cancelled")
        val factory = CohereRecognizers(
            model = { folder.newFile().absolutePath },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            cache = { recording -> FileCohereRawCache(dir, recording) },
            openVad = { alwaysSpeechVad() },
        )
        val preview = preview(worker)
        val cancelled = assertThrows(UserFacingException::class.java) {
            factory.open(null, preview).use { it.accept(voiced(16), 16 * RATE) }
        }
        assertEquals(Failure.CANCELLED, cancelled.failure)
        assertEquals(1, runtime.aborts)
        assertEquals(1, runtime.closes)
        assertTrue(chunks.isEmpty())
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun aCacheHitOrPartialCannotReuseAnEarlierHardwareSignal() {
        val runtime = FakeTranscribe()
        val model = folder.newFile("signal.gguf").absolutePath
        val open = { CohereDecoder(model, runtime, threads = 1, expectedSha256 = null) }
        CohereDecodeSession(open, cancellationJob = null, accelerated = { true }).use { session ->
            val worker = checkNotNull(session.worker)
            val pcm = FloatArray(16_000)
            worker.executor.submit { session.decode(pcm) }.get()
            assertTrue(worker.takeReady())
            // A cached segment skips the decoder.
            assertFalse(worker.takeReady())
            runtime.runStatus = CohereWords.STATUS_OUTPUT_TRUNCATED
            worker.executor.submit { session.decode(pcm) }.get()
            assertFalse(worker.takeReady())
        }
        assertEquals(1, runtime.closes)
    }

    @Test fun cancellationDuringAnOverlappedNativeCallDropsTheResultAndClosesTheSession() {
        val worker = Job()
        val runtime = FakeTranscribe(onRun = { worker.cancel() })
        val model = folder.newFile("cancel.gguf").absolutePath
        val factory = CohereRecognizers(
            model = { model },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
            accelerated = { true },
        )
        val batch = Recognizer.Callbacks(
            callbacks.onChunk,
            callbacks.onStage,
            callbacks.onProgress,
            cancellationJob = worker,
        )
        val cancelled = assertThrows(UserFacingException::class.java) {
            factory.open(null, batch).use {
                it.accept(voiced(16), 16 * RATE)
                it.finish(16_000)
            }
        }
        assertEquals(Failure.CANCELLED, cancelled.failure)
        assertEquals(1, runtime.aborts)
        assertEquals(1, runtime.closes)
        assertTrue(chunks.isEmpty())
    }

    @Test fun whistleProgressNeverResumesThroughCohere() {
        val factory = CohereRecognizers(
            model = { "unused" },
            detector = { "unused" },
            runtime = FakeTranscribe(),
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
        )
        val chunks = IncrementalState(0, 0, FloatArray(0), emptyList())
        val whistle = RecognitionState(0, chunks, whistle = WhistleResume("pipeline", false, "0".repeat(64)))
        assertThrows(IllegalArgumentException::class.java) { factory.open(whistle, callbacks) }
    }

    @Test fun provenanceNamesTheRuntimeThePinnedModelAndTheProfile() {
        val record = JobProvenance.recognition(
            Transcript.UNDETERMINED,
            10,
            "s",
            0,
            SpeechModel.COHERE_NANO,
            CohereFinalProfile.VAD_FINAL,
        )
        assertEquals("transcribe.cpp", record.getString("backend"))
        assertEquals("CohereLabs/cohere-transcribe-2.0-nano Q4_K_M", record.getString("model"))
        assertEquals(CohereFinalProfile.VAD_FINAL.id, record.getString("x-recognitionProfile"))
        assertTrue(ModelCatalog.COHERE_NANO_REVISION in record.getString("version"))
        assertTrue(ModelCatalog.TRANSCRIBE_CPP_REVISION in record.getString("version"))
    }

    private companion object {
        const val RATE = 16_000
    }
}
