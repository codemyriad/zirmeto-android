package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.UserFacingException
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WordEncodingTest {
    private val prefix = "ZIRMETO_TX_WORDS_PAYLOAD_"

    private fun checkedBody(transcript: Transcript): String {
        val text = transcript.json()
        val (expected, original) = ZirmetoPayload.encode(prefix, ZirmetoPayload.WORD_MIME, text)
        val (ref, tags) = ZirmetoPayload.encodeWords(prefix, transcript)
        assertEquals(expected.toString(), ref.toString())
        assertEquals(original, tags)
        val digest = ZirmetoPayload.sha(text.toByteArray())
        assertEquals(digest, ref.getString("sha256"))
        assertEquals(prefix + "SHA256=" + digest, tags[3])
        val chunks = tags.takeLast(ref.getInt("chunkCount")).map { it.substringAfter('=') }
        val decoded = ZirmetoPayload.decode(chunks, ref.getLong("rawBytes"), ref.getLong("gzipBytes"), digest)
        assertEquals(text, decoded)
        return decoded
    }

    @Test fun generatedWordsKeepTheReferenceAndEveryEncodedByte() {
        val texts = listOf("Then", "Caffè", "西", "Hello, \"there\".", "a\\b/c", "x\u0000\t😃", "\n\rline")
        val words = List(2048) { i ->
            Word("voice/\"${i % 3}", i * 57L, i * 57L + 36L, texts[i % texts.size] + i)
        }
        for (size in listOf(0, 1, 2, 7, 2048)) {
            for (tag in listOf("", "it")) {
                val value = Transcript(words.take(size), tag)
                assertEquals(value, Transcript.fromJson(checkedBody(value), allowPhrases = true))
            }
        }
    }

    @Test fun decodingTheGeneratedBodyStillChecksWordTimesAndSpeakers() {
        for (bad in listOf(Word("", 1, 2, "text"), Word("a", 9, 8, "text"), Word("a", 0, 1, " "))) {
            val body = checkedBody(Transcript(listOf(Word("a", 0, 1, "ok"), bad)))
            assertThrows(UserFacingException::class.java) { Transcript.fromJson(body, allowPhrases = true) }
        }
    }

    @Test fun genericEncodingStillRequiresAnObjectAndRejectsDuplicateKeys() {
        for (mime in listOf(ZirmetoPayload.WORD_MIME, ZirmetoPayload.MIME)) {
            assertThrows(JSONException::class.java) { ZirmetoPayload.encode(prefix, mime, "[]") }
            assertThrows(IllegalArgumentException::class.java) {
                ZirmetoPayload.encode(prefix, mime, """{"x":0,"\u0078":1}""")
            }
        }
    }
}
