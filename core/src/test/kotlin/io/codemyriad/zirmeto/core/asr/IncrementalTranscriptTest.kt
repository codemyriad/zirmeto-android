package io.codemyriad.zirmeto.core.asr

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import org.junit.Assert.*
import org.junit.Test

class IncrementalTranscriptTest {
    private val rate = Limits.ASR_RATE

    @Test fun publishesBeforeEndAndReconcilesOverlapsOnRecordingClock() {
        val calls = mutableListOf<Long>()
        val pipeline = IncrementalTranscript { audio, start ->
            calls.add(start)
            // A word per second, encoded in the audio itself so placement and borrowed-buffer
            // handling are checked independently of the window's reported offset.
            Transcript((0 until audio.samples.size / rate).map { second ->
                Word("spk_1", second * 1000L, second * 1000L + 600, "word${audio.samples[second * rate].toInt()}")
            })
        }
        val borrowed = FloatArray(rate)
        val reports = mutableListOf<Pair<Long, List<Word>>>()
        repeat(70) { second ->
            borrowed.fill(second.toFloat())
            pipeline.accept(borrowed, borrowed.size) { done, words -> reports.add(done to words) }
            if (second == 25) assertTrue(reports.isEmpty())
            if (second == 26) {
                assertEquals(27_000L, reports.single().first)
                assertEquals(27, reports.single().second.size)
            }
        }
        borrowed.fill(-1f)
        val result = pipeline.finish()
        assertEquals(listOf(0L, 25_000L, 50_000L), calls)
        assertEquals((0 until 70).map { "word$it" }, result.words.map { it.text })
        assertEquals((0 until 70).map { it * 1000L }, result.words.map { it.startMs })
        // Later merges must not mutate lists already delivered to the UI.
        assertEquals(27, reports.first().second.size)
    }

    @Test fun exactWindowDoesNotRecognizeTheRetainedOverlapAgain() {
        var calls = 0
        val pipeline = IncrementalTranscript { _, _ -> calls++; Transcript(emptyList()) }
        pipeline.accept(FloatArray(27 * rate), 27 * rate)
        pipeline.finish()
        assertEquals(1, calls)
    }

    @Test fun shortAndEmptyInputsFlushOnlyRealAudio() {
        for (count in listOf(0, 17, rate * 3 + 11)) {
            val sizes = mutableListOf<Int>()
            val pipeline = IncrementalTranscript { audio, _ -> sizes.add(audio.samples.size); Transcript(emptyList()) }
            pipeline.accept(FloatArray(count), count)
            pipeline.finish()
            assertEquals(if (count == 0) emptyList() else listOf(count), sizes)
        }
    }

    @Test fun cancellationStopsBeforeRecognition() {
        var calls = 0
        val pipeline = IncrementalTranscript { _, _ -> calls++; Transcript(emptyList()) }
        Thread.currentThread().interrupt()
        try {
            pipeline.accept(FloatArray(27 * rate), 27 * rate)
            fail("Cancelled audio must not start inference")
        } catch (error: UserFacingException) {
            assertEquals(Failure.CANCELLED, error.failure)
        } finally { Thread.interrupted() }
        assertEquals(0, calls)
    }

    @Test fun restoredBorrowedBufferTailContinuesWithoutRepeatingCompletedWindows() {
        val calls = mutableListOf<Long>()
        val recognize: (PcmAudio, Long) -> Transcript = { audio, start ->
            calls.add(start)
            Transcript((0 until audio.samples.size / rate).map { second ->
                Word("voice", second * 1000L, second * 1000L + 600, "word${audio.samples[second * rate].toInt()}")
            })
        }
        val audio = FloatArray(70 * rate) { (it / rate).toFloat() }
        val original = IncrementalTranscript(recognize = recognize)
        val split = 27 * rate + 177
        original.accept(audio.copyOfRange(0, split), split)
        val written = CheckpointState.json(original.checkpoint()).toString()
        val saved = CheckpointState.incremental(org.json.JSONObject(written))
        assertEquals(27000L, original.doneMs)
        val restored = IncrementalTranscript(saved, recognize)
        assertEquals(split.toLong(), restored.positionSamples)
        restored.accept(audio.copyOfRange(split, audio.size), audio.size - split)
        val result = restored.finish()
        assertEquals(listOf(0L, 25000L, 50000L), calls)
        assertEquals((0 until 70).map { "word$it" }, result.words.map { it.text })
    }

