package io.codemyriad.zirmeto.core.audio

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.requireUser
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class PcmAudio(val samples: FloatArray, val sampleRate: Int) {
    val durationMs: Long get() = samples.size * 1000L / sampleRate
}

/** Random-access audio for encoding and voiceprints without retaining a recording in RAM. */
interface PcmSource {
    val sampleRate: Int
    val sampleCount: Int
    val durationMs: Long get() = sampleCount * 1000L / sampleRate
    fun read(start: Int, count: Int): FloatArray
}

fun PcmAudio.source(): PcmSource = object : PcmSource {
    override val sampleRate = this@source.sampleRate
    override val sampleCount = samples.size
    override fun read(start: Int, count: Int) = samples.copyOfRange(start, start + count)
}

/**
 * Temporary float PCM; fixed IO buffers, no array sized to the recording. Owned by one job, whose decoder and speaker
 * threads can read at the same time: they share one file position and buffer, so each access is exclusive.
 */
class PcmFile(private val file: File, private val deleteOnClose: Boolean = true) : PcmSource, AutoCloseable {
    private val data = RandomAccessFile(file, "rw").also {
        if (it.length() % 4 != 0L || it.length() / 4 > Limits.MAX_SAMPLES) { it.close(); throw IllegalArgumentException("Invalid PCM cache length") }
    }
    private val bytes = ByteArray(64 * 1024)
    private val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    override val sampleRate = Limits.ASR_RATE
    override var sampleCount = (file.length() / 4).toInt()
        private set

    @Synchronized
    fun append(samples: FloatArray, count: Int) {
        require(count in 0..samples.size)
        requireUser(sampleCount.toLong() + count <= Limits.MAX_SAMPLES, Failure.LONG)
        if (sampleCount / (4 * 1024 * 1024) != (sampleCount + count) / (4 * 1024 * 1024))
            requireUser(file.parentFile!!.usableSpace >= Limits.MIN_FREE_BYTES, Failure.SPACE)
        data.seek(sampleCount * 4L)
        var at = 0
        while (at < count) {
            val n = minOf(bytes.size / 4, count - at)
            buffer.clear()
            buffer.put(samples, at, n)
            data.write(bytes, 0, n * 4)
            at += n
        }
        sampleCount += count
    }

    override fun read(start: Int, count: Int): FloatArray {
        checkWindow(start, count)
        return FloatArray(count).also { readWindow(start, count, it, 0) }
    }

    /** Fill a bounded slice of an existing recognition window without a second PCM allocation. */
    fun readInto(start: Int, count: Int, destination: FloatArray, offset: Int) {
        checkWindow(start, count)
        require(offset >= 0 && offset <= destination.size - count)
        readWindow(start, count, destination, offset)
    }

    private fun checkWindow(start: Int, count: Int) {
        require(start >= 0 && count in 0..10 * sampleRate && start.toLong() + count <= sampleCount)
    }

    @Synchronized
    private fun readWindow(start: Int, count: Int, destination: FloatArray, offset: Int) {
        data.seek(start * 4L)
        var at = 0
        while (at < count) {
            val n = minOf(bytes.size / 4, count - at)
            data.readFully(bytes, 0, n * 4)
            buffer.clear()
            buffer.get(destination, offset + at, n)
            at += n
        }
    }

    fun truncate(samples: Int) { require(samples >= 0 && samples <= sampleCount); data.setLength(samples * 4L); sampleCount = samples }
    fun sync() = data.fd.sync()
    override fun close() { try { data.close() } finally { if (deleteOnClose) file.delete() } }
}
