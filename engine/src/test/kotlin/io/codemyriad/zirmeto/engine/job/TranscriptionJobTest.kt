@file:OptIn(ExperimentalCoroutinesApi::class)

package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.core.asr.TranscriptionProgress.Stage
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.CohereResume
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.RecordingDetails
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.WordBodyBudget
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.library.PauseReason
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.engine.asr.NativeWordDecoder
import io.codemyriad.zirmeto.engine.asr.Parakeet
import io.codemyriad.zirmeto.engine.cohere.CohereFinalRecognizer
import io.codemyriad.zirmeto.engine.cohere.FakeTranscribe
import io.codemyriad.zirmeto.engine.cohere.FrameProbabilityVad
import io.codemyriad.zirmeto.engine.cohere.TranscribeRuntime
import io.codemyriad.zirmeto.engine.decode.OpusImport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Suppress("LargeClass") // one test per rule of architecture 5.4, sharing one harness
class TranscriptionJobTest {
    @get:Rule val temp = TemporaryFolder()

    private val inference: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { Thread(it, "test-inference") }.asCoroutineDispatcher()

    @After fun closeInference() = inference.close()

    // Ids as Diarization.assign makes them with the injected prefix: speaker k of the script is diar_test_<k+1>.
    private val sp1 = "diar_test_1"
    private val sp2 = "diar_test_2"
    private val sp3 = "diar_test_3"

    @Test fun aReplayMismatchOffersStartOverInsteadOfAnUnknownFailure() = runBlocking {
        val h = Harness(speechModel = SpeechModel.INCLUDED)
        h.script.beforeDecode = { throw RecognitionCheckpointMismatch("Saved prefix changed") }
        val (outcome, _) = h.run()
        assertEquals(JobOutcome.Failed(JobFailure.CheckpointMismatch), outcome)
    }

