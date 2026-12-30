package io.codemyriad.zirmeto.engine.asr

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.TimedWord
import io.codemyriad.zirmeto.core.format.Word
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only a completed native call can be handed over. The detector and word timing rules still run. */
@OptIn(ExperimentalCoroutinesApi::class)
class ParakeetStopTest {
    private val source = ParakeetStop.Source("mic", ParakeetFiles("e", "d", "j", "t"), 2)
    private val samples = PcmAudio(FloatArray(10) { it * 0.125f }, 16_000)
    private val live = listOf(TimedWord(Word("spk_1", 10, 30, "test"), 37))
    private val fresh = listOf(TimedWord(Word("spk_1", 12, 31, "fresh"), 41))

    private class Decoder(private val result: () -> List<TimedWord>) : NativeWordDecoder {
        var calls = 0
        var closed = false
        override fun decode(audio: PcmAudio, start: Int, length: Int, headPad: Int, tailPad: Int): List<TimedWord> {
            calls++
            return result()
        }
        override fun close() { closed = true }
    }

    private fun NativeWordDecoder.recognize() = decode(samples, 2, 6, 3, 5)

    private fun ParakeetStop.finish(words: List<TimedWord> = live, stopped: Boolean = true, note: String? = "mic") {
        val job = Job()
        val native = Decoder {
            if (note != null) stopping(note)
            if (stopped) job.cancel()
            words
        }
        wrap(native, source, job) { 25_000L }.use {
            assertEquals(words, it.recognize())
        }
        job.complete()
        assertTrue(native.closed)
    }

    @Test fun onlyTheSameCallCanReuseTheTimedWordsAndOnlyOnce() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish()
        val native = Decoder { fresh }
        slot.wrap(native, source, null) { 25_000L }.use {
            val outside = samples.samples.copyOf().apply { set(1, -0.5f) }
            assertEquals(live, it.decode(PcmAudio(outside, 16_000), 2, 6, 3, 5))
            assertEquals(0, native.calls)
            assertEquals(fresh, it.recognize())
            assertEquals(1, native.calls)
        }
        assertTrue(native.closed)
    }

    @Test fun aOneBitChangeInsideTheCallNeedsRecognition() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish()
        val data = samples.samples.copyOf()
        data[7] = Float.fromBits(data[7].toRawBits() xor 1)
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use {
            assertEquals(fresh, it.decode(PcmAudio(data, 16_000), 2, 6, 3, 5))
            assertEquals(live, it.recognize())
        }
    }

    @Test fun recheckTheRecordingModelThreadsWindowAndCuts() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish()
        fun read(key: ParakeetStop.Source = source, start: Long = 25_000L) =
            slot.wrap(Decoder { fresh }, key, null) { start }.use { it.recognize() }
        assertEquals(fresh, read(source.copy(noteId = "other")))
        assertEquals(fresh, read(source.copy(model = source.model.copy(tokens = "different"))))
        assertEquals(fresh, read(source.copy(threads = 3)))
        assertEquals(fresh, read(start = 0))
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use {
            assertEquals(fresh, it.decode(samples.copy(sampleRate = 8_000), 2, 6, 3, 5))
            assertEquals(fresh, it.decode(samples, 1, 6, 3, 5))
            assertEquals(fresh, it.decode(samples, 2, 7, 3, 5))
            assertEquals(fresh, it.decode(samples, 2, 6, 4, 5))
            assertEquals(fresh, it.decode(samples, 2, 6, 3, 4))
        }
        assertEquals(live, read())
    }

    @Test fun aPauseOrdinaryProgressOrAnotherRecordingCannotSupplyTheCall() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish(note = null)
        slot.finish(note = "other")
        slot.finish(stopped = false)
        slot.stopping("mic") // A late signal from the closed session must not arm a new decoder.
        slot.finish(note = null)
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use { assertEquals(fresh, it.recognize()) }
    }

    @Test fun aWatcherCanCancelBeforeTheOwnerClaimsStop() = runTest {
        val slot = ParakeetStop(backgroundScope)
        val job = Job()
        val native = Decoder {
            job.cancel()
            slot.stopping("mic")
            slot.stopping("later")
            live
        }
        slot.wrap(native, source, job) { 25_000L }.use { it.recognize() }
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use { assertEquals(live, it.recognize()) }
    }

    @Test fun aNativeFailureAtStopLeavesNothingToUse() = runTest {
        val slot = ParakeetStop(backgroundScope)
        val job = Job()
        val failure = IllegalStateException("failed to decode")
        val native = Decoder {
            slot.stopping("mic")
            job.cancel()
            throw failure
        }
        try {
            slot.wrap(native, source, job) { 25_000L }.use { it.recognize() }
            error("Native failure was swallowed")
        } catch (error: IllegalStateException) {
            assertTrue(error === failure)
        }
        assertTrue(native.closed)
        val saved = Decoder { fresh }
        slot.wrap(saved, source, null) { 25_000L }.use { assertEquals(fresh, it.recognize()) }
        assertEquals(1, saved.calls)
    }

    @Test fun anInterruptedSavedJobCannotTakeTheResult() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish()
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use {
            try {
                Thread.currentThread().interrupt()
                it.recognize()
                error("Ignored cancellation on a cache hit")
            } catch (error: UserFacingException) {
                assertEquals(Failure.CANCELLED, error.failure)
            } finally {
                Thread.interrupted()
            }
            assertEquals(live, it.recognize())
        }
    }

    @Test fun anEmptyOrUnexpectedlyLargeResultIsNotKept() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish(emptyList())
        slot.finish(List(257) { live.single() })
        slot.finish(listOf(TimedWord(live.single().word.copy(text = "x".repeat(8193)))))
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use { assertEquals(fresh, it.recognize()) }
    }

    @Test fun theOlderTimerCannotEvictANewerCall() = runTest {
        val slot = ParakeetStop(backgroundScope)
        slot.finish()
        advanceTimeBy(10_000)
        val newer = listOf(live.single().copy(capMs = 73))
        slot.finish(newer)
        advanceTimeBy(50_001)
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use { assertEquals(newer, it.recognize()) }
        slot.finish()
        advanceTimeBy(60_001)
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use { assertEquals(fresh, it.recognize()) }
    }

    @Test fun closingTheAppScopeReleasesTheResult() = runTest {
        val scope = TestScope(testScheduler)
        val slot = ParakeetStop(scope)
        slot.finish()
        scope.cancel()
        advanceTimeBy(1)
        slot.wrap(Decoder { fresh }, source, null) { 25_000L }.use { assertEquals(fresh, it.recognize()) }
    }
}
