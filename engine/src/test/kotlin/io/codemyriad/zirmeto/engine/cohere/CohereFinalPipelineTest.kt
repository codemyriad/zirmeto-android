package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.asr.CohereSegmentKey
import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.asr.FileCohereRawCache
import io.codemyriad.zirmeto.core.asr.InMemoryCohereRawCache
import io.codemyriad.zirmeto.core.asr.IncrementalState
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.CohereResume
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.RecordingDetails
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.WritingDownFacts
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.engine.asr.NativeWordDecoder
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import io.codemyriad.zirmeto.engine.job.Recognizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end offline tests for D-1352 (single `cohere-vad-final-v1` profile since D-1394):
 * - Original SpeechGate spans decoded one by one, never joined (the `cohere-final-v1` joining profile is retired)
 * - Short and mixed-language abstentions (`und`) and Italian/English labeling
 * - Cold output authority across empty, partial, warm, and stale/corrupt raw caches
 * - Resume refuses checkpoints of the retired `cohere-final-v1` profile
 * - Weight SHA-256 verification on Silero VAD
 * - Persistence of `recordingDetails.writingDown.recognitionProfile` without migrating existing transcripts
 */
class CohereFinalPipelineTest {
    @get:Rule val folder = TemporaryFolder()

    private val pcm = FloatArray(160_000) { idx -> ((idx % 97) - 48) / 100f }
    private val spanA = CohereSpan(0, 16_000, "silence")
    private val spanB = CohereSpan(24_000, 40_000, "silence")

    private val italianA = listOf(
        Word("source", 0, 400, "Buongiorno"),
        Word("source", 400, 600, "a"),
        Word("source", 600, 950, "tutti."),
    )
    private val italianB = listOf(
        Word("source", 0, 300, "Oggi"),
        Word("source", 300, 700, "parliamo"),
        Word("source", 700, 950, "della"),
    )
    private fun slice(start: Long, end: Long): FloatArray = pcm.copyOfRange(start.toInt(), end.toInt())

