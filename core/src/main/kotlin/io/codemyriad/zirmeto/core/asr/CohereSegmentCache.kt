package io.codemyriad.zirmeto.core.asr

import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Raw PCM-keyed segment cache for Cohere finalization (`docs/cohere-final.md` step 3, D-1352).
 *
 * A cache hit replaces ONLY raw `transcribe_run` inference under the exact `(modelIdentity, pcmSha256, sampleCount, style)`
 * key; placement, clamping, presence filtering, candidate acceptance/rejection, and final text language labeling
 * always run on the result. Corrupt or stale entries (e.g. another model/runtime identity) are ignored as misses.
 */
interface CohereRawCache {
    fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>?

    fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>)

    object Empty : CohereRawCache {
        override fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>? = null
        override fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>) = Unit
    }
}

/** Key helper and SHA-256 of canonical little-endian float32 PCM (matching GNOME `samples.astype("<f4").tobytes()`). */
object CohereSegmentKey {
    private val SHA_HEX = Regex("[0-9a-f]{64}")
    private const val CHUNK_SAMPLES = 4096

    fun pcmSha256(samples: FloatArray, start: Int = 0, length: Int = samples.size - start): String {
        require(start >= 0 && length >= 0 && length <= samples.size - start) { "Invalid PCM slice" }
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(minOf(length, CHUNK_SAMPLES) * Float.SIZE_BYTES)
        val buf = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        var offset = start
        val end = start + length
        while (offset < end) {
            val count = minOf(CHUNK_SAMPLES, end - offset)
            buf.clear()
            buf.put(samples, offset, count)
            digest.update(chunk, 0, count * Float.SIZE_BYTES)
            offset += count
        }
        return digest.digest().toHexString()
    }

    fun key(model: String, hash: String, samples: Int, style: TranscriptStyle): String {
        val input = "cassini.recognition-cache.v2\n$model\n$hash\n$samples\n${style.wire}"
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).toHexString()
    }

    fun isValidKey(modelIdentity: String, pcmSha256: String, sampleCount: Int): Boolean =
        modelIdentity.isNotBlank() && SHA_HEX.matches(pcmSha256) && sampleCount > 0

    fun isValidWords(words: List<Word>): Boolean = words.all { word ->
        word.text.isNotBlank() && word.startMs >= 0L && word.endMs >= word.startMs
    }
}

/** In-memory raw segment cache, used in unit tests and within a single job run. */
class InMemoryCohereRawCache : CohereRawCache {
    private data class Key(val modelIdentity: String, val pcmSha256: String, val sampleCount: Int)

    private val entries = LinkedHashMap<Key, List<Word>>()

    override fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>? {
        val valid = CohereSegmentKey.isValidKey(modelIdentity, pcmSha256, sampleCount)
        val found = if (valid) entries[Key(modelIdentity, pcmSha256, sampleCount)] else null
        return found?.takeIf(CohereSegmentKey::isValidWords)?.map { it.copy() }
    }

    override fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>) {
        if (!CohereSegmentKey.isValidKey(modelIdentity, pcmSha256, sampleCount)) return
        if (!CohereSegmentKey.isValidWords(words)) return
        entries[Key(modelIdentity, pcmSha256, sampleCount)] = words.map { it.copy() }
    }
}

/**
 * One checksummed record per closed span in the note's work directory. The native budget serializes writers.
 * A failed write loses at most one hit. Batch only reads, so cold jobs never create recording work.
 */
class FileCohereRawCache(
    private val directory: File,
    private val recording: Boolean = false,
    private val style: TranscriptStyle = TranscriptStyle.CLEAN,
) : CohereRawCache {
    private val format = "cassini.recognition-cache.v2/cohere-vad-final-v1/${style.wire}/auto/word-timestamps/no-padding"
    private var entries = -1

    override fun get(modelIdentity: String, pcmSha256: String, sampleCount: Int): List<Word>? {
        if (!CohereSegmentKey.isValidKey(modelIdentity, pcmSha256, sampleCount)) return null
        val file = File(directory, CohereSegmentKey.key(modelIdentity, pcmSha256, sampleCount, style))
        return try {
            if (file.length() in (DIGEST_BYTES + 1L)..MAX_BYTES) {
                read(file.readBytes(), modelIdentity, pcmSha256, sampleCount)
            } else {
                null
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun read(bytes: ByteArray, model: String, hash: String, samples: Int): List<Word>? {
        if (bytes.size <= DIGEST_BYTES) return null
        val payload = bytes.copyOfRange(DIGEST_BYTES, bytes.size)
        val intact = digest(payload).contentEquals(bytes.copyOf(DIGEST_BYTES))
        return DataInputStream(payload.inputStream()).use { input ->
            if (!intact || input.readUTF() != format || input.readUTF() != model) return@use null
            if (input.readUTF() != hash || input.readInt() != samples) return@use null
            val count = input.readInt()
            if (count !in 0..MAX_WORDS) return@use null
            val words = List(count) { Word("source", input.readLong(), input.readLong(), input.readUTF()) }
            words.takeIf { input.available() == 0 && valid(it, samples) }
        }
    }

    override fun put(modelIdentity: String, pcmSha256: String, sampleCount: Int, words: List<Word>) {
        if (!recording || !CohereSegmentKey.isValidKey(modelIdentity, pcmSha256, sampleCount) || !valid(words, sampleCount)) return
        try {
            if (hasSpace()) {
                val payload = encode(modelIdentity, pcmSha256, sampleCount, words)
                if (payload.size + DIGEST_BYTES <= MAX_BYTES) {
                    val key = CohereSegmentKey.key(modelIdentity, pcmSha256, sampleCount, style)
                    publish(File(directory, key), payload)
                }
            }
        } catch (_: IOException) {
            // The finalized recording is authoritative.
        }
    }

    private fun hasSpace(): Boolean {
        if (!directory.isDirectory && !directory.mkdirs()) return false
        if (entries < 0) entries = directory.list()?.size ?: MAX_ENTRIES
        return entries < MAX_ENTRIES
    }

    private fun encode(model: String, hash: String, samples: Int, words: List<Word>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeUTF(format)
            output.writeUTF(model)
            output.writeUTF(hash)
            output.writeInt(samples)
            output.writeInt(words.size)
            for (word in words) {
                output.writeLong(word.startMs)
                output.writeLong(word.endMs)
                output.writeUTF(word.text)
                if (bytes.size() > MAX_BYTES) break
            }
        }
        return bytes.toByteArray()
    }

    private fun publish(file: File, payload: ByteArray) {
        val tmp = File(directory, "pending")
        try {
            tmp.outputStream().use {
                it.write(digest(payload))
                it.write(payload)
            }
            if (tmp.renameTo(file)) entries++
        } finally {
            tmp.delete()
        }
    }

    private fun valid(words: List<Word>, samples: Int): Boolean =
        words.size <= MAX_WORDS && CohereSegmentKey.isValidWords(words) &&
            words.all { it.endMs <= samples * MS_PER_SECOND / CohereFinal.RATE } &&
            (1 until words.size).all { words[it - 1].startMs <= words[it].startMs }

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private companion object {
        const val MS_PER_SECOND = 1000L
        const val MAX_ENTRIES = 4096
        const val MAX_BYTES = 16 * 1024L
        const val MAX_WORDS = 512
        const val DIGEST_BYTES = 32
    }
}
