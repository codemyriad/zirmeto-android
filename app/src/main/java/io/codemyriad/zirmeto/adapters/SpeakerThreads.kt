package io.codemyriad.zirmeto.adapters

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

private const val FAST_THREADS = 4
private val measuredChips = setOf("SM7675", "Tensor G5")

// Four threads reduced wall time but used more CPU on both tested SoCs.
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
