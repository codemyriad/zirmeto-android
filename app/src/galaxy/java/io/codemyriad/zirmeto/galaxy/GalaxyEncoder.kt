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

internal fun galaxyEncoder(context: Context): FinalEncoder? {
    if (!BuildConfig.GALAXY_APP || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
    val eligible =
        packagedGpu.supports(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, Build.ID, Build.SOC_MODEL)
    return if (eligible) GalaxyEncoder(context.applicationContext) else null
}

// On a hot phone the CPU has to do the same work for longer, so leaving the GPU
// neither saves time nor cools the phone. On the Galaxy S25 and S26 family the
// GPU therefore keeps going until Android reports CRITICAL. That is not measured
// on Xclipse, which leaves the GPU earlier and does not start on a warm phone.
internal fun galaxyPowerReady(
    charging: Boolean?,
    saving: Boolean?,
    thermal: Int?,
    starting: Boolean = true,
    gpu: GalaxyGpu = packagedGpu,
): Boolean {
    if (charging != true || saving != false || thermal == null) return false
    val hottest = when (gpu) {
        GalaxyGpu.ADRENO -> if (starting) PowerManager.THERMAL_STATUS_LIGHT else PowerManager.THERMAL_STATUS_SEVERE
        GalaxyGpu.XCLIPSE -> if (starting) PowerManager.THERMAL_STATUS_NONE else PowerManager.THERMAL_STATUS_LIGHT
    }
    return thermal in PowerManager.THERMAL_STATUS_NONE..hottest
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