    @Test fun includedDoesNotRequestDownloadsOrConsentAndWritesItsOwnIdentity() = runBlocking {
        val h = Harness(speechModel = SpeechModel.INCLUDED)
        h.models.readyParts = emptySet()
        h.models.consent = false
        h.models.authorizedParts = setOf(ModelPart.SPEECH)
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.Done, outcome)
        assertTrue(events.none { it is JobEvent.Downloading })
        assertTrue(h.storage.saved.all { it.model == SpeechModel.INCLUDED.identity })
        val json = JobProvenance.recognition("und", 1, "desktop-gate", 0, SpeechModel.INCLUDED)
        assertEquals("needle", json.getString("backend"))
        assertEquals("Whistle", json.getString("engine"))
    }

    /**
     * D-1394: progress paused under the retired `cohere-final-v1` profile is discarded and the note transcribed again
     * from the start with `cohere-vad-final-v1`, instead of failing with "Saved progress no longer matches".
     */
    @Test
    fun retiredProfileRestartsBatch() = restartCohere { it.put("profile", "cohere-final-v1") }

    @Test fun differentStyleRestartsBatch() = restartCohere { it.put("transcriptStyle", "verbatim") }

    @Test fun unspecifiedStyleRestartsBatch() = restartCohere { it.remove("transcriptStyle") }

    /** Both the existing progress and its reader must survive an update. */
    @Test fun progressOnAudioFromThePlatformDecoderContinuesAfterAnUpdate() =
        restartCohere(decodes = 2) { it.put("pcmVersion", CohereResume.CURRENT_PCM_VERSION) }

    @Test fun aPausedCohereImportReplaysAndContinuesWithTheReaderThatOpenedTheFile() = runBlocking {
        val groups = listOf(listOf(Word("spk_1", 0, 400, "Buongiorno")), listOf(Word("spk_1", 0, 400, "iniziamo")))
        val whole = Harness(speechModel = SpeechModel.COHERE_NANO, totalMs = 6_000L)
        whole.audioOverride = ImportAudio(whole.audioSource, libraryAvailable = true)
        whole.recognizerFactory = cohereInTwoGroups(groups, AtomicReference(), AtomicBoolean(false)) {}
        assertEquals(JobOutcome.Done, whole.run().first)

        for (native in listOf(false, true)) {
            val h = Harness(speechModel = SpeechModel.COHERE_NANO, totalMs = 6_000L)
            val audio = ImportAudio(h.audioSource, libraryAvailable = native)
            h.audioOverride = audio
            val job = AtomicReference<TranscriptionJob?>()
            var decoded = 0
            h.recognizerFactory = cohereInTwoGroups(groups, job, AtomicBoolean(true)) { decoded++ }
            val first = h.job().also(job::set)
            assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(first).first)
            assertEquals(1, decoded)
            val saved = JSONObject(checkNotNull(h.storage.checkpointJson))
            val cohere = saved.getJSONObject("recognition").getJSONObject("cohere")
            assertEquals(1, cohere.getInt("completedGroups"))
            val version = if (native) CohereResume.IMPORT_PCM_VERSION else CohereResume.CURRENT_PCM_VERSION
            assertEquals(version, cohere.getInt("pcmVersion"))
            assertEquals(native, h.storage.saved.first().recognition.nativeOpusImport)

            // Even if the library becomes available, a platform prefix keeps the platform reader.
            audio.libraryAvailable = true
            val second = h.job().also(job::set)
            assertEquals(JobOutcome.Done, h.run(second).first)
            assertEquals(2, decoded)
            // Once to create the checkpoint and once for the entire resume, with the original reader.
            assertEquals(listOf(0L, 0L), h.audioSource.starts)
            assertImportReaders(h, audio, native)
            assertEquals(whole.sealed().selected(null)!!.transcript, h.sealed().selected(null)!!.transcript)
        }
    }

    private fun assertImportReaders(h: Harness, audio: ImportAudio, native: Boolean) {
        assertEquals(listOf(false, native), h.importChoices)
        assertEquals(listOf(native, native), audio.opened)
        assertEquals(if (native) 2 else 1, audio.attempts)
        assertTrue(h.storage.saved.all { it.recognition.nativeOpusImport == native })
    }

    /** The app's own decoder already read its recordings then. */
    @Test fun progressOnARecordingOfTheAppContinuesAfterAnUpdate() =
        restartCohere(ownRecording = true, decodes = 2) {
            it.put("pcmVersion", CohereResume.CURRENT_PCM_VERSION)
        }

    /** [decodes] is 3 when both groups are decoded again after the one before the pause, and 2 when the job goes on. */
    @Suppress("LongMethod") // Pause, mutate the checkpoint, restart and verify the sealed document.
    private fun restartCohere(
        ownRecording: Boolean = false,
        decodes: Int = 3,
        change: (JSONObject) -> Unit,
    ) = runBlocking {
        val jobRef = AtomicReference<TranscriptionJob?>()
        val pauseAfterFirstCheckpoint = AtomicBoolean(true)
        val groupWords = listOf(
            listOf(Word("spk_1", 0, 400, "Buongiorno"), Word("spk_1", 400, 800, "tutti")),
            listOf(Word("spk_1", 0, 400, "iniziamo"), Word("spk_1", 400, 800, "subito")),
        )
        var decodedGroups = 0
        val factory = cohereInTwoGroups(groupWords, jobRef, pauseAfterFirstCheckpoint) { decodedGroups++ }
        val h = Harness(
            speechModel = SpeechModel.COHERE_NANO,
            totalMs = 6_000L,
        )
        h.recognizerFactory = factory
        h.models.readyParts = emptySet()
        if (ownRecording) OggOpus.rewrite(FIXTURE_OPUS, ZirmetoDocument.tagsPacket(emptyList()), h.audio)

        val firstJob = h.job()
        jobRef.set(firstJob)
        val (firstOutcome, _) = h.run(firstJob)
        assertEquals(JobOutcome.Paused(PauseReason.USER), firstOutcome)
        assertEquals(1, decodedGroups)

        // Simulate the checkpoint of a different version or transcription style.
        val saved = JSONObject(checkNotNull(h.storage.checkpointJson))
        val cohere = saved.getJSONObject("recognition").getJSONObject("cohere")
        assertEquals(CohereFinalProfile.VAD_FINAL.id, cohere.getString("profile"))
        assertEquals(1, cohere.getInt("completedGroups"))
        assertEquals("clean", cohere.getString("transcriptStyle"))
        change(cohere)
        h.storage.checkpointJson = saved.toString()

        val resumedJob = h.job()
        jobRef.set(resumedJob)
        val (secondOutcome, _) = h.run(resumedJob)
        assertEquals(JobOutcome.Done, secondOutcome)
        assertEquals(decodes, decodedGroups)
        val native = cohere.getInt("pcmVersion") == CohereResume.IMPORT_PCM_VERSION
        assertEquals(native, h.importChoices.last())
        assertEquals(native, h.storage.saved.last().recognition.nativeOpusImport)

        val sealed = h.sealed()
        assertEquals(groupWords.flatten().map { it.text }, sealed.selected(null)!!.transcript!!.words.map { it.text })
        assertEquals(TranscriptStyle.CLEAN, sealed.transcriptStyle())
        assertEquals(CohereFinalProfile.VAD_FINAL.id, RecordingDetails.recognitionProfile(sealed.manifest))
        assertEquals(CohereFinalProfile.VAD_FINAL.id, h.provenance().getString("x-recognitionProfile"))
    }

    private fun cohereInTwoGroups(
        groupWords: List<List<Word>>,
        jobRef: AtomicReference<TranscriptionJob?>,
        pauseAfterFirstCheckpoint: AtomicBoolean,
        onDecode: () -> Unit,
    ) = RecognizerFactory { restored, callbacks ->
        // Span numbering restarts with each recognizer (from its restored progress, if any).
        var spanIndex = restored?.cohere?.completedGroups ?: 0
        val wrapped = Recognizer.Callbacks(
            checkReplayActive = callbacks.checkReplayActive,
            onChunk = callbacks.onChunk,
            onStage = callbacks.onStage,
            onProgress = callbacks.onProgress,
            onTrack = callbacks.onTrack,
            onCheckpoint = {
                callbacks.onCheckpoint()
                if (pauseAfterFirstCheckpoint.compareAndSet(true, false)) {
                    jobRef.get()?.stop(PauseReason.USER)
                }
            },
        )
        CohereFinalRecognizer(
            openDecoder = {
                object : NativeWordDecoder {
                    override fun decode(
                        audio: io.codemyriad.zirmeto.core.audio.PcmAudio,
                        start: Int,
                        length: Int,
                        headPad: Int,
                        tailPad: Int,
                    ): List<TimedWord> {
                        onDecode()
                        return groupWords[spanIndex++].map { TimedWord(it, 0) }
                    }

                    override fun close() = Unit
                }
            },
            openVad = {
                var frame = 0
                object : FrameProbabilityVad {
                    override fun probability(frame512: FloatArray): Float {
                        val sample = frame * 512
                        frame++
                        return if (sample < 16_000 || (sample >= 16_000 * 4 && sample < 16_000 * 5)) 0.95f else 0.01f
                    }

                    override fun reset() = Unit

                    override fun close() = Unit
                }
            },
            callbacks = wrapped,
            pcmScratch = File.createTempFile("cohere-job-resume-", ".f32", temp.root),
            restored = restored,
        )
    }

    @Test fun anIncompleteReplayCannotReplaceOrAdvanceTheSavedTranscript() = runBlocking {
        val job = AtomicReference<TranscriptionJob?>()
        val words = listOf(listOf(Word("spk_1", 0, 400, "uno")), listOf(Word("spk_1", 0, 400, "due")))
        val h = Harness(speechModel = SpeechModel.COHERE_NANO, totalMs = 6_000L)
        var calls = 0
        h.recognizerFactory = cohereInTwoGroups(words, job, AtomicBoolean(true)) { calls++ }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(h.job().also(job::set)).first)
        val saved = checkNotNull(h.storage.checkpointJson)
        val failed = JobOutcome.Failed(JobFailure.CheckpointMismatch)

        // The source still matches the note. Its decoder now stops before the saved position.
        h.audioOverride = FakeAudio(4_000L)
        assertEquals(failed, h.run().first)
        assertEquals(saved, h.storage.checkpointJson)
        h.audioOverride = null

        // Two clocks describing the same reader must agree before it can feed the encoder.
        val changed = JSONObject(saved)
        h.storage.checkpointJson = changed.put("positionSamples", changed.getLong("positionSamples") - 1).toString()
        assertEquals(failed, h.run().first)
        assertTrue(h.storage.adoptions.isEmpty())
        assertEquals(listOf(0L), h.audioSource.starts)
        assertEquals(1, calls)

        h.storage.checkpointJson = saved
        assertEquals(JobOutcome.Done, h.run().first)
        assertEquals(2, calls)
        assertEquals(listOf("uno", "due"), h.sealed().selected(null)!!.transcript!!.words.map { it.text })
    }

    /** Speakers follow the whole track, so they can be ahead of the words when a run stops. */
    @Test
    fun aResumedCohereRunReusesTheSpeakersThatWereAheadOfItsWords() = runBlocking {
        val jobRef = AtomicReference<TranscriptionJob?>()
        val groupWords = listOf(listOf(Word("spk_1", 0, 400, "Buongiorno")), listOf(Word("spk_1", 0, 400, "iniziamo")))
        var decoded = 0
        val h = Harness(speechModel = SpeechModel.COHERE_NANO, totalMs = 6_000L)
        h.recognizerFactory = cohereInTwoGroups(groupWords, jobRef, AtomicBoolean(true)) { decoded++ }

        val first = h.job().also(jobRef::set)
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(first).first)
        assertEquals(1, decoded)
        val saved = CheckpointState.decode(JSONObject(checkNotNull(h.storage.checkpointJson))).diarizer!!
        assertEquals(6_000L * 16, saved.trackSamples)
        assertEquals(100L, saved.elapsedMs)

        val second = h.job().also(jobRef::set)
        val (secondOutcome, secondEvents) = h.run(second)
        assertEquals(JobOutcome.Done, secondOutcome)
        assertTrue(
            "Resumed Cohere replay should emit Reading progress for wake-lock renewal",
            JobEvent.Reading(250L, 6_000L) in secondEvents,
        )
        assertEquals(2, decoded)
        // One call for the whole 6 s, before the pause: none for the second window.
        val resumed = h.script.diarizers.last()
        assertEquals(100L, resumed.elapsedMs)
        assertEquals(saved.turns, resumed.turns)
        val words = h.sealed().selected(null)!!.transcript!!.words
        assertEquals(listOf("Buongiorno", "iniziamo"), words.map { it.text })
        assertEquals(1, words.map { it.speaker }.distinct().size)
        assertTrue(h.provenance().has("x-speakerDiarization"))
        // The second run made no speaker call, but the first one followed the track.
        assertEquals(
            "24 s track steps with 3.2 s look-ahead, persistent Sortformer speaker cache",
            h.provenance().getString("x-incrementalDiarization"),
        )
    }

    @Test fun cohereWordsComeWhileTheAudioIsStillReadAndTheResultIsTheSame() = runBlocking {
        val before = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(before, FakeTranscribe(), ahead = false))

        val h = cohereNote()
        val second = CountDownLatch(2)
        var early = emptyList<CheckpointState>()
        val outcome = runCohere(h, FakeTranscribe(onRun = second::countDown), ahead = true) { at, _ ->
            // The decoder takes the second phrase only when it is done with the first.
            if (at == COHERE_GATE) assertTrue(second.await(10, TimeUnit.SECONDS))
            if (at == COHERE_GATE + COHERE_BLOCK) early = h.storage.saved.toList()
        }
        assertEquals(JobOutcome.Done, outcome)
        assertEquals(listOf(1), early.map { it.recognition.cohere!!.completedGroups })
        assertTrue(early.single().recognition.chunks.words.isNotEmpty())
        // The encoder and the recognizer resume at the same sample, wherever the reader was.
        assertTrue(h.storage.saved.all { it.positionSamples == it.encoder!!.samples })
        assertEquals(before.storage.saved.map { it.doneMs }, h.storage.saved.map { it.doneMs })
        assertEquals(cohereResult(before), cohereResult(h))
    }

    @Test fun cohereCanLoadTheModelBeforeTheFirstFullSpeakerWindow() = runBlocking {
        val expected = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(expected, FakeTranscribe(), ahead = false))
        for (together in listOf(false, true)) {
            val h = cohereNote().also { it.together = together }
            val calls = mutableListOf<Long>()
            h.script.beforeTrackSpeakers = { calls += it }
            val result = holdFirstDecode(h) {
                if (together) assertTrue(h.modelLoaded.await(10, TimeUnit.SECONDS))
                assertEquals(if (together) 1 else 0, h.script.diarizers.size)
                assertTrue(calls.isEmpty())
                assertTrue(h.storage.saved.isEmpty())
            }
            assertEquals(JobOutcome.Done, result)
            assertEquals(if (together) 1L else 0L, h.script.besideWords.get())
            assertEquals(1, h.script.diarizers.single().closeCount)
            assertEquals(listOf(0L, 24L, 48L, 72L, 96L).map { it * Limits.ASR_RATE }, calls)
            val positions = expected.storage.saved.map { it.diarizer!!.trackSamples }
            assertEquals(positions, h.storage.saved.map { it.diarizer!!.trackSamples })
            assertEquals(cohereResult(expected), cohereResult(h))
        }
    }

    @Test fun aPolicyReadFailureStillLetsTheFirstWindowIdentifySpeakers() = runBlocking {
        val expected = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(expected, FakeTranscribe(), ahead = false))
        // Check the caller and the worker independently. A later policy read can succeed.
        for (failAt in listOf(1L, 2L)) {
            val h = cohereNote().also { it.together = true }
            val checks = AtomicLong()
            val tried = CountDownLatch(1)
            h.beforeSpeakerPolicy = {
                if (checks.incrementAndGet() == failAt) {
                    tried.countDown()
                    error("power status temporarily unavailable")
                }
            }
            val result = holdFirstDecode(h) {
                assertTrue(tried.await(10, TimeUnit.SECONDS))
                assertTrue(h.script.diarizers.isEmpty())
                assertTrue(h.storage.saved.isEmpty())
            }
            assertEquals(JobOutcome.Done, result)
            assertEquals(failAt + 1, checks.get())
            assertEquals(1L, h.script.besideWords.get())
            assertEquals(1, h.script.diarizers.single().closeCount)
            assertFalse(h.storage.saved.first().speakerFailure)
            assertEquals(cohereResult(expected), cohereResult(h))
        }
    }

    @Test fun aPersistentPolicyErrorLeavesTheWordsAndTheUsualFallback() = runBlocking {
        val h = cohereNote().also { it.together = true }
        val checks = AtomicLong()
        h.beforeSpeakerPolicy = {
            checks.incrementAndGet()
            error("power status unavailable")
        }
        val result = holdFirstDecode(h) {
            assertEquals(1L, checks.get())
            assertTrue(h.storage.saved.isEmpty())
        }
        assertEquals(JobOutcome.Done, result)
        assertEquals(2L, checks.get())
        assertTrue(h.script.diarizers.isEmpty())
        assertTrue(h.storage.saved.first().speakerFailure)
        assertTrue(h.storage.saved.first().recognition.chunks.words.isNotEmpty())
    }

    @Test fun aTransientLoadFailureStillLetsTheFirstWindowIdentifySpeakers() = runBlocking {
        val expected = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(expected, FakeTranscribe(), ahead = false))
        for (allowOverlap in listOf(false, true)) {
            val h = cohereNote().also { it.together = true }
            val tried = CountDownLatch(1)
            h.beforeSpeakerOpen = {
                if (h.script.besideWords.get() == 1L) {
                    h.together = allowOverlap
                    tried.countDown()
                    error("speaker model temporarily unavailable")
                }
            }
            val result = holdFirstDecode(h) {
                assertTrue(tried.await(10, TimeUnit.SECONDS))
                assertTrue(h.storage.saved.isEmpty())
            }
            assertEquals(JobOutcome.Done, result)
            assertEquals(if (allowOverlap) 2L else 1L, h.script.besideWords.get())
            assertEquals(1, h.script.diarizers.single().closeCount)
            assertFalse(h.storage.saved.first().speakerFailure)
            assertEquals(cohereResult(expected), cohereResult(h))
        }
    }

    @Test fun aFailedModelLoadUsesTheUsualFallbackOnlyWhenTheWordsArrive() = runBlocking {
        val h = cohereNote().also { it.together = true }
        val tried = CountDownLatch(1)
        h.beforeSpeakerOpen = {
            tried.countDown()
            error("cannot load speaker model")
        }
        val result = holdFirstDecode(h) {
            assertTrue(tried.await(10, TimeUnit.SECONDS))
            assertTrue(h.storage.saved.isEmpty())
        }
        assertEquals(JobOutcome.Done, result)
        assertEquals(2L, h.script.besideWords.get())
        assertTrue(h.script.diarizers.isEmpty())
        assertTrue(h.storage.saved.first().speakerFailure)
        assertTrue(h.storage.saved.first().recognition.chunks.words.isNotEmpty())
    }

    @Test fun aStopBeforeWordsClosesEvenAModelThatFinishesLoadingAfterCancellation() = runBlocking {
        for (late in listOf(false, true)) {
            val h = cohereNote().also { it.together = true }
            val started = CountDownLatch(1)
            val block = CountDownLatch(1)
            h.beforeSpeakerOpen = {
                started.countDown()
                if (late) {
                    try {
                        check(block.await(10, TimeUnit.SECONDS))
                    } catch (_: InterruptedException) {
                        // Model creation returns a handle despite the caller cancelling the Future.
                    }
                }
            }
            val outcome = holdFirstDecode(h) { job ->
                assertTrue(started.await(10, TimeUnit.SECONDS))
                if (!late) assertTrue(h.modelLoaded.await(10, TimeUnit.SECONDS))
                job.stop()
            }
            assertEquals(JobOutcome.Paused(PauseReason.USER), outcome)
            assertEquals(1, h.script.diarizers.single().closeCount)
            assertTrue(h.storage.saved.isEmpty())
            assertFalse(NativeBudget.isHeld)
        }
    }

    @Test fun cancellationAndMemoryFailureWhileLoadingDoNotLoseAStopOrSaveAPrefix() = runBlocking {
        val memory = JobOutcome.Paused(PauseReason.MEMORY)
        for (expected in listOf(JobOutcome.Cancelled, memory)) {
            val h = cohereNote().also { it.together = true }
            val tried = CountDownLatch(1)
            h.beforeSpeakerOpen = {
                tried.countDown()
                if (expected == memory) throw OutOfMemoryError("speaker model")
                throw UserFacingException(Failure.CANCELLED)
            }
            val result = holdFirstDecode(h) { assertTrue(tried.await(10, TimeUnit.SECONDS)) }
            assertEquals(expected, result)
            assertTrue(h.script.diarizers.isEmpty())
            assertTrue(h.storage.saved.isEmpty())
            assertFalse(NativeBudget.isHeld)
        }
    }

    /** At 24 seconds the first word decode is still running and there is too little audio for a speaker call. */
    private suspend fun holdFirstDecode(h: Harness, beforeRelease: (TranscriptionJob) -> Unit): JobOutcome {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = FakeTranscribe(onRun = {
            waiting.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS))
        })
        return try {
            runCohere(h, runtime, ahead = true) { at, job ->
                if (at == 20L * Limits.ASR_RATE) assertTrue(waiting.await(10, TimeUnit.SECONDS))
                if (at == 24L * Limits.ASR_RATE) {
                    try {
                        beforeRelease(job)
                    } finally {
                        release.countDown()
                    }
                }
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun theFirstSpeakerStepSufficesToPauseAtTheFirstCoherePhrase() = runBlocking {
        val expected = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(expected, FakeTranscribe(), ahead = false))
        val h = cohereNote()
        val second = CountDownLatch(2)
        // The first step needs just over 27.19 s. The second phrase closes at about 30 s. The old rule
        // kept the first words until after 42 s, even though the first speaker call ends well before that.
        val boundary = 31L * Limits.ASR_RATE
        val paused = runCohere(h, FakeTranscribe(onRun = second::countDown), ahead = true) { at, job ->
            if (at == boundary) assertTrue(second.await(10, TimeUnit.SECONDS))
            if (at == boundary + COHERE_BLOCK) job.stop()
        }
        assertEquals(JobOutcome.Paused(PauseReason.USER), paused)
        val state = h.storage.saved.last()
        assertEquals(1, state.recognition.cohere!!.completedGroups)
        assertEquals(24L * Limits.ASR_RATE, state.diarizer!!.trackSamples)
        assertEquals(state.positionSamples, state.encoder!!.samples)
        assertEquals(JobOutcome.Done, runCohere(h, FakeTranscribe(), ahead = true))
        assertEquals(cohereResult(expected), cohereResult(h))
    }

    @Test fun withoutSpeakersEvenTheSecondPhraseDoesNotWaitForAnotherSpeakerStep() = runBlocking {
        val h = cohereNote()
        h.models.readyParts -= setOf(ModelPart.SPEAKERS, ModelPart.VOICES)
        h.models.authorizedParts = h.models.readyParts
        val third = CountDownLatch(3)
        val boundary = 46L * Limits.ASR_RATE
        val outcome = runCohere(h, FakeTranscribe(onRun = third::countDown), ahead = true) { at, _ ->
            if (at == boundary) assertTrue(third.await(10, TimeUnit.SECONDS))
            if (at == boundary + 2 * COHERE_BLOCK) {
                val state = h.storage.saved.last()
                assertTrue(state.speakerFailure)
                assertTrue(state.recognition.cohere!!.completedGroups >= 2)
            }
        }
        assertEquals(JobOutcome.Done, outcome)
        assertTrue(h.script.diarizers.isEmpty())
        assertEquals(1, h.sealed().selected(null)!!.transcript!!.words.map { it.speaker }.distinct().size)
    }

    @Test fun aStopWhileCohereStillReadsKeepsThePhraseAndTheResumeGivesTheSameResult() = runBlocking {
        val before = cohereNote()
        val all = FakeTranscribe()
        assertEquals(JobOutcome.Done, runCohere(before, all, ahead = false))

        for (reason in listOf(PauseReason.MEMORY, PauseReason.SYSTEM)) {
            val h = cohereNote()
            val second = CountDownLatch(2)
            val outcome = runCohere(h, FakeTranscribe(onRun = second::countDown), ahead = true) { at, job ->
                if (at == COHERE_GATE) assertTrue(second.await(10, TimeUnit.SECONDS))
                if (at == COHERE_GATE + COHERE_BLOCK) job.stop(reason)
            }
            assertEquals(JobOutcome.Paused(reason), outcome)
            val saved = h.storage.saved.last()
            assertEquals(1, saved.recognition.cohere!!.completedGroups)
            assertEquals(COHERE_GATE + 2 * COHERE_BLOCK, saved.positionSamples)

            val rest = FakeTranscribe()
            assertEquals(JobOutcome.Done, runCohere(h, rest, ahead = true))
            assertEquals(listOf(0L, 0L), h.audioSource.starts)
            assertEquals(all.runs.size - 1, rest.runs.size)
            assertEquals(cohereResult(before), cohereResult(h))
        }
    }

    private suspend fun pausedCohereNote(): Harness {
        val h = cohereNote()
        val second = CountDownLatch(2)
        val first = runCohere(h, FakeTranscribe(onRun = second::countDown), ahead = true) { at, job ->
            if (at == COHERE_GATE) assertTrue(second.await(10, TimeUnit.SECONDS))
            if (at == COHERE_GATE + COHERE_BLOCK) job.stop()
        }
        assertEquals(JobOutcome.Paused(PauseReason.USER), first)
        return h
    }

    @Test fun resumingCohereCanDecodeWhileItRestoresTheSavedSpeakers() = runBlocking {
        val expected = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(expected, FakeTranscribe(), ahead = false))
        val h = pausedCohereNote()
        val saved = h.storage.saved.size
        val opening = CountDownLatch(1)
        val decoded = CountDownLatch(1)
        h.together = true
        h.beforeSpeakerOpen = {
            opening.countDown()
            assertTrue(decoded.await(10, TimeUnit.SECONDS))
            assertEquals(saved, h.storage.saved.size)
        }
        val model = FakeTranscribe(onRun = {
            assertTrue(opening.await(10, TimeUnit.SECONDS))
            decoded.countDown()
        })
        assertEquals(JobOutcome.Done, runCohere(h, model, ahead = true))
        assertEquals(1L, h.script.besideWords.get())
        assertEquals(listOf(1, 1), h.script.diarizers.map { it.closeCount })
        assertEquals(cohereResult(expected), cohereResult(h))
    }

    @Test fun aSerialOrLowMemoryResumeRestoresTheSpeakerStateBeforeReplay() = runBlocking {
        for (together in listOf(false, true)) {
            val h = pausedCohereNote()
            h.together = together
            h.lowMemory = together
            val result = runCohere(h, FakeTranscribe(), ahead = true) { at, _ ->
                if (at == 0L) assertEquals(2, h.script.diarizers.size)
            }
            assertEquals(JobOutcome.Done, result)
            assertEquals(if (together) 1L else 0L, h.script.besideWords.get())
            assertEquals(listOf(1, 1), h.script.diarizers.map { it.closeCount })
        }
    }

    @Test fun aFailedSpeakerRestoreNeverReplacesTheCheckpointWithOneVoice() = runBlocking {
        val h = pausedCohereNote()
        h.together = true
        val saved = checkNotNull(h.storage.checkpointJson)
        val count = h.storage.saved.size
        val memory = JobOutcome.Paused(PauseReason.MEMORY)
        val failed = JobOutcome.Failed(JobFailure.Processing(Failure.UNKNOWN))
        for (expected in listOf(failed, memory, JobOutcome.Cancelled)) {
            h.beforeSpeakerOpen = {
                if (expected == memory) throw OutOfMemoryError("speaker state")
                if (expected == failed) error("bad speaker state")
                throw UserFacingException(Failure.CANCELLED)
            }
            assertEquals(expected, runCohere(h, FakeTranscribe(), ahead = true))
            assertEquals(saved, h.storage.checkpointJson)
            assertEquals(count, h.storage.saved.size)
            assertTrue(h.storage.adoptions.isEmpty())
            assertFalse(NativeBudget.isHeld)
        }
        h.beforeSpeakerOpen = {}
        assertEquals(JobOutcome.Done, runCohere(h, FakeTranscribe(), ahead = true))
        assertFalse(h.storage.saved.last().speakerFailure)
    }

    @Test fun stoppingDuringRestoreClosesALateSpeakerModelAndKeepsTheSavedWords() = runBlocking {
        val h = pausedCohereNote()
        h.together = true
        val saved = checkNotNull(h.storage.checkpointJson)
        val opened = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        h.beforeSpeakerOpen = {
            opened.countDown()
            try {
                check(blocked.await(10, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                // A native restore can still return a handle while the job is closing.
            }
        }
        val result = runCohere(h, FakeTranscribe(), ahead = true) { at, job ->
            if (at == COHERE_BLOCK) {
                assertTrue(opened.await(10, TimeUnit.SECONDS))
                job.stop()
            }
        }
        assertEquals(JobOutcome.Paused(PauseReason.USER), result)
        assertEquals(saved, h.storage.checkpointJson)
        assertEquals(listOf(1, 1), h.script.diarizers.map { it.closeCount })
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun aResumeWithNoFurtherPhrasesKeepsTheFinalSpeakerState() = runBlocking {
        val h = cohereNote()
        var active: TranscriptionJob? = null
        h.storage.onCheckpoint = { state ->
            if (state.recognition.cohere?.finished == true) checkNotNull(active).stop()
        }
        val result = runCohere(h, FakeTranscribe(), ahead = false) { _, job -> active = job }
        assertEquals(JobOutcome.Paused(PauseReason.USER), result)
        val saved = checkNotNull(h.storage.saved.last().diarizer)
        h.storage.onCheckpoint = {}
        h.together = true
        val model = FakeTranscribe()
        assertEquals(JobOutcome.Done, runCohere(h, model, ahead = true))
        assertTrue(model.runs.isEmpty())
        val latest = checkNotNull(h.storage.saved.last().diarizer)
        assertEquals(saved.turns, latest.turns)
        assertEquals(saved.trackSamples, latest.trackSamples)
        assertTrue(saved.cache.contentEquals(latest.cache))
        assertTrue(h.provenance().has("x-speakerDiarization"))
        assertEquals(listOf(1, 1), h.script.diarizers.map { it.closeCount })
    }

    @Test fun stoppingDuringCohereReplayKeepsThePreviousCheckpoint() = runBlocking {
        val h = pausedCohereNote()
        val saved = checkNotNull(h.storage.checkpointJson)
        val count = h.storage.saved.size
        val replay = FakeTranscribe()
        val stopped = runCohere(h, replay, ahead = true) { at, job ->
            if (at == COHERE_BLOCK) job.stop()
        }
        assertEquals(JobOutcome.Paused(PauseReason.USER), stopped)
        assertTrue(replay.runs.isEmpty())
        assertEquals(saved, h.storage.checkpointJson)
        assertEquals(count, h.storage.saved.size)
        assertEquals(JobOutcome.Done, runCohere(h, FakeTranscribe(), ahead = true))
        assertEquals(listOf(0L, 0L, 0L), h.audioSource.starts)
        val whole = cohereNote()
        assertEquals(JobOutcome.Done, runCohere(whole, FakeTranscribe(), ahead = false))
        assertEquals(cohereResult(whole), cohereResult(h))
    }

    /** An import of 100 s of speech, which closes a phrase about every 15 s. */
    private fun cohereNote() = Harness(source = "source.mp3", totalMs = 100_000L, speechModel = SpeechModel.COHERE_NANO)

    /** Runs [h] with Cohere, which starts before the audio has been read only with [ahead]. [onBlock] precedes each block. */
    private suspend fun runCohere(
        h: Harness,
        runtime: TranscribeRuntime,
        ahead: Boolean,
        onBlock: (Long, TranscriptionJob) -> Unit = { _, _ -> },
    ): JobOutcome {
        val model = temp.newFile().absolutePath
        h.recognizerFactory = CohereRecognizers(
            model = { model },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = {
                object : FrameProbabilityVad {
                    override fun probability(frame512: FloatArray) = 0.9f
                    override fun reset() = Unit
                    override fun close() = Unit
                }
            },
            mayDecodeAhead = if (ahead) ({ true }) else null,
        )
        val job = h.job()
        h.audioOverride = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                var at = startSample
                val gated = { samples: FloatArray, count: Int ->
                    onBlock(at, job)
                    at += count
                    onSamples(samples, count)
                }
                return h.audioSource.stream(file, startSample, gated, onProgress)
            }
        }
        return h.run(job).first
    }

    /** What must not depend on the order of reading and recognizing: words, speakers, voice clips and the last checkpoint. */
    private fun cohereResult(h: Harness): List<Any?> {
        val last = h.storage.saved.last()
        val diarizer = h.script.diarizers.last()
        return listOf(
            h.sealed().selected(null)!!.transcript,
            CheckpointState.json(last.recognition.copy(inferenceMs = 0L)).toString(),
            listOf(last.positionSamples, last.doneMs, last.durationMs, last.encoder!!.samples),
            diarizer.turns,
            diarizer.trackSamples,
            diarizer.elapsedMs,
            sha256(File(h.storage.work, "clips.pcm")),
            h.storage.adoptions.single().labels,
        )
    }

    @Test fun includedInstallsAuthorisedSpeakerModelsWithoutSpeechConsentOrParakeet() = runBlocking {
        val h = Harness(speechModel = SpeechModel.INCLUDED)
        h.models.readyParts = emptySet()
        h.models.authorizedParts = setOf(ModelPart.SPEAKERS, ModelPart.VOICES)
        h.models.consent = false
        h.models.detector = false
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.Done, outcome)
        assertEquals(listOf(setOf(ModelPart.SPEAKERS, ModelPart.VOICES)), h.models.installs)
        assertTrue(events.any { it is JobEvent.Downloading })
        assertTrue(h.provenance().has("x-speakerDiarization"))
        assertTrue(h.storage.saved.all { it.model == SpeechModel.INCLUDED.identity })
        assertFalse(h.models.ready(ModelPart.SPEECH))
    }

    @Test fun failedIncludedSpeakerDownloadKeepsTheWordsWithoutClaimingAttribution() = runBlocking {
        val h = Harness(speechModel = SpeechModel.INCLUDED)
        h.models.readyParts = emptySet()
        h.models.authorizedParts = setOf(ModelPart.SPEAKERS, ModelPart.VOICES)
        h.models.consent = false
        h.models.outcome = InstallOutcome.Installed(failed = mapOf(ModelPart.SPEAKERS to DownloadError.NO_CONNECTION))
        val (outcome, _) = h.run()
        assertEquals(JobOutcome.Done, outcome)
        assertTrue(h.sealed().selected(null)!!.transcript!!.words.isNotEmpty())
        assertFalse(h.provenance().has("x-speakerDiarization"))
        assertFalse(h.models.ready(ModelPart.SPEAKERS))
        assertEquals(listOf(setOf(ModelPart.SPEAKERS, ModelPart.VOICES)), h.models.installs)
    }

    @Test fun includedHonoursAnInstallOwnerConsentRefusalBeforeDecoding() = runBlocking {
        val h = Harness(speechModel = SpeechModel.INCLUDED)
        h.models.readyParts = emptySet()
        h.models.authorizedParts = setOf(ModelPart.SPEAKERS)
        h.models.outcome = InstallOutcome.NeedsConsent(123)
        val (outcome, _) = h.run()
        assertEquals(JobOutcome.NeedsConsent(123), outcome)
        assertTrue(h.script.recognizers.isEmpty())
        assertTrue(h.storage.saved.isEmpty())
    }

    @Test fun decodesIn27SecondWindowsAndSavesOneCheckpointPerWindow() = runBlocking {
        val h = Harness()
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.Done, outcome)
        assertEquals(listOf(0L, 25_000L, 50_000L), h.script.windows)
        // One checkpoint after each window and a complete one after the final partial window. Unlike 0.1.0, none at the
        // first sample block: until the first window is done there is nothing to keep (TX_PAUSED_EARLY).
        assertEquals(listOf(27_000L, 52_000L, 70_000L), h.storage.saved.map { it.doneMs })
        val checkpointed = events.filterIsInstance<JobEvent.Checkpointed>().map { it.doneMs }
        assertEquals(listOf(27_000L, 52_000L, 70_000L), checkpointed)
        assertTrue(events.first() is JobEvent.Started)
        assertEquals(JobEvent.Ended(JobOutcome.Done), events.last())
        val stages = events.filterIsInstance<JobEvent.StageChanged>().map { it.stage }.distinct()
        assertEquals(
            listOf(
                Stage.PREPARING,
                Stage.WORDS,
                Stage.SPEAKERS,
                Stage.MATCHING,
                Stage.SAVING,
            ),
            stages,
        )
        assertTrue(events.indexOf(JobEvent.NamingClosed(true)) > events.indexOfLast { it is JobEvent.Checkpointed })
        val sealed = h.sealed()
        assertEquals((0 until 70).map { "w$it" }, sealed.selected(null)!!.transcript!!.words.map { it.text })
        val checkpoints = listOf("checkpoint 27000", "checkpoint 52000", "checkpoint 70000")
        assertEquals(checkpoints + listOf("pending", "marker", "adopt"), h.log)
        assertEquals(1, h.storage.adoptions.size)
        assertFalse(File(h.noteDir, "document.opus").exists())
    }

    @Test fun theRecognizersLanguageIsWrittenAlikeInBodyDescriptorAndProvenance() = runBlocking {
        // D53.2: a Parakeet run writes "und" in all three places, never "" or a missing key.
        val h = Harness()
        assertEquals(JobOutcome.Done, h.run().first)
        val variant = h.sealed().selected(null)!!
        assertEquals("und", JSONObject(variant.body!!).getString("language"))
        assertEquals("und", variant.transcript!!.language)
        assertEquals("und", variant.descriptor.getString("language"))
        assertEquals("und", h.provenance().getString("language"))
    }

    @Test fun checkpointsOnlyCountWhatWasFsynced() = runBlocking {
        val h = Harness(source = "source.mp3", recordSyncs = true)
        h.storage.onCheckpoint = { state ->
            // The fake encoder keeps its bytes in memory until its fsync: the file holds them only after it.
            assertEquals(state.encoder!!.length, File(h.storage.work, "audio.opus.part").length())
            assertEquals(state.clipSamples * 4L, File(h.storage.work, "clips.pcm").length())
            assertEquals("source.mp3", state.source)
            assertEquals(CheckpointState.signature(h.audio), state.signature)
        }
        assertEquals(JobOutcome.Done, h.run().first)
        val sink = h.script.sinks.single()
        assertTrue(sink.finished && sink.closed)
        assertEquals(3, h.storage.saved.size)
        // Both work files are fsynced after the previous checkpoint and before each new one.
        var since = mutableListOf<String>()
        h.log.toList().forEach { entry ->
            if (entry.startsWith("checkpoint ")) {
                assertTrue("$entry after $since", "sync clips.pcm" in since && "sync audio.opus.part" in since)
                since = mutableListOf()
            } else {
                since += entry
            }
        }
        // The sealed file is fsynced before the pending prints and the marker that say it is complete.
        val sealedSync = h.log.indexOf("sync sealed.opus")
        assertTrue(h.log.toString(), sealedSync in 0 until h.log.indexOf("pending"))
        assertTrue(h.log.indexOf("pending") < h.log.indexOf("marker"))
    }

    @Test fun withoutAContainerDurationTheRowsDurationIsTheTotal() = runBlocking {
        val known = Harness(reportsTotal = false)
        known.storage.knownMs = 70_000L
        val events = known.run().second
        assertEquals(70_000L, events.filterIsInstance<JobEvent.Started>().single().totalMs)
        assertTrue(events.filterIsInstance<JobEvent.Reading>().all { it.totalMs == 70_000L })
        assertEquals(listOf(70_000L, 70_000L, 70_000L), known.storage.saved.map { it.durationMs })

        val unknown = Harness(reportsTotal = false)
        assertEquals(0L, unknown.run().second.filterIsInstance<JobEvent.Started>().single().totalMs)
        assertEquals(0L, unknown.storage.saved.first().durationMs)

        // The decoder's duration wins over the row's when the container tells it.
        val decoded = Harness()
        decoded.storage.knownMs = 65_000L
        decoded.run()
        assertEquals(70_000L, decoded.storage.saved.first().durationMs)
    }

    @Test fun aNamesWriteFailureAtTheStartIsASaveFailureNotAnOpenOne() = runBlocking {
        val h = Harness()
        h.storage.namesFailure = IOException("No space left on device")
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.SAVE)), h.run().first)
        assertTrue(h.audioSource.starts.isEmpty())
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun aStopBeforeTheFirstWindowIsDoneLeavesNoCheckpoint() = runBlocking {
        val h = Harness()
        val job = h.job()
        job.stop()
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(job).first)
        assertEquals(listOf(0L), h.audioSource.starts)
        assertTrue(h.storage.saved.isEmpty())
        assertNull(h.storage.checkpointJson)
        assertTrue(h.script.recognizers.single().closed)
    }

    @Test fun aWorkFileWriteFailureIsASaveFailureNotAnOpenOne() = runBlocking {
        val h = Harness()
        h.storage.checkpointFailure = IOException("No space left on device")
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.SAVE)), h.run().first)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun aWorkFileFailureWhileRecognizingDuringTheReadIsASaveFailureNotAnOpenOne() = runBlocking {
        val h = Harness()
        h.script.beforeDecode = { throw IOException("Read error") }
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.SAVE)), h.run().first)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun anErrorThatIsNotOutOfMemoryStillClosesTheEvents() = runBlocking {
        val h = Harness()
        h.script.beforeDecode = { throw NotImplementedError("native library missing") }
        val job = h.job()
        try {
            withTimeout(60_000) { job.run() }
            fail("The error must reach the caller")
        } catch (expected: NotImplementedError) {
            assertEquals("native library missing", expected.message)
        }
        // toList returns only once the channel is closed.
        val events = withTimeout(10_000) { job.events.toList() }
        assertTrue(events.first() is JobEvent.Started)
        assertTrue(h.script.recognizers.single().closed)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun aTranscriptReportsOnlyAWorkerCountUsedForEverySpeakerWindow() = runBlocking {
        val whole = Harness()
        whole.script.speakerThreads = 4
        assertEquals(JobOutcome.Done, whole.run().first)
        val backend = "sherpa-onnx 1.13.7 with Sortformer diarization, CPU"
        val detection = whole.provenance().getJSONObject("x-speakerDiarization")
        assertEquals("$backend, 4 threads", detection.getString("backend"))

        val stopped = Harness()
        stopped.script.speakerThreads = 4
        val first = stopped.job()
        stopped.script.beforeDecode = { start -> if (start == 25_000L) first.stop() }
        assertEquals(JobOutcome.Paused(PauseReason.USER), stopped.run(first).first)
        assertEquals(4, stopped.storage.saved.last().diarizer?.threads)
        stopped.script.speakerThreads = 2
        stopped.script.beforeDecode = {}
        assertEquals(JobOutcome.Done, stopped.run().first)
        assertEquals(backend, stopped.provenance().getJSONObject("x-speakerDiarization").getString("backend"))
    }

    @Test fun aPausedParakeetImportKeepsItsReaderAndItsWords() = runBlocking {
        val whole = Harness()
        whole.audioOverride = ImportAudio(whole.audioSource, libraryAvailable = true)
        assertEquals(JobOutcome.Done, whole.run().first)
        for (native in listOf(false, true)) {
            val h = Harness()
            val audio = ImportAudio(h.audioSource, libraryAvailable = native)
            h.audioOverride = audio
            val first = h.job()
            h.script.beforeDecode = { start -> if (start == 0L) first.stop() }
            assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(first).first)
            val saved = JSONObject(checkNotNull(h.storage.checkpointJson))
            assertEquals(27_000L, saved.getLong("doneMs"))
            val recognition = saved.getJSONObject("recognition")
            assertEquals(native, recognition.has("parakeetOpusImport"))
            assertEquals(native, recognition.optBoolean("parakeetOpusImport", false))
            assertEquals(native, h.storage.saved.first().recognition.nativeOpusImport)

            audio.libraryAvailable = true
            h.script.beforeDecode = {}
            assertEquals(JobOutcome.Done, h.run().first)
            assertImportReaders(h, audio, native)
            assertEquals(listOf(0L, 25_000L, 50_000L), h.script.windows)
            assertEquals(whole.sealed().selected(null)!!.transcript, h.sealed().selected(null)!!.transcript)
        }
    }

    @Test fun stopAtAWindowThenResumeEqualsAnUninterruptedRun() = runBlocking {
        val whole = Harness(source = "source.mp3").also { assertEquals(JobOutcome.Done, it.run().first) }

        val stopped = Harness(source = "source.mp3")
        val first = stopped.job()
        stopped.script.beforeDecode = { start -> if (start == 25_000L) first.stop() }
        val (outcome, events) = stopped.run(first)
        assertEquals(JobOutcome.Paused(PauseReason.USER), outcome)
        assertTrue(JobEvent.Stopping in events)
        assertEquals(52_000L, stopped.storage.saved.last().doneMs)
        assertTrue(stopped.script.recognizers.single().closed)
        assertTrue(stopped.script.diarizers.single().closed)
        assertTrue(stopped.script.sinks.single().closed)
        assertFalse(NativeBudget.isHeld)
        assertTrue(stopped.storage.adoptions.isEmpty())

        stopped.script.beforeDecode = {}
        val checkpoint = stopped.storage.saved.last()
        val (resumedOutcome, resumedEvents) = stopped.run()
        assertEquals(JobOutcome.Done, resumedOutcome)
        // The tracker starts the resumed draft from the checkpoint's words and elapsed time.
        val restored = resumedEvents.filterIsInstance<JobEvent.Started>().single().restored!!
        assertEquals(checkpoint.recognition.chunks.words, restored.words)
        assertEquals(checkpoint.elapsedMs to checkpoint.doneMs, restored.elapsedMs to restored.doneMs)
        assertEquals(stopped.storage.saved.dropLast(1).last().positionSamples, stopped.audioSource.starts.last())
        assertEquals(listOf(0L, 25_000L, 50_000L), stopped.script.windows)

        val expected = whole.sealed().selected(null)!!
        val actual = stopped.sealed().selected(null)!!
        assertEquals(expected.transcript, actual.transcript)
        val speakers = { h: Harness -> h.sealed().manifest!!.getJSONArray("speakers").toString() }
        assertEquals(speakers(whole), speakers(stopped))
        val wholeRecord = whole.provenance()
        val resumedRecord = stopped.provenance()
        assertEquals(0L, wholeRecord.getLong("x-resumedFromMs"))
        assertEquals(52_000L, resumedRecord.getLong("x-resumedFromMs"))
        wholeRecord.remove("x-resumedFromMs")
        resumedRecord.remove("x-resumedFromMs")
        assertTrue("$wholeRecord\n$resumedRecord", sameJson(wholeRecord, resumedRecord))
    }

    /** AudioDecoder reads a damaged m4a again, and gives empty blocks for the audio that it passed on before. */
    @Test fun aStopWhileTheDecoderReadsTheFileAgainKeepsTheProgress() = runBlocking {
        val whole = Harness(source = "source.mp3").also { assertEquals(JobOutcome.Done, it.run().first) }
        val h = Harness(source = "source.mp3")
        val first = h.job()
        val given = 40_000L * Limits.ASR_RATE / 1000
        var continuedAfterStop = false
        h.audioOverride = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                FakeAudio(40_000L).stream(file, startSample, onSamples, onProgress)
                onSamples(FloatArray(0), 0)
                first.stop(PauseReason.USER)
                onSamples(FloatArray(0), 0)
                continuedAfterStop = true
                return 40_000L
            }
        }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(first).first)
        assertFalse("An empty block must be enough to stop", continuedAfterStop)
        assertEquals("No audio twice", given, h.storage.saved.last().positionSamples)

        h.audioOverride = null
        assertEquals(JobOutcome.Done, h.run().first)
        assertEquals(given, h.audioSource.starts.last())
        assertEquals(whole.sealed().selected(null)!!.transcript, h.sealed().selected(null)!!.transcript)
    }

    @Test fun stopDuringRecognizerReplayKeepsTheExistingCheckpoint() = runBlocking {
        val h = Harness(source = "source.mp3")
        val first = h.job()
        h.script.beforeDecode = { start -> if (start == 25_000L) first.stop() }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(first).first)
        val checkpoint = h.storage.checkpointJson
        val replayStarted = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        h.recognizerFactory = RecognizerFactory { _, callbacks ->
            replayStarted.countDown()
            check(proceed.await(20, TimeUnit.SECONDS))
            callbacks.checkReplayActive()
            error("A stopped replay must not continue")
        }
        val resumed = h.job()
        val result = async(Dispatchers.Default) { resumed.run() }
        try {
            assertTrue(replayStarted.await(20, TimeUnit.SECONDS))
            resumed.stop(PauseReason.USER)
        } finally {
            proceed.countDown()
        }
        assertEquals(JobOutcome.Paused(PauseReason.USER), withTimeout(20_000) { result.await() })
        assertNotNull(checkpoint)
        assertEquals(checkpoint, h.storage.checkpointJson)
    }

    @Test fun stopDuringResumedPrefixSkipPausesImmediatelyAndKeepsCheckpoint() = runBlocking {
        val h = Harness(source = "source.mp3")
        val first = h.job()
        h.script.beforeDecode = { start -> if (start == 25_000L) first.stop() }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(first).first)
        val checkpoint = checkNotNull(h.storage.checkpointJson)
        val savedCount = h.storage.saved.size

        h.script.beforeDecode = {}
        val resumed = h.job()
        var progressCalls = 0
        var continuedAfterStop = false
        h.audioOverride = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                assertTrue(startSample > 0L)
                progressCalls++
                onProgress(1_000L, 70_000L)
                resumed.stop(PauseReason.USER)
                progressCalls++
                onProgress(2_000L, 70_000L)
                continuedAfterStop = true
                onProgress(3_000L, 70_000L)
                onSamples(FloatArray(4_000), 4_000)
                return 70_000L
            }
        }

        val (outcome, events) = h.run(resumed)
        assertEquals(JobOutcome.Paused(PauseReason.USER), outcome)
        assertEquals(2, progressCalls)
        assertFalse(
            "Prefix skip must pause immediately on Stop without waiting for resumed samples",
            continuedAfterStop,
        )
        assertTrue(JobEvent.Reading(1_000L, 70_000L) in events)
        assertTrue(JobEvent.Stopping in events)
        assertEquals(checkpoint, h.storage.checkpointJson)
        assertEquals(savedCount, h.storage.saved.size)
        assertTrue(h.script.recognizers.last().closed)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun cancellingBatchCohereSignalsTheOpenSessionBeforeReleasingIt() = runBlocking {
        val entered = CountDownLatch(1)
        val leave = Semaphore(0)
        val runtime = FakeTranscribe(
            runStatus = CohereWords.STATUS_ABORTED,
            onRun = {
                entered.countDown()
                leave.acquireUninterruptibly()
            },
        )
        val scratch = temp.newFolder("cohere-scratch")
        val h = Harness(totalMs = 3_000L, speechModel = SpeechModel.COHERE_NANO)
        h.recognizerFactory = CohereRecognizers(
            model = { temp.newFile().absolutePath },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { speechVad() },
            scratchDir = scratch,
            cache = { recording ->
                assertFalse(recording)
                CohereRawCache.Empty
            },
        )
        val job = h.job()
        val running = async(Dispatchers.Default) { job.run() }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertTrue(scratch.listFiles()!!.single().isFile)
            running.cancel()
            assertEquals(1, runtime.aborts)
            assertEquals(0, runtime.closes)
            assertTrue(NativeBudget.isHeld)
        } finally {
            leave.release()
        }
        withTimeout(10_000) { running.join() }
        assertEquals(JobEvent.Ended(JobOutcome.Cancelled), job.events.toList().last())
        assertEquals(1, runtime.closes)
        assertTrue(scratch.listFiles()!!.isEmpty())
        assertTrue(h.storage.saved.isEmpty())
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun cancelInsideASlowNativeCallKeepsThePreviousCheckpointAndReleasesHandles() = runBlocking {
        val h = Harness()
        val entered = CountDownLatch(1)
        val cancelObserved = CountDownLatch(1)
        val returnFromNative = Semaphore(0)
        val interrupted = AtomicBoolean()
        val finishedNativeCall = AtomicBoolean()
        // Sampled at the end of the native call: recognizer closed, diarizer closed, budget held.
        val atTheEnd = AtomicReference<List<Boolean>>()
        h.script.beforeDecode = { start ->
            if (start == 25_000L) {
                entered.countDown()
                // Simulate native work that receives cancellation but cannot return until the test releases it.
                // acquire clears the interrupt when it throws; restore it before returning to the job.
                try {
                    returnFromNative.acquire()
                } catch (_: InterruptedException) {
                    cancelObserved.countDown()
                    returnFromNative.acquireUninterruptibly()
                    Thread.currentThread().interrupt()
                }
                interrupted.set(Thread.currentThread().isInterrupted)
                val recognizer = h.script.recognizers.single().closed
                atTheEnd.set(listOf(recognizer, h.script.diarizers.single().closed, NativeBudget.isHeld))
                finishedNativeCall.set(true)
            }
        }
        val job = h.job()
        val running = async(Dispatchers.Default) { job.run() }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            running.cancel()
            assertTrue(
                "native call must receive the cancellation interrupt",
                cancelObserved.await(10, TimeUnit.SECONDS),
            )
            assertFalse(finishedNativeCall.get())
            assertFalse(h.script.recognizers.single().closed)
            assertFalse(h.script.diarizers.single().closed)
            assertTrue(NativeBudget.isHeld)
        } finally {
            returnFromNative.release()
        }
        withTimeout(10_000) { running.join() }
        assertTrue(interrupted.get())
        assertTrue(finishedNativeCall.get())
        // While the call ran, the job closed nothing and kept the budget.
        assertEquals(listOf(false, false, true), atTheEnd.get())
        assertEquals(JobEvent.Ended(JobOutcome.Cancelled), job.events.toList().last())
        assertEquals(listOf(27_000L), h.storage.saved.map { it.doneMs })
        assertEquals(27_000L, JSONObject(h.storage.checkpointJson!!).getLong("doneMs"))
        assertTrue(h.script.recognizers.single().closed)
        assertTrue(h.script.diarizers.single().closed)
        assertFalse(NativeBudget.isHeld)
        assertFalse(h.storage.marker.exists())
        assertTrue(h.storage.adoptions.isEmpty())
    }

    @Test fun javaOutOfMemoryPausesWithMemoryAndKeepsTheCheckpoint() = runBlocking {
        val h = Harness()
        h.script.beforeDecode = { start -> if (start == 25_000L) throw OutOfMemoryError("test") }
        val (outcome, _) = h.run()
        assertEquals(JobOutcome.Paused(PauseReason.MEMORY), outcome)
        assertEquals(listOf(27_000L), h.storage.saved.map { it.doneMs })
        assertTrue(h.script.recognizers.single().closed)
        assertTrue(h.script.diarizers.single().closed)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun withoutConsentNothingIsInstalledAndNothingIsDecoded() = runBlocking {
        val h = Harness()
        h.models.readyParts = emptySet()
        h.models.consent = false
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.NeedsConsent(ModelPlan.forSpeech(SpeechModel.PARAKEET) { false }.totalBytes), outcome)
        assertTrue(h.models.installs.isEmpty())
        assertTrue(h.audioSource.starts.isEmpty())
        assertTrue(h.storage.saved.isEmpty())
        assertTrue(events.none { it is JobEvent.Downloading })
    }

    @Test fun missingModelsAreInstalledWithConsentAndADownloadFailureFailsTheJob() = runBlocking {
        val installed = Harness()
        installed.models.readyParts = setOf(ModelPart.SPEECH)
        val (outcome, events) = installed.run()
        assertEquals(JobOutcome.Done, outcome)
        assertEquals(listOf(setOf(ModelPart.SPEAKERS, ModelPart.VOICES)), installed.models.installs)
        assertTrue(events.any { it is JobEvent.Downloading && it.progress?.part == ModelPart.SPEAKERS })

        val failed = Harness()
        failed.models.readyParts = emptySet()
        failed.models.outcome = InstallOutcome.Failed(ModelPart.SPEECH, DownloadError.NO_CONNECTION, 1)
        val noConnection = JobFailure.Download(DownloadError.NO_CONNECTION, ModelPart.SPEECH, 1)
        assertEquals(JobOutcome.Failed(noConnection), failed.run().first)
        assertTrue(failed.audioSource.starts.isEmpty())

        // The banner's "Free about N MB" comes from the figure the installer's space check used.
        val full = Harness()
        full.models.readyParts = emptySet()
        full.models.outcome = InstallOutcome.Failed(ModelPart.SPEECH, DownloadError.NOT_ENOUGH_STORAGE, 861L shl 20)
        val noSpace = JobFailure.Download(DownloadError.NOT_ENOUGH_STORAGE, ModelPart.SPEECH, 861L shl 20)
        assertEquals(JobOutcome.Failed(noSpace), full.run().first)
    }

    @Test fun speechOnlyPlanCompletesParakeetWithOptionalModelsMissing() = runBlocking {
        for (speechReady in listOf(false, true)) {
            for (detectorReady in listOf(false, true)) {
                val h = Harness(speechModel = SpeechModel.PARAKEET)
                h.models.readyParts = if (speechReady) setOf(ModelPart.SPEECH) else emptySet()
                h.models.authorizedParts = setOf(ModelPart.SPEECH)
                h.models.detector = detectorReady
                assertEquals(JobOutcome.Done, h.run().first)
                val expected = if (speechReady && detectorReady) emptyList() else listOf(setOf(ModelPart.SPEECH))
                assertEquals(expected, h.models.installs)
                assertFalse(h.models.ready(ModelPart.SPEAKERS))
                assertFalse(h.models.ready(ModelPart.VOICES))
                assertEquals(1, h.storage.adoptions.size)
            }
        }
    }

    @Test fun aStopDuringTheDownloadStopsWaitingAndPauses() = runBlocking {
        val h = Harness()
        h.models.readyParts = emptySet()
        h.models.hang = true
        val job = h.job()
        val running = async(Dispatchers.Default) { h.run(job) }
        assertTrue(h.models.installing.await(10, TimeUnit.SECONDS))
        job.stop(PauseReason.SYSTEM)
        val (outcome, events) = running.await()
        assertEquals(JobOutcome.Paused(PauseReason.SYSTEM), outcome)
        assertTrue(events.any { it is JobEvent.Downloading })
        assertTrue(h.audioSource.starts.isEmpty())
        assertTrue(h.storage.saved.isEmpty())
    }

    @Test fun aMissingSpeechDetectorIsFetchedAgainOnlyOnline() = runBlocking {
        val online = Harness()
        online.models.detector = false
        assertEquals(JobOutcome.Done, online.run().first)
        assertEquals(listOf(setOf(ModelPart.SPEECH)), online.models.installs)

        val offline = Harness()
        offline.models.detector = false
        offline.models.online = false
        val (outcome, events) = offline.run()
        assertEquals(JobOutcome.Done, outcome)
        assertTrue(offline.models.installs.isEmpty())
        assertTrue(events.none { it is JobEvent.Downloading })
    }

    @Test fun audioLongerThanTheLimitFailsBeforeAnyWork() = runBlocking {
        val h = Harness(maxDurationMs = 60_000)
        h.storage.knownMs = 70_000L
        h.models.readyParts = emptySet()
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.LONG)), h.run().first)
        assertTrue("nothing is decoded", h.audioSource.starts.isEmpty())
        assertTrue("nothing is installed", h.models.installs.isEmpty())
        assertTrue(h.storage.saved.isEmpty())
    }

    @Test fun aContainerDurationOverTheLimitFailsAtTheFirstBlock() = runBlocking {
        val h = Harness(maxDurationMs = 60_000)
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.LONG)), h.run().first)
        assertTrue("no window is decoded", h.script.windows.isEmpty())
    }

    /** At the full limits a 36 h recording starts: the duration limit is not the old 2 h cap. */
    @Test fun aLongRecordingIsNotRefusedForItsDuration() = runBlocking {
        val h = Harness()
        h.storage.knownMs = 30 * 3_600_000L
        val outcome = h.run().first
        assertEquals(JobOutcome.Done, outcome)
    }

    /**
     * Words that outgrow the word body of the format code end the job at the window that passes the limit, with the
     * checkpoint of the window before it, and not at the seal.
     */
    @Test fun wordsThatOutgrowTheWordBodyFailAtTheWindowThatPassesTheLimit() = runBlocking {
        val h = Harness(totalMs = 200_000, maxBodyBytes = 4_000)
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.LONG)), outcome)
        assertEquals("the second window passes the limit", listOf(0L, 25_000L), h.script.windows.toList())
        assertEquals(listOf(27_000L), h.storage.saved.map { it.doneMs })
        assertFalse(h.storage.marker.exists())
        assertTrue(events.none { it is JobEvent.NamingClosed })

        // Try again resumes from that checkpoint and fails again at the same window, not after a full run.
        h.script.windows.clear()
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.LONG)), h.run().first)
        assertEquals(listOf(25_000L), h.script.windows.toList())
    }

    private fun speechVad() = object : FrameProbabilityVad {
        override fun probability(frame512: FloatArray) = 0.95f
        override fun reset() = Unit
        override fun close() = Unit
    }

    @Test fun cohereFinalizationCountsEachWordOnceAndRejectsTheFirstOversizedSpan() = runBlocking {
        var reads = 0
        val factory = CohereRecognizers(
            model = { temp.newFile().absolutePath },
            detector = { "fake-vad" },
            runtime = FakeTranscribe(),
            expectedModelSha256 = null,
            openVad = { speechVad() },
        )
        fun harness(limit: Long) = Harness(
            totalMs = 46_000L,
            speechModel = SpeechModel.COHERE_NANO,
            maxBodyBytes = limit,
        ).apply {
            models.readyParts = emptySet()
            recognizerFactory = RecognizerFactory { restored, callbacks ->
                val wrapped = Recognizer.Callbacks(
                    onChunk = callbacks.onChunk,
                    onStage = callbacks.onStage,
                    onCheckpoint = callbacks.onCheckpoint,
                    checkReplayActive = callbacks.checkReplayActive,
                    onProgress = { p ->
                        val counted = object : AbstractList<Word>() {
                            override val size get() = p.words.size
                            override fun get(index: Int): Word {
                                reads++
                                return p.words[index]
                            }
                        }
                        callbacks.onProgress(Parakeet.Progress(p.doneMs, p.totalMs, p.elapsedMs, counted))
                    },
                )
                factory.open(restored, wrapped)
            }
        }

        val (outcome, events) = harness(WordBodyBudget.MAX_BYTES).run()
        assertEquals(JobOutcome.Done, outcome)
        val snapshots = events.filterIsInstance<JobEvent.WindowDone>().map { it.words }
        assertEquals(listOf(15, 30, 45, 46, 46), snapshots.map { it.size })
        assertEquals("the last progress event repeats the final prefix", 46, reads)
        snapshots.forEach { assertEquals(snapshots.last().take(it.size), it) }

        val limited = harness(WordBodyBudget.bytes(snapshots.first()))
        val (failure, limitedEvents) = limited.run()
        assertEquals(JobOutcome.Failed(JobFailure.Processing(Failure.LONG)), failure)
        assertEquals(listOf(15), limitedEvents.filterIsInstance<JobEvent.WindowDone>().map { it.words.size })
        assertEquals(1, limited.storage.saved.last().recognition.cohere?.completedGroups)
        assertFalse(limited.storage.marker.exists())
    }

    @Test fun aCheckpointThatNoLongerMatchesFailsTheJob() = runBlocking {
        val h = Harness()
        h.storage.mismatch = true
        assertEquals(JobOutcome.Failed(JobFailure.CheckpointMismatch), h.run().first)
        assertTrue(h.audioSource.starts.isEmpty())
    }

    @Test fun theJobNeverWritesDocumentOpus() = runBlocking {
        for (autoName in listOf(true, false)) {
            val h = Harness(source = "document.opus", autoNameVoices = autoName)
            // Transcribe again: the note's audio is a sealed document whose speaker "old_a" the user called Anna.
            val document = oldDocument("document.tmp", anna = true)
            File(temp.root, "document.tmp").copyTo(h.audio, overwrite = true)
            h.audio.setLastModified(1_700_000_000_000L)
            h.storage.existing = document
            h.voices.noteVoices = mapOf("old_a" to SpeakerPrint(axis(1), 30.0, null))
            val before = sha256(h.audio) to h.audio.lastModified()

            assertEquals(JobOutcome.Done, h.run().first)

            assertEquals(before, sha256(h.audio) to h.audio.lastModified())
            val sealed = h.sealed()
            assertEquals(2, sealed.variants.size)
            val meeting = { doc: ZirmetoDocument -> doc.manifest!!.getJSONObject("meeting").getString("id") }
            assertEquals(meeting(document), meeting(sealed))
            // The name carries over through the note-local voice; that match is stored as no match, never a live name.
            assertEquals("Anna", sealed.speakerLabel(sp1))
            assertEquals("Anna", h.storage.adoptions.single().labels[sp1])
            assertNull(h.voices.pending.single().prints.getValue(sp1).match)
            assertTrue(h.storage.jobNames.none { sp1 in it.automatic || sp1 in it.live })
        }
    }

    @Test fun freshRunIdsKeepNoteLocalAndSavedVoiceSlots() = runBlocking {
        for (autoName in listOf(true, false)) {
            for (saved in listOf(false, true)) {
                val oldPrefix = "diar_${java.util.UUID.randomUUID()}_"
                val oldId = oldPrefix + "2"
                val prefix = "diar_${java.util.UUID.randomUUID()}_"
                val h = Harness(runPrefix = prefix, autoNameVoices = autoName)
                val target = temp.newFile()
                val words = listOf(Word(oldPrefix + "1", 0, 500, "first"), Word(oldId, 1000, 1500, "hello"))
                val old = ZirmetoDocument.create(
                    FIXTURE_OPUS,
                    Transcript(words),
                    "Meeting",
                    JSONObject().put("x-speakerDiarization", JSONObject()),
                    null,
                    mapOf(oldId to "Anna"),
                    target,
                )
                target.copyTo(h.audio, overwrite = true)
                h.storage.existing = old
                val match = if (saved) Match("saved-anna", 1f, Match.State.CONFIRMED) else null
                h.voices.noteVoices = mapOf(oldId to SpeakerPrint(axis(1), 30.0, match))
                if (saved) h.voices.people = listOf(voice("saved-anna", "Anna", axis(1)))
                assertEquals(JobOutcome.Done, h.run().first)
                assertEquals("Anna", h.sealed().speakerLabel(prefix + "1"))
                assertEquals(1L, h.sealed().speakerColourIndex(prefix + "1"))
                assertEquals(2L, h.sealed().speakerColourIndex(prefix + "2"))
            }
        }
    }

    @Test fun autoNameOffSuggestsNewSavedVoicesWithoutDroppingCarriedNames() = runBlocking {
        val fresh = Harness(autoNameVoices = false)
        fresh.voices.people = listOf(voice("saved-anna", "Anna", axis(1)))
        assertEquals(JobOutcome.Done, fresh.run().first)
        assertEquals("Speaker 1", fresh.sealed().speakerLabel(sp1))
        assertEquals(Match.State.SUGGESTED, fresh.voices.pending.single().prints.getValue(sp1).match?.state)
        assertEquals("saved-anna", fresh.voices.pending.single().prints.getValue(sp1).match?.voiceId)

        val rerun = Harness(source = "document.opus", autoNameVoices = false)
        val old = oldDocument("document-suggest.tmp", anna = true)
        File(temp.root, "document-suggest.tmp").copyTo(rerun.audio, overwrite = true)
        rerun.storage.existing = old
        rerun.voices.noteVoices = mapOf("old_a" to SpeakerPrint(axis(1), 30.0, null))
        rerun.voices.people = listOf(voice("saved-bob", "Bob", axis(2)))
        assertEquals(JobOutcome.Done, rerun.run().first)
        assertEquals("Anna", rerun.sealed().speakerLabel(sp1))
        assertEquals("Speaker 2", rerun.sealed().speakerLabel(sp2))
        assertNull(rerun.voices.pending.single().prints.getValue(sp1).match)
        val bobMatch = rerun.voices.pending.single().prints.getValue(sp2).match
        assertEquals("saved-bob", bobMatch?.voiceId)
        assertEquals(Match.State.SUGGESTED, bobMatch?.state)
    }

    @Test fun firstSeparationAndRerunMergesUseOriginalRunOffsetsWithFreshIds() = runBlocking {
        for (separated in listOf(false, true)) {
            val oldId = "diar_${java.util.UUID.randomUUID()}_1"
            val prefix = "diar_${java.util.UUID.randomUUID()}_"
            val h = Harness(runPrefix = prefix)
            val target = temp.newFile()
            val processing = JSONObject().apply { if (separated) put("x-speakerDiarization", JSONObject()) }
            val old = ZirmetoDocument.create(
                FIXTURE_OPUS,
                Transcript(listOf(Word(oldId, 0, 500, "hello"))),
                "Meeting",
                processing,
                null,
                emptyMap(),
                target,
            )
            target.copyTo(h.audio, overwrite = true)
            h.storage.existing = old
            if (separated) {
                h.script.beforeDecode = { start ->
                    if (start == 50000L) h.storage.names.updateAndGet { it.merge(prefix + "1", prefix + "2") }
                }
            }
            assertEquals(JobOutcome.Done, h.run().first)
            if (separated) {
                assertEquals(2L, h.sealed().speakerColourIndex(prefix + "2"))
                assertEquals(3L, h.sealed().speakerColourIndex(prefix + "3"))
            } else {
                assertEquals(0L, h.sealed().speakerColourIndex(prefix + "1"))
                assertEquals(1L, h.sealed().speakerColourIndex(prefix + "2"))
            }
        }
    }

    @Test fun productionSealWritesTheIndependentCaptureClock() = runBlocking {
        val h = Harness()
        val start = java.time.Instant.parse("2026-11-11T12:00:00Z")
        h.storage.captureStart = start
        assertEquals(JobOutcome.Done, h.run().first)
        val document = h.sealed()
        assertEquals(start, document.meetingTime?.instant)
        assertTrue(document.comments.contains("DATE=$start"))
        assertTrue(document.comments.contains("CASSINI_RECORDED_AT_UTC=$start"))
    }

    @Test fun sharedRetryCasesPublishWordsAndStyleTogether() = runBlocking {
        val file = File("../third_party/zirmeto-ux/vectors/transcription-parity/cohere-policy-vectors.json")
        val cases = JSONObject(file.readText()).getJSONArray("retryCases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val h = Harness(source = "document.opus", speechModel = SpeechModel.COHERE_NANO)
            val facts = io.codemyriad.zirmeto.core.format.WritingDownFacts(
                50,
                false,
                CohereFinalProfile.VAD_FINAL,
                false,
                1,
                transcriptStyle = TranscriptStyle.parse(case.getString("prior")),
            )
            val prior = Transcript(listOf(Word("old", 0, 500, "prior")))
            val bytes = ZirmetoDocument.create(h.audio.readBytes(), prior, "Test", JSONObject(), writingDown = facts)
            h.audio.writeBytes(bytes)
            h.storage.existing = ZirmetoDocument.read(h.audio)
            val job = h.job()
            when (case.getString("outcome")) {
                "cancel" -> h.storage.duringSeal = { job.stop() }
                "failure" -> h.storage.duringSeal = { throw java.io.IOException("write refused") }
            }
            val result = h.run(job).first
            val success = case.getString("expectedWords") == "new"
            assertEquals(success, result == JobOutcome.Done)
            val doc = if (success) h.sealed() else ZirmetoDocument.read(h.audio)
            assertEquals(case.getString("expectedStyle"), doc.transcriptStyle()?.wire)
            assertEquals(!success, doc.selected(null)!!.transcript!!.words == prior.words)
            if (!success) assertFalse(h.storage.marker.exists())
        }
    }

    @Test fun transcribeAgainOnAStaleDocumentSealsAFreshDocument() = runBlocking {
        val h = Harness(source = "document.opus")
        val old = oldDocument("old.tmp", anna = true)
        File(temp.root, "old.tmp").copyTo(h.audio, overwrite = true)
        val before = sha256(h.audio)
        // The audio changed under the transcript: it can not take a new variant (features.md section 6).
        old.manifest!!.getJSONObject("meeting").put("recordedAtLocal", "2026-11-11T13:00:00")
        h.storage.captureStart = java.time.Instant.parse("2026-11-11T12:00:00Z")
        h.storage.existing = old.copy(state = "stale-audio")
        h.voices.noteVoices = mapOf("old_a" to SpeakerPrint(axis(1), 30.0, null))

        assertEquals(JobOutcome.Done, h.run().first)

        assertEquals(before, sha256(h.audio))
        val sealed = h.sealed()
        assertEquals(1, sealed.variants.size)
        val freshMeeting = checkNotNull(sealed.manifest).getJSONObject("meeting")
        assertFalse(freshMeeting.has("recordedAtLocal"))
        assertFalse(freshMeeting.has("recordedAtUtc"))
        assertNull(sealed.meetingTime)
        assertEquals(70, sealed.selected(null)!!.transcript!!.words.size)
        val meeting = { doc: ZirmetoDocument -> doc.manifest!!.getJSONObject("meeting").getString("id") }
        assertNotEquals(meeting(old), meeting(sealed))
        // No old transcript body or manifest stays beside the new one, and names do not carry over.
        val bodies = sealed.comments.filter { it.startsWith("CASSINI_TX_WORDS_PAYLOAD_000=") }
        assertEquals(1, bodies.size)
        assertEquals(1, sealed.comments.count { it.startsWith("CASSINI_PAYLOAD_000=") })
        assertEquals("Speaker 1", sealed.speakerLabel(sp1))
        assertTrue(sealed.comments.any { it.startsWith("TITLE=") })
    }

    @Test fun aFreshDocumentKeepsTheExtensionsOfTheStaleOneVerbatim() = runBlocking {
        // D53.2: `x` is never dropped, notes from a stale-audio source included; trust is computed again.
        val h = Harness(source = "document.opus")
        val notes = JSONArray().put(JSONObject().put("text", "Ricorda"))
        val x = JSONObject().put("gocassini.com", JSONObject().put("notes", notes))
        val old = ZirmetoDocument.create(
            FIXTURE_OPUS,
            Transcript(listOf(Word("old_a", 0, 500, "hello"))),
            "Weekly sync",
            JSONObject(),
            null,
            emptyMap(),
            File(temp.root, "old-x.opus"),
            x,
        )
        File(temp.root, "old-x.opus").copyTo(h.audio, overwrite = true)
        h.storage.existing = old.copy(state = "stale-audio")

        assertEquals(JobOutcome.Done, h.run().first)

        val sealed = h.sealed()
        assertEquals("ok", sealed.state)
        assertTrue(sameJson(x, sealed.manifest!!.getJSONObject("x")))
    }

    @Test fun replacingStaleAudioPreservesOpaqueExtensionValues() = runBlocking {
        val values = listOf("private", 42, JSONArray().put("kept"), JSONObject.NULL)
        for ((index, value) in values.withIndex()) {
            val h = Harness(source = "document.opus")
            val old = oldDocument("opaque-$index.tmp")
            File(temp.root, "opaque-$index.tmp").copyTo(h.audio, overwrite = true)
            requireNotNull(old.manifest).put("x", value)
            h.storage.existing = old.copy(state = "stale-audio")
            assertEquals(JobOutcome.Done, h.run().first)
            val manifest = requireNotNull(h.sealed().manifest)
            assertTrue(sameJson(value, manifest.get("x")))
        }
    }

    @Test fun transcribeAgainOnAnUnverifiedOrNewerDocumentIsRefusedBeforeAnyWork() = runBlocking {
        for (state in listOf(DocumentState.UNVERIFIED, DocumentState.UNKNOWN_FORMAT)) {
            val h = Harness(source = "document.opus")
            val old = oldDocument("old-${state.name}.tmp")
            File(temp.root, "old-${state.name}.tmp").copyTo(h.audio, overwrite = true)
            h.storage.existing = old.copy(state = state.code)
            val before = sha256(h.audio)

            val outcome = h.run().first

            assertEquals(JobOutcome.Failed(JobFailure.DocumentRefused(state)), outcome)
            assertEquals("DOCUMENT_${state.name}", (outcome as JobOutcome.Failed).failure.code)
            assertTrue(h.audioSource.starts.isEmpty())
            assertTrue(h.storage.saved.isEmpty())
            assertFalse(File(h.storage.work, "sealed.opus").exists())
            assertTrue(h.storage.adoptions.isEmpty())
            assertEquals(before, sha256(h.audio))
        }
    }

    @Test fun aDocumentThatBecomesUnverifiedBeforeTheSealIsNotReplaced() = runBlocking {
        val h = Harness()
        val other = oldDocument("other.tmp")
        h.storage.duringSeal = { h.storage.existing = other.copy(state = DocumentState.UNVERIFIED.code) }

        assertEquals(JobOutcome.Failed(JobFailure.DocumentRefused(DocumentState.UNVERIFIED)), h.run().first)
        assertFalse(h.storage.marker.exists())
        assertFalse(File(h.storage.work, "sealed.opus").exists())
        assertNotNull(h.storage.checkpointJson)
    }

    @Test fun aCrashAfterTheMarkerLeavesAnAdoptableState() = runBlocking {
        val h = Harness()
        h.voices.people = listOf(voice("marco", "Marco", axis(2)))
        h.storage.adoptFailure = IOException("Process died")
        val (outcome, _) = h.run()
        // Never FAILED (architecture section 5.3): the coordinator finishes adopt.
        assertEquals(JobOutcome.AdoptPending, outcome)
        assertTrue(h.storage.marker.isFile)
        val sealed = ZirmetoDocument.read(File(h.storage.work, "sealed.opus"))
        assertEquals("ok", sealed.state)
        assertEquals(70, sealed.selected(null)!!.transcript!!.words.size)
        // The pending prints are complete before the marker; the checkpoint stays for a re-seal if adopt cannot finish.
        assertEquals(listOf("pending", "marker", "adopt"), h.log.takeLast(3))
        assertEquals(sealed.defaultId, h.voices.pending.single().variantId)
        assertEquals(3L, h.voices.pending.single().generation)
        // The marker gets the verified document, so adopt does not read and hash the file again.
        val marked = h.storage.markedDocument!!
        assertEquals("ok", marked.state)
        assertEquals(sealed.defaultId, marked.defaultId)
        assertEquals(sealed.selected(null)!!.transcript, marked.selected(null)!!.transcript)
        assertNotNull(h.storage.checkpointJson)
    }

    @Test fun aStopDuringFinalizationDeletesOnlyTheSealedFileAndKeepsTheCheckpoint() = runBlocking {
        val h = Harness()
        val job = h.job()
        h.storage.duringSeal = { job.stop() }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(job).first)
        assertFalse(File(h.storage.work, "sealed.opus").exists())
        assertFalse(h.storage.marker.exists())
        assertEquals(70_000L, JSONObject(h.storage.checkpointJson!!).getLong("doneMs"))
        assertTrue(h.storage.adoptions.isEmpty())
        assertFalse(File(h.noteDir, "document.opus").exists())

        // Naming is open again while the note is paused: a rename from the UI is accepted and kept by the resume.
        assertFalse(h.storage.namingClosed)
        h.storage.mutateNames("note-1") { it.rename(sp1, "Chiara") }

        // Resuming the complete checkpoint decodes nothing again.
        h.storage.duringSeal = {}
        assertEquals(JobOutcome.Done, h.run().first)
        assertEquals(listOf(0L, 25_000L, 50_000L), h.script.windows)
        assertEquals(1, h.storage.adoptions.size)
        assertEquals("Chiara", h.storage.adoptions.single().labels[sp1])
    }

    @Test fun aStopAfterTheMarkerLeavesNoStalePendingPrintsForTheNextRun() = runBlocking {
        val h = Harness()
        h.voices.people = listOf(voice("marco", "Marco", axis(2)))
        val job = h.job()
        h.storage.afterMarker = { job.stop() }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(job).first)
        assertFalse(h.storage.marker.exists())
        assertFalse(h.storage.namingClosed)
        assertNotNull(h.voices.pendingFile)

        // The resumed run gets no prints: the earlier run's pending file must not reach its adopt.
        h.storage.afterMarker = {}
        h.script.beforePrints = { error("Voiceprint model removed") }
        assertEquals(JobOutcome.Done, h.run().first)
        assertNull(h.voices.pendingFile)
        assertEquals(listOf("discard pending", "marker", "adopt"), h.log.takeLast(3))
    }

    @Test fun aNotLucaArrivingDuringAWindowIsNotOverwrittenByTheJob() = runBlocking {
        val h = Harness()
        h.voices.people = listOf(voice("luca", "Luca", near(1, 0.6f)))
        // The second print extraction is the next live match (in the last window): the user answers "Not Luca" while it
        // runs, after the job read the names and before it writes its result.
        h.script.beforePrints = { call ->
            if (call == 2) {
                assertEquals(Match.State.SUGGESTED, h.storage.names.get().live[sp1]?.state)
                h.storage.names.updateAndGet { it.reject(sp1, "luca", "Luca") }
            }
        }
        assertEquals(JobOutcome.Done, h.run().first)
        val names = h.storage.names.get()
        assertEquals(setOf("luca"), names.rejected[sp1])
        assertNull(names.live[sp1])
        assertTrue(h.storage.jobNames.size >= 3)
        assertTrue(h.storage.jobNames.drop(2).all { it.rejected[sp1] == setOf("luca") && it.live[sp1] == null })
    }

    @Test fun aVoiceForgottenDuringTheRunIsNotRecognisedAgain() = runBlocking {
        val h = Harness()
        val marco = voice("marco", "Marco", axis(2))
        h.voices.people = listOf(voice("luca", "Luca", axis(1)), marco)
        val forgottenAt = AtomicLong(-1)
        h.script.beforeDecode = { start ->
            if (start == 25_000L) {
                // VoiceRepository.forget: the person goes, and every draft loses their live and automatic entries.
                h.voices.people = listOf(marco)
                h.storage.names.updateAndGet { names ->
                    names.copy(
                        automatic = names.automatic.filterValues { it != "Luca" },
                        live = names.live.filterValues { it.voiceId != "luca" },
                    )
                }
                forgottenAt.set(h.storage.jobNames.size.toLong())
            }
        }
        assertEquals(JobOutcome.Done, h.run().first)
        val before = h.storage.jobNames.take(forgottenAt.get().toInt())
        assertTrue(before.any { it.automatic[sp1] == "Luca" })
        val later = h.storage.jobNames.drop(forgottenAt.get().toInt())
        assertTrue(later.isNotEmpty())
        assertTrue(later.all { sp1 !in it.automatic && it.live[sp1]?.voiceId != "luca" })
        assertEquals("Speaker 1", h.storage.adoptions.single().labels[sp1])
        assertEquals("Marco", h.storage.adoptions.single().labels[sp2])
        assertEquals("Speaker 1", h.sealed().speakerLabel(sp1))
        assertNull(h.voices.pending.single().prints.getValue(sp1).match)
    }

    @Test fun forgetEveryoneDuringTheRunDropsTheSavedVoices() = runBlocking {
        val h = Harness()
        h.voices.people = listOf(voice("luca", "Luca", axis(1)))
        h.script.beforeDecode = { start -> if (start == 50_000L) h.voices.generation = 4L }
        assertEquals(JobOutcome.Done, h.run().first)
        assertEquals("Speaker 1", h.storage.adoptions.single().labels[sp1])
        // Adopt drops these prints: they carry the generation of step 1.
        assertEquals(3L, h.voices.pending.single().generation)
    }

    @Test fun aRejectedVoiceIsNeverSuggestedAgain() = runBlocking {
        val h = Harness()
        h.voices.people = listOf(voice("luca", "Luca", near(1, 0.6f)))
        val rejectedAt = AtomicLong(-1)
        h.script.beforeDecode = { start ->
            if (start == 25_000L) {
                h.storage.names.updateAndGet { it.reject(sp1, "luca", "Luca") }
                rejectedAt.set(h.storage.jobNames.size.toLong())
            }
        }
        assertEquals(JobOutcome.Done, h.run().first)
        val later = h.storage.jobNames.drop(rejectedAt.get().toInt())
        assertTrue(later.isNotEmpty())
        assertTrue(later.all { it.live[sp1]?.voiceId != "luca" })
        // Nor in the final matching: the print is stored without a match and the label stays a placeholder.
        assertNull(h.voices.pending.single().prints.getValue(sp1).match)
        assertEquals("Speaker 1", h.storage.adoptions.single().labels[sp1])
    }

    @Test fun labelsFollowDraftNameThenAutoMatchThenPlaceholder() = runBlocking {
        val h = Harness()
        h.voices.people = listOf(voice("marco", "Marco", axis(2)), voice("luca", "Luca", axis(1)))
        h.script.beforeDecode = { start ->
            if (start == 25_000L) h.storage.names.updateAndGet { it.rename(sp1, "Chiara") }
        }
        assertEquals(JobOutcome.Done, h.run().first)
        val labels = h.storage.adoptions.single().labels
        assertEquals(mapOf(sp1 to "Chiara", sp2 to "Marco", sp3 to "Speaker 3"), labels)
        assertEquals("Marco", h.storage.jobNames.last().automatic[sp2])
        val sealed = h.sealed()
        assertEquals(labels, listOf(sp1, sp2, sp3).associateWith { sealed.speakerLabel(it) })
    }

    /** Within each window, the words and the speakers both wait until the other has started. */
    private fun Harness.requireOverlap() {
        val meet = CyclicBarrier(2)
        script.beforeSpeakers = { meet.await(10, TimeUnit.SECONDS) }
        script.beforeDecode = { meet.await(10, TimeUnit.SECONDS) }
    }

    @Test fun speakersFoundDuringTheWordsGiveTheSameNoteAndCheckpoints() = runBlocking {
        val turns = Harness().also { assertEquals(JobOutcome.Done, it.run().first) }
        val together = Harness(together = true).also { it.requireOverlap() }
        assertEquals(JobOutcome.Done, together.run().first)

        assertEquals(turns.sealed().selected(null)!!.transcript, together.sealed().selected(null)!!.transcript)
        assertTrue(sameJson(turns.provenance(), together.provenance()))
        val states = { h: Harness ->
            h.storage.saved.map { state -> listOf(state.doneMs, state.positionSamples, state.diarizer!!.turns) }
        }
        assertEquals(states(turns), states(together))
        assertEquals(turns.script.diarizers.single().overlaps, together.script.diarizers.single().overlaps)
        assertTrue(together.script.diarizers.single().closed)
        assertEquals(0L to 1L, turns.script.besideWords.get() to together.script.besideWords.get())
    }

    @Test fun cohereOpensTheSpeakerModelForSharedCoresToo() = runBlocking {
        for (together in listOf(false, true)) {
            val h = Harness(speechModel = SpeechModel.COHERE_NANO, totalMs = 6_000L, together = together)
            assertEquals(JobOutcome.Done, h.run().first)
            assertEquals(if (together) 1L else 0L, h.script.besideWords.get())
        }
    }

    @Test fun thePolicyMayChangeBetweenWindows() = runBlocking {
        val expected = Harness().also { assertEquals(JobOutcome.Done, it.run().first) }
        val h = Harness(together = true)
        // Together, in turns, together.
        h.script.beforeDecode = { start -> h.together = start != 0L }
        assertEquals(JobOutcome.Done, h.run().first)
        assertEquals(expected.sealed().selected(null)!!.transcript, h.sealed().selected(null)!!.transcript)
        assertEquals(expected.script.diarizers.single().overlaps, h.script.diarizers.single().overlaps)
    }

    @Test fun runningOutOfMemoryBesideTheWordsPausesAndKeepsTheCheckpoint() = runBlocking {
        val h = Harness(together = true)
        h.script.beforeSpeakers = { start -> if (start == 25_000L) throw OutOfMemoryError("speakers") }
        assertEquals(JobOutcome.Paused(PauseReason.MEMORY), h.run().first)
        assertEquals(listOf(27_000L), h.storage.saved.map { it.doneMs })
        assertTrue(h.script.diarizers.single().closed)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun aStopWithSpeakersDuringTheWordsResumesToTheSameNote() = runBlocking {
        val whole = Harness().also { assertEquals(JobOutcome.Done, it.run().first) }
        val h = Harness(together = true)
        val job = h.job()
        h.script.beforeDecode = { start -> if (start == 25_000L) job.stop() }
        assertEquals(JobOutcome.Paused(PauseReason.USER), h.run(job).first)
        assertEquals(52_000L, h.storage.saved.last().doneMs)
        assertTrue(h.script.diarizers.single().closed)
        h.requireOverlap()
        assertEquals(JobOutcome.Done, h.run().first)
        assertEquals(listOf(0L, 25_000L, 50_000L), h.script.windows)
        assertEquals(whole.sealed().selected(null)!!.transcript, h.sealed().selected(null)!!.transcript)
    }

    @Test fun cancellingTheWordsWaitsForTheSpeakersBeforeReleasingThem() {
        val neverDecoded = CountDownLatch(1)
        try {
            speakersOutliveTheWords(JobOutcome.Cancelled, cancel = true) {
                try {
                    neverDecoded.await()
                } catch (_: InterruptedException) {
                    throw UserFacingException(Failure.CANCELLED)
                }
            }
        } finally {
            neverDecoded.countDown()
        }
    }

    @Test fun runningOutOfMemoryInTheWordsWaitsForTheSpeakersBeforeReleasingThem() {
        val expected = JobOutcome.Paused(PauseReason.MEMORY)
        speakersOutliveTheWords(expected, cancel = false) { throw OutOfMemoryError("words") }
    }

    /** [words] ends the second window, on request of [cancel] or by itself, inside a speaker call of that window. */
    private fun speakersOutliveTheWords(expected: JobOutcome, cancel: Boolean, words: () -> Unit) = runBlocking {
        val h = Harness(together = true)
        val bothRun = CyclicBarrier(3)
        val wordsEnded = CountDownLatch(1)
        val returnFromNative = Semaphore(0)
        val closedDuringCall = AtomicBoolean()
        h.script.beforeSpeakers = { start ->
            if (start == 25_000L) {
                bothRun.await(10, TimeUnit.SECONDS)
                returnFromNative.acquireUninterruptibly()
                closedDuringCall.set(h.script.diarizers.single().closed || !NativeBudget.isHeld)
            }
        }
        h.script.beforeDecode = { start ->
            if (start == 25_000L) {
                bothRun.await(10, TimeUnit.SECONDS)
                try {
                    words()
                } finally {
                    wordsEnded.countDown()
                }
            }
        }
        val job = h.job()
        val running = async(Dispatchers.Default) { job.run() }
        try {
            bothRun.await(10, TimeUnit.SECONDS)
            if (cancel) running.cancel()
            assertTrue(wordsEnded.await(10, TimeUnit.SECONDS))
            assertFalse(h.script.diarizers.single().closed)
            assertTrue(NativeBudget.isHeld)
        } finally {
            returnFromNative.release()
        }
        withTimeout(10_000) { running.join() }
        assertFalse(closedDuringCall.get())
        assertEquals(JobEvent.Ended(expected), job.events.toList().last())
        assertEquals(listOf(27_000L), h.storage.saved.map { it.doneMs })
        assertTrue(h.script.diarizers.single().closed)
        assertFalse(NativeBudget.isHeld)
    }

    @Test fun aDiarizerFailureDegradesToOneVoice() = degradesToOneVoice(together = false)

    @Test fun aDiarizerFailureDuringTheWordsDegradesToOneVoice() = degradesToOneVoice(together = true)

    private fun degradesToOneVoice(together: Boolean) = runBlocking {
        val h = Harness(together = together)
        h.script.diarizerFailsFrom = 25_000L
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.Done, outcome)
        assertTrue(JobEvent.SpeakersUnavailable in events)
        assertTrue(h.storage.saved.last().speakerFailure)
        val words = h.sealed().selected(null)!!.transcript!!.words
        assertTrue(words.filter { it.startMs >= 30_000 }.all { it.speaker == sp1 })
        // The first window was told apart, so its speakers stay: the record is sealed and matching still runs
        // (0.1.0). Only a failure at the first window leaves the note "All words shown as one voice".
        assertTrue(words.filter { it.endMs <= 25_000 }.map { it.speaker }.distinct().size > 1)
        assertTrue(h.provenance().has("x-speakerDiarization"))
        assertTrue(JobEvent.NamingClosed(true) in events)
        assertTrue(events.any { it is JobEvent.StageChanged && it.stage == Stage.MATCHING })
    }

    @Test fun aDiarizerFailureAtTheFirstWindowSealsOneVoiceWithoutTheRecord() = runBlocking {
        val h = Harness()
        h.script.diarizerFailsFrom = 0L
        val (outcome, events) = h.run()
        assertEquals(JobOutcome.Done, outcome)
        assertTrue(h.sealed().selected(null)!!.transcript!!.words.all { it.speaker == sp1 })
        assertFalse(h.provenance().has("x-speakerDiarization"))
        assertTrue(JobEvent.NamingClosed(false) in events)
        assertTrue(events.none { it is JobEvent.StageChanged && it.stage == Stage.MATCHING })
    }

    @Test fun provenanceEqualsThe010Record() = runBlocking {
        val h = Harness()
        val people = listOf(voice("marco", "Marco", axis(2)), voice("luca", "Luca", near(1, 0.6f)))
        h.voices.people = people
        // A draft merge, so the record also carries x-speakerMerges.
        h.script.beforeDecode = { start ->
            if (start == 50_000L) h.storage.names.updateAndGet { it.merge(sp3, sp1) }
        }
        assertEquals(JobOutcome.Done, h.run().first)
        val merges = mapOf(sp3 to sp1)
        val transcript = h.sealed().selected(null)!!.transcript!!
        val diarizer = h.script.diarizers.single()
        val computed = h.script.lastPrints
        val golden = Golden010.provenance(
            transcript = transcript,
            elapsed = h.script.recognizers.single().inferenceMs,
            segmentation = h.script.recognizers.single().segmentation,
            resumedDoneMs = null,
            turns = diarizer.turns,
            diarizationMs = diarizer.elapsedMs,
            computed = computed,
            knownVoices = people,
            voiceprintReady = true,
            merges = merges,
        )
        val actual = h.provenance()
        assertTrue("expected $golden\nactual   $actual", sameJson(golden, actual))
        assertTrue(listOf("x-speakerMerges", "x-speakerIdentification", "x-speakerDiarization").all(actual::has))
        assertEquals(Golden010.labels(transcript, emptyMap(), computed, people), h.storage.adoptions.single().labels)
    }

    @Test fun provenanceWithoutTheDiarizerEqualsThe010Record() = runBlocking {
        val h = Harness()
        h.models.readyParts = setOf(ModelPart.SPEECH)
        h.models.outcome = InstallOutcome.Installed(skipped = setOf(ModelPart.SPEAKERS, ModelPart.VOICES))
        assertEquals(JobOutcome.Done, h.run().first)
        val transcript = h.sealed().selected(null)!!.transcript!!
        assertTrue(transcript.words.all { it.speaker == sp1 })
        val golden = Golden010.provenance(
            transcript = transcript,
            elapsed = h.script.recognizers.single().inferenceMs,
            segmentation = h.script.recognizers.single().segmentation,
            resumedDoneMs = null,
            turns = null,
            diarizationMs = 0,
            computed = emptyMap(),
            knownVoices = emptyList(),
            voiceprintReady = false,
            merges = emptyMap(),
        )
        val actual = h.provenance()
        assertTrue("expected $golden\nactual   $actual", sameJson(golden, actual))
        assertTrue(h.script.diarizers.isEmpty())
    }

    @Test fun theTrackerTurnsTheJobEventsIntoMonotonicProgress() {
        val events = runBlocking { Harness().run().second }
        runTest {
            val channel = Channel<JobEvent>(Channel.UNLIMITED)
            val tracker = ProgressTracker(
                DraftSources({ CheckpointNames(emptyMap(), emptyMap()) }, { emptyMap() }, { "Speaker $it" }),
                finalizationMs = 0,
                battery = { null },
                clock = { testScheduler.currentTime },
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            val outcome = backgroundScope.async { tracker.run(channel) }
            val seen = mutableListOf<RunningProgress>()
            events.forEach { event ->
                advanceTimeBy(700)
                channel.trySend(event)
                runCurrent()
                (tracker.phase.value as? JobPhase.Transcribing)?.let { seen += it.progress }
            }
            channel.close()
            assertEquals(JobOutcome.Done, outcome.await())
            val percents = seen.mapNotNull { it.percent }
            assertEquals(percents.sorted(), percents)
            assertEquals(seen.map { it.step }.sorted(), seen.map { it.step })
            assertEquals(100, seen.last().percent)
            assertEquals(70, seen.last().words)
            assertTrue(seen.dropLast(1).all { (it.percent ?: 0) <= 99 })
            val headlines = seen.map { it.headline }.distinct()
            assertTrue(headlines.toString(), ProgressHeadline.FINDING_WORDS_AND_SPEAKERS in headlines)
            assertTrue(headlines.toString(), ProgressHeadline.SAVING in headlines)
            val firstWords = headlines.indexOf(ProgressHeadline.FINDING_WORDS_AND_SPEAKERS)
            assertTrue(ProgressHeadline.READING_AUDIO !in headlines.drop(firstWords))
            assertFalse(seen.last().matchingSkipped)
        }
    }

    // ------------------------------------------------------------------------------------------------------------

    /**
     * One note and its fakes. With [recordSyncs] the log also records each fsync ("sync clips.pcm",
     * "sync audio.opus.part", "sync sealed.opus") in order with the checkpoints and the marker.
     */
    @Suppress("LongParameterList") // One optional test input per job constraint.
    private inner class Harness(
        source: String = "capture.opus",
        totalMs: Long = 70_000,
        reportsTotal: Boolean = true,
        recordSyncs: Boolean = false,
        private val speechModel: SpeechModel = SpeechModel.PARAKEET,
        private val maxDurationMs: Long = Limits.MAX_TRANSCRIBE_MS,
        private val maxBodyBytes: Long = WordBodyBudget.MAX_BYTES,
        private val runPrefix: String = "diar_test_",
        private val autoNameVoices: Boolean = true,
        @Volatile var together: Boolean = false,
    ) {
        val noteDir: File = temp.newFolder("notes-$source-${System.nanoTime()}", "note-1")
        val audio = File(noteDir, source)
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val script = Script()
        val modelLoaded = CountDownLatch(1)

        @Volatile var beforeSpeakerPolicy: () -> Unit = {}

        @Volatile var lowMemory = false

        @Volatile var beforeSpeakerOpen: () -> Unit = {}

        var recognizerFactory: RecognizerFactory? = null
        var audioOverride: AudioSource? = null
        val importChoices = mutableListOf<Boolean>()
        val storage = FakeStorage(noteDir, audio, log)
        val voices = FakeVoices(log)
        val models = FakeModels()
        val audioSource = FakeAudio(totalMs, reportsTotal)
        private val syncLog = log.takeIf { recordSyncs }
        private val clock = AtomicLong(1_000_000_000L)
        private val engines = JobEngines(
            recognizers = { restored, callbacks ->
                recognizerFactory?.open(restored, callbacks)
                    ?: FakeRecognizer(restored, callbacks, script).also { script.recognizers += it }
            },
            diarizers = object : DiarizerFactory {
                override val duringWords: Boolean
                    get() {
                        beforeSpeakerPolicy()
                        return together
                    }

                override fun open(restored: DiarizerState?) =
                    FakeDiarizer(restored, script).also { script.diarizers += it }

                override fun openBesideWords(restored: DiarizerState?): StreamingDiarizer {
                    script.besideWords.incrementAndGet()
                    beforeSpeakerOpen()
                    return open(restored).also { modelLoaded.countDown() }
                }
            },
            prints = FakePrints(script),
            audio = object : AudioSource {
                override fun withOpusImport(choice: OpusImport): AudioSource {
                    importChoices += choice.native
                    return (audioOverride ?: audioSource).withOpusImport(choice)
                }

                override fun stream(
                    file: File,
                    startSample: Long,
                    onSamples: (FloatArray, Int) -> Unit,
                    onProgress: (Long, Long?) -> Unit,
                ): Long = (audioOverride ?: audioSource).stream(file, startSample, onSamples, onProgress)
            },
            encoders = { file, restored -> FakeSink(file, restored, syncLog).also { script.sinks += it } },
        )

        init {
            if (source.endsWith(".opus")) {
                FIXTURE_OPUS.copyTo(audio)
            } else {
                audio.writeBytes(ByteArray(64) { it.toByte() })
            }
        }

        fun job() = TranscriptionJob(
            "note-1",
            storage,
            voices,
            models,
            engines,
            JobEnvironment(
                placeholderLabel = { "Speaker $it" },
                inference = inference,
                io = Dispatchers.IO,
                nanoTime = { clock.addAndGet(1_000_000L) },
                lowMemory = { lowMemory },
                speakerPrefix = { runPrefix },
                warn = { _, _ -> },
                syncFile = { file, sync ->
                    sync()
                    syncLog?.add("sync ${file.name}")
                },
                maxDurationMs = maxDurationMs,
                maxBodyBytes = maxBodyBytes,
            ),
            speechModel,
            autoNameVoices,
        )

        suspend fun run(job: TranscriptionJob = job()): Pair<JobOutcome, List<JobEvent>> {
            val outcome = withTimeout(60_000) { job.run() }
            return outcome to job.events.toList()
        }

        fun sealed(): ZirmetoDocument =
            ZirmetoDocument.read(File(storage.work, "sealed.opus")).also { assertEquals("ok", it.state) }

        fun provenance(): JSONObject {
            val document = sealed()
            val speech = document.manifest!!.getJSONObject("provenance").getJSONObject("speechToText")
            return speech.getJSONObject(document.defaultId!!)
        }
    }

    /** A sealed document of one word by "old_a" (called Anna when [anna]), written as [name] in the temp folder. */
    private fun oldDocument(name: String, anna: Boolean = false): ZirmetoDocument = ZirmetoDocument.create(
        FIXTURE_OPUS,
        Transcript(listOf(Word("old_a", 0, 500, "hello"))),
        "Weekly sync",
        JSONObject().put("source", "test"),
        null,
        if (anna) mapOf("old_a" to "Anna") else emptyMap(),
        File(temp.root, name),
    )

    /** Order-insensitive structural equality; the android.jar org.json the tests compile against has no `similar`. */
    private fun sameJson(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> {
            val keys = a.keys().asSequence().toSet()
            keys == b.keys().asSequence().toSet() && keys.all { sameJson(a.get(it), b.get(it)) }
        }
        a is org.json.JSONArray && b is org.json.JSONArray ->
            a.length() == b.length() && (0 until a.length()).all { sameJson(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toString() == b.toString() || a.toDouble() == b.toDouble()
        else -> a == b
    }

    private fun sha256(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val COHERE_BLOCK = 4_000L

        /** Two phrases have closed, and only the first has the audio after it that its speakers may need. */
        const val COHERE_GATE = 45L * Limits.ASR_RATE
    }
}
