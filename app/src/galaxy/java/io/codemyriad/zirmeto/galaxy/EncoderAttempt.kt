package io.codemyriad.zirmeto.galaxy

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One worker at a time. If either process dies before acknowledging shutdown,
 * replay the next job on CPU. A single stale marker must not disable later jobs.
 */
internal class EncoderAttempt(private val directory: File, private val gpu: GalaxyGpu) {
    private val marker = File(directory, gpu.marker)
    private var owner = false

    fun start(): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        owner = true
        val fresh = marker.createNewFile()
        if (!fresh) {
            // The last process may have died while loading a cached program.
            // Evict only its disposable binaries, including any interrupted writes.
            if (gpu == GalaxyGpu.ADRENO) programCache(directory).listFiles()?.forEach { it.delete() }
            marker.delete()
        }
        return fresh
    }

    fun finish(interrupted: Boolean) {
        if (!owner) return
        try {
            if (!interrupted) marker.delete()
        } finally {
            owner = false
            busy.set(false)
        }
    }

    companion object {
        private val busy = AtomicBoolean()

        fun programCache(directory: File) = File(directory, "opencl-programs")
    }
}
