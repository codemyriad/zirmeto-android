package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.UserFacingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

class TranscriptPayloadTest {
    @Test
    fun retainTheExactBodyAndApplyWordChecksToEachVersion() {
        val text = """
            {
              "format":"cassini.words.v1", "language":"it",
              "items":[{"speaker":"A", "startMs":17, "endMs":20, "text":"caff\u00e8 e tè"}],
              "future":{"scale":-1.23e+02, "offset":0.0, "flags":[true,false,null]}
            }
        """.trimIndent()
        val first = unpack(text)
        val second = unpack(text)
        assertEquals(text, first.text)
        assertNotSame(first.value, second.value)
        val expected = Transcript(listOf(Word("A", 17, 20, "caffè e tè")), "it")
        assertEquals(expected, Transcript.fromChecked(first, allowPhrases = true))
        assertEquals(expected, Transcript.fromJson(text, allowPhrases = true))
        assertThrows(UserFacingException::class.java) { Transcript.fromChecked(second, allowPhrases = false) }
        val backwards = unpack(text.replace("\"endMs\":20", "\"endMs\":12"))
        assertThrows(UserFacingException::class.java) { Transcript.fromChecked(backwards, allowPhrases = true) }
    }

    @Test
    fun malformedNumbersEscapesAndDuplicateKeysStillFailInsideVerifiedGzip() {
        val invalid = listOf("01", "+1", "1e", "1.", "NaN", "1e+", ".5", "1 2", """{"x":0,"\u0078":1}""")
        for (value in invalid) {
            val text = """{"format":"cassini.words.v1","items":[],"extra":$value}"""
            assertThrows(IllegalArgumentException::class.java) { unpack(text) }
        }
        assertThrows(IllegalArgumentException::class.java) { unpack("""{"s":"\u006Z"}""") }
    }

    /** Package without parsing first so even malformed fixtures reach the read boundary. */
    private fun unpack(text: String): ZirmetoPayload.CheckedJson {
        val bytes = text.toByteArray()
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        val data = Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
        val hash = ZirmetoPayload.sha(bytes)
        val result = ZirmetoPayload.decodeJson(data.chunked(17), bytes.size.toLong(), out.size().toLong(), hash)
        assertEquals(text, ZirmetoPayload.decode(data.chunked(17), bytes.size.toLong(), out.size().toLong(), hash))
        return result
    }
}
