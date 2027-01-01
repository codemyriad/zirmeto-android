package io.codemyriad.zirmeto.core.checkpoint

import io.codemyriad.zirmeto.core.format.Word
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * The words of the settled windows of checkpoint version 2. A job keeps them in `work/words.log`, not in
 * checkpoint.json, so a checkpoint has a size that does not grow with the recording: each window appends only its
 * new settled words (docs/architecture.md section 3.5).
 *
 * The log has one line for each word: a compact JSON array `["<speaker>",<startMs>,<endMs>,"<text>"]` and `\n`.
 * The checkpoint names the valid prefix ([WordLogRef]): its first `count` words, in the first `bytes` bytes. Bytes
 * after the prefix are the rest of a write that a crash interrupted, and the reader ignores them.
 */
object WordLog {
    /**
     * A word that ends this long before the start of the window being filled never changes again. Only the merge of
     * the next window changes words, and only in its 2 s overlap (`SeamMerge`, 400 ms tolerance).
     */
    const val SETTLE_MS = 10_000L

    /**
     * How many leading [words] are settled while the window that starts at [windowStartMs] fills: the longest prefix
     * of words that end at or before `windowStartMs - SETTLE_MS`. The scan starts at [from], a count already known
     * to be settled, so each window costs only its new words.
     */
    fun settled(words: List<Word>, windowStartMs: Long, from: Int = 0): Int {
        require(from in 0..words.size)
        val limit = windowStartMs - SETTLE_MS
        var count = from
        while (count < words.size && words[count].endMs <= limit) count++
        return count
    }

    /** The log lines of `words[from until to]`, as UTF-8. */
    fun lines(words: List<Word>, from: Int, to: Int): ByteArray {
        require(from in 0..to && to <= words.size)
        val text = StringBuilder()
        // The same long speaker ID often appears throughout a turn. Only reuse a successful check.
        var plainSpeaker: String? = null
        for (i in from until to) {
            val word = words[i]
            val speaker = word.speaker
            if ((speaker == plainSpeaker || speaker.plain()) && word.text.plain()) {
                plainSpeaker = speaker
                text.append("[\"").append(speaker).append("\",")
                    .append(word.startMs).append(',').append(word.endMs).append(",\"").append(word.text).append("\"]")
            } else {
                text.append(JSONArray().put(word.speaker).put(word.startMs).put(word.endMs).put(word.text))
            }
            text.append('\n')
        }
        return text.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * The words of a log prefix: exactly [count] lines that fill [bytes] exactly. Throws [IllegalArgumentException]
     * for any other content, so a damaged log never resumes.
     */
    fun read(bytes: ByteArray, count: Int): List<Word> {
        // Each declared word needs at least a newline. Check this before sizing the array from disk.
        require(count in 0..bytes.size)
        val text = String(bytes, Charsets.UTF_8)
        val words = ArrayList<Word>(count)
        val plain = PlainLine(text)
        var at = 0
        while (at < text.length) {
            val end = text.indexOf('\n', at)
            require(end >= 0) { "Unterminated word log line" }
            val word = plain.read(at, end) ?: word(text.substring(at, end))
            val validTimes = word.startMs >= 0 && word.endMs >= word.startMs
            require(validTimes && word.speaker.isNotEmpty() && word.text.isNotEmpty())
            words += word
            at = end + 1
        }
        require(words.size == count) { "Word log holds ${words.size} words, expected $count" }
        return words
    }

    private fun word(line: String): Word = try {
        val item = JSONTokener(line).nextValue() as? JSONArray ?: throw IllegalArgumentException("Not a word")
        require(item.length() == WORD_MEMBERS) { "Not a word" }
        val speaker = item.get(0) as? String ?: throw IllegalArgumentException("Not a speaker")
        val text = item.get(TEXT) as? String ?: throw IllegalArgumentException("Not a word text")
        Word(speaker, item.getLong(1), item.getLong(2), text)
    } catch (error: JSONException) {
        throw IllegalArgumentException("Damaged word log line", error)
    }

    // The usual log line contains two unescaped strings and two decimal millisecond counts.
    // Keep platform JSON rules for all other input, including escapes, whitespace, padded numbers
    // (some readers accept octal), large integers, and malformed lines.
    private class PlainLine(private val source: String) {
        private var at = 0
        private var end = 0

        fun read(from: Int, to: Int): Word? {
            at = from
            end = to
            val speaker = stringAfter('[')
            val startMs = millis()
            val endMs = millis()
            val text = stringAfter(',')
            val hasTimes = startMs >= 0 && endMs >= 0
            if (speaker == null || text == null || !hasTimes) return null
            return if (take(']') && at == end) Word(speaker, startMs, endMs, text) else null
        }

        private fun take(c: Char): Boolean {
            if (at >= end || source[at] != c) return false
            at++
            return true
        }

        private fun stringAfter(marker: Char): String? {
            if (!take(marker) || !take('"')) return null
            val start = at
            while (at < end && source[at].plain()) at++
            return if (take('"')) source.substring(start, at - 1) else null
        }

        private fun millis(): Long {
            if (!take(',') || at >= end || source[at] !in '0'..'9') return -1
            val start = at
            var value = 0L
            while (at < end && at - start < TIME_DIGITS && source[at] in '0'..'9') {
                value = value * RADIX + (source[at++] - '0')
            }
            return if (at - start > 1 && source[start] == '0') -1 else value
        }
    }

    private fun String.plain(): Boolean {
        for (i in indices) if (!this[i].plain()) return false
        return true
    }

    // JSONStringer on Android and org.json on the JVM differ on slashes and some Unicode ranges.
    // Only copy characters that both write literally.
    private fun Char.plain(): Boolean = when (this) {
        '"', '\\', '/' -> false
        in ' '..'~', in '\u00a0'..'\u1fff', in '\u2100'..'\ud7ff' -> true
        else -> false
    }

    private const val TIME_DIGITS = 9
    private const val RADIX = 10
    private const val WORD_MEMBERS = 4
    private const val TEXT = 3
}

/**
 * The `wordLog` member of checkpoint version 2: the first [count] words of the transcript are the first [bytes]
 * bytes of `work/words.log`.
 */
data class WordLogRef(val count: Int, val bytes: Long) {
    init {
        require(count >= 0 && bytes >= 0 && (count == 0) == (bytes == 0L)) { "Invalid word log reference" }
    }

    fun json(): JSONObject = JSONObject().put("count", count).put("bytes", bytes)

    companion object {
        val EMPTY = WordLogRef(0, 0)

        fun of(json: JSONObject) = WordLogRef(json.getInt("count"), json.getLong("bytes"))
    }
}
