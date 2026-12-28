package io.codemyriad.zirmeto.adapters

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

private const val FAST_THREADS = 4
private val measuredChips = setOf("SM7675", "Tensor G4", "Tensor G5", "s5e8835")

// Four threads shortened speaker detection on these chips but used more CPU time.
// s5e8835 is the SoC identifier reported by the Galaxy A54.
// Choose once per streaming session so thread changes never reset speaker state.
internal fun speakerThreads(context: Context): Int {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 2
    val power = context.getSystemService(PowerManager::class.java)
    return speakerThreads(
        soc = Build.SOC_MODEL,
        charging = context.getSystemService(BatteryManager::class.java)?.isCharging == true,
        saver = power?.isPowerSaveMode != false,
        cool = power?.currentThermalStatus == PowerManager.THERMAL_STATUS_NONE,
    )
}

internal fun speakerThreads(soc: String, charging: Boolean, saver: Boolean, cool: Boolean): Int {
    val canUseMoreCpu = charging && !saver && cool
    return if (canUseMoreCpu && soc in measuredChips) FAST_THREADS else 2
}

// Parakeet and the speaker model each keep only a few cores busy, so a long job ends sooner when they work on the same
// window at once. That took about a third more processor time than in turns on two phones, so battery saver keeps them in
// turns. Low memory does too.
internal fun speakersDuringWords(context: Context): Boolean = speakersDuringWords(
    cores = Runtime.getRuntime().availableProcessors(),
    saver = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode != false,
    lowMemory = InstalledEngines.lowMemory(context, null),
)

private const val CORES_FOR_BOTH = 6

internal fun speakersDuringWords(cores: Int, saver: Boolean, lowMemory: Boolean): Boolean =
    cores >= CORES_FOR_BOTH && !saver && !lowMemory

/** Whether Cohere may go on with the next words on the processor while the job finds speakers. */
internal fun cohereDuringSpeakers(context: Context): Boolean =
    cohereDuringSpeakers(speakerThreads(context), speakersDuringWords(context))

// Only two speaker threads were measured beside the words. With four the two models would compete for the fast cores.
internal fun cohereDuringSpeakers(speakerThreads: Int, together: Boolean): Boolean = speakerThreads == 2 && together
