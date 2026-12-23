package io.codemyriad.zirmeto.galaxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncoderAttemptTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun aSecondSessionCannotClearTheActiveSessionAndOneDeathOnlySkipsOneRetry() {
        val first = EncoderAttempt(folder.root, GalaxyGpu.ADRENO)
        try {
            assertTrue(first.start())
            val second = EncoderAttempt(folder.root, GalaxyGpu.ADRENO)
            assertFalse(second.start())
            second.finish(interrupted = false)
        } finally {
            first.finish(interrupted = true)
        }
        checkAttempt(expected = false)
        checkAttempt(expected = true)
        checkAttempt(expected = true)
    }

    @Test
    fun onlyAStaleMarkerClearsCompiledProgramsBeforeRetry() {
        val cache = EncoderAttempt.programCache(folder.root)
        assertTrue(cache.mkdir())
        val binary = cache.resolve("kernel.clbin")
        val unrelated = folder.newFile()
        assertTrue(binary.createNewFile())
        checkAttempt(expected = true)
        assertTrue(binary.isFile)
        val interrupted = EncoderAttempt(folder.root, GalaxyGpu.ADRENO)
        try {
            assertTrue(interrupted.start())
            checkAttempt(expected = false)
            assertTrue(binary.isFile)
        } finally {
            interrupted.finish(interrupted = true)
        }
        checkAttempt(expected = false)
        assertFalse(binary.exists())
        assertTrue(unrelated.isFile)
        checkAttempt(expected = true)
    }

    @Test
    fun anInterruptedVulkanRunOnlyAffectsTheNextVulkanAttempt() {
        val cache = EncoderAttempt.programCache(folder.root)
        assertTrue(cache.mkdir())
        val binary = cache.resolve("kernel.clbin")
        assertTrue(binary.createNewFile())
        val first = EncoderAttempt(folder.root, GalaxyGpu.XCLIPSE)
        try {
            assertTrue(first.start())
        } finally {
            first.finish(interrupted = true)
        }
        checkAttempt(expected = true)
        for (expected in listOf(false, true)) {
            val next = EncoderAttempt(folder.root, GalaxyGpu.XCLIPSE)
            try {
                if (expected) assertTrue(next.start()) else assertFalse(next.start())
            } finally {
                next.finish(interrupted = false)
            }
        }
        assertTrue(binary.isFile)
    }

    @Test
    fun cancellationAcknowledgedByTheWorkerDoesNotBlockTheNextJob() {
        checkAttempt(expected = true)
        checkAttempt(expected = true)
    }

    private fun checkAttempt(expected: Boolean) {
        val attempt = EncoderAttempt(folder.root, GalaxyGpu.ADRENO)
        try {
            if (expected) assertTrue(attempt.start()) else assertFalse(attempt.start())
        } finally {
            attempt.finish(interrupted = false)
        }
    }
}
