package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.requireUser
import org.json.JSONArray
import org.json.JSONObject

data class Word(val speaker: String, val startMs: Long, val endMs: Long, val text: String)

/**
 * Decode scaffolding, never transcript data: [capMs] is the furthest end [WordGate] may extend
 * the word to over its speaker's continuing audio, the end of its last piece INCLUDING trailing
 * punctuation. A cap not above the word's end permits no extension.
 */
data class TimedWord(val word: Word, val capMs: Long = 0) {
    val extentCapMs: Long get() = if (capMs > word.endMs) capMs else word.endMs
}

/** Word order is canonical; never sort a Zirmeto transcript by time. */
/**
 * [language] is the BCP-47 tag of the recognizer run that made the words (coordination D53.2), the same in the word
 * body, the descriptor and the provenance. Parakeet does not identify the spoken language, so its runs write
 * [UNDETERMINED]. Empty only where no run is known yet (decoded windows, a body that has no tag).
 */
data class Transcript(val words: List<Word>, val language: String = "") {
    fun json(): String = if (words.size >= 2 && sameLayout) writeWords() else objectJson()

    // Internal so the host tests can exercise Android's layout even when their JSON library differs.
    internal fun writeWords(): String = buildString(minOf(words.size, PREALLOC_LIMIT) * ITEM_CHARS) {
        append("{\n  \"format\": \"cassini.words.v1\"")
        if (language.isNotEmpty()) {
            append(",\n  \"language\": ")
            appendQuoted(language)
        }
        append(",\n  \"wordCount\": ").append(words.size).append(",\n  \"items\": [\n")
        words.forEachIndexed { index, word ->
            if (index != 0) append(",\n")
            append("    {\n      \"speaker\": ")
            appendQuoted(word.speaker)
            append(",\n      \"startMs\": ").append(word.startMs)
            append(",\n      \"endMs\": ").append(word.endMs)
            append(",\n      \"text\": ")
            appendQuoted(word.text)
            append("\n    }")
        }
        append("\n  ]\n}")
    }

    private fun StringBuilder.appendQuoted(value: String) {
        if (value.any { it !in ' '..'~' || it in "\"\\/" }) {
            append(JSONObject.quote(value))
        } else {
            append('"').append(value).append('"')
        }
    }

    private fun objectJson(): String = JSONObject()
        .put("format", "cassini.words.v1")
        .apply { if (language.isNotEmpty()) put("language", language) }
        .put("wordCount", words.size)
        .put("items", JSONArray().also { items ->
            words.forEach { word ->
                items.put(JSONObject().put("speaker", word.speaker)
                    .put("startMs", word.startMs).put("endMs", word.endMs).put("text", word.text))
            }
        }).toString(2)

    companion object {
        // Initial capacity only. WordBodyBudget and the payload codec enforce the actual size limits.
        private const val ITEM_CHARS = 112
        private const val PREALLOC_LIMIT = ZirmetoPayload.MAX_RAW / ITEM_CHARS

        // Android and the host JSON library can order fields and indent arrays differently.
        // Leave singletons to the library and write larger bodies directly only for a matching layout.
        internal val sameLayout by lazy {
            val sample = listOf(Word("a", 0, 1, "A"), Word("b", 1, 2, "B"))
            listOf("", "en").all { tag ->
                val body = Transcript(sample, tag)
                body.writeWords() == body.objectJson()
            }
        }

        /** BCP-47 "undetermined": a recognizer run that does not identify the language (Parakeet), D53.2. */
        const val UNDETERMINED = "und"

        /** [tag] when it names a language; null for an empty tag or [UNDETERMINED], which the UI does not show. */
        fun knownLanguage(tag: String?): String? =
            tag?.takeUnless { it.isEmpty() || it.equals(UNDETERMINED, ignoreCase = true) }

        fun fromJson(json: String, allowPhrases: Boolean = false): Transcript =
            fromChecked(ZirmetoPayload.CheckedJson(json), allowPhrases)

        internal fun fromChecked(payload: ZirmetoPayload.CheckedJson, allowPhrases: Boolean): Transcript {
            val body = payload.value
            requireUser(body.getString("format") == "cassini.words.v1", Failure.TIMINGS)
            require(body.get("format") is String)
            require(!body.has("items") || body.isNull("items") || body.get("items") is JSONArray)
            val items = body.optJSONArray("items") ?: JSONArray()
            val words = (0 until items.length()).map { i ->
                val item = items.getJSONObject(i)
                require(item.get("speaker") is String && item.get("text") is String)
                val word = Word(item.getString("speaker"), ZirmetoDocument.number(item, "startMs"), ZirmetoDocument.number(item, "endMs"), item.getString("text"))
                // D124 recordings can time a whole phrase as one item. Keep its exact text and extent.
                requireUser(word.endMs >= word.startMs && word.speaker.isNotEmpty(), Failure.TIMINGS)
                requireUser(word.text.isNotBlank(), Failure.TIMINGS)
                requireUser(allowPhrases || word.text.none { it.isWhitespace() }, Failure.TIMINGS)
                word
            }
            return Transcript(words, body.optString("language", ""))
        }
    }
}
