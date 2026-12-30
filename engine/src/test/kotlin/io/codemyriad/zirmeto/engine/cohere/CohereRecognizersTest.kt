package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.asr.CohereSegmentKey
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.core.asr.FileCohereRawCache
import io.codemyriad.zirmeto.core.asr.IncrementalState
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.checkpoint.SpeechGateState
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
import io.codemyriad.zirmeto.engine.job.SpeechTrack
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.Job
import org.json.JSONObject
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Cohere Transcribe 2 Nano through the job's recognizer seam (D-1341): the same incremental windows as Parakeet, with
 * [FakeTranscribe] standing in for transcribe.cpp, so the words land on the recording clock without a native library.
 */
@Suppress("LargeClass") // One test per rule of the seam, sharing the fakes.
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
                mayDecodeAhead = if (ahead) ({ true }) else null,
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

    @Test fun aPhoneThatChoosesItsEncoderByTheRemainingSpeechReadsEverythingFirst() {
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
                gpu
            },
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
            mayDecodeAhead = { true },
        )
        val audio = voiced(100)
        factory.open(null, callbacks).use {
            feed(it, audio)
            assertEquals(emptyList<Long>(), chunks)
            assertNull(gpu.opened)
            it.finish(100_000)
        }
        assertNull(cpu.opened)
        assertEquals(listOf(gpu.runs.sumOf { it.size.toLong() }), choices)
    }

    @Test fun takingTurnsWithTheReaderGivesTheSameWordsFromTheSamePhrases() {
        val audio = FloatArray(100 * RATE) { (it % 397) / 512f }
        val results = listOf<(() -> Boolean)?>(null, { false }).map { mayDecodeAhead ->
            val runtime = FakeTranscribe()
            chunks.clear()
            val transcript = whileReading(runtime, audio, mayDecodeAhead).open(null, callbacks).use {
                feed(it, audio)
                it.finish(100_000)
            }
            Triple(transcript, chunks.toList(), runtime.runs.map { CohereSegmentKey.pcmSha256(it) })
        }
        assertEquals(results.first(), results.last())
    }

    @Suppress("LongMethod") // One overlapped run, then a resume from each of its checkpoints.
    @Test
    fun everyCheckpointOfAnOverlappedReadResumesWithoutRepeatingAPhrase() {
        val audio = FloatArray(100 * RATE) { (it % 397) / 512f }
        val before = FakeTranscribe()
        val expected = whileReading(before, audio, null).open(null, callbacks).use {
            feed(it, audio)
            it.finish(100_000)
        }
        val starts = chunks.toList()
        chunks.clear()

        val second = CountDownLatch(2)
        val saved = mutableListOf<RecognitionState>()
        var open: Recognizer? = null
        val saving = Recognizer.Callbacks(
            callbacks.onChunk,
            callbacks.onStage,
            callbacks.onProgress,
            // Through the codec, as a new process reads it.
            onCheckpoint = {
                val json = CheckpointState.json(checkNotNull(open).checkpoint()).toString()
                saved += CheckpointState.recognition(JSONObject(json))
            },
        )
        val runtime = FakeTranscribe(onRun = second::countDown)
        val overlapped = whileReading(runtime, audio) { true }.open(null, saving).use {
            open = it
            feed(it, audio, until = GATE)
            // The decoder takes the second phrase only when it is done with the first.
            assertTrue(second.await(10, TimeUnit.SECONDS))
            feed(it, audio, GATE, GATE + BLOCK)
            assertEquals(listOf(0L), chunks)
            assertEquals(1, saved.size)
            feed(it, audio, GATE + BLOCK)
            it.finish(100_000)
        }
        assertEquals(expected, overlapped)
        assertEquals(starts, chunks)
        val hashes = before.runs.map { CohereSegmentKey.pcmSha256(it) }
        assertEquals(hashes, runtime.runs.map { CohereSegmentKey.pcmSha256(it) })
        assertEquals((1..starts.size).toList(), saved.map { it.cohere!!.completedGroups })
        assertTrue(saved.first().chunks.end <= GATE + BLOCK)

        for (state in saved) {
            val rest = FakeTranscribe()
            val resumed = whileReading(rest, audio) { true }.open(state, callbacks).use {
                feed(it, audio, it.positionSamples.toInt())
                it.finish(100_000)
            }
            assertEquals(expected, resumed)
            assertEquals(starts.size - state.cohere!!.completedGroups, rest.runs.size)
        }
    }

    /** Recognizers for [audio] that may start before it has been read, unless [mayDecodeAhead] is null. */
    private fun whileReading(
        runtime: FakeTranscribe,
        audio: FloatArray,
        mayDecodeAhead: (() -> Boolean)?,
    ): CohereRecognizers {
        val path = folder.newFile().absolutePath
        return CohereRecognizers(
            model = { path },
            detector = { "fake-vad" },
            runtime = runtime,
            expectedModelSha256 = null,
            openVad = { alwaysSpeechVad() },
            replay = CohereReplay { start, end, sink, _, _ ->
                val slice = audio.copyOfRange(start.toInt(), end.toInt())
                sink(slice, slice.size)
            },
            mayDecodeAhead = mayDecodeAhead,
        )
    }

    private fun feed(recognizer: Recognizer, audio: FloatArray, from: Int = 0, until: Int = audio.size) {
        for (at in from until until step BLOCK) {
            val block = audio.copyOfRange(at, minOf(at + BLOCK, until))
            recognizer.accept(block, block.size)
        }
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
            mayDecodeAhead = { error("Live capture must not ask to decode ahead") },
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

    /** Every answer depends on all the audio so far, as with a recurrent model. */
    private class RememberingVad(private val heard: (Int) -> Unit) : FrameProbabilityVad {
        private var memory = 0f
        override fun probability(frame512: FloatArray): Float {
            heard(1)
            memory = memory * 0.97f + frame512.maxOf { abs(it) }
            return if (memory % 1f < 0.75f) 0.9f else 0.1f
        }
        override fun reset() {
            memory = 0f
        }
        override fun state() = FloatArray(SpeechGateState.DETECTOR_FLOATS).also { it[0] = memory }
        override fun restore(state: FloatArray) {
            memory = state[0]
        }
        override fun close() = Unit
    }

    @Test fun aResumeHearsOnlyTheAudioAfterTheLastClosedSpan() {
        var heard = 0
        val replayRanges = mutableListOf<Pair<Long, Long>>()
        val readingEvents = mutableListOf<Pair<Long, Long?>>()
        val audio = FloatArray(70 * RATE) { (0.3 * sin(it / 50.0) * sin(it / 40_000.0)).toFloat() }
        val factory = CohereRecognizers(
            model = { folder.newFile().absolutePath },
            detector = { "fake-vad" },
            runtime = FakeTranscribe(),
            expectedModelSha256 = null,
            openVad = { RememberingVad { heard += it } },
            replay = CohereReplay { start, end, sink, onProgress, _ ->
                replayRanges += start to end
                onProgress(end * 1000L / RATE, audio.size * 1000L / RATE)
                val slice = audio.copyOfRange(start.toInt(), end.toInt())
                sink(slice, slice.size)
            },
        )
        val tracks = mutableListOf<SpeechTrack>()
        val following = Recognizer.Callbacks(
            onChunk = callbacks.onChunk,
            onStage = callbacks.onStage,
            onProgress = callbacks.onProgress,
            onReading = { readMs, totalMs -> readingEvents += readMs to totalMs },
            onTrack = tracks::add,
        )
        fun finished(from: RecognitionState?): Transcript = factory.open(from, following).use {
            val start = it.positionSamples.toInt()
            it.accept(audio.copyOfRange(start, audio.size), audio.size - start)
            it.finish(audio.size * 1000L / RATE)
        }
        val whole = finished(null)
        assertEquals(audio.size / 512, heard)
        // Uneven blocks: the span closes inside one, so the live position is past the saved one.
        val live = factory.open(null, preview(Job())).use {
            for (at in 0 until 50 * RATE step 7001) it.accept(audio.copyOfRange(at, at + 7001), 7001)
            it.checkpoint()
        }
        val saved = CheckpointState.recognition(JSONObject(CheckpointState.json(live).toString()))
        val gate = saved.cohere!!.gate!!
        assertTrue(gate.groups > 1)
        assertEquals(gate.samples, saved.chunks.end)

        heard = 0
        assertEquals(whole, finished(saved))
        assertEquals((audio.size - gate.samples).toInt() / 512, heard)
        // The speakers go on where the live ones stopped, on the clock of the whole recording.
        val track = tracks.last()
        assertEquals(gate.samples, track.doneSample)
        assertEquals(audio.size.toLong(), track.samples)
        assertEquals(tracks.first().spans.drop(gate.groups), track.spans)

        // A final job that stopped while reading has a later position than the gate: only that part is replayed.
        val later = saved.copy(
            chunks = IncrementalState(gate.samples + 9000, gate.samples + 9000, FloatArray(0), saved.chunks.words),
        )
        heard = 0
        replayRanges.clear()
        readingEvents.clear()
        assertEquals(whole, finished(later))
        assertEquals((audio.size - gate.samples).toInt() / 512, heard)
        assertEquals(listOf(gate.samples to gate.samples + 9000), replayRanges)
        assertEquals(listOf((gate.samples + 9000) * 1000L / RATE to 70_000L), readingEvents)

        // Another detector cannot continue from this state: everything is heard again, with the same result.
        val other = SpeechGateState(gate.samples, gate.groups, gate.filter, gate.detector, "other")
        heard = 0
        assertEquals(whole, finished(saved.copy(cohere = saved.cohere!!.copy(gate = other))))
        assertEquals(audio.size / 512, heard)
    }

    @Test fun aSavedJobResumesDetectionFromItsPublishedSpeechWithEitherOpusReader() {
        checkSavedResume(native = false, overlap = false)
        checkSavedResume(native = true, overlap = true)
    }

    private fun checkSavedResume(native: Boolean, overlap: Boolean) {
        val audio = FloatArray(83 * RATE + 137) { (0.3 * sin(it / 50.0) * sin(it / 40_000.0)).toFloat() }
        var heard = 0
        val ranges = mutableListOf<Pair<Long, Long>>()
        val factory = CohereRecognizers(
            model = { folder.newFile().absolutePath },
            detector = { "fake-vad" },
            runtime = FakeTranscribe(),
            expectedModelSha256 = null,
            openVad = { RememberingVad { heard += it } },
            mayDecodeAhead = if (overlap) ({ true }) else null,
            replay = CohereReplay { start, end, sink, _, nativeOpus ->
                assertEquals(native, nativeOpus)
                ranges += start to end
                val slice = audio.copyOfRange(start.toInt(), end.toInt())
                sink(slice, slice.size)
            },
        )
        val states = mutableListOf<RecognitionState>()
        val tracks = mutableListOf<SpeechTrack>()
        var job: Recognizer? = null
        val saving = Recognizer.Callbacks(
            onChunk = { _, start, text ->
                text.copy(words = text.words.map { it.copy(speaker = "spk_${start % 3}") })
            },
            onStage = callbacks.onStage,
            onProgress = callbacks.onProgress,
            onCheckpoint = {
                val state = checkNotNull(job).checkpoint().withOpusImport(native)
                states += CheckpointState.recognition(JSONObject(CheckpointState.json(state).toString()))
            },
            onTrack = tracks::add,
        )
        fun complete(from: RecognitionState?) = factory.open(from, saving).use {
            job = it
            feed(it, audio, it.positionSamples.toInt())
            it.finish(audio.size * 1000L / RATE)
        }
        val whole = complete(null)
        val original = tracks.single()
        val first = states.first { it.cohere!!.gate != null }
        // A checkpoint with no detector history must still give the same result after a full replay.
        heard = 0
        assertEquals(whole, complete(first.copy(cohere = first.cohere!!.copy(gate = null))))
        assertEquals(audio.size / 512, heard)

        // Pause again after the next group of each restored job. Group counts stay on the original clock.
        var state = first
        for (group in first.cohere!!.completedGroups..original.spans.size) {
            val gate = checkedGate(state, original, group)
            heard = 0
            ranges.clear()
            states.clear()
            assertEquals(whole, complete(state))
            assertEquals((audio.size - gate.samples).toInt() / 512, heard)
            assertEquals(original.spans.drop(gate.groups), tracks.last().spans)
            assertEquals(original.spans[group - 1].endSample, tracks.last().doneSample)
            val end = state.chunks.end
            val expected = if (gate.samples < end) listOf(gate.samples to end) else emptyList()
            assertEquals(expected, ranges)
            if (group < original.spans.size) state = states.first() else assertTrue(states.isEmpty())
        }
        assertTrue(state.cohere!!.gate!!.samples > first.cohere!!.gate!!.samples)
    }

    private fun checkedGate(state: RecognitionState, original: SpeechTrack, group: Int): SpeechGateState {
        val resume = checkNotNull(state.cohere)
        val gate = checkNotNull(resume.gate)
        assertEquals(group, resume.completedGroups)
        assertTrue(gate.groups <= resume.completedGroups)
        assertEquals(original.spans[gate.groups - 1].endSample, gate.samples)
        assertTrue(gate.samples <= state.chunks.end)
        return gate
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
        CohereDecodeSession(open, cancellationJob = null, mayDecodeAhead = { true }).use { session ->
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
            mayDecodeAhead = { true },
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
        const val BLOCK = 4_000

        /** Two phrases of 15 s have closed, and only the first has the audio after it that its speakers may need. */
        const val GATE = 45 * RATE
    }
}
