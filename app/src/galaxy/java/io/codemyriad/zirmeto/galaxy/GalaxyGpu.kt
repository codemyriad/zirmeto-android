package io.codemyriad.zirmeto.galaxy

import android.os.Build
import io.codemyriad.zirmeto.BuildConfig

internal enum class GalaxyGpu(val library: String, val marker: String) {
    ADRENO("zirmeto_opencl", "opencl-active"),
    XCLIPSE("zirmeto_xclipse", "vulkan-active"),
}

internal val packagedGpu: GalaxyGpu
    get() = if (BuildConfig.XCLIPSE_APP) GalaxyGpu.XCLIPSE else GalaxyGpu.ADRENO

internal fun GalaxyGpu.supports(manufacturer: String, model: String, api: Int, build: String, soc: String): Boolean {
    if (!manufacturer.equals("samsung", ignoreCase = true)) return false
    val android15 = api == Build.VERSION_CODES.VANILLA_ICE_CREAM && build == "AP3A.240905.015.A2"
    val android16 = api == Build.VERSION_CODES.BAKLAVA && build == "BP4A.251205.006"
    return when (this) {
        GalaxyGpu.ADRENO ->
            (model == "SM-S938U1" && android15 && soc == "SM8750") ||
                ((model == "SM-S942U1" || model == "SM-S948U1") && android16 && soc == "SM8850")
        GalaxyGpu.XCLIPSE -> model == "SM-A566U1" && android15 && soc == "s5e8855"
    }
}
