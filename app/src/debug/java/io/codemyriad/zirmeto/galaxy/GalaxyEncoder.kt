package io.codemyriad.zirmeto.galaxy

import android.app.ActivityManager
import android.content.Context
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
    val supported = qualified(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT)
    return if (supported) GalaxyEncoder(context.applicationContext) else null
}

internal fun qualified(manufacturer: String, model: String, api: Int): Boolean =
    manufacturer.equals("samsung", ignoreCase = true) && when (model) {
        "SM-S938U1" -> api == Build.VERSION_CODES.VANILLA_ICE_CREAM
        "SM-S948U1" -> api == Build.VERSION_CODES.BAKLAVA
        else -> false
    }

// Even on the supported phones, compiling GPU programs can cost more than
// decoding a short message. Count only speech that still needs transcription.
private const val MIN_SPEECH_SAMPLES = 8L * 60 * CohereFinal.RATE

internal fun enoughGalaxySpeech(samples: Long): Boolean = samples >= MIN_SPEECH_SAMPLES

@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
private class GalaxyEncoder(private val context: Context) : FinalEncoder {
    private val power = context.getSystemService(PowerManager::class.java)
    private val manager = context.getSystemService(ActivityManager::class.java)
    private val accelerated = ThreadLocal<Boolean>()

    override val available get() = TranscribeNative.available

    override fun forSpeech(remainingSamples: Long) = takeIf { enoughGalaxySpeech(remainingSamples) }

    override fun open(model: String, threads: Int): TranscribeSession {
        accelerated.remove()
        return GalaxySession(
            GalaxyWorker(context, model, threads, ::ready),
            { TranscribeNative.open(model, threads) },
            { enabled -> if (enabled) accelerated.set(true) else accelerated.remove() },
        )
    }

    override fun readyForOverlap() = accelerated.get() == true && ready()

    private fun ready(): Boolean {
        if (power == null || power.isPowerSaveMode || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return false
        return enoughMemory()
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
