package io.codemyriad.zirmeto.core.checkpoint

import io.codemyriad.zirmeto.core.format.Word
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONTokener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WordLogJsonTest {
    private val regular = Word("diar_1", 500, 700, "yes")

    private fun encoded(words: List<Word>) = buildString {
        for (word in words) {
            append(JSONArray().put(word.speaker).put(word.startMs).put(word.endMs).put(word.text)).append('\n')
        }
    }.toByteArray()

    @Test fun writeTheSameBytesForEveryCharacter() {
        // Keep individual strings short so each literal character gets a chance to take the common path.
        for (block in 0..0xffff step 256) {
            val words = List(256) {
                val value = "a" + (block + it).toChar() + "z"
                Word(value, it.toLong(), it + 1L, value)
            }
            assertArrayEquals("at $block", encoded(words), WordLog.lines(words, 0, words.size))
        }
    }

    @Test fun alternateEscapesAndOrdinaryWordsWithLargeAndSmallTimes() {
        val special = listOf("ça", "è/o", "</tag>", "🌍", "東京", "s\\n", "\"", "a\nb", "\u2028", "ὕδωρ", "ही", "Olá!")
        val words = listOf(0L, 123L, 129_600_000L, 999_999_999L, 1_000_000_000L, Long.MAX_VALUE).flatMap { time ->
            special.flatMap { value -> listOf(Word(value, 0, time, "word"), Word("s", time, time, value), regular) }
        }
        val slice = words.subList(1, words.lastIndex)
        val lines = WordLog.lines(words, 1, words.lastIndex)
        assertArrayEquals(encoded(slice), lines)
        assertEquals(slice, WordLog.read(lines, slice.size))
    }

    /** The platform reader decides which noncanonical arrays are words. Android and the JVM can differ. */
    @Test fun repeatedSpeakersKeepTheirEscapesAcrossPlainAndQuotedWords() {
        val long = "diar_0f8e2c3a_6b7d_4e1f_9a2b_3c4d5e6f7a8b_1"
        val names = listOf(long, "s/1", long, "s\\2", "s\"3", long, "s\n4", long)
        val words = names.flatMap { name ->
            listOf("yes", "é", "a\"b", "東京", "hello!", "🍋").map {
                Word(String(name.toCharArray()), 140, 320, it)
            }
        }
        for (first in listOf(0, 3, 7)) {
            val part = words.drop(first)
            val actual = WordLog.lines(words, first, words.size)
            assertArrayEquals(encoded(part), actual)
            assertEquals(part, WordLog.read(actual, part.size))
        }
    }

    private fun original(line: String): Word? = try {
        val item = JSONTokener(line).nextValue() as? JSONArray
        val speaker = item?.opt(0) as? String
        val text = item?.opt(3) as? String
        if (item?.length() == 4 && !speaker.isNullOrEmpty() && !text.isNullOrEmpty()) {
            val start = item.getLong(1)
            val end = item.getLong(2)
            if (start >= 0 && end >= start) Word(speaker, start, end, text) else null
        } else {
            null
        }
    } catch (_: JSONException) {
        null
    }

    private fun checkLine(line: String) {
        val expected = original(line)
        val bytes = encoded(listOf(regular)) + (line + "\n").toByteArray() + encoded(listOf(regular))
        if (expected == null) {
            assertThrows(line, IllegalArgumentException::class.java) { WordLog.read(bytes, 3) }
        } else {
            assertEquals(line, listOf(regular, expected, regular), WordLog.read(bytes, 3))
        }
    }

    @Test fun keepPlatformNumberAndStringRulesAndRejectTheSameDamage() {
        val numbers = listOf(
            "0", "1", "3", "08", "012", "0x12", "000", "-1", "+0", "-0", "123 ", "1.5", "1E2", "\"10\"", "null",
            "4_2", "999999999", "0123456789", "1000000000", "9223372036854775807", "9223372036854775808", "", "٢",
        )
        for (value in numbers) {
            checkLine("[\"x\",0,$value,\"z\"]")
            checkLine("[\"x\",$value,999999999,\"z\"]")
        }
        val line = "[\"diar_1\",500,700,\"yes\"]"
        for (index in line.indices) {
            checkLine(line.substring(0, index))
            checkLine(line.removeRange(index, index + 1))
            for (extra in listOf("\"", "\\", ",", " ", "0", "\t", "[", "]", "z")) {
                checkLine(line.replaceRange(index, index + 1, extra))
            }
        }
        for (extra in listOf(",1", "[]", "false", " ", "null", "// later")) checkLine(line + extra)
        checkLine("[\"\",1,2,\"y\"]")
        checkLine("[\"x\",1,2,\"\"]")
        checkLine("[\"x\",1,2,\"\\u0041\\tb\"]")
    }

    @Test fun aShortFileCannotAskForALargeAllocation() {
        assertThrows(IllegalArgumentException::class.java) { WordLog.read(byteArrayOf(10), Int.MAX_VALUE) }
    }
}
