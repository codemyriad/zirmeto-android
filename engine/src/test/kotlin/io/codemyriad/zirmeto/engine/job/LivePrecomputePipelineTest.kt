package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.ProcessingPaused
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.WordBodyBudget
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.engine.asr.Parakeet
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LivePrecomputePipelineTest {
    @get:Rule val temp = TemporaryFolder()

    private val word = Word("test_1", 0L, 500L, "hello")
    private val warnings = mutableListOf<Throwable>()

    @Test fun cohereProgressReadsOnlyNewWordsAndStartsFreshOnReplay() {
        withPipeline(SpeechModel.COHERE_NANO) { pipeline ->
            var reads = 0
            val progress = pipeline.callbacks({ _, _, _ -> }).onProgress
            for (count in 1_000..100_000 step 1_000) {
                val words = object : AbstractList<Word>() {
                    override val size = count
                    override fun get(index: Int): Word {
                        reads++
                        return word
                    }
                }
                progress(Parakeet.Progress(0, 0, 0, words))
                assertEquals(count, reads)
            }
            val replay = pipeline.callbacks({ _, _, _ -> }).onProgress
            replay(Parakeet.Progress(0, 0, 0, listOf(word)))
        }
    }

    @Test fun parakeetCountsTheChangedSuffixBeforePublishingOrAcceptingAReplay() {
        val words = MutableList(12) { word }
        withPipeline(SpeechModel.PARAKEET, maxBodyBytes = WordBodyBudget.bytes(words)) { pipeline ->
            val published = mutableListOf<List<Word>>()
            fun callbacks() = pipeline.callbacks({ _, items, _ -> published += items.toList() }).onProgress
            fun draft() = Parakeet.Progress(0, 0, 0, words)
            val progress = callbacks()
            progress(draft())
            words[10] = word.copy(text = word.text + "x")
            val error = assertThrows(UserFacingException::class.java) { progress(draft()) }
            assertEquals(Failure.LONG, error.failure)
            assertEquals(listOf(List(12) { word }), published)
            words.removeAt(0)
            callbacks()(draft())
            assertEquals(words, published.last())
        }
    }

    @Test fun aRevisedSeamAtTheSameWordCountIsCheckedBeforePublication() {
        for (model in listOf(SpeechModel.PARAKEET, SpeechModel.INCLUDED)) {
            withPipeline(model, maxBodyBytes = WordBodyBudget.bytes(listOf(word))) { pipeline ->
                val published = mutableListOf<List<Word>>()
                val progress = pipeline.callbacks({ _, words, _ -> published += words }).onProgress
                progress(Parakeet.Progress(0, 0, 0, listOf(word)))
                val error = assertThrows(UserFacingException::class.java) {
                    progress(Parakeet.Progress(0, 0, 0, listOf(word.copy(text = "longer"))))
                }
                assertEquals(Failure.LONG, error.failure)
                assertEquals(listOf(listOf(word)), published)
            }
        }
    }

    @Test fun pausesAndCancellationPropagateButSpeakerFailureDegradesOnce() {
        val audio = PcmAudio(FloatArray(Limits.ASR_RATE), Limits.ASR_RATE)
        val words = Transcript(listOf(word.copy(speaker = "")))
        val failure = UserFacingException(Failure.SPEAKERS)
        var problem: Exception = failure
        var attempts = 0
        val factory = DiarizerFactory {
            attempts++
            throw problem
        }
        withPipeline(SpeechModel.PARAKEET, diarizers = factory) { pipeline ->
            val chunk = pipeline.callbacks({ _, _, _ -> }).onChunk
            for (stop in listOf(ProcessingPaused(), CancellationException(), UserFacingException(Failure.CANCELLED))) {
                problem = stop
                assertSame(stop, assertThrows(stop.javaClass) { val _ = chunk(audio, 0L, words) })
            }
            problem = failure
            assertEquals(listOf(word), chunk(audio, 0L, words).words)
            assertEquals(listOf(word), chunk(audio, 1_000L, words).words)
            assertEquals(4, attempts)
            assertEquals(listOf(failure), warnings)
        }
    }

    private fun withPipeline(
        model: SpeechModel,
        maxBodyBytes: Long = WordBodyBudget.MAX_BYTES,
        diarizers: DiarizerFactory = DiarizerFactory { error("Unexpected diarization") },
        block: (LivePrecomputePipeline) -> Unit,
    ) {
        val engines = JobEngines(
            recognizers = RecognizerFactory { _, _ -> error("Only callbacks are used") },
            diarizers = diarizers,
            prints = FakePrints(Script()),
            audio = FakeAudio(0L),
            encoders = OpusSinkFactory { _, _ -> error("No encoding") },
        )
        val env = JobEnvironment(
            placeholderLabel = { "Speaker $it" },
            speakerPrefix = { "test_" },
            maxBodyBytes = maxBodyBytes,
            warn = { _, cause -> warnings += cause },
        )
        PcmFile(temp.newFile()).use { clips ->
            LivePrecomputePipeline(
                speechModel = model,
                engines = engines,
                env = env,
                models = FakeModels(),
                voices = FakeVoices(mutableListOf()),
                clips = clips,
                resumed = null,
                inference = { RecordingInference.DIARIZATION },
                autoName = true,
                checkActive = {},
            ).use(block)
        }
    }
}