    @Test fun windowFitsInOneSortformerCallWithoutSkipping() {
        assertEquals(27 * rate, IncrementalTranscript.WINDOW_SAMPLES)
        assertEquals(28 * rate, IncrementalTranscript.LEGACY_WINDOW_SAMPLES)
        assertTrue(IncrementalTranscript.WINDOW_SAMPLES <= SpeakerBudget.ONE_CALL_SAMPLES)
        assertEquals(0, SpeakerBudget.repeatToSkip(IncrementalTranscript.WINDOW_SAMPLES, 0L, overlapping = false))
        assertEquals(0, SpeakerBudget.repeatToSkip(IncrementalTranscript.WINDOW_SAMPLES, 0L, overlapping = true))
        assertEquals(0, SpeakerBudget.repeatToSkip(IncrementalTranscript.WINDOW_SAMPLES, 25_000L, overlapping = true))
    }

    @Test fun restoresOversizedLegacyBufferAndContinuesWithNewAudio() {
        val halfRate = rate / 2
        val calls = mutableListOf<Pair<Long, Int>>()
        val recognize: (PcmAudio, Long) -> Transcript = { audio, start ->
            calls.add(start to audio.samples.size)
            val words = (0 until audio.samples.size / halfRate).map { step ->
                val index = audio.samples[step * halfRate].toInt()
                Word("voice", step * 500L, step * 500L + 300L, "w$index")
            }
            Transcript(words)
        }
        val audio = FloatArray(80 * rate) { (it / halfRate).toFloat() }
        val pausedAt = 53 * rate + halfRate
        val priorWords = (0 until 56).map { h -> Word("voice", h * 500L, h * 500L + 300L, "w$h") }
        val legacy = IncrementalState(
            start = 26L * rate,
            end = 28L * rate,
            window = audio.copyOfRange(26 * rate, pausedAt),
            words = priorWords,
        )
        val saved = CheckpointState.incremental(org.json.JSONObject(CheckpointState.json(legacy).toString()))
        val restored = IncrementalTranscript(saved, recognize)
        assertEquals(pausedAt.toLong(), restored.positionSamples)
        assertEquals(28_000L, restored.doneMs)
        val reports = mutableListOf<Pair<Long, List<Word>>>()
        restored.accept(audio.copyOfRange(pausedAt, audio.size), audio.size - pausedAt) { done, words ->
            reports.add(done to words)
        }
        val result = restored.finish()
        assertEquals(
            listOf(26_000L to 27 * rate, 51_000L to 27 * rate, 76_000L to 4 * rate),
            calls,
        )
        assertEquals(listOf(53_000L, 78_000L), reports.map { it.first })
        assertEquals((0 until 160).map { "w$it" }, result.words.map { it.text })
        assertEquals((0 until 160).map { it * 500L }, result.words.map { it.startMs })
    }

    @Test fun finishesOversizedLegacyBufferWithoutDroppingSamplesOrDuplicatingWords() {
        val halfRate = rate / 2
        val calls = mutableListOf<Pair<Long, Int>>()
        val recognize: (PcmAudio, Long) -> Transcript = { audio, start ->
            calls.add(start to audio.samples.size)
            val words = (0 until audio.samples.size / halfRate).map { step ->
                val index = audio.samples[step * halfRate].toInt()
                Word("voice", step * 500L, step * 500L + 300L, "w$index")
            }
            Transcript(words)
        }
        val totalSamples = 53 * rate + halfRate
        val audio = FloatArray(totalSamples) { (it / halfRate).toFloat() }
        val priorWords = (0 until 56).map { h -> Word("voice", h * 500L, h * 500L + 300L, "w$h") }
        val legacy = IncrementalState(
            start = 26L * rate,
            end = 28L * rate,
            window = audio.copyOfRange(26 * rate, totalSamples),
            words = priorWords,
        )
        val saved = CheckpointState.incremental(org.json.JSONObject(CheckpointState.json(legacy).toString()))
        val restored = IncrementalTranscript(saved, recognize)
        assertEquals(totalSamples.toLong(), restored.positionSamples)
        assertEquals(28_000L, restored.doneMs)
        val result = restored.finish()
        assertEquals(listOf(26_000L to 27 * rate + halfRate), calls)
        assertEquals(53_500L, restored.doneMs)
        assertEquals((0 until 107).map { "w$it" }, result.words.map { it.text })
        assertEquals((0 until 107).map { it * 500L }, result.words.map { it.startMs })
    }
}
