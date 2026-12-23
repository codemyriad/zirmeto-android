package io.codemyriad.zirmeto.galaxy

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import io.codemyriad.zirmeto.BuildConfig
import io.codemyriad.zirmeto.adapters.FinalEncoder
import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeSession

internal enum class GalaxyGpu(val library: String, val marker: String) {
    ADRENO("zirmeto_opencl", "opencl-active"),
    XCLIPSE("zirmeto_xclipse", "vulkan-active"),
}

internal val packagedGpu: GalaxyGpu
    get() = if (BuildConfig.XCLIPSE_APP) GalaxyGpu.XCLIPSE else GalaxyGpu.ADRENO

internal fun galaxyEncoder(context: Context): FinalEncoder? {
    if (!BuildConfig.GALAXY_APP || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
    val supported = packagedGpu.supports(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, Build.ID, Build.SOC_MODEL)
    return if (supported) GalaxyEncoder(context.applicationContext) else null
}

internal fun GalaxyGpu.supports(manufacturer: String, model: String, api: Int, build: String, soc: String): Boolean {
    if (!manufacturer.equals("samsung", ignoreCase = true)) return false
    val android15 = api == Build.VERSION_CODES.VANILLA_ICE_CREAM && build == "AP3A.240905.015.A2"
    val android16 = api == Build.VERSION_CODES.BAKLAVA && build == "BP4A.251205.006"
    return when (this) {
        GalaxyGpu.ADRENO ->
            (model == "SM-S938U1" && android15 && soc == "SM8750") ||
                (model == "SM-S948U1" && android16 && soc == "SM8850")
        GalaxyGpu.XCLIPSE -> model == "SM-A566U1" && android15 && soc == "s5e8855"
    }
}

// Starting the worker on an already warm phone can mean paying for two model
// loads if Android soon raises the thermal status and we have to switch to CPU.
internal fun galaxyPowerReady(charging: Boolean?, saving: Boolean?, thermal: Int?, starting: Boolean = true): Boolean {
    if (charging != true || saving != false) return false
    return when (thermal) {
        PowerManager.THERMAL_STATUS_NONE -> true
        PowerManager.THERMAL_STATUS_LIGHT -> !starting
        else -> false
    }
}

// Even on the supported phones, compiling GPU programs can cost more than
// decoding a short message. Count only speech that still needs transcription.
private const val MIN_SPEECH_SAMPLES = 8L * 60 * CohereFinal.RATE

internal fun enoughGalaxySpeech(samples: Long): Boolean = samples >= MIN_SPEECH_SAMPLES

@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
private class GalaxyEncoder(private val context: Context) : FinalEncoder {
    private val power = context.getSystemService(PowerManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val accelerated = ThreadLocal<Boolean>()

    override val available get() = TranscribeNative.available

    override fun forSpeech(remainingSamples: Long) =
        takeIf { enoughGalaxySpeech(remainingSamples) && ready(starting = true) }

    override fun open(model: String, threads: Int): TranscribeSession {
        accelerated.remove()
        return GalaxySession(
            GalaxyWorker(context, model, threads) { ready(starting = false) },
            { TranscribeNative.open(model, threads) },
            { enabled -> if (enabled) accelerated.set(true) else accelerated.remove() },
        )
    }

    override fun readyForOverlap() = accelerated.get() == true && ready(starting = false)

    private fun ready(starting: Boolean): Boolean = try {
        galaxyPowerReady(battery?.isCharging, power?.isPowerSaveMode, power?.currentThermalStatus, starting) &&
            enoughMemory()
    } catch (_: RuntimeException) {
        // An unavailable system service must not prevent a CPU transcript.
        false
    }

    private fun enoughMemory(): Boolean {
        if (manager == null || manager.isLowRamDevice) return false
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        return !memory.lowMemory && memory.availMem > memory.threshold + RESERVE
    }

    private companion object {
        const val RESERVE = 1_536L * 1_024 * 1_024
    }
}