    @Test
    fun closeShortSpansAreDecodedSeparatelyAndLabelled() {
        // spanA and spanB are short and 0.5 s apart: the retired cohere-final-v1 profile would have joined them.
        val decodedLengths = mutableListOf<Int>()
        val result = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { samples ->
                decodedLengths += samples.size
                val words = when (samples.size) {
                    16_000 -> if (samples.contentEquals(slice(0, 16_000))) italianA else italianB
                    else -> error("cohere-vad-final-v1 must never join spans")
                }
                CohereDecode(words, complete = true)
            },
        )
        assertEquals(listOf(spanA, spanB), result.segments)
        assertEquals(listOf(16_000, 16_000), decodedLengths)
        assertEquals("it", result.transcript.language)
        assertEquals(
            listOf("Buongiorno", "a", "tutti.", "Oggi", "parliamo", "della"),
            result.transcript.words.map { it.text },
        )
        assertEquals(listOf(0L, 400L, 600L, 1500L, 1800L, 2200L), result.transcript.words.map { it.startMs })
    }

    @Test
    fun shortAndMixedLanguageAbstainWithUnd() {
        // Short (< 4 tokens): abstains.
        val shortResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA),
            readSlice = ::slice,
            decodeRaw = {
                val words = listOf(Word("source", 0, 400, "Grazie"), Word("source", 400, 800, "mille"))
                CohereDecode(words, complete = true)
            },
        )
        assertEquals(Transcript.UNDETERMINED, shortResult.transcript.language)

        // Mixed Italian + English across blocks: abstains with "und".
        val italianBlock = List(32) { idx -> Word("source", idx * 10L, idx * 10L + 5L, "riunione") }
        val englishBlock = List(32) { idx -> Word("source", idx * 10L, idx * 10L + 5L, "meeting") }
        val mixedResult = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { samples ->
                val words = if (samples.contentEquals(slice(0, 16_000))) italianBlock else englishBlock
                CohereDecode(words, complete = true)
            },
        )
        assertEquals(Transcript.UNDETERMINED, mixedResult.transcript.language)
    }

    @Suppress("LongMethod") // Exercises cold, partial, warm, stale, and corrupt cache parity together.
    @Test
    fun identicalFinalsAcrossEmptyPartialWarmAndStaleCaches() {
        val modelId = SpeechModel.COHERE_NANO.identity
        val decode: (FloatArray) -> CohereDecode<Word> = { samples ->
            CohereDecode(if (samples.contentEquals(slice(0, 16_000))) italianA else italianB, complete = true)
        }

        // 1. Cold (empty cache): authoritative output.
        val cold = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            modelIdentity = modelId,
        )
        assertEquals(listOf(spanA, spanB), cold.segments)
        assertEquals(0, cold.cacheHits)
        assertEquals(2, cold.decodedSegments)

        // 2. Partial cache (only spanA cached).
        val partialCache = InMemoryCohereRawCache().apply {
            val pcmA = slice(0, 16_000)
            put(modelId, CohereSegmentKey.pcmSha256(pcmA), pcmA.size, italianA)
        }
        val partial = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            modelIdentity = modelId,
            cache = partialCache,
        )
        assertEquals(cold.transcript, partial.transcript)
        assertEquals(cold.segments, partial.segments)
        assertEquals(1, partial.cacheHits)
        assertEquals(1, partial.decodedSegments)

        // 3. Warm cache (both original spans cached: zero neural decodes).
        val warmCache = InMemoryCohereRawCache().apply {
            val pcmA = slice(0, 16_000)
            val pcmB = slice(24_000, 40_000)
            put(modelId, CohereSegmentKey.pcmSha256(pcmA), pcmA.size, italianA)
            put(modelId, CohereSegmentKey.pcmSha256(pcmB), pcmB.size, italianB)
        }
        val warm = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = { error("Warm cache must not invoke decoder") },
            modelIdentity = modelId,
            cache = warmCache,
        )
        assertEquals(cold.transcript, warm.transcript)
        assertEquals(cold.segments, warm.segments)
        assertEquals(2, warm.cacheHits)
        assertEquals(0, warm.decodedSegments)

        // 4. Stale model and corrupted span files both miss.
        val directory = folder.newFolder("cohere-segments")
        val key = CohereSegmentKey.pcmSha256(slice(0, 16_000))
        val writer = FileCohereRawCache(directory, recording = true)
        writer.put("stale-model-id", key, 16_000, listOf(Word("source", 0, 100, "STALE")))
        val stale = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            modelIdentity = modelId,
            cache = FileCohereRawCache(directory),
        )
        assertEquals(cold.transcript, stale.transcript)
        assertEquals(0, stale.cacheHits)

        directory.listFiles()!!.single().writeText("truncated")
        val corrupt = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(spanA, spanB),
            readSlice = ::slice,
            decodeRaw = decode,
            modelIdentity = modelId,
            cache = FileCohereRawCache(directory),
        )
        assertEquals(cold.transcript, corrupt.transcript)
        assertEquals(0, corrupt.cacheHits)
    }

    @Test
    fun sileroVadRejectsWrongWeightHash() {
        val badVad = folder.newFile("silero_vad.onnx").apply { writeText("not the pinned silero weights") }
        val error = assertThrows(UserFacingException::class.java) {
            SileroFrameVad(badVad.absolutePath)
        }
        assertEquals(Failure.MODEL, error.failure)
    }

    @Test
    fun recordingDetailsPersistsRecognitionProfileWithoutMigratingExistingTranscripts() {
        val manifest = JSONObject()
            .put("meeting", JSONObject().put("id", "mtg_11111111-1111-1111-1111-111111111111").put("title", "Test"))
            .put("speakers", org.json.JSONArray())

        // Null facts (non-Cohere or legacy) does not create x["codemyriad.io"].
        RecordingDetails.applyWritingDown(manifest, null)
        assertNull(manifest.optJSONObject("x"))
        assertNull(RecordingDetails.recognitionProfile(manifest))

        // Default Cohere profile writes schema-required writingDown facts + recognitionProfile.
        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 1234L,
                resumed = false,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = false,
                speakersFound = 0,
                diarizationFailed = false,
            ),
        )
        assertEquals(CohereFinalProfile.VAD_FINAL.id, RecordingDetails.recognitionProfile(manifest))
        val wd = manifest.getJSONObject("x").getJSONObject("codemyriad.io")
            .getJSONObject("meeting").getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertEquals(1234L, wd.getLong("wallDurationMs"))
        assertEquals(false, wd.getBoolean("resumed"))
        assertEquals("skipped", wd.getJSONObject("speakerSeparation").getString("status"))

        // A later run updates the facts cleanly.
        RecordingDetails.applyWritingDown(
            manifest,
            WritingDownFacts(
                wallDurationMs = 2345L,
                resumed = true,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                diarizationRan = true,
                speakersFound = 2,
                diarizationFailed = false,
            ),
        )
        assertEquals(CohereFinalProfile.VAD_FINAL.id, RecordingDetails.recognitionProfile(manifest))
        val updated = manifest.getJSONObject("x").getJSONObject("codemyriad.io")
            .getJSONObject("meeting").getJSONObject("recordingDetails").getJSONObject("writingDown")
        assertEquals(2345L, updated.getLong("wallDurationMs"))
        assertEquals(true, updated.getBoolean("resumed"))
        assertEquals("completed", updated.getJSONObject("speakerSeparation").getString("status"))
        assertEquals(2, updated.getJSONObject("speakerSeparation").getInt("speakersFound"))
    }

    @Test
    fun finalCheckpointResumePreservesWordsAndLanguageAtEof() {
        val audio = FloatArray(16_000 * 3) { 0.1f }
        val decodeCalls = AtomicInteger(0)
        val first = CohereFinalRecognizer(
            openDecoder = {
                decodeCalls.incrementAndGet()
                fakeDecoder(italianA + italianB)
            },
            openVad = { constantVad(1.0f) },
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = folder.newFile("cohere-eof-1.f32"),
        )
        val initialTranscript = first.use { rec ->
            rec.accept(audio, audio.size)
            rec.finish(3_000L)
        }
        val savedCheckpoint = first.checkpoint()
        assertEquals(1, decodeCalls.get())
        assertEquals("it", initialTranscript.language)
        assertTrue(initialTranscript.words.isNotEmpty())
        assertTrue(savedCheckpoint.cohere?.finished == true)
        assertEquals("it", savedCheckpoint.cohere?.language)

        // Resuming at EOF after final checkpoint must not re-decode or overwrite with an empty transcript.
        val resumed = CohereFinalRecognizer(
            openDecoder = { error("Finished Cohere checkpoint must not re-decode") },
            openVad = { error("Finished Cohere checkpoint must not re-run VAD") },
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = folder.newFile("cohere-eof-2.f32"),
            restored = savedCheckpoint,
        )
        val resumedTranscript = resumed.use { rec -> rec.finish(3_000L) }
        assertEquals(initialTranscript, resumedTranscript)
        assertEquals("it", resumed.language)
    }

    @Test
    fun midFinalizationStopCheckpointsAndResumesWithoutRedecodingCompletedGroups() = checkPause(ahead = false)

    @Test
    fun midFinalizationStopDiscardsTheUnpublishedResultBeforeResume() = checkPause(ahead = true)

    @Suppress("LongMethod") // Event-gated stop + resume across two Cohere finalization groups.
    private fun checkPause(ahead: Boolean) {
        // Two speech regions separated by 2.0 s silence -> 2 independent spans (groups).
        val totalSamples = 16_000 * 6
        val audio = FloatArray(totalSamples) { idx ->
            if (idx < 16_000 || idx >= 16_000 * 4) 0.2f else 0.0f
        }
        val vad: () -> FrameProbabilityVad = {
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
        }
        val decodeIndex = AtomicInteger(0)
        val groupWords = listOf(italianA, italianB)
        val stopNow = AtomicBoolean(false)
        val owner = Thread.currentThread()
        val secondDecode = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val firstGroupCheckpointed = CountDownLatch(1)
        var savedState: io.codemyriad.zirmeto.core.checkpoint.RecognitionState? = null

        class PausedSignal : RuntimeException()

        var firstRef: CohereFinalRecognizer? = null
        val first = CohereFinalRecognizer(
            mayDecodeAhead = if (ahead) ({ true }) else null,
            openDecoder = {
                val decoderThread = Thread.currentThread()
                assertEquals(ahead, decoderThread !== owner)
                object : NativeWordDecoder {
                    override fun decode(
                        audio: io.codemyriad.zirmeto.core.audio.PcmAudio,
                        start: Int,
                        length: Int,
                        headPad: Int,
                        tailPad: Int,
                    ): List<TimedWord> {
                        assertEquals(decoderThread, Thread.currentThread())
                        val idx = decodeIndex.getAndIncrement()
                        if (idx == 1) secondDecode.countDown()
                        return groupWords[idx].map { TimedWord(it, 0) }
                    }

                    override fun close() {
                        assertEquals(decoderThread, Thread.currentThread())
                        closed.set(true)
                    }
                }
            },
            openVad = vad,
            callbacks = Recognizer.Callbacks(
                checkReplayActive = {
                    if (stopNow.get()) throw PausedSignal()
                },
                onChunk = { _, _, words ->
                    assertEquals(owner, Thread.currentThread())
                    if (ahead) assertTrue(secondDecode.await(10, TimeUnit.SECONDS))
                    words
                },
                onStage = { _, _, _ -> },
                onProgress = {},
                onCheckpoint = {
                    savedState = firstRef?.checkpoint()
                    stopNow.set(true)
                    firstGroupCheckpointed.countDown()
                },
            ),
            pcmScratch = folder.newFile("cohere-stop-1.f32"),
        )
        firstRef = first

        var paused = false
        first.use { rec ->
            rec.accept(audio, audio.size)
            try {
                rec.finish(6_000L)
            } catch (_: PausedSignal) {
                paused = true
            }
        }
        assertTrue("Expected stop after first finalized group", paused)
        assertTrue(firstGroupCheckpointed.await(2, TimeUnit.SECONDS))
        assertTrue(closed.get())
        assertEquals(if (ahead) 2 else 1, decodeIndex.get())
        val checkpoint = checkNotNull(savedState)
        assertEquals(1, checkpoint.cohere?.completedGroups)
        assertEquals(italianA.size, checkpoint.chunks.words.size)
        assertEquals(false, checkpoint.cohere?.finished)

        // Resume from checkpoint: group 0 is skipped, only group 1 is decoded, and final result matches full run.
        val resumedDecodes = AtomicInteger(0)
        val resumed = CohereFinalRecognizer(
            mayDecodeAhead = if (ahead) ({ true }) else null,
            openDecoder = { remaining ->
                object : NativeWordDecoder {
                    override fun decode(
                        audio: io.codemyriad.zirmeto.core.audio.PcmAudio,
                        start: Int,
                        length: Int,
                        headPad: Int,
                        tailPad: Int,
                    ): List<TimedWord> {
                        assertEquals(length.toLong(), remaining)
                        resumedDecodes.incrementAndGet()
                        return italianB.map { TimedWord(it, 0) }
                    }

                    override fun close() = Unit
                }
            },
            openVad = vad,
            callbacks = Recognizer.Callbacks(
                onChunk = { _, _, words -> words },
                onStage = { _, _, _ -> },
                onProgress = {},
            ),
            pcmScratch = folder.newFile("cohere-stop-2.f32"),
            restored = checkpoint,
            replay = CohereReplay { start, end, sink, _, _ ->
                val slice = audio.copyOfRange(start.toInt(), end.toInt())
                sink(slice, slice.size)
            },
        )
        val resumedTranscript = resumed.use { rec -> rec.finish(6_000L) }
        assertEquals("Resume must decode only remaining group", 1, resumedDecodes.get())
        assertEquals("it", resumedTranscript.language)
        assertEquals(italianA.size + italianB.size, resumedTranscript.words.size)
    }

    @Test
    fun checkpointSnapshotsDoNotMutateFinalLanguageAcrossMultiGroupBoundaries() {
        // Group 1 has 8 tokens (< 32-token block) that confidently classify as "en" on their own; Group 2 adds 24
        // Italian tokens so the single 32-token block classifies as "it". Mutating evidence at Group 1 would
        // permanently record "en" and force the final language to "und" on an uninterrupted run.
        val group1 = "Good morning everyone thank you for joining today".split(" ")
            .mapIndexed { i, text -> Word("source", i * 100L, i * 100L + 90L, text) }
        val group2 = List(24) { i ->
            Word("source", i * 30L, i * 30L + 20L, if (i % 2 == 0) "buongiorno" else "riunione")
        }
        val span1 = CohereSpan(0L, 16_000L, "speech")
        val span2 = CohereSpan(64_000L, 80_000L, "speech")
        val decode: (FloatArray) -> CohereDecode<Word> = { pcm ->
            CohereDecode(if (pcm.contentEquals(slice(0L, 16_000L))) group1 else group2, complete = true)
        }

        val referenceEvidence = io.codemyriad.zirmeto.core.asr.CohereLanguage.Evidence().apply {
            addWords(0, group1)
            addWords(0, group2)
        }
        val referenceLang = referenceEvidence.finish()
        assertEquals("it", referenceLang)

        val checkpointLangs = ArrayList<String>()
        val uninterrupted = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(span1, span2),
            readSlice = ::slice,
            decodeRaw = decode,
            onGroupComplete = { _, _, lang -> checkpointLangs += lang },
        )
        assertEquals(referenceLang, uninterrupted.transcript.language)
        assertEquals(listOf("en", "it"), checkpointLangs)

        val resumed = CohereFinalPipeline.finalizeTrack(
            originalSpans = listOf(span1, span2),
            readSlice = ::slice,
            decodeRaw = decode,
            skipGroups = 1,
            initialWords = uninterrupted.transcript.words.take(group1.size),
        )
        assertEquals(referenceLang, resumed.transcript.language)
        assertEquals(uninterrupted.transcript, resumed.transcript)
    }

    @Test
    fun cancellationDuringResumeReplayClosesVadAndDeletesScratchFile() {
        val totalSamples = 16_000 * 2
        val audio = FloatArray(totalSamples) { 0.2f }
        val scratchFile = folder.newFile("cohere-replay-cancel.f32")
        val vadOpened = AtomicBoolean(false)
        val vadClosed = AtomicBoolean(false)
        val chunksReplayed = AtomicInteger(0)

        class ReplayCancelled : RuntimeException("stop during replay")

        val checkpoint = io.codemyriad.zirmeto.core.checkpoint.RecognitionState(
            inferenceMs = 0L,
            chunks = io.codemyriad.zirmeto.core.asr.IncrementalState(
                start = totalSamples.toLong(),
                end = totalSamples.toLong(),
                window = FloatArray(0),
                words = emptyList(),
            ),
            cohere = io.codemyriad.zirmeto.core.checkpoint.CohereResume(
                profile = CohereFinalProfile.VAD_FINAL.id,
                transcriptStyle = "clean",
                finished = false,
                completedGroups = 0,
                language = Transcript.UNDETERMINED,
            ),
        )

        val thrown = assertThrows(ReplayCancelled::class.java) {
            CohereFinalRecognizer(
                openDecoder = { error("Decoder must not open during replay") },
                openVad = {
                    vadOpened.set(true)
                    object : FrameProbabilityVad {
                        override fun probability(frame512: FloatArray): Float = 0.9f

                        override fun reset() = Unit

                        override fun close() {
                            vadClosed.set(true)
                        }
                    }
                },
                callbacks = Recognizer.Callbacks(
                    checkReplayActive = {
                        if (chunksReplayed.get() >= 1) throw ReplayCancelled()
                    },
                    onChunk = { _, _, words -> words },
                    onStage = { _, _, _ -> },
                    onProgress = {},
                ),
                pcmScratch = scratchFile,
                restored = checkpoint,
                replay = CohereReplay { start, end, sink, _, _ ->
                    val startIdx = start.toInt()
                    val length = (end - start).toInt()
                    val half = length / 2
                    sink(audio.copyOfRange(startIdx, startIdx + half), half)
                    chunksReplayed.incrementAndGet()
                    sink(audio.copyOfRange(startIdx + half, end.toInt()), length - half)
                },
            )
        }
        assertEquals("stop during replay", thrown.message)
        assertTrue("VAD must have been opened during first replay chunk", vadOpened.get())
        assertTrue("VAD must be closed when constructor replay fails", vadClosed.get())
        assertFalse("Scratch PCM file must be deleted when constructor replay fails", scratchFile.exists())
    }

    @Test
    fun legacyCohereCheckpointIsRejectedWhenUpgradeReplayMergesGroups() {
        val totalSamples = 16_000 * 2
        val audio = FloatArray(totalSamples) { 0.2f }
        val first = Word("spk_1", 100L, 400L, "first")
        val second = Word("spk_1", 1_100L, 1_400L, "second")
        val callbacks = Recognizer.Callbacks(
            onChunk = { _, _, words -> words },
            onStage = { _, _, _ -> },
            onProgress = {},
        )
        val mergedVad: () -> FrameProbabilityVad = {
            object : FrameProbabilityVad {
                override fun probability(frame512: FloatArray): Float = 0.9f
                override fun reset() = Unit
                override fun close() = Unit
            }
        }

        // Cold post-upgrade run merges the whole clip into 1 group and emits both words.
        val cold = CohereFinalRecognizer(
            openDecoder = { fakeDecoder(listOf(first, second)) },
            openVad = mergedVad,
            callbacks = callbacks,
            pcmScratch = folder.newFile("cohere-cold.f32"),
        ).use { recognizer ->
            recognizer.accept(audio, audio.size)
            recognizer.finish(2_000L)
        }
        assertEquals(listOf("first", "second"), cold.words.map { it.text })

        // Pre-upgrade checkpoint saved after group 1 of 2 (missing pcmVersion). Post-upgrade replay yields 1 merged
        // group so completedGroups == 1 still fits 0..1; it must still fail with RecognitionCheckpointMismatch.
        val legacyCheckpoint = legacyCohereCheckpoint(totalSamples.toLong(), listOf(first))
        assertEquals(CohereResume.LEGACY_PCM_VERSION, legacyCheckpoint.cohere?.pcmVersion)

        val scratchFile = folder.newFile("cohere-legacy-resume.f32")
        val replayed = AtomicBoolean(false)
        assertThrows(RecognitionCheckpointMismatch::class.java) {
            CohereFinalRecognizer(
                openDecoder = { error("Decoder must not open for legacy checkpoint") },
                openVad = { error("VAD must not open for legacy checkpoint") },
                callbacks = callbacks,
                pcmScratch = scratchFile,
                restored = legacyCheckpoint,
                replay = CohereReplay { start, end, sink, _, _ ->
                    replayed.set(true)
                    val slice = audio.copyOfRange(start.toInt(), end.toInt())
                    sink(slice, slice.size)
                },
            )
        }
        assertFalse("Legacy checkpoint must fail before replaying audio", replayed.get())
        assertFalse("Scratch PCM file must be deleted when version check fails", scratchFile.exists())
    }

    @Test
    fun retiredContextProfileCheckpointIsRejectedBeforeReplay() {
        // D-1394: a checkpoint saved under the retired cohere-final-v1 profile planned joined groups.
        val base = legacyCohereCheckpoint(16_000L, listOf(Word("spk_1", 100L, 400L, "first")))
        val retired = base.copy(
            cohere = base.cohere?.copy(profile = "cohere-final-v1", pcmVersion = CohereResume.CURRENT_PCM_VERSION),
        )
        val scratchFile = folder.newFile("cohere-retired-resume.f32")
        assertThrows(RecognitionCheckpointMismatch::class.java) {
            CohereFinalRecognizer(
                openDecoder = { error("Decoder must not open for a retired profile") },
                openVad = { error("VAD must not open for a retired profile") },
                callbacks = Recognizer.Callbacks(
                    onChunk = { _, _, words -> words },
                    onStage = { _, _, _ -> },
                    onProgress = {},
                ),
                pcmScratch = scratchFile,
                restored = retired,
                replay = CohereReplay { _, _, _, _, _ -> error("A retired profile must fail before replay") },
            )
        }
        assertFalse("Scratch PCM file must be deleted when the profile check fails", scratchFile.exists())
    }

    @Test
    fun mismatchedCoherePcmVersionIsRejectedBeforeReplay() {
        val base = legacyCohereCheckpoint(16_000L, listOf(Word("spk_1", 100L, 400L, "first")))
        val mismatched = base.copy(
            cohere = base.cohere?.copy(pcmVersion = CohereResume.IMPORT_PCM_VERSION + 1),
        )
        assertThrows(RecognitionCheckpointMismatch::class.java) {
            CohereFinalRecognizer(
                openDecoder = { error("Decoder must not open for mismatched version") },
                openVad = { error("VAD must not open for mismatched version") },
                callbacks = Recognizer.Callbacks(
                    onChunk = { _, _, words -> words },
                    onStage = { _, _, _ -> },
                    onProgress = {},
                ),
                pcmScratch = folder.newFile("cohere-mismatch-resume.f32"),
                restored = mismatched,
                replay = CohereReplay { _, _, _, _, _ -> error("Mismatched version must fail before replay") },
            )
        }
    }

    private fun legacyCohereCheckpoint(samples: Long, words: List<Word>): RecognitionState {
        val state = RecognitionState(
            inferenceMs = 50L,
            chunks = IncrementalState(samples, samples, FloatArray(0), words),
            cohere = CohereResume(
                profile = CohereFinalProfile.VAD_FINAL.id,
                transcriptStyle = "clean",
                finished = false,
                completedGroups = 1,
                language = Transcript.UNDETERMINED,
            ),
        )
        val savedJson = JSONObject(CheckpointState.json(state).toString()).apply {
            getJSONObject("cohere").remove("pcmVersion")
        }
        return CheckpointState.recognition(savedJson)
    }

    private fun fakeDecoder(words: List<Word>): NativeWordDecoder = object : NativeWordDecoder {
        override fun decode(
            audio: io.codemyriad.zirmeto.core.audio.PcmAudio,
            start: Int,
            length: Int,
            headPad: Int,
            tailPad: Int,
        ): List<TimedWord> = words.map { TimedWord(it, 0) }

        override fun close() = Unit
    }

    private fun constantVad(prob: Float): FrameProbabilityVad = object : FrameProbabilityVad {
        override fun probability(frame512: FloatArray): Float = prob

        override fun reset() = Unit

        override fun close() = Unit
    }
}
