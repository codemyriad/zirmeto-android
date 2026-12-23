package io.codemyriad.zirmeto.galaxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WorkerExitTest {
    @Test
    fun aDeliveredDeathCallbackConfirmsShutdown() {
        assertTrue(awaitWorkerExit(CountDownLatch(0), 0) { error("No probe needed") })
    }

    @Test
    fun aLateCallbackDoesNotDiscardTheCacheOfADeadWorker() {
        val pending = CountDownLatch(1)
        assertTrue(awaitWorkerExit(pending, 0) { false })
        assertFalse(awaitWorkerExit(pending, 0) { true })
    }

    @Test
    fun anInterruptDuringCleanupDoesNotLoseAWorkerExitOrResetTheDeadline() {
        val signal = object : CountDownLatch(1) {
            var firstBudget = 0L
            override fun await(timeout: Long, unit: TimeUnit): Boolean {
                val remaining = unit.toNanos(timeout)
                if (firstBudget == 0L) {
                    firstBudget = remaining
                    throw InterruptedException()
                }
                assertTrue(remaining <= firstBudget)
                countDown()
                return true
            }
        }
        try {
            assertTrue(awaitWorkerExit(signal, 1_000) { error("Death was confirmed") })
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun cancellationIsPreservedEvenWhenTheWorkerHasAlreadyExited() {
        Thread.currentThread().interrupt()
        try {
            assertTrue(awaitWorkerExit(CountDownLatch(1), 0) { false })
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
