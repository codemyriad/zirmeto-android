package io.codemyriad.zirmeto.core.checkpoint

import org.json.JSONObject

/** Insert only the app's own Base64 into a freshly encoded checkpoint. All other fields go through JSONObject. */
internal object SpeakerCacheBytes {
    // At 768 floats the cache alone would need 4096 characters.
    const val MIN_FLOATS = 768
    private const val SLOT = "\"cache\":\"\""
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/="
    private val slash = '/'.code.toByte()
    private val backslash = '\\'.code.toByte()

    // Standard Base64 contains no quotes, controls, backslashes or '<'. Only slash escaping varies.
    private val escapeSlash = when (JSONObject.quote(ALPHABET)) {
        "\"$ALPHABET\"" -> false
        "\"${ALPHABET.replace("/", "\\/")}\"" -> true
        else -> null
    }

    /** Fall back to the full encoder unless the platform uses a known spelling and the slot is unambiguous. */
    fun fill(template: String, cache: FloatArray): ByteArray? {
        val escape = escapeSlash
        val key = template.indexOf(SLOT)
        if (escape == null || key < 0 || key != template.lastIndexOf(SLOT)) return null

        val slot = key + SLOT.length - 1
        val before = template.substring(0, slot).toByteArray(Charsets.UTF_8)
        val after = template.substring(slot).toByteArray(Charsets.UTF_8)
        val encoded = CheckpointData.base64Floats(cache)
        val extra = if (escape) encoded.count { it == slash } else 0
        val bytes = ByteArray(before.size + encoded.size + extra + after.size)
        before.copyInto(bytes)
        var at = before.size
        for (byte in encoded) {
            if (escape && byte == slash) bytes[at++] = backslash
            bytes[at++] = byte
        }
        after.copyInto(bytes, at)
        return bytes
    }
}
