package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.asr.InMemoryCohereRawCache
import io.codemyriad.zirmeto.core.format.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CohereDecodeAheadTest {
    private val caller = Thread.currentThread()

    @Test
    fun aBoundedNumberOfWindowsRunsAheadAndAllPublicationsStayOnTheCaller() {
        val last = COHERE_WINDOWS_AHEAD + 5
        val decoded = AtomicInteger()
        val finished = List(last + 1) { CountDownLatch(1) }
        val published = mutableListOf<Int>()
        withExecutor { worker ->
            processCohereWindows(
                indices = 0..last,
                worker = worker,
                checkActive = { assertSame(caller, Thread.currentThread()) },
                prepare = { i ->
                    assertFalse(caller === Thread.currentThread())
                    assertEquals(i, decoded.getAndIncrement())
                    finished[i].countDown()
                    i
                },
            ) { i, result ->
                assertSame(caller, Thread.currentThread())
                assertEquals(i, result)
                val furthest = minOf(i + COHERE_WINDOWS_AHEAD, last)
                assertTrue(finished[furthest].await(10, TimeUnit.SECONDS))
                worker.executor.submit {}.get(10, TimeUnit.SECONDS)
                assertEquals(furthest + 1, decoded.get())
                published += result
            }
        }
        assertEquals((0..last).toList(), published)
    }

    @Test
    fun theWindowsAheadStopWhenTheHardwareStopsBeingReadyAndContinueWhenItRecovers() {
        val decoded = mutableListOf<Int>() // Written by the decoder thread, read behind its queue.
        val seen = mutableListOf<Int>()
        withExecutor(ready = { decoded.last() != 2 }) { worker ->
            processCohereWindows(0..7, worker, checkActive = {}, prepare = { it.also(decoded::add) }) { i, result ->
                assertEquals(i, result)
                worker.executor.submit {}.get(10, TimeUnit.SECONDS)
                seen += decoded.size
            }
        }
        assertEquals((0..7).toList(), decoded)
        // Window 2 loses the hardware: 3 waits for the caller, then the rest runs ahead again.
        assertEquals(listOf(3, 3, 3, 8, 8, 8, 8, 8), seen)
    }

    @Test
    fun aFailedPublicationDoesNotStartTheQueuedWindows() {
        val expected = IllegalStateException("checkpoint")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decoded = mutableListOf<Int>()
        withExecutor(abandon = { release.countDown() }) { worker ->
            val failure = assertThrows(IllegalStateException::class.java) {
                processCohereWindows(0..4, worker, checkActive = {}, prepare = {
                    decoded += it
                    if (it == 1) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    it
                }) { _, _ ->
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    throw expected
                }
            }
            assertSame(expected, failure)
            assertEquals(listOf(0, 1), decoded)
        }
    }

    @Test
    fun aStopDuringTheDecodePreventsPublicationAndTheNextDecode() {
        val pause = IllegalStateException("stop")
        val prepared = AtomicInteger()
        withExecutor { worker ->
            val failure = assertThrows(IllegalStateException::class.java) {
                processCohereWindows(
                    1..3,
                    worker,
                    checkActive = { if (prepared.get() != 0) throw pause },
                    prepare = { prepared.incrementAndGet() },
                ) { _, _ -> error("Paused result was published") }
            }
            assertSame(pause, failure)
            assertEquals(1, prepared.get())
        }
    }

    @Test
    fun cpuFallbackProcessesOnlyOneWindowAtATime() {
        var complete = 0
        withExecutor(ready = { false }) { worker ->
            processCohereWindows(
                0..3,
                worker,
                checkActive = {},
                prepare = { complete },
            ) { index, publishedCount ->
                // Wait behind any accidentally queued work.
                worker.executor.submit {}.get(10, TimeUnit.SECONDS)
                assertEquals(index, publishedCount)
                complete++
            }
        }
        assertEquals(4, complete)
    }

    @Test
    fun aFailedNextWindowDoesNotLoseTheCurrentCheckpointOrWrapTheError() {
        val expected = UserFacingException(Failure.MODEL)
        val published = mutableListOf<Int>()
        withExecutor { executor ->
            val failure = assertThrows(UserFacingException::class.java) {
                processCohereWindows(
                    1..3,
                    executor,
                    checkActive = {},
                    prepare = { if (it == 2) throw expected else it },
                ) { _, result -> published += result }
            }
            assertSame(expected, failure)
        }
        assertEquals(listOf(1), published)
    }

    @Test
    fun aFailedCheckpointWinsAndTheWorkerHasFinishedBeforeReturning() {
        val expected = IllegalStateException("checkpoint")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        withExecutor(abandon = { release.countDown() }) { executor ->
            val failure = assertThrows(IllegalStateException::class.java) {
                processCohereWindows(
                    1..3,
                    executor,
                    checkActive = {},
                    prepare = {
                        if (it == 2) {
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            finished.countDown()
                            error("speculative")
                        }
                        it
                    },
                ) { _, _ ->
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    throw expected
                }
            }
            assertSame(expected, failure)
            assertEquals(0L, finished.count)
        }
    }

    @Test
    fun interruptionWhileWaitingCancelsPublicationAndRestoresTheFlag() {
        withExecutor { executor ->
            try {
                val failure = assertThrows(UserFacingException::class.java) {
                    processCohereWindows(
                        1..2,
                        executor,
                        checkActive = {},
                        prepare = {
                            caller.interrupt()
                            it
                        },
                    ) { _, _ -> error("Interrupted result was published") }
                }
                assertEquals(Failure.CANCELLED, failure.failure)
                assertTrue(caller.isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun cacheHitsAndUnpublishedDecodesDoNotAdvanceCheckpointTime() {
        val spans = List(3) { CohereSpan(it * 16_000L, (it + 1) * 16_000L, "silence") }
        val cache = InMemoryCohereRawCache()
        val checkpoints = mutableListOf<Long>()
        val lastDecode = CountDownLatch(1)
        var elapsed = 0L
        var calls = 0
        withExecutor { executor ->
            fun run() = CohereFinalPipeline.finalizeTrack(
                originalSpans = spans,
                readSlice = { start, _ -> FloatArray(16_000) { start / 100_000f } },
                decodeRaw = { samples ->
                    val n = (samples[0] * 100).toInt()
                    calls++
                    if (n == 32) lastDecode.countDown()
                    CohereDecode(listOf(Word("source", 0, 500, "word$n")), complete = n != 16, elapsedMs = 100L + n)
                },
                cache = cache,
                decodeAhead = executor,
                languageProvider = { null },
                onDecoded = { elapsed += it },
                onGroupComplete = { done, words, _ ->
                    assertSame(caller, Thread.currentThread())
                    if (done == 2) assertTrue(lastDecode.await(10, TimeUnit.SECONDS))
                    assertEquals(done, words.size)
                    checkpoints += elapsed
                },
            )

            val cold = run()
            val warm = run()
            assertEquals(cold.transcript, warm.transcript)
            assertEquals(3, cold.decodedSegments)
            assertEquals(2, warm.cacheHits)
            assertEquals(1, warm.decodedSegments)
        }
        assertEquals(4, calls)
        assertEquals(listOf(100L, 216L, 348L, 348L, 464L, 464L), checkpoints)
    }

    private fun withExecutor(
        ready: () -> Boolean = { true },
        abandon: () -> Unit = {},
        block: (CohereDecodeAhead) -> Unit,
    ) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            block(CohereDecodeAhead(executor, ready, abandon))
        } finally {
            executor.shutdown()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS))
        }
    }
}
