package io.codemyriad.zirmeto.core.format

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordBodyWriterTest {
    private fun original(body: Transcript): String {
        val items = JSONArray()
        for (word in body.words) {
            items.put(
                JSONObject().put("speaker", word.speaker)
                    .put("startMs", word.startMs).put("endMs", word.endMs).put("text", word.text),
            )
        }
        return JSONObject().put("format", "cassini.words.v1")
            .apply { if (body.language.isNotEmpty()) put("language", body.language) }
            .put("wordCount", body.words.size).put("items", items).toString(2)
    }

    private fun checkBody(body: Transcript) {
        val expected = original(body)
        val actual = body.json()
        assertEquals(expected, actual)
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
        if (body.words.size >= 2) checkDirectWriter(body, expected)
    }

    private fun checkDirectWriter(body: Transcript, expected: String) {
        val direct = body.writeWords()
        val decoded = ZirmetoPayload.json(direct)
        assertTrue(JSONObject(expected).similar(decoded))
        if (body.language.isNotEmpty()) {
            assertTrue(direct.contains("\"language\": " + JSONObject.quote(body.language) + ",\n"))
        }
        val items = decoded.getJSONArray("items")
        for ((index, word) in body.words.withIndex()) {
            val item = items.getJSONObject(index)
            assertEquals(word.speaker, item.getString("speaker"))
            assertEquals(word.startMs, item.getLong("startMs"))
            assertEquals(word.endMs, item.getLong("endMs"))
            assertEquals(word.text, item.getString("text"))
            assertTrue(direct.contains("\"speaker\": " + JSONObject.quote(word.speaker) + ",\n"))
            assertTrue(direct.contains("\"text\": " + JSONObject.quote(word.text) + "\n"))
        }
    }

    @Test fun writesThePlatformBytesForEachArrayShapeAndBothLanguageLayouts() {
        val words = listOf(
            Word("Alice", 1300, 1500, "Ciao"),
            Word("a/b", 0, 1410, "a \"phrase\""),
            Word("声", 1440, 1560, "か\u3099"),
            Word("a\\b", 1560, 1660, "👩🏿‍💻"),
        )
        for (language in listOf("", "zh-Hant", "a\"b/c")) {
            for (count in 0..words.size) checkBody(Transcript(words.take(count), language))
        }
    }

    @Test fun preservesControlsSurrogatesAndAllIntegerDigits() {
        val extremes = listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)
        val values = (0..255).map { it.toChar().toString() } +
            listOf("", "</", "\u2028", "\u2029", "\uD800", "\uDC00", "\uDBFF\uDFFF", "a\tb\r\n")
        val words = values.mapIndexed { i, value ->
            Word(value, extremes[i % extremes.size], Long.MAX_VALUE, value)
        }
        checkBody(Transcript(words))
        checkBody(Transcript(words.asReversed(), "und"))
        checkBody(Transcript(words, "a\"b/c"))
    }
}
