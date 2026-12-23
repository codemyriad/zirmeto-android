package io.codemyriad.zirmeto

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Only the opt-in debug build can activate these device-compiled graphs. */
internal object PixelEncoderPack {
    private const val DIRECTORY = "tensor-g5-192"
    private const val BLOCKS = 24
    private const val SHA256_LENGTH = 64
    private val digest = Regex("[a-f0-9]{$SHA256_LENGTH}")

    fun active(root: File, model: String, fingerprint: String): File? {
        val supported = model == "Pixel 10" || model == "Pixel 10 Pro"
        if (!supported || fingerprint.isBlank() || fingerprint == "unknown") return null
        val directory = File(root, DIRECTORY)
        val pack = readDigest(File(directory, "ready"))?.let { File(directory, it) }
        return pack?.takeIf { folder ->
            // Copied stages bypass LiteRT's compiler cache. Check the build before loading a
            // driver or looking up recognition results. LiteRT checks dimensions and delegation.
            val build = MessageDigest.getInstance("SHA-256").digest(fingerprint.encodeToByteArray()).toHexString()
            fun present(name: String): Boolean = File(folder, "$name.tflite").let { it.isFile && it.length() > 0 }
            readDigest(File(folder, "build.sha256")) == build &&
                present("pre") && present("boundary") && (0 until BLOCKS).all { present(it.toString()) }
        }
    }

    private fun readDigest(file: File): String? = try {
        if (file.isFile && file.length() == SHA256_LENGTH.toLong()) {
            file.readText().takeIf(digest::matches)
        } else {
            null
        }
    } catch (_: IOException) {
        null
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
