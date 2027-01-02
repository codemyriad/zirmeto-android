package io.codemyriad.zirmeto.core.format

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class JsonBoundaryTest {
    @Test fun duplicateNamesAgreeAcrossPlainAndEscapedSpellings() {
        for ((plain, escaped) in listOf(
            "speaker" to "sp\\u0065aker",
            "西" to "\\u897f",
            "🫠" to "\\ud83e\\udee0",
            "/" to "\\/",
            "" to "",
        )) {
            for ((first, second) in listOf(plain to escaped, escaped to plain)) {
                val text = """{"nested":[{"$first":"a","$second":"b"}]}"""
                assertThrows(IllegalArgumentException::class.java) { ZirmetoPayload.json(text) }
            }
        }
        val text = """{"a":{"x":""},"b":{"\u0078":"西"},"X":"x","x":"X"}"""
        val parsed = ZirmetoPayload.json(text)
        assertEquals("", parsed.getJSONObject("a").getString("x"))
        assertEquals("西", parsed.getJSONObject("b").getString("x"))
        assertEquals("X", parsed.getString("x"))
    }

    @Test fun plainAndEscapedValuesStillRejectControlsAndIncompleteEscapes() {
        for (c in 0..31) {
            for (prefix in listOf("plain", "\\u0078")) {
                val bad = """{"x":"$prefix${c.toChar()}value"}"""
                assertThrows(IllegalArgumentException::class.java) { ZirmetoPayload.json(bad) }
            }
        }
        val body = """{"x":"space \" \\ \/ \b \f \n \r \t \u0000"}"""
        assertEquals("space \" \\ / \b \u000c \n \r \t \u0000", ZirmetoPayload.json(body).getString("x"))
        for (tail in listOf("\\", "\\u", "\\u0", "\\u00", "\\u000", "\\u000g")) {
            assertThrows(IllegalArgumentException::class.java) { ZirmetoPayload.json("{\"x\":\"$tail") }
        }
    }

    @Test fun integerPrefixesCannotHideAnInvalidToken() {
        val bad = listOf(
            "", "00", "09", "0123", "-01", "00.1", "00e3", "0e", "1e-", "4e++1", "1..0",
            "4.", "12xy", "1null", "0x1", "2_0", "0/1", "1:0", "1 0", "１", "0١", "9\u0000",
        )
        for (token in bad) {
            assertThrows(token, IllegalArgumentException::class.java) {
                ZirmetoPayload.json("""{"x":[1,$token,2]}""")
            }
        }
        val text = """{"x":[0,1,100,2147483648,0.5,-0,-1,2.1e+2,1E-2,true,false,null]}"""
        val items = ZirmetoPayload.json(text).getJSONArray("x")
        assertEquals(12, items.length())
        assertEquals(2147483648L, items.getLong(3))
        assertEquals(210.0, items.getDouble(7), 0.0)
    }
}
