package io.codemyriad.zirmeto.galaxy

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereWords
import io.codemyriad.zirmeto.engine.cohere.TranscribeException
import io.codemyriad.zirmeto.engine.cohere.TranscribeSession
import io.codemyriad.zirmeto.engine.cohere.TranscribeWords
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class GalaxySessionTest {
    private val samples = FloatArray(16_001) { it.toFloat() }
    private val remote = Worker()
    private val cpu = Cpu()
    private var opens = 0
    private var accelerated = false
    private val session = GalaxySession(remote, { opens++; cpu }) { accelerated = it }

    private fun run() = session.run(samples, 16_000, "it", true)

    @Test
    fun shortSpeechDoesNotPayForGpuStartup() {
        val eightMinutes = 480L * 16_000
        assertFalse(enoughGalaxySpeech(0L))
        assertFalse(enoughGalaxySpeech(eightMinutes - 1L))
        assertTrue(enoughGalaxySpeech(eightMinutes))
    }

    @Test
    fun deathAfterSuccessReplaysExactlyOneActivePrefixAndPermanentlyRetiresTheWorker() {
        assertEquals(0, run())
        assertEquals("gpu", session.fullText())
        assertTrue(accelerated)
        assertArrayEquals(arrayOf("gpu"), session.words().texts)
        assertEquals(0, opens)
        remote.answer = null
        assertEquals(0, run())
        assertFalse(accelerated)
        assertEquals(1, remote.closed)
        assertSame(samples, cpu.input)
        assertEquals(1, cpu.runs)
        assertEquals("cpu", session.fullText())
        assertArrayEquals(arrayOf("cpu"), session.words().texts)
        assertEquals(0, run())
        assertEquals(1, opens)
        assertEquals(2, remote.calls)
        assertEquals(2, cpu.runs)
        session.close()
        session.close()
        assertEquals(1, cpu.closed)
        assertEquals(1, remote.closed)
        assertNull(session.fullText())
    }

    @Test
    fun explicitSilenceClearsPriorWordsAndLeavesTheWorkerAvailable() {
        val speech = remote.answer
        assertEquals(0, run())
        remote.answer = EncoderReply.unpack("", emptyArray(), longArrayOf(), longArrayOf())
        assertEquals(0, run())
        assertEquals("", session.fullText())
        assertEquals(0, session.words().texts.size)
        remote.answer = speech
        assertEquals(0, run())
        assertEquals("gpu", session.fullText())
        assertEquals(0, opens)
        assertEquals(3, remote.calls)
        session.close()
    }

    @Test
    fun aLongEmptyDecodeGetsCheckedByTheCpuInsteadOfLosingASentence() {
        val empty = EncoderReply("", TranscribeWords(emptyArray(), longArrayOf(), longArrayOf()))
        assertTrue(empty.valid(64_000))
        assertFalse(empty.valid(64_001))
        remote.answer = empty
        cpu.expectedCount = 64_001
        val pcm = FloatArray(64_001)
        assertEquals(0, session.run(pcm, pcm.size, "it", true))
        assertEquals("cpu", session.fullText())
        assertSame(pcm, cpu.input)
        assertEquals(1, remote.closed)
        assertEquals(1, cpu.runs)
        assertFalse(accelerated)
        session.close()
    }

    @Test
    fun missingFieldsCannotBecomeSilence() {
        val words = emptyArray<String>()
        val times = longArrayOf()
        assertNull(EncoderReply.unpack(null, words, times, times))
        assertNull(EncoderReply.unpack("", null, times, times))
        assertNull(EncoderReply.unpack("", words, null, times))
        assertNull(EncoderReply.unpack("", words, times, null))
        assertFalse(EncoderReply("", TranscribeWords(words, longArrayOf(0), times)).valid(16_000))
        remote.answer = EncoderReply.unpack(null, null, null, null)
        assertEquals(0, run())
        assertEquals("cpu", session.fullText())
        assertEquals(1, opens)
        session.close()
    }

    @Test
    fun malformedAndInconsistentRepliesAreCheckedAgainOnTheHost() {
        val invalid = listOf(
            TranscribeWords(arrayOf("one"), longArrayOf(), longArrayOf(1)),
            TranscribeWords(arrayOf("one"), longArrayOf(-1), longArrayOf(1)),
            TranscribeWords(arrayOf("one"), longArrayOf(2), longArrayOf(1)),
            TranscribeWords(arrayOf("one"), longArrayOf(1), longArrayOf(1_001)),
            TranscribeWords(arrayOf("a", "b"), longArrayOf(30, 20), longArrayOf(40, 50)),
            TranscribeWords(arrayOf(""), longArrayOf(1), longArrayOf(1)),
            TranscribeWords(emptyArray(), longArrayOf(), longArrayOf()),
            TranscribeWords(arrayOf("x".repeat(17_000)), longArrayOf(1), longArrayOf(1)),
        )
        for (words in invalid) {
            assertFalse(EncoderReply("hello", words).valid(16_000))
        }
        remote.answer = EncoderReply("hello", invalid.first())
        assertEquals(0, run())
        assertFalse(accelerated)
        assertEquals("cpu", session.fullText())
        cpu.status = CohereWords.STATUS_OUTPUT_REPETITION
        assertEquals(cpu.status, run())
        assertEquals(1, opens)
        session.close()
    }

    @Test
    fun cancellationDuringBindStopsTheWaitAndCannotBeOverriddenByALateReply() {
        remote.wait = true
        val inFlight = FutureTask { run() }
        Thread(inFlight).start()
        assertTrue(remote.entered.await(5, TimeUnit.SECONDS))
        session.abort()
        assertEquals(CohereWords.STATUS_ABORTED, inFlight.get(5, TimeUnit.SECONDS))
        assertEquals(CohereWords.STATUS_ABORTED, run())
        assertEquals(0, opens)
        assertNull(session.fullText())
        assertTrue(session.words().texts.isEmpty())
        session.close()
        assertEquals(1, remote.closed)
    }

    @Test
    fun cancellationDuringCpuLoadNeverStartsAnotherDecodeOrLeaksTheHandle() {
        remote.answer = null
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pair = GalaxySession(remote, {
            loading.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            cpu
        }) {}
        val inFlight = FutureTask { pair.run(samples, 16_000, "it", true) }
        Thread(inFlight).start()
        assertTrue(loading.await(5, TimeUnit.SECONDS))
        pair.abort()
        release.countDown()
        assertEquals(CohereWords.STATUS_ABORTED, inFlight.get(5, TimeUnit.SECONDS))
        assertEquals(0, cpu.runs)
        pair.close()
        assertEquals(1, cpu.closed)
    }

    @Test
    fun abortAfterFallbackStopsCpuAndDoesNotAccessAClosedHandle() {
        remote.answer = null
        assertEquals(0, run())
        session.abort()
        session.close()
        session.abort()
        assertEquals(1, cpu.aborts)
        assertEquals(1, cpu.closed)
    }

    @Test
    fun cpuOpenRefusalIsAModelFailureAndClearsPriorWords() {
        val pair = GalaxySession(remote, {
            opens++
            throw TranscribeException(7, "memory")
        }) {}
        assertEquals(0, pair.run(samples, 16_000, "it", true))
        remote.answer = null
        val refusal = assertThrows(UserFacingException::class.java) { pair.run(samples, 16_000, "it", true) }
        assertEquals(Failure.MODEL, refusal.failure)
        assertEquals(7, (refusal.cause as TranscribeException).status)
        assertEquals(1, opens)
        assertNull(pair.fullText())
        assertTrue(pair.words().texts.isEmpty())
        pair.close()
    }

    @Test
    fun abortAfterSuccessCannotConvertACompleteResultToAnEmptyTranscript() {
        assertEquals(0, run())
        session.abort()
        assertEquals("gpu", session.fullText())
        assertArrayEquals(arrayOf("gpu"), session.words().texts)
        assertEquals(CohereWords.STATUS_ABORTED, run())
        assertTrue(session.words().texts.isEmpty())
        session.close()
    }

    @Test
    fun deviceSelectionIsRestrictedToTheTestedPhonesAndReleases() {
        val s25 = "AP3A.240905.015.A2"
        val s26 = "BP4A.251205.006"
        assertTrue(GalaxyGpu.ADRENO.supports("samsung", "SM-S938U1", 35, s25, "SM8750"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("samsung", "SM-S938U1", 35, s25, "SM8750"))
        assertTrue(GalaxyGpu.ADRENO.supports("Samsung", "SM-S948U1", 36, s26, "SM8850"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("Samsung", "SM-S948U1", 36, s26, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S938U1", 36, s25, "SM8750"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S948B", 36, s26, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("other", "SM-S948U1", 36, s26, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S948U1", 36, "new", "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S938U1", 35, s25, "unknown"))
    }

    @Test
    fun onlyTheMeasuredGalaxyS26CanUseAdreno() {
        val os = "BP4A.251205.006"
        assertTrue(GalaxyGpu.ADRENO.supports("samsung", "SM-S942U1", 36, os, "SM8850"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("samsung", "SM-S942U1", 36, os, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S947U1", 36, os, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S942B", 36, os, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S942U1", 36, os, "SM8750"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S942U1", 35, os, "SM8850"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-S942U1", 36, "new", "SM8850"))
    }

    @Test
    fun xclipseIsRestrictedToTheMeasuredA56Build() {
        val os = "AP3A.240905.015.A2"
        assertTrue(GalaxyGpu.XCLIPSE.supports("samsung", "SM-A566U1", 35, os, "s5e8855"))
        assertFalse(GalaxyGpu.ADRENO.supports("samsung", "SM-A566U1", 35, os, "s5e8855"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("samsung", "SM-A556E", 35, os, "s5e8855"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("samsung", "SM-A566U1", 35, os, "s5e8845"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("samsung", "SM-A566U1", 36, os, "s5e8855"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("samsung", "SM-A566U1", 35, "unknown", "s5e8855"))
        assertFalse(GalaxyGpu.XCLIPSE.supports("other", "SM-A566U1", 35, os, "s5e8855"))
    }

    private fun statuses(gpu: GalaxyGpu, starting: Boolean) =
        (-1..6).filter { galaxyPowerReady(true, false, it, starting, gpu) }

    @Test
    fun adrenoStartsOnAWarmPhoneAndContinuesUntilCritical() {
        assertEquals(listOf(0, 1), statuses(GalaxyGpu.ADRENO, starting = true))
        assertEquals(listOf(0, 1, 2, 3), statuses(GalaxyGpu.ADRENO, starting = false))
    }

    @Test
    fun xclipseStartsOnlyOnACoolPhoneAndStopsAtModerate() {
        assertEquals(listOf(0), statuses(GalaxyGpu.XCLIPSE, starting = true))
        assertEquals(listOf(0, 1), statuses(GalaxyGpu.XCLIPSE, starting = false))
    }

    @Test
    fun theGpuNeedsAChargingPhoneWithoutBatterySaverAndAKnownThermalStatus() {
        for (gpu in GalaxyGpu.entries) for (starting in listOf(true, false)) {
            assertTrue(galaxyPowerReady(true, false, 0, starting, gpu))
            assertFalse(galaxyPowerReady(false, false, 0, starting, gpu))
            assertFalse(galaxyPowerReady(null, false, 0, starting, gpu))
            assertFalse(galaxyPowerReady(true, true, 0, starting, gpu))
            assertFalse(galaxyPowerReady(true, null, 0, starting, gpu))
            assertFalse(galaxyPowerReady(true, false, null, starting, gpu))
        }
    }

    private class Worker : EncoderWorker {
        var answer: EncoderReply? = EncoderReply("gpu", TranscribeWords(arrayOf("gpu"), longArrayOf(0), longArrayOf(1_000)))
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        var wait = false
        var calls = 0
        var closed = 0

        override fun decode(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): EncoderReply? {
            calls++
            entered.countDown()
            if (wait) check(cancelled.await(5, TimeUnit.SECONDS))
            return answer
        }

        override fun cancel() = cancelled.countDown()
        override fun close() { closed++ }
    }

    private class Cpu : TranscribeSession {
        var input: FloatArray? = null
        var expectedCount = 16_000
        var runs = 0
        var aborts = 0
        var closed = 0
        var status = 0

        override fun run(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int {
            check(closed == 0)
            input = pcm
            assertEquals(expectedCount, count)
            assertEquals("it", language)
            assertTrue(verbatim)
            runs++
            return status
        }

        override fun fullText() = "cpu"
        override fun words() = TranscribeWords(arrayOf("cpu"), longArrayOf(0), longArrayOf(1_000))
        override fun describe(status: Int) = status.toString()
        override fun abort() { check(closed == 0); aborts++ }
        override fun close() { closed++ }
    }
}
