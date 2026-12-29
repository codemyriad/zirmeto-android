package io.codemyriad.zirmeto.processing

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import io.codemyriad.zirmeto.engine.job.RecordingInference
import io.codemyriad.zirmeto.recording.RecordingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Point-in-time resource snapshot evaluated before starting or continuing recording-time live transcription
 * (D-1337). Kept as pure data so backoff policy can be verified deterministically without Android services.
 */
data class RecordingResourceSnapshot(
    val thermalThrottled: Boolean = false,
    val powerSaveMode: Boolean = false,
    val lowMemory: Boolean = false,
    val isLowRamDevice: Boolean = false,
    val availableRamBytes: Long = Long.MAX_VALUE,
    val lowMemoryThresholdBytes: Long = 0L,
)

/**
 * CPU / memory / thermal / battery-saver backoff guard for recording-time live transcription (D-1337).
 *
 * Backs off cleanly (never dropping audio or failing capture) when:
 * - device thermal status is at or above `PowerManager.THERMAL_STATUS_SEVERE`,
 * - Android Battery Saver (`PowerManager.isPowerSaveMode`) is active,
 * - the OS flags low memory or the device is a low-RAM device, or
 * - available RAM headroom falls below [MIN_AVAILABLE_RAM_BYTES] or below
 *   `lowMemoryThresholdBytes * HEADROOM_NUMERATOR / HEADROOM_DENOMINATOR`.
 *
 * Once constrained, hysteresis requires higher RAM headroom ([RESUME_AVAILABLE_RAM_BYTES] and
 * `lowMemoryThresholdBytes * RESUME_HEADROOM_MULTIPLIER`) before resuming, avoiding rapid model
 * load/unload thrashing near the threshold.
 */
object RecordingResourceGuard {
    /** Minimum free RAM headroom required to keep live preview running (256 MiB). */
    const val MIN_AVAILABLE_RAM_BYTES: Long = 256L * 1024L * 1024L

    /** Higher free RAM headroom required to resume after a resource backoff (384 MiB). */
    const val RESUME_AVAILABLE_RAM_BYTES: Long = 384L * 1024L * 1024L

    /** Periodic sampling interval while a recording is active (5 seconds). */
    const val SAMPLE_INTERVAL_MS: Long = 5_000L

    /** Back off at 1.5x the OS low-memory threshold before Android begins killing background work. */
    private const val HEADROOM_NUMERATOR = 3L
    private const val HEADROOM_DENOMINATOR = 2L

    /** Require 2.0x the OS low-memory threshold to resume after backing off. */
    private const val RESUME_HEADROOM_MULTIPLIER = 2L

    /**
     * True when live preview should back off to protect capture durability, thermals, and battery.
     *
     * Pass [currentlyConstrained] = true when already backed off so hysteresis applies a higher RAM
     * threshold before clearing the constraint.
     */
    fun shouldBackOff(snapshot: RecordingResourceSnapshot, currentlyConstrained: Boolean = false): Boolean {
        val minFloor = if (currentlyConstrained) RESUME_AVAILABLE_RAM_BYTES else MIN_AVAILABLE_RAM_BYTES
        val thresholdHeadroom = if (snapshot.lowMemoryThresholdBytes > 0L) {
            if (currentlyConstrained) {
                snapshot.lowMemoryThresholdBytes * RESUME_HEADROOM_MULTIPLIER
            } else {
                snapshot.lowMemoryThresholdBytes / HEADROOM_DENOMINATOR * HEADROOM_NUMERATOR
            }
        } else {
            0L
        }
        val requiredRam = maxOf(minFloor, thresholdHeadroom)
        return snapshot.thermalThrottled ||
            snapshot.powerSaveMode ||
            snapshot.lowMemory ||
            snapshot.isLowRamDevice ||
            snapshot.availableRamBytes < requiredRam
    }

    private const val SORTFORMER_MIN_BYTES = 320L * 1024L * 1024L

    fun inference(
        snapshot: RecordingResourceSnapshot,
        api: Int,
        visible: Boolean,
        previous: RecordingInference = RecordingInference.OFF,
    ): RecordingInference = when {
        api < android.os.Build.VERSION_CODES.Q || !visible || shouldBackOff(snapshot) -> RecordingInference.OFF
        snapshot.availableRamBytes < SORTFORMER_MIN_BYTES -> RecordingInference.ASR
        previous == RecordingInference.ASR && snapshot.availableRamBytes < RESUME_AVAILABLE_RAM_BYTES -> RecordingInference.ASR
        snapshot.availableRamBytes < RESUME_AVAILABLE_RAM_BYTES -> RecordingInference.DIARIZATION
        else -> RecordingInference.NAMING
    }

    fun sample(context: Context, thermalThrottled: Boolean): RecordingResourceSnapshot {
        val app = context.applicationContext
        val activity = app.getSystemService(ActivityManager::class.java)
        val memInfo = activity?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo) }
        val power = app.getSystemService(PowerManager::class.java)
        return RecordingResourceSnapshot(
            thermalThrottled = thermalThrottled,
            powerSaveMode = power?.isPowerSaveMode == true,
            lowMemory = memInfo?.lowMemory == true,
            isLowRamDevice = activity?.isLowRamDevice == true,
            availableRamBytes = memInfo?.availMem ?: 0L,
            lowMemoryThresholdBytes = memInfo?.threshold ?: 0L,
        )
    }

    /** True when a fresh sample passes the higher resume threshold. Heat has its own signal and is left out. */
    fun hasRecovered(context: Context): Boolean =
        !shouldBackOff(sample(context, thermalThrottled = false), currentlyConstrained = true)

    /**
     * Samples system resource state periodically on [scope] only while [recordingState] is
     * [RecordingState.Active], exposing the cached result as a [StateFlow] so inference hot paths
     * never make binder calls.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(
        context: Context,
        scope: CoroutineScope,
        recordingState: StateFlow<RecordingState>,
        thermalThrottled: StateFlow<Boolean>,
        sampleIntervalMs: Long = SAMPLE_INTERVAL_MS,
    ): StateFlow<Boolean> {
        val constrained = MutableStateFlow(false)
        scope.launch {
            recordingState
                .map { it is RecordingState.Active }
                .distinctUntilChanged()
                .collectLatest { active ->
                    if (!active) {
                        constrained.value = false
                        return@collectLatest
                    }
                    while (isActive) {
                        constrained.value = shouldBackOff(
                            sample(context, thermalThrottled.value),
                            currentlyConstrained = constrained.value,
                        )
                        delay(sampleIntervalMs)
                    }
                }
        }
        return constrained.asStateFlow()
    }
}
