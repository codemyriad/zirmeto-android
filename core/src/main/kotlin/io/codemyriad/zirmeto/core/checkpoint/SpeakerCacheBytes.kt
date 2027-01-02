package io.codemyriad.zirmeto.core.checkpoint

import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import org.json.JSONArray
import org.json.JSONObject

/** Only Base64 and integer triples bypass JSONObject. The template supplies every other field and all user text. */
internal object SpeakerCacheBytes {
    // At 768 floats the cache alone would need 4096 characters.
    const val MIN_FLOATS = 768

    // For short histories the existing array writer costs about the same as locating a second slot.
    const val MIN_TURNS = 512

    // Two eight-digit millisecond times, a speaker number, brackets and commas. Longer values still fit.
    private const val TURN_CHARS = 22
    private const val SLOT = "\"cache\":\"\""
    private const val TURNS = "\"turns\":[]"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/="
    private val slash = '/'.code.toByte()
    private val backslash = '\\'.code.toByte()

    // Standard Base64 contains no quotes, controls, backslashes or '<'. Only slash escaping varies.
    private val escapeSlash = when (JSONObject.quote(ALPHABET)) {
        "\"$ALPHABET\"" -> false
        "\"${ALPHABET.replace("/", "\\/")}\"" -> true
        else -> null
    }

    private val compactTurns = JSONArray(listOf(JSONArray(listOf(Long.MIN_VALUE, Long.MAX_VALUE, -1)))).toString() ==
        "[[${Long.MIN_VALUE},${Long.MAX_VALUE},-1]]"

    /** Fall back to the full encoder on an unknown spelling or ambiguous slots. */
    fun fill(template: String, cache: FloatArray, turns: List<SpeakerTurn>): ByteArray? {
        val text = if (turns.isEmpty()) template else withTurns(template, turns) ?: return null
        return withCache(text, cache)
    }

    private fun withTurns(template: String, turns: List<SpeakerTurn>): String? {
        val key = template.indexOf(TURNS)
        val unique = key >= 0 && key == template.lastIndexOf(TURNS)
        val room = (Int.MAX_VALUE - template.length) / TURN_CHARS
        if (!compactTurns || !unique || turns.size > room) return null

        val slot = key + TURNS.length - 1
        return buildString(template.length + turns.size * TURN_CHARS) {
            append(template, 0, slot)
            for ((index, turn) in turns.withIndex()) {
                if (index > 0) append(',')
                append('[').append(turn.startMs).append(',').append(turn.endMs)
                append(',').append(turn.speaker).append(']')
            }
            append(template, slot, template.length)
        }
    }

    private fun withCache(template: String, cache: FloatArray): ByteArray? {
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
