package io.codemyriad.zirmeto

import java.io.File
import java.io.IOException

/** Only the opt-in debug build can activate these device-compiled graphs. */
internal object PixelEncoderPack {
    private const val DIRECTORY = "tensor-g5-192"
    private const val BLOCKS = 24
    private const val SHA256_LENGTH = 64
    private val digest = Regex("[a-f0-9]{$SHA256_LENGTH}")

    fun active(root: File, model: String): File? {
        if (model != "Pixel 10" && model != "Pixel 10 Pro") return null
        val directory = File(root, DIRECTORY)
        val pack = selectedPack(directory)
        // LiteRT also checks tensor dimensions and full delegation as it loads each stage.
        return pack?.takeIf { folder ->
            fun present(name: String): Boolean = File(folder, "$name.tflite").let { it.isFile && it.length() > 0 }
            present("pre") && present("boundary") && (0 until BLOCKS).all { present(it.toString()) }
        }
    }

    private fun selectedPack(directory: File): File? {
        val marker = File(directory, "ready")
        return try {
            if (marker.isFile && marker.length() == SHA256_LENGTH.toLong()) {
                marker.readText().takeIf(digest::matches)?.let { File(directory, it) }
            } else {
                null
            }
        } catch (_: IOException) {
            null
        }
    }

    /** Only an active, immutable pack can enable the decoder worker. Check actual execution on that worker. */
    fun probe(encoder: String?): (() -> Boolean)? =
        encoder?.let { File(it).name }?.takeIf(digest::matches)?.let { { lastEncodeSucceeded() } }

    private val plugin by lazy {
        try {
            System.loadLibrary("zirmeto_pixel")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private fun lastEncodeSucceeded(): Boolean = try {
        plugin && nativeLastEncodeSucceeded()
    } catch (_: UnsatisfiedLinkError) {
        // A plugin built without the execution query can still decode sequentially.
        false
    }

    @JvmStatic private external fun nativeLastEncodeSucceeded(): Boolean

    /** The installed pack is immutable. Its directory identifies the compiled stages for the life of this process. */
    fun segmentDirectory(encoder: String?): String =
        encoder?.let { File(it).name }?.takeIf(digest::matches)
            ?.let { "cohere-segments-g5-192-v1-$it" } ?: "cohere-segments"
}
