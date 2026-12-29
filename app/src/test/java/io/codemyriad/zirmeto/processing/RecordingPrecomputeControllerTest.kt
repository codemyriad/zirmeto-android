package io.codemyriad.zirmeto.processing

import android.os.PowerManager
import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.audio.RecordingSpace
import io.codemyriad.zirmeto.core.models.ParakeetSuggestion
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.engine.job.PrecomputeStopReason
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.recording.RecordingOutcome
import io.codemyriad.zirmeto.recording.RecordingPause
import io.codemyriad.zirmeto.recording.RecordingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [RecordingPrecomputeController] policy, resource/pause/background/thermal/preemption yielding,
 * AAC skip, OOM suppression, low-memory retry, and [ThermalMonitor] threshold using deterministic event gates (D88: zero sleeps).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecordingPrecomputeControllerTest {
    private class Harness(
        scope: CoroutineScope,
        initialMode: TranscriptionMode.ParseResult = TranscriptionMode.ParseResult(
            TranscriptionMode.TRANSCRIBE_WHILE_RECORDING,
            fellBackToDefault = false,
        ),
        deviceTotalRamBytes: Long = ParakeetSuggestion.MIN_TOTAL_BYTES,
        initialResourceConstrained: Boolean = false,
        onRecordingEnded: () -> Unit = {},
        run: suspend (String, () -> Boolean) -> PrecomputeStopReason,
    ) {
        val recording = MutableStateFlow<RecordingState>(RecordingState.Idle)
        val mode = MutableStateFlow(initialMode)
        val visible = MutableStateFlow(true)
        val throttled = MutableStateFlow(false)
        val busy = MutableStateFlow(false)
        val speech = MutableStateFlow<SpeechModel?>(SpeechModel.PARAKEET)
        val resourceConstrained = MutableStateFlow(initialResourceConstrained)
        val memoryRecovered = AtomicBoolean(true)
        val controller = RecordingPrecomputeController(
            RecordingPrecomputeController.Parts(
                scope = scope,
                recordingState = recording,
                transcriptionMode = mode,
                visible = visible,
                throttled = throttled,
                foregroundBusy = busy,
                speechModel = speech,
                deviceTotalRamBytes = { deviceTotalRamBytes },
                resourceConstrained = resourceConstrained,
                memoryRecovered = { memoryRecovered.get() },
                onRecordingEnded = onRecordingEnded,
                runPrecompute = run,
            ),
        )
    }

    private fun active(
        noteId: String = "note-1",
        format: CaptureFormat = CaptureFormat.OPUS,
        pause: RecordingPause? = null,
        elapsedMs: Long = 1_000L,
    ) = RecordingState.Active(
        noteId = noteId,
        title = "Meeting",
        defaultTitle = "Meeting",
        format = format,
        sampleRateHz = format.sampleRateHz,
        elapsedMs = elapsedMs,
        pause = pause,
        space = RecordingSpace.of(10_000_000_000L, 6_000L, Long.MAX_VALUE),
        warning = null,
    )

    @Test fun thermalThresholdTriggersAtSevereAndAbove() {
        assertFalse(ThermalMonitor.isThrottled(PowerManager.THERMAL_STATUS_NONE))
        assertFalse(ThermalMonitor.isThrottled(PowerManager.THERMAL_STATUS_LIGHT))
        assertFalse(ThermalMonitor.isThrottled(PowerManager.THERMAL_STATUS_MODERATE))
        assertTrue(ThermalMonitor.isThrottled(PowerManager.THERMAL_STATUS_SEVERE))
        assertTrue(ThermalMonitor.isThrottled(PowerManager.THERMAL_STATUS_CRITICAL))
        assertTrue(ThermalMonitor.isThrottled(PowerManager.THERMAL_STATUS_EMERGENCY))
    }

    @Test fun afterStopRecordOnlyAndAacNeverSpawnPrecompute() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val h = Harness(
            backgroundScope,
            initialMode = TranscriptionMode.ParseResult(TranscriptionMode.AFTER_STOP, fellBackToDefault = false),
        ) { _, _ ->
            starts.incrementAndGet()
            PrecomputeStopReason.YIELDED
        }

        h.recording.value = active(format = CaptureFormat.OPUS)
        runCurrent()
        assertEquals("AFTER_STOP must not spawn precompute", 0, starts.get())

        h.mode.value = TranscriptionMode.ParseResult(TranscriptionMode.RECORD_ONLY, fellBackToDefault = false)
        runCurrent()
        assertEquals("RECORD_ONLY must not spawn precompute", 0, starts.get())

        h.recording.value = active(format = CaptureFormat.M4A)
        h.mode.value = TranscriptionMode.ParseResult(
            TranscriptionMode.TRANSCRIBE_WHILE_RECORDING,
            fellBackToDefault = false,
        )
        runCurrent()
        assertEquals("API 26-28 AAC capture must not spawn precompute", 0, starts.get())

        h.controller.close()
    }

    @Test fun defaultParakeetPrecomputeRequiresSixGigabytesRamUnlessExplicitlyEnabled() =
        runTest(UnconfinedTestDispatcher()) {
            val lowRamStarts = AtomicInteger()
            val lowRam = Harness(
                backgroundScope,
                initialMode = TranscriptionMode.ParseResult(
                    TranscriptionMode.TRANSCRIBE_WHILE_RECORDING,
                    fellBackToDefault = true,
                ),
                deviceTotalRamBytes = 4_000_000_000L,
            ) { _, _ ->
                lowRamStarts.incrementAndGet()
                awaitCancellation()
            }

            lowRam.recording.value = active(format = CaptureFormat.OPUS)
            runCurrent()
            assertEquals("Default Parakeet precompute must not start below 6 GB RAM", 0, lowRamStarts.get())

            // Whistle (INCLUDED) is not blocked by the Parakeet 6 GB gate.
            lowRam.speech.value = SpeechModel.INCLUDED
            runCurrent()
            assertEquals("Default Whistle precompute may start below 6 GB RAM", 1, lowRamStarts.get())

            // Returning to Parakeet with default mode yields again.
            lowRam.speech.value = SpeechModel.PARAKEET
            runCurrent()
            assertEquals(1, lowRamStarts.get())

            // Explicitly stored transcribeWhileRecording overrides the default RAM gate.
            lowRam.mode.value = TranscriptionMode.ParseResult(
                TranscriptionMode.TRANSCRIBE_WHILE_RECORDING,
                fellBackToDefault = false,
            )
            runCurrent()
            assertEquals("Explicit transcribeWhileRecording must override the default RAM gate", 2, lowRamStarts.get())
            lowRam.controller.close()

            // Devices with >= 6 GB RAM run default Parakeet precompute.
            val sixGbStarts = AtomicInteger()
            val sixGb = Harness(
                backgroundScope,
                initialMode = TranscriptionMode.ParseResult(
                    TranscriptionMode.TRANSCRIBE_WHILE_RECORDING,
                    fellBackToDefault = true,
                ),
                deviceTotalRamBytes = ParakeetSuggestion.MIN_TOTAL_BYTES,
            ) { _, _ ->
                sixGbStarts.incrementAndGet()
                awaitCancellation()
            }

            sixGb.recording.value = active(format = CaptureFormat.OPUS)
            runCurrent()
            assertEquals("Default Parakeet precompute must start at >= 6 GB RAM", 1, sixGbStarts.get())
            sixGb.controller.close()
        }

    @Test fun yieldsImmediatelyOnPauseBackgroundThermalAndPreempt() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val cancels = AtomicInteger()
        val activeNow = AtomicInteger()
        val started = Channel<Int>(Channel.UNLIMITED)
        val stopped = Channel<Int>(Channel.UNLIMITED)
        val h = Harness(backgroundScope) { _, _ ->
            val n = starts.incrementAndGet()
            activeNow.incrementAndGet()
            started.trySend(n)
            var wasCancelled = false
            try {
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                wasCancelled = true
                throw cancelled
            } finally {
                activeNow.decrementAndGet()
                if (wasCancelled) stopped.trySend(cancels.incrementAndGet())
            }
        }

        h.speech.value = SpeechModel.COHERE_NANO
        h.recording.value = active()
        assertEquals(1, started.receive())
        assertEquals(1 to 1, starts.get() to activeNow.get())

        h.recording.value = active(pause = RecordingPause.USER)
        assertEquals(1, stopped.receive())
        assertEquals(0 to 1, activeNow.get() to cancels.get())
        h.recording.value = active(pause = null)
        assertEquals(2, started.receive())
        assertEquals(2 to 1, starts.get() to activeNow.get())

        h.visible.value = false
        assertEquals(2, stopped.receive())
        assertEquals(0 to 2, activeNow.get() to cancels.get())
        h.visible.value = true
        assertEquals(3, started.receive())
        assertEquals(3 to 1, starts.get() to activeNow.get())

        h.throttled.value = true
        assertEquals(3, stopped.receive())
        assertEquals(0 to 3, activeNow.get() to cancels.get())
        h.throttled.value = false
        assertEquals(4, started.receive())
        assertEquals(4 to 1, starts.get() to activeNow.get())

        h.busy.value = true
        assertEquals(4, stopped.receive())
        assertEquals(0 to 4, activeNow.get() to cancels.get())
        h.busy.value = false
        assertEquals(5, started.receive())
        assertEquals(5 to 1, starts.get() to activeNow.get())

        h.controller.stopAndJoin()
        assertEquals(5, stopped.receive())
        assertEquals(0 to 5, activeNow.get() to cancels.get())
        h.controller.close()
    }

    @Test fun oomSuppressesRestartForSameRecordingButAllowsNextRecording() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val seenNotes = Channel<String>(Channel.UNLIMITED)
        val h = Harness(backgroundScope) { noteId, _ ->
            starts.incrementAndGet()
            seenNotes.trySend(noteId)
            if (noteId == "note-1") PrecomputeStopReason.OUT_OF_MEMORY else PrecomputeStopReason.YIELDED
        }

        h.recording.value = active(noteId = "note-1")
        assertEquals("note-1", seenNotes.receive())
        runCurrent()
        assertEquals(1, starts.get())

        // Subsequent recording ticks, visibility changes, and pause/resume must NOT restart after OOM.
        h.recording.value = active(noteId = "note-1", elapsedMs = 2_000L)
        runCurrent()
        h.recording.value = active(noteId = "note-1", elapsedMs = 3_000L)
        runCurrent()
        h.visible.value = false
        runCurrent()
        h.visible.value = true
        runCurrent()
        h.recording.value = active(noteId = "note-1", pause = RecordingPause.USER, elapsedMs = 4_000L)
        runCurrent()
        h.recording.value = active(noteId = "note-1", pause = null, elapsedMs = 5_000L)
        runCurrent()
        assertEquals(1, starts.get())
        advanceTimeBy(RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS * 32)
        runCurrent()
        assertEquals("OUT_OF_MEMORY must not end like a cooldown", 1, starts.get())

        h.recording.value = RecordingState.Idle
        runCurrent()
        h.recording.value = active(noteId = "note-2")
        assertEquals("note-2", seenNotes.receive())
        assertEquals(2, starts.get())

        h.controller.close()
    }

    @Test fun cohereDecodeErrorSuppressesTicksOnlyForThatModelAndNote() = runTest(UnconfinedTestDispatcher()) {
        val starts = mutableListOf<String>()
        val h = Harness(backgroundScope) { noteId, _ ->
            starts += noteId
            PrecomputeStopReason.DECODE_ERROR
        }
        h.speech.value = SpeechModel.COHERE_NANO
        repeat(5) { tick ->
            h.recording.value = active(noteId = "first", elapsedMs = (tick + 1) * 1_000L)
            runCurrent()
        }
        assertEquals(listOf("first"), starts)
        h.speech.value = SpeechModel.PARAKEET
        runCurrent()
        h.speech.value = SpeechModel.COHERE_NANO
        runCurrent()
        assertEquals(listOf("first", "first"), starts)
        h.recording.value = active(noteId = "next")
        runCurrent()
        assertEquals(listOf("first", "first", "next"), starts)
        h.controller.close()
    }

    @Test fun lowMemoryBlocksRestartDuringCooldownButThermalAllowsResume() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val h = Harness(backgroundScope) { noteId, shouldContinue ->
            starts.incrementAndGet()
            if (noteId == "note-lm") {
                PrecomputeStopReason.LOW_MEMORY
            } else {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    if (!shouldContinue()) PrecomputeStopReason.YIELDED else PrecomputeStopReason.CANCELLED
                }
            }
        }

        h.speech.value = SpeechModel.COHERE_NANO
        h.recording.value = active(noteId = "note-lm")
        runCurrent()
        assertEquals(1, starts.get())
        h.recording.value = active(noteId = "note-lm", elapsedMs = 2_000L)
        runCurrent()
        assertEquals("LOW_MEMORY must block restart on same note during its cooldown", 1, starts.get())

        h.recording.value = active(noteId = "note-th")
        runCurrent()
        assertEquals(2, starts.get())
        h.throttled.value = true
        runCurrent()
        h.throttled.value = false
        runCurrent()
        assertEquals("Thermal yield must resume once unthrottled", 3, starts.get())
        h.controller.close()
    }

    @Test fun eachLowMemoryStopDoublesTheCooldownUpToABoundAndTheNextRecordingStartsAgain() =
        runTest(UnconfinedTestDispatcher()) {
            val cooldown = RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS
            val starts = AtomicInteger()
            val h = Harness(backgroundScope) { _, _ ->
                starts.incrementAndGet()
                PrecomputeStopReason.LOW_MEMORY
            }

            h.recording.value = active(noteId = "first")
            runCurrent()
            listOf(1, 2, 4, 8, 16, 16).forEachIndexed { index, factor ->
                advanceTimeBy(cooldown * factor)
                assertEquals("No restart before cooldown ${index + 1} ends", index + 1, starts.get())
                runCurrent()
                assertEquals("Cooldown ${index + 1} must end with one restart", index + 2, starts.get())
            }

            h.recording.value = active(noteId = "second")
            runCurrent()
            assertEquals("Another recording must start without waiting", 8, starts.get())
            advanceTimeBy(cooldown)
            runCurrent()
            assertEquals("Another recording must begin with the first cooldown", 9, starts.get())
            h.controller.close()
        }

    @Test fun lowMemoryRetryWaitsForRecoveredMemoryAndAClearGuard() = runTest(UnconfinedTestDispatcher()) {
        val cooldown = RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS
        val starts = AtomicInteger()
        val h = Harness(backgroundScope) { _, _ ->
            if (starts.incrementAndGet() == 1) PrecomputeStopReason.LOW_MEMORY else awaitCancellation()
        }

        h.memoryRecovered.set(false)
        h.recording.value = active()
        runCurrent()
        advanceTimeBy(cooldown + 10 * RecordingResourceGuard.SAMPLE_INTERVAL_MS)
        runCurrent()
        assertEquals("Memory below the resume threshold must block the retry", 1, starts.get())

        h.resourceConstrained.value = true
        h.memoryRecovered.set(true)
        advanceTimeBy(RecordingResourceGuard.SAMPLE_INTERVAL_MS)
        runCurrent()
        assertEquals("A constrained guard must block the retry", 1, starts.get())

        h.resourceConstrained.value = false
        runCurrent()
        assertEquals("The retry must start without a clock tick", 2, starts.get())
        h.recording.value = active(elapsedMs = 2_000L)
        advanceTimeBy(cooldown * 2)
        runCurrent()
        assertEquals("One cooldown must cause one restart", 2, starts.get())
        h.controller.close()
    }

    @Test fun lowMemoryRetryRespectsPauseAndRecordingEnd() = runTest(UnconfinedTestDispatcher()) {
        val cooldown = RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS
        val starts = AtomicInteger()
        val h = Harness(backgroundScope) { _, _ ->
            starts.incrementAndGet()
            PrecomputeStopReason.LOW_MEMORY
        }

        h.recording.value = active(noteId = "note-1")
        runCurrent()
        h.recording.value = active(noteId = "note-1", pause = RecordingPause.USER)
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals("A paused recording must not retry", 1, starts.get())
        h.recording.value = active(noteId = "note-1")
        runCurrent()
        assertEquals("Resuming after the cooldown must retry", 2, starts.get())

        h.recording.value = RecordingState.Idle
        advanceTimeBy(cooldown * 2)
        runCurrent()
        assertEquals("An ended recording must not retry", 2, starts.get())
        h.recording.value = active(noteId = "note-2")
        runCurrent()
        assertEquals("The next recording must start without waiting", 3, starts.get())
        h.controller.close()
    }

    @Test fun lowMemoryCooldownReplacesTheShorterGuardCooldown() = runTest(UnconfinedTestDispatcher()) {
        val cooldown = RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS
        val starts = AtomicInteger()
        // The guard trips while the worker is already ending with LOW_MEMORY.
        val h = Harness(backgroundScope) { _, _ ->
            starts.incrementAndGet()
            try {
                awaitCancellation()
            } catch (_: CancellationException) {
                PrecomputeStopReason.LOW_MEMORY
            }
        }

        h.recording.value = active()
        runCurrent()
        h.resourceConstrained.value = true
        runCurrent()
        h.resourceConstrained.value = false
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals(2, starts.get())

        h.resourceConstrained.value = true
        runCurrent()
        h.resourceConstrained.value = false
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals("The guard's cooldown must not shorten the second low-memory cooldown", 2, starts.get())
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals(3, starts.get())
        h.controller.close()
    }

    @Test fun everyMemoryYieldAfterALowMemoryStopDoublesTheCooldown() = runTest(UnconfinedTestDispatcher()) {
        val cooldown = RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS
        val starts = AtomicInteger()
        // The second run yields to its own sampler while the guard is clear. Its model is closed, so memory looks recovered.
        val h = Harness(backgroundScope) { _, _ ->
            when (starts.incrementAndGet()) {
                1 -> PrecomputeStopReason.LOW_MEMORY
                2 -> PrecomputeStopReason.YIELDED
                else -> awaitCancellation()
            }
        }

        h.recording.value = active()
        runCurrent()
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals(2, starts.get())
        h.recording.value = active(elapsedMs = 2_000L)
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals("A yield without a guard trip must wait for the second cooldown", 2, starts.get())
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals(3, starts.get())

        h.resourceConstrained.value = true
        runCurrent()
        h.resourceConstrained.value = false
        advanceTimeBy(cooldown * 3)
        runCurrent()
        assertEquals("A guard trip must wait for the third cooldown", 3, starts.get())
        advanceTimeBy(cooldown)
        runCurrent()
        assertEquals(4, starts.get())
        h.controller.close()
    }

    @Test fun screenOffAndHeatAfterALowMemoryStopResumeWithoutACooldown() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val h = Harness(backgroundScope) { _, _ ->
            if (starts.incrementAndGet() == 1) {
                PrecomputeStopReason.LOW_MEMORY
            } else {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    PrecomputeStopReason.YIELDED
                }
            }
        }

        h.recording.value = active()
        runCurrent()
        advanceTimeBy(RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS)
        runCurrent()
        assertEquals(2, starts.get())
        h.visible.value = false
        runCurrent()
        h.visible.value = true
        runCurrent()
        assertEquals("Screen on must resume at once", 3, starts.get())
        h.throttled.value = true
        runCurrent()
        h.throttled.value = false
        runCurrent()
        assertEquals("Cooling down must resume at once", 4, starts.get())
        h.controller.close()
    }

    @Test fun resourceConstraintBacksOffAndResumesWhenHeadroomRecovers() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val continueChecks = Channel<Boolean>(Channel.UNLIMITED)
        val cleared = AtomicInteger()
        val h = Harness(
            backgroundScope,
            initialResourceConstrained = true,
            onRecordingEnded = { cleared.incrementAndGet() },
        ) { _, shouldContinue ->
            starts.incrementAndGet()
            continueChecks.trySend(shouldContinue())
            awaitCancellation()
        }

        h.speech.value = SpeechModel.COHERE_NANO
        h.resourceConstrained.value = RecordingResourceGuard.shouldBackOff(RecordingResourceSnapshot(powerSaveMode = true))
        h.recording.value = active(noteId = "note-rg", elapsedMs = 1_000L)
        runCurrent()
        assertEquals("Constrained resources must block precompute start", 0, starts.get())

        // Clearing the StateFlow triggers reconcile directly without needing a clock tick.
        h.resourceConstrained.value = false
        runCurrent()
        assertEquals("Recovering headroom must start precompute", 1, starts.get())
        assertTrue(continueChecks.receive())

        val clearedBeforeFinishing = cleared.get()
        h.recording.value = RecordingState.Finishing("note-rg", "Meeting", 2_000L)
        runCurrent()
        assertEquals("Finishing must keep live transcript visible until Ended", clearedBeforeFinishing, cleared.get())

        h.recording.value = RecordingState.Ended(null, RecordingOutcome.CouldNotStart)
        runCurrent()
        assertEquals("Ended must clear live transcript board", clearedBeforeFinishing + 1, cleared.get())
        h.controller.close()
    }

    @Test fun flappingResourceGuardDoesNotRestartWorkerInALoop() = runTest(UnconfinedTestDispatcher()) {
        val starts = AtomicInteger()
        val started = Channel<Int>(Channel.UNLIMITED)
        val stopped = Channel<Int>(Channel.UNLIMITED)
        val h = Harness(backgroundScope) { _, _ ->
            val n = starts.incrementAndGet()
            started.trySend(n)
            try {
                awaitCancellation()
            } finally {
                stopped.trySend(n)
            }
        }

        h.recording.value = active(noteId = "note-flap", elapsedMs = 1_000L)
        assertEquals(1, started.receive())

        // Guard trips while worker is running -> yields and enters cooldown.
        h.resourceConstrained.value = true
        assertEquals(1, stopped.receive())

        // Rapidly flapping the guard and ticking elapsedMs during cooldown must NOT restart the worker.
        repeat(5) { step ->
            h.resourceConstrained.value = false
            h.recording.value = active(noteId = "note-flap", elapsedMs = (step + 2) * 1_000L)
            runCurrent()
            h.resourceConstrained.value = true
            runCurrent()
        }
        h.resourceConstrained.value = false
        runCurrent()
        assertEquals("Flapping guard within cooldown must not restart worker", 1, starts.get())

        // Once the cooldown expires with headroom clear, the worker resumes automatically without a clock tick.
        advanceTimeBy(RecordingPrecomputeController.DEFAULT_RESOURCE_COOLDOWN_MS)
        runCurrent()
        assertEquals(2, started.receive())
        assertEquals(2, starts.get())

        h.controller.close()
    }
}
