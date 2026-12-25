package io.codemyriad.zirmeto.recorder

import io.codemyriad.zirmeto.core.asr.IncrementalTranscript
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmSource
import io.codemyriad.zirmeto.core.audio.WavDecoder
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.checkpoint.CheckpointOrigin
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.checkpoint.EncoderState
import io.codemyriad.zirmeto.core.checkpoint.PrefixDecision
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.speakers.PrintWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.job.Adoption
import io.codemyriad.zirmeto.engine.job.AudioSource
import io.codemyriad.zirmeto.engine.job.CheckpointLoad
import io.codemyriad.zirmeto.engine.job.DiarizerFactory
import io.codemyriad.zirmeto.engine.job.DownloadProgress
import io.codemyriad.zirmeto.engine.job.ExtractedPrint
import io.codemyriad.zirmeto.engine.job.InstallOutcome
import io.codemyriad.zirmeto.engine.job.JobEngines
import io.codemyriad.zirmeto.engine.job.JobEnvironment
import io.codemyriad.zirmeto.engine.job.JobOutcome
import io.codemyriad.zirmeto.engine.job.JobStorage
import io.codemyriad.zirmeto.engine.job.JobVoices
import io.codemyriad.zirmeto.engine.job.ModelAccess
import io.codemyriad.zirmeto.engine.job.OpusSink
import io.codemyriad.zirmeto.engine.job.OpusSinkFactory
import io.codemyriad.zirmeto.engine.job.PrintExtractor
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.RecognizerFactory
import io.codemyriad.zirmeto.engine.job.RecordingInference
import io.codemyriad.zirmeto.engine.job.RecordingPrintCache
import io.codemyriad.zirmeto.engine.job.StreamingDiarizer
import io.codemyriad.zirmeto.engine.job.TranscriptionJob
import io.codemyriad.zirmeto.engine.job.WorkFiles
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RecorderLivePrecomputerTest {
    @get:Rule val temp = TemporaryFolder()

    private val inference: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { Thread(it, "test-live-precompute") }.asCoroutineDispatcher()

    @After fun closeInference() = inference.close()

    @Test fun streamingWavPrefixReaderMatchesWavDecoderBitForBit() {
        for (channels in listOf(1, 2)) {
            val frames = 16_000 * 3
            val wav = buildPcmWav(sampleRate = 16_000, channels = channels, frames = frames)
            val fullFile = temp.newFile("full-ch$channels.wav").apply { writeBytes(wav) }
            val expected = RandomAccessFile(fullFile, "r").use {
                WavDecoder.decodeWav(it, retainPcm = true, included = false)
            }

            val partFile = temp.newFile("part-ch$channels.wav.part")
            val staleHeader = buildWavHeader(dataBytes = 1024, sampleRate = 16_000, channels = channels)
            partFile.writeBytes(staleHeader)

            val reader = StreamingWavPrefixReader(partFile, included = false)
            val collected = ArrayList<Float>(frames)
            assertEquals(0, reader.poll { s, n -> for (i in 0 until n) collected += s[i] })

            var cursor = 44
            val chunks = listOf(513, 19_001, wav.size - 44 - 513 - 19_001)
            for (step in chunks) {
                partFile.appendBytes(wav.copyOfRange(cursor, cursor + step))
                cursor += step
                while (reader.poll { s, n -> for (i in 0 until n) collected += s[i] } > 0) {
                    // Drain all full 4096-sample resampler blocks emitted for this chunk.
                }
            }
            reader.finish { s, n -> for (i in 0 until n) collected += s[i] }
            reader.close()

            assertEquals("channels=$channels sample count", expected.samples.size, collected.size)
            assertArrayEquals(expected.samples, collected.toFloatArray(), 0f)
        }
    }

    @Test fun livePrecomputerCheckpointResumesCleanlyInTranscriptionJob() = runBlocking {
        val totalSeconds = 40
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * totalSeconds)
        val prefixBytes = 44 + 16_000 * 30 * 2
        val partFile = temp.newFile("REC_0001.wav.part").apply {
            writeBytes(buildWavHeader(dataBytes = prefixBytes - 44, sampleRate = 16_000, channels = 1))
            appendBytes(wav.copyOfRange(44, prefixBytes))
        }

        val noteDir = temp.newFolder("note-live")
        val finalAudio = File(noteDir, "source.wav")
        val storage = TestJobStorage(noteDir, finalAudio, SpeechModel.PARAKEET)
        val voices = TestJobVoices()
        val models = TestModelAccess()
        val decodedWindows = CopyOnWriteArrayList<Long>()
        val audioStarts = CopyOnWriteArrayList<Long>()
        val engines = buildTestEngines(decodedWindows, audioStarts)
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)
        val firstCheckpoint = CompletableDeferred<Long>()
        val liveWords = CopyOnWriteArrayList<Pair<Long, List<String>>>()
        val precomputer = RecorderLivePrecomputer(
            RecorderLivePrecomputer.Parts(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                partFile = partFile,
                stagingDir = temp.newFolder("staging-live"),
                speechModel = SpeechModel.PARAKEET,
                models = models,
                engines = engines,
                env = env,
                storage = storage,
                voices = voices,
                speakerPrefix = { "diar_live_" },
                onCheckpointed = { doneMs -> if (doneMs > 0L) firstCheckpoint.complete(doneMs) },
                onWords = { doneMs, words, _ -> liveWords += doneMs to words.map { it.text } },
            ),
        )
        precomputer.onBytesAvailable(partFile.length())
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { firstCheckpoint.await() })
        // The live transcript screen (D-1275) gets the provisional words as each window is transcribed.
        val (wordsDoneMs, texts) = liveWords.first { it.first >= 28_000L }
        assertEquals(28_000L, wordsDoneMs)
        assertEquals((0 until 28).map { "w$it" }, texts.take(28))

        finalAudio.writeBytes(wav)
        precomputer.finishAndInstall("note-live")

        val state = (storage.loadCheckpoint("note-live") as CheckpointLoad.Valid).state
        assertEquals(CheckpointOrigin.PRECOMPUTE, state.origin)
        assertNull(state.committedPrefix)
        assertEquals(CheckpointState.signature(finalAudio), state.signature)
        assertEquals(28_000L, state.doneMs)

        val job = TranscriptionJob("note-live", storage, voices, models, engines, env, SpeechModel.PARAKEET)
        assertEquals(JobOutcome.Done, job.run())
        assertEquals(listOf(0L, 26_000L), decodedWindows.toList())
        assertEquals(listOf(state.positionSamples), audioStarts.toList())
        assertNotNull(storage.markedDocument)
        assertEquals(
            (0 until totalSeconds).map { "w$it" },
            storage.markedDocument!!.selected(null)!!.transcript!!.words.map { it.text },
        )
    }

    @Test fun concurrentJobOwnershipSkipsSnapshotInstallUnderNoteLock() = runBlocking {
        val totalSeconds = 40
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * totalSeconds)
        val prefixBytes = 44 + 16_000 * 30 * 2
        val partFile = temp.newFile("REC_0002.wav.part").apply {
            writeBytes(buildWavHeader(dataBytes = prefixBytes - 44, sampleRate = 16_000, channels = 1))
            appendBytes(wav.copyOfRange(44, prefixBytes))
        }

        val noteDir = temp.newFolder("note-locked")
        val finalAudio = File(noteDir, "source.wav")
        val storage = TestJobStorage(noteDir, finalAudio, SpeechModel.PARAKEET)
        val voices = TestJobVoices()
        val models = TestModelAccess()
        val decodedWindows = CopyOnWriteArrayList<Long>()
        val audioStarts = CopyOnWriteArrayList<Long>()
        val engines = buildTestEngines(decodedWindows, audioStarts)
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)
        val firstCheckpoint = CompletableDeferred<Long>()
        val stagingDir = temp.newFolder("staging-locked")
        var lockSeenByGuard = false
        val precomputer = RecorderLivePrecomputer(
            RecorderLivePrecomputer.Parts(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                partFile = partFile,
                stagingDir = stagingDir,
                speechModel = SpeechModel.PARAKEET,
                models = models,
                engines = engines,
                env = env,
                storage = storage,
                voices = voices,
                speakerPrefix = { "diar_live_" },
                canInstallBlocking = {
                    lockSeenByGuard = storage.insideLock
                    false
                },
                onCheckpointed = { doneMs -> if (doneMs > 0L) firstCheckpoint.complete(doneMs) },
            ),
        )
        precomputer.onBytesAvailable(partFile.length())
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { firstCheckpoint.await() })

        precomputer.awaitStopped()
        finalAudio.writeBytes(wav)
        precomputer.finishAndInstall("note-locked")

        assertTrue(lockSeenByGuard)
        assertEquals(CheckpointLoad.Missing, storage.loadCheckpoint("note-locked"))
        assertFalse(stagingDir.exists())
    }

    private class PrecomputeRig(
        private val partFile: File,
        private val stagingDir: File,
        private val storage: TestJobStorage,
        private val engines: JobEngines,
        private val env: JobEnvironment,
        private val deleteStaging: (File) -> Unit = { it.deleteRecursively() },
    ) {
        fun start(
            level: () -> RecordingInference = { RecordingInference.DIARIZATION },
            voices: JobVoices = TestJobVoices(),
            onWords: (Long, List<Word>, Map<String, String>) -> Unit = { _, _, _ -> },
            onCheckpointed: (Long) -> Unit,
        ): RecorderLivePrecomputer = RecorderLivePrecomputer(
            RecorderLivePrecomputer.Parts(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                partFile = partFile,
                stagingDir = stagingDir,
                speechModel = SpeechModel.PARAKEET,
                models = TestModelAccess(),
                engines = engines,
                env = env,
                storage = storage,
                voices = voices,
                inference = level,
                onWords = onWords,
                speakerPrefix = { "diar_live_" },
                onCheckpointed = onCheckpointed,
                deleteStaging = deleteStaging,
            ),
        ).also { it.onBytesAvailable(partFile.length()) }
    }

    @Test fun shedBluetoothSessionInstallsOnlyItsCompletePrefixAndMatchesColdNaming() = runBlocking {
        val audio = temp.newFile("source.wav").apply { writeBytes(buildPcmWav(16_000, 1, 65 * 16_000)) }
        val part = audio.copyTo(File(temp.root, "source.wav.part"))
        val staging = temp.newFolder("staging")
        val storage = TestJobStorage(temp.newFolder("note"), audio, SpeechModel.PARAKEET)
        val people = listOf("Alice", "Bob").mapIndexed { index, name ->
            val embedding = FloatArray(8).apply { this[index + 1] = 1f }
            Voice("v$index", name, ModelCatalog.voiceprintModel.sha256, embedding, 1, 30.0, 0, 0)
        }
        val voices = TestJobVoices(people)
        val extracted = mutableListOf<String>()
        val audioStarts = mutableListOf<Long>()
        val engines = buildTestEngines(mutableListOf(), audioStarts, RecordingPrintCache(TestPrints(extracted)))
        val env = JobEnvironment({ "Speaker $it" }, inference = inference, speakerPrefix = { "diar_live_" })
        val level = AtomicReference(RecordingInference.NAMING)
        val labelsAt = mutableMapOf<Long, Map<String, String>>()
        val shedWindow = CompletableDeferred<Unit>()
        val checkpoints = mutableListOf<Long>()
        val pre = PrecomputeRig(part, staging, storage, engines, env).start(level::get, voices, { done, _, labels ->
            labelsAt[done] = labels
            if (done == 54_000L) shedWindow.complete(Unit)
        }) { done ->
            checkpoints += done
            level.set(RecordingInference.ASR)
        }
        withTimeout(TIMEOUT_MS) { shedWindow.await() }
        pre.awaitStopped()
        val names = mapOf("diar_live_1" to "Alice", "diar_live_2" to "Bob")
        assertEquals(names, labelsAt[28_000L])
        assertEquals(emptyMap<String, String>(), labelsAt[54_000L])
        assertEquals(listOf(28_000L), checkpoints)
        assertEquals(names.keys, extracted.toSet())

        val stagedBytes = File(staging, RecorderLivePrecomputeStore.WORK_AUDIO_PART).length()
        pre.finishAndInstall("note")
        val state = (storage.loadCheckpoint("note") as CheckpointLoad.Valid).state
        assertEquals(28_000L, state.doneMs)
        val length = requireNotNull(state.encoder).length
        assertTrue(stagedBytes > length)
        assertEquals(length, storage.workFiles("note").encodedAudio.length())

        extracted.clear()
        val models = TestModelAccess()
        val resumedJob = TranscriptionJob("note", storage, voices, models, engines, env, SpeechModel.PARAKEET)
        assertEquals(JobOutcome.Done, resumedJob.run())
        // Alice only speaks in the first ten seconds. Bob's clips grow during the replay.
        assertEquals(setOf("diar_live_2"), extracted.toSet())
        assertEquals(listOf(state.positionSamples), audioStarts)
        val cold = TestJobStorage(temp.newFolder("cold"), audio, SpeechModel.PARAKEET)
        val coldVoices = TestJobVoices(people)
        val coldEngines = buildTestEngines(mutableListOf(), mutableListOf())
        val job = TranscriptionJob("cold", cold, coldVoices, models, coldEngines, env, SpeechModel.PARAKEET)
        assertEquals(JobOutcome.Done, job.run())
        val expected = requireNotNull(cold.markedDocument)
        val actual = requireNotNull(storage.markedDocument)
        assertEquals(expected.selected(null)!!.transcript!!.words, actual.selected(null)!!.transcript!!.words)
        assertEquals(names, names.keys.associateWith(expected::speakerLabel))
        assertEquals(names, names.keys.associateWith(actual::speakerLabel))
        assertEquals(names.keys, voices.pending.keys)
        assertEquals(coldVoices.pending.mapValues { it.value.match }, voices.pending.mapValues { it.value.match })
    }

    @Test fun bluetoothReopenedUnderPressureYieldsAndResumesSpeakerCheckpointsOnRecovery() = runBlocking {
        val wav = buildPcmWav(16_000, 1, 90 * 16_000)
        val prefix = 44 + 30 * 16_000 * 2
        val part = temp.newFile("recovery.wav.part").apply { writeBytes(wav.copyOf(prefix)) }
        val storage = TestJobStorage(temp.newFolder("note"), part, SpeechModel.PARAKEET)
        val windows = mutableListOf<Long>()
        val engines = buildTestEngines(windows, mutableListOf())
        val env = JobEnvironment({ "Speaker $it" }, inference = inference)
        val rig = PrecomputeRig(part, temp.newFolder("staging"), storage, engines, env)
        val first = CompletableDeferred<Long>()
        val initial = rig.start { first.complete(it) }
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { first.await() })
        initial.awaitStopped()
        part.appendBytes(wav.copyOfRange(prefix, wav.size))

        val level = AtomicReference(RecordingInference.ASR)
        val snapshots = mutableListOf<Long>()
        val shed = rig.start(level::get, onWords = { done, _, _ ->
            if (done == 54_000L) level.set(RecordingInference.NAMING)
        }) { snapshots += it }
        val stopped = CompletableDeferred<Unit>()
        shed.invokeOnStopped { stopped.complete(Unit) }
        withTimeout(TIMEOUT_MS) { stopped.await() }
        assertTrue(snapshots.isEmpty())
        assertEquals(RecordingInference.NAMING, level.get())
        windows.clear()
        val caughtUp = CompletableDeferred<Unit>()
        val resumed = rig.start(level::get) {
            snapshots += it
            if (it == 80_000L) caughtUp.complete(Unit)
        }
        withTimeout(TIMEOUT_MS) { caughtUp.await() }
        resumed.awaitStopped()
        assertEquals(listOf(54_000L, 80_000L), snapshots)
        assertEquals(listOf(26_000L, 52_000L), windows)
    }

    @Test fun livePrecomputerResumesAcrossDisconnectAndMatchesSinglePass() = runBlocking {
        val totalSeconds = 65
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * totalSeconds)
        val prefixBytes = 44 + 16_000 * 30 * 2
        val partFile = temp.newFile("REC_0010.wav.part").apply {
            writeBytes(buildWavHeader(dataBytes = 1024, sampleRate = 16_000, channels = 1))
            appendBytes(wav.copyOfRange(44, prefixBytes))
        }
        val stagingDir = temp.newFolder("staging-resume")
        val noteDir = temp.newFolder("note-resume")
        val finalAudio = File(noteDir, "source.wav")
        val storage = TestJobStorage(noteDir, finalAudio, SpeechModel.PARAKEET)
        val decodedWindows = CopyOnWriteArrayList<Long>()
        val engines = buildTestEngines(decodedWindows, CopyOnWriteArrayList())
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)

        val ckpt1 = CompletableDeferred<Long>()
        val rig = PrecomputeRig(partFile, stagingDir, storage, engines, env)
        val pre1 = rig.start { if (it > 0L) ckpt1.complete(it) }
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { ckpt1.await() })
        pre1.awaitStopped()
        pre1.close()
        assertTrue(stagingDir.isDirectory && File(stagingDir, "checkpoint.json").isFile)

        partFile.appendBytes(wav.copyOfRange(prefixBytes, wav.size))
        val ckpt2 = CompletableDeferred<Long>()
        val pre2 = rig.start { if (it >= 54_000L) ckpt2.complete(it) }
        assertEquals(54_000L, withTimeout(TIMEOUT_MS) { ckpt2.await() })
        assertEquals(listOf(0L, 26_000L), decodedWindows.toList())

        finalAudio.writeBytes(wav)
        RandomAccessFile(partFile, "rw").use { raf ->
            raf.seek(0L)
            raf.write(wav.copyOf(44))
        }
        pre2.finishAndInstall("note-resume")
        assertFalse(stagingDir.exists())
        assertEquals(54_000L, (storage.loadCheckpoint("note-resume") as CheckpointLoad.Valid).state.doneMs)

        val job = TranscriptionJob(
            "note-resume",
            storage,
            TestJobVoices(),
            TestModelAccess(),
            engines,
            env,
            SpeechModel.PARAKEET,
        )
        assertEquals(JobOutcome.Done, job.run())
        assertEquals(listOf(0L, 26_000L, 52_000L), decodedWindows.toList())
        assertEquals(
            (0 until totalSeconds).map { "w$it" },
            storage.markedDocument!!.selected(null)!!.transcript!!.words.map { it.text },
        )
    }

    @Test fun standaloneInstallInstallsDurableCheckpointAfterPostStopReconnect() = runBlocking {
        val totalSeconds = 40
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * totalSeconds)
        val prefixBytes = 44 + 16_000 * 30 * 2
        val partFile = temp.newFile("REC_0011.wav.part").apply {
            writeBytes(buildWavHeader(dataBytes = 1024, sampleRate = 16_000, channels = 1))
            appendBytes(wav.copyOfRange(44, prefixBytes))
        }
        val stagingDir = temp.newFolder("staging-poststop")
        val noteDir = temp.newFolder("note-poststop")
        val finalAudio = File(noteDir, "source.wav")
        val storage = TestJobStorage(noteDir, finalAudio, SpeechModel.PARAKEET)
        val decodedWindows = CopyOnWriteArrayList<Long>()
        val engines = buildTestEngines(decodedWindows, CopyOnWriteArrayList())
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)

        val ckpt = CompletableDeferred<Long>()
        val pre = PrecomputeRig(partFile, stagingDir, storage, engines, env)
            .start { if (it > 0L) ckpt.complete(it) }
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { ckpt.await() })
        pre.awaitStopped()
        pre.close()

        partFile.writeBytes(wav)
        finalAudio.writeBytes(wav)
        val checkpointFile = File(stagingDir, "checkpoint.json")
        val checkpoint = JSONObject(checkpointFile.readText())
        File(stagingDir, "live-source.json").writeText(checkNotNull(checkpoint.remove("liveSource")).toString())
        checkpointFile.writeText(checkpoint.toString())
        RecorderLivePrecomputeStore.installIntoNote(
            noteId = "note-poststop",
            partFile = partFile,
            stagingDir = stagingDir,
            speechModel = SpeechModel.PARAKEET,
            models = TestModelAccess(),
            storage = storage,
            voices = TestJobVoices(),
            env = env,
            canInstallBlocking = { true },
        )
        assertFalse(stagingDir.exists())
        assertEquals(28_000L, (storage.loadCheckpoint("note-poststop") as CheckpointLoad.Valid).state.doneMs)

        val job = TranscriptionJob(
            "note-poststop",
            storage,
            TestJobVoices(),
            TestModelAccess(),
            engines,
            env,
            SpeechModel.PARAKEET,
        )
        assertEquals(JobOutcome.Done, job.run())
        assertEquals(listOf(0L, 26_000L), decodedWindows.toList())
        assertEquals(
            (0 until totalSeconds).map { "w$it" },
            storage.markedDocument!!.selected(null)!!.transcript!!.words.map { it.text },
        )
    }

    @Test fun discardDeletesStagingOnlyAfterTheWorkerStopsSaving() = runBlocking {
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * 30)
        val partFile = temp.newFile("REC_0013.wav.part").apply { writeBytes(wav) }
        val stagingDir = temp.newFolder("staging-discard")
        val noteDir = temp.newFolder("note-discard")
        val storage = TestJobStorage(noteDir, File(noteDir, "source.wav"), SpeechModel.PARAKEET)
        val engines = buildTestEngines(CopyOnWriteArrayList(), CopyOnWriteArrayList())
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)
        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pre = PrecomputeRig(partFile, stagingDir, storage, engines, env).start {
            if (it > 0L) {
                saving.countDown()
                awaitIgnoringInterrupts(release)
            }
        }
        assertTrue(saving.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        val stopped = CompletableDeferred<Unit>()
        pre.discard()
        pre.invokeOnStopped { stopped.complete(Unit) }
        // The cancelled worker is still inside its checkpoint save: the staging directory must outlive it.
        assertTrue(File(stagingDir, "checkpoint.json").isFile)
        release.countDown()
        withTimeout(TIMEOUT_MS) { stopped.await() }
        assertFalse(stagingDir.exists())
    }

    @Test fun reopeningWaitsForAnInFlightDiscardDeletion() = runBlocking {
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * 30)
        val partFile = temp.newFile("REC_0014.wav.part").apply { writeBytes(wav) }
        val stagingDir = temp.newFolder("staging-reopen")
        val noteDir = temp.newFolder("note-reopen")
        val storage = TestJobStorage(noteDir, File(noteDir, "source.wav"), SpeechModel.PARAKEET)
        val engines = buildTestEngines(CopyOnWriteArrayList(), CopyOnWriteArrayList())
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)
        val events = CopyOnWriteArrayList<String>()
        val deleting = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val pre = PrecomputeRig(partFile, stagingDir, storage, engines, env, deleteStaging = { dir ->
            events += "delete-start"
            deleting.countDown()
            awaitIgnoringInterrupts(releaseDelete)
            dir.deleteRecursively()
            events += "delete-end"
        }).discardAtCheckpoint()
        val handled = CompletableDeferred<Unit>()
        val reopen: Job
        try {
            // The worker has finished (its job already counts as completed) and the deletion is now blocked mid-way.
            assertTrue(deleting.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            // Undispatched: with a bare job join the reopen would pass straight through before this launch returns.
            reopen = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                pre.awaitStopped()
                events += "reopen"
            }
            pre.invokeOnStopped {
                events += "stopped-handler"
                handled.complete(Unit)
            }
            assertEquals(listOf("delete-start"), events.toList())
        } finally {
            releaseDelete.countDown()
        }
        withTimeout(TIMEOUT_MS) { reopen.join() }
        withTimeout(TIMEOUT_MS) { handled.await() }
        assertEquals("delete-end", events[1])
        assertTrue(events.containsAll(listOf("reopen", "stopped-handler")))
        assertEquals(4, events.size)
        assertFalse(stagingDir.exists())

        // A discard arriving after the worker stopped still deletes before a later reopen proceeds.
        val second = CountDownLatch(1)
        val secondCheckpoint = CompletableDeferred<Long>()
        val pre2 = PrecomputeRig(partFile, stagingDir, storage, engines, env)
            .start { if (it > 0L) secondCheckpoint.complete(it) }
        withTimeout(TIMEOUT_MS) { secondCheckpoint.await() }
        withTimeout(TIMEOUT_MS) { pre2.awaitStopped() }
        assertTrue(stagingDir.isDirectory)
        pre2.discard()
        pre2.invokeOnStopped { second.countDown() }
        withTimeout(TIMEOUT_MS) { pre2.awaitStopped() }
        assertTrue(second.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertFalse(stagingDir.exists())
    }

    private suspend fun PrecomputeRig.discardAtCheckpoint(): RecorderLivePrecomputer {
        val checkpointed = CompletableDeferred<Long>()
        val releaseCheckpoint = CountDownLatch(1)
        val pre = start {
            if (it > 0L) {
                checkpointed.complete(it)
                awaitIgnoringInterrupts(releaseCheckpoint)
            }
        }
        try {
            withTimeout(TIMEOUT_MS) { checkpointed.await() }
            // Keep the worker in its save until discard has registered the request. Otherwise a fast
            // worker can finish during close(), making this thread run the deletion it must release.
            pre.discard()
            return pre
        } finally {
            releaseCheckpoint.countDown()
        }
    }

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        var interrupted = false
        var released: Boolean
        while (true) {
            try {
                released = latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        assertTrue("Timed out waiting for the test to release the worker", released)
    }

    @Test fun mutatedPcmDiscardsStaleStagedPrecomputeCleanly() = runBlocking {
        val wav = buildPcmWav(sampleRate = 16_000, channels = 1, frames = 16_000 * 30)
        val partFile = temp.newFile("REC_0012.wav.part").apply { writeBytes(wav) }
        val stagingDir = temp.newFolder("staging-corrupt")
        val noteDir = temp.newFolder("note-corrupt")
        val finalAudio = File(noteDir, "source.wav")
        val storage = TestJobStorage(noteDir, finalAudio, SpeechModel.PARAKEET)
        val models = TestModelAccess()
        val decodedWindows = CopyOnWriteArrayList<Long>()
        val engines = buildTestEngines(decodedWindows, CopyOnWriteArrayList())
        val env = JobEnvironment(placeholderLabel = { "Speaker $it" }, inference = inference, io = Dispatchers.IO)

        val ckpt = CompletableDeferred<Long>()
        val pre = RecorderLivePrecomputer(
            RecorderLivePrecomputer.Parts(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                partFile = partFile,
                stagingDir = stagingDir,
                speechModel = SpeechModel.PARAKEET,
                models = models,
                engines = engines,
                env = env,
                storage = storage,
                voices = TestJobVoices(),
                onCheckpointed = { doneMs -> if (doneMs > 0L) ckpt.complete(doneMs) },
            ),
        )
        pre.onBytesAvailable(partFile.length())
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { ckpt.await() })
        pre.awaitStopped()
        pre.close()

        val bytes = partFile.readBytes()
        bytes[100] = (bytes[100].toInt() xor 0x5A).toByte()
        partFile.writeBytes(bytes)
        // Opening the replacement must recover in the same worker, even when verification removes the old directory.
        val replacementCheckpoint = CompletableDeferred<Long>()
        val replacement = PrecomputeRig(partFile, stagingDir, storage, engines, env)
            .start { replacementCheckpoint.complete(it) }
        assertEquals(28_000L, withTimeout(TIMEOUT_MS) { replacementCheckpoint.await() })
        replacement.awaitStopped()
        assertEquals(listOf(0L, 0L), decodedWindows.toList())

        // The source can also change between the worker stopping and import. A cached snapshot must be revalidated.
        partFile.writeBytes(wav)
        finalAudio.writeBytes(wav)
        replacement.finishAndInstall("note-corrupt")
        assertEquals(CheckpointLoad.Missing, storage.loadCheckpoint("note-corrupt"))
        assertFalse(stagingDir.exists())
    }

    private fun buildTestEngines(
        decodedWindows: MutableList<Long>,
        audioStarts: MutableList<Long>,
        prints: PrintExtractor = TestPrints(),
    ): JobEngines = JobEngines(
        recognizers = RecognizerFactory { restored, cb -> TestRecognizer(restored, cb, decodedWindows) },
        diarizers = DiarizerFactory { restored -> TestDiarizer(restored) },
        prints = prints,
        audio = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                audioStarts += startSample
                return RandomAccessFile(file, "r").use { raf ->
                    var total = startSample
                    WavDecoder.decodeWav(
                        raf,
                        onSamples = { s, n ->
                            total += n
                            onSamples(s, n)
                        },
                        retainPcm = false,
                        startSample = startSample,
                        included = false,
                        onProgress = onProgress,
                    )
                    total * 1000L / Limits.ASR_RATE
                }
            }
        },
        encoders = OpusSinkFactory { file, restored -> TestOpusSink(file, restored) },
    )

    private fun buildPcmWav(sampleRate: Int, channels: Int, frames: Int): ByteArray {
        val dataBytes = frames * channels * 2
        val header = buildWavHeader(dataBytes, sampleRate, channels)
        val out = ByteArray(44 + dataBytes)
        header.copyInto(out)
        val buf = ByteBuffer.wrap(out, 44, dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            repeat(channels) { ch ->
                val sample = (((f * (17 + ch * 13)) % 12000) - 6000).toShort()
                buf.putShort(sample)
            }
        }
        return out
    }

    private fun buildWavHeader(dataBytes: Int, sampleRate: Int, channels: Int): ByteArray {
        val out = ByteArray(44)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        "RIFF".toByteArray(Charsets.US_ASCII).forEach(buf::put)
        buf.putInt(36 + dataBytes)
        "WAVE".toByteArray(Charsets.US_ASCII).forEach(buf::put)
        "fmt ".toByteArray(Charsets.US_ASCII).forEach(buf::put)
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * channels * 2)
        buf.putShort((channels * 2).toShort())
        buf.putShort(16)
        "data".toByteArray(Charsets.US_ASCII).forEach(buf::put)
        buf.putInt(dataBytes)
        return out
    }

    private class TestRecognizer(
        restored: RecognitionState?,
        private val callbacks: Recognizer.Callbacks,
        private val decodedWindows: MutableList<Long>,
    ) : Recognizer {
        override var totalMs = 0L
        override var inferenceMs = restored?.inferenceMs ?: 0L
            private set
        override val segmentation = "Fake segmentation"
        override val language = Transcript.UNDETERMINED

        private val chunks = IncrementalTranscript(restored?.chunks) { audio, startMs ->
            decodedWindows += startMs
            inferenceMs += 100L
            val endMs = startMs + audio.durationMs
            val words = (startMs / 1000..endMs / 1000).mapNotNull { sec ->
                val s = sec * 1000 + 100
                val e = sec * 1000 + 800
                if (s >= startMs && e <= endMs) Word("", s - startMs, e - startMs, "w$sec") else null
            }
            callbacks.onChunk(audio, startMs, Transcript(words))
        }

        override val positionSamples: Long get() = chunks.positionSamples
        override val doneMs: Long get() = chunks.doneMs

        override fun accept(samples: FloatArray, count: Int) = chunks.accept(samples, count) { done, words ->
            callbacks.onProgress(Parakeet.Progress(done, maxOf(totalMs, done), 0, words))
        }

        override fun finish(durationMs: Long): Transcript = chunks.finish().also {
            callbacks.onProgress(Parakeet.Progress(durationMs, durationMs, 0, it.words))
        }

        override fun checkpoint() = RecognitionState(inferenceMs, chunks.checkpoint())

        override fun close() = Unit
    }

    private class TestDiarizer(restored: DiarizerState?) : StreamingDiarizer {
        private val found = restored?.turns.orEmpty().toMutableList()
        override val turns: List<SpeakerTurn> get() = found.toList()
        override var elapsedMs = restored?.elapsedMs ?: 0L
            private set

        override fun process(audio: PcmAudio, startMs: Long, overlapping: Boolean): List<SpeakerTurn> {
            val endMs = startMs + audio.durationMs
            return (startMs / 10_000L..(endMs - 1) / 10_000L).map { k ->
                val s = maxOf(k * 10_000L, startMs)
                val e = minOf((k + 1) * 10_000L, endMs)
                val spk = if (k == 0L) 0 else 1
                found += SpeakerTurn(s, e, spk)
                SpeakerTurn(s - startMs, e - startMs, spk)
            }
        }

        override fun processTrack(audio: PcmAudio, startSample: Long, keep: Int) = error("Live audio has no look-ahead")

        override fun checkpoint() = DiarizerState(floatArrayOf(1f, 2f, 3f), elapsedMs, turns)

        override fun close() = Unit
    }

    private class TestPrints(private val extracted: MutableList<String> = mutableListOf()) : PrintExtractor {
        override fun compute(
            audio: PcmSource,
            windows: Map<String, List<PrintWindow>>,
            active: () -> Unit,
        ): Map<String, ExtractedPrint> = windows.mapValues { (id, spans) ->
            active()
            extracted += id
            val sec = spans.sumOf { it.endSample - it.startSample }.toDouble() / Limits.ASR_RATE
            val vec = FloatArray(8).also { it[(id.last().digitToIntOrNull() ?: 0) % 8] = 1f }
            vec to sec
        }
    }

    private class TestOpusSink(
        private val file: File,
        restored: EncoderState?,
    ) : OpusSink {
        private var sampleCount = restored?.samples ?: 0L
        private var syncs = restored?.sequence ?: 0

        init {
            if (restored == null) {
                file.writeBytes(ByteArray(0))
            } else {
                RandomAccessFile(file, "rw").use { it.setLength(restored.length) }
            }
        }

        override fun accept(samples: FloatArray, count: Int) {
            file.appendBytes(byteArrayOf(1, 2, 3, 4))
            sampleCount += count
        }

        override fun checkpoint(): EncoderState {
            syncs++
            return EncoderState(
                history = null,
                frame = FloatArray(CheckpointState.FRAME_FLOATS),
                samples = sampleCount,
                pending = 0,
                length = file.length(),
                serial = 7,
                sequence = syncs,
                granule = 0,
                packet = null,
            )
        }

        override fun finish() {
            FIXTURE_OPUS.copyTo(file, overwrite = true)
        }

        override fun close() = Unit
    }

    private class TestJobStorage(
        noteDir: File,
        private val audio: File,
        private val speechModel: SpeechModel,
    ) : JobStorage {
        private val work = File(noteDir, "work")
        private val marker = File(work, "sealed")
        private val namesRef = AtomicReference(CheckpointNames(emptyMap(), emptyMap()))
        private var checkpointJson: String? = null
        private var lockDepth = 0
        val insideLock: Boolean get() = lockDepth > 0
        var markedDocument: ZirmetoDocument? = null

        override suspend fun loadCheckpoint(noteId: String): CheckpointLoad {
            val raw = checkpointJson ?: return CheckpointLoad.Missing
            val json = JSONObject(raw)
            val expected = CheckpointState.Expected(
                source = audio.name,
                signature = CheckpointState.signature(audio),
                modelRevision = speechModel.identity,
                speakersSha256 = ModelCatalog.diarizationModel.sha256,
                clipsBytes = File(work, "clips.pcm").length(),
                audioBytes = File(work, "audio.opus.part").length(),
                wordLogBytes = 0L,
            )
            val result = CheckpointState.validateWithResult(json, expected)
            return when (result.decision) {
                PrefixDecision.RESUME -> CheckpointLoad.Valid(CheckpointState.decode(json))
                PrefixDecision.DISCARD_AND_FULL_DECODE -> {
                    discardWorkBlocking(noteId)
                    CheckpointLoad.Missing
                }
                PrefixDecision.REJECT_BATCH_CHECKPOINT ->
                    CheckpointLoad.Mismatch(result.reason?.token ?: "mismatch")
            }
        }

        override fun saveCheckpoint(noteId: String, state: CheckpointState) {
            checkpointJson = CheckpointState.encode(state).toString()
        }

        override fun names(noteId: String) = namesRef

        override fun mutateNames(noteId: String, reducer: (CheckpointNames) -> CheckpointNames): CheckpointNames =
            namesRef.updateAndGet(reducer)

        override fun openNames(noteId: String) = Unit

        override fun closeNames(noteId: String): CheckpointNames = namesRef.get()

        override suspend fun audioFile(noteId: String) = audio

        override suspend fun knownDurationMs(noteId: String): Long? = null

        override fun workFiles(noteId: String): WorkFiles {
            work.mkdirs()
            return WorkFiles(File(work, "audio.opus.part"), File(work, "clips.pcm"))
        }

        override fun sealTarget(noteId: String) = File(work, "sealed.opus")

        override fun <T> withNoteLockBlocking(noteId: String, block: () -> T): T {
            lockDepth++
            return try {
                block()
            } finally {
                lockDepth--
            }
        }

        override fun existingDocumentBlocking(noteId: String): ZirmetoDocument? = null

        override fun recordedAtUtcBlocking(noteId: String): Instant? = null

        override fun titleBlocking(noteId: String) = "Live sync"

        override fun markSealedBlocking(noteId: String, document: ZirmetoDocument) {
            markedDocument = document
            marker.writeText("ok")
        }

        override fun discardSealedBlocking(noteId: String) {
            marker.delete()
            sealTarget(noteId).delete()
        }

        override fun discardWorkBlocking(noteId: String) {
            checkpointJson = null
            work.deleteRecursively()
        }

        override suspend fun adopt(noteId: String, adoption: Adoption) = Unit
    }

    private class TestJobVoices(private val people: List<Voice> = emptyList()) : JobVoices {
        var pending = emptyMap<String, SpeakerPrint>()
        override fun peopleBlocking() = people
        override fun generationBlocking(): Long = 1L
        override fun noteVoicesBlocking(noteId: String): Map<String, SpeakerPrint> = emptyMap()
        override fun savePendingBlocking(
            noteId: String,
            variantId: String,
            model: String,
            prints: Map<String, SpeakerPrint>,
            generation: Long,
        ) {
            pending = prints
        }
        override fun discardPendingBlocking(noteId: String) = Unit
    }

    private class TestModelAccess : ModelAccess {
        override suspend fun consented(): Boolean = true
        override fun ready(part: ModelPart): Boolean = true
        override fun plan(): ModelPlan = ModelPlan(emptyList())
        override fun detectorReady(): Boolean = true
        override fun hasValidatedNetwork(): Boolean = true
        override suspend fun install(parts: Set<ModelPart>, onProgress: (DownloadProgress) -> Unit): InstallOutcome =
            InstallOutcome.Installed()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        val FIXTURE_OPUS: File by lazy {
            generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
                .map { File(it, "fixtures/audio/fleurs-it-short.opus") }
                .first { it.isFile }
        }
    }
}
