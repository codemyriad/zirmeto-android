package io.codemyriad.zirmeto

import android.media.MediaCodec
import android.net.Uri
import android.os.Build
import android.os.Process
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.CodecUse
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Reads [file] from the 16 kHz sample [start] on, to compare two ways to give its packets to MediaCodec. */
internal class CodecReading(file: File, start: Long, decoder: (onCodecUse: (CodecUse) -> Unit) -> AudioDecoder) {
    lateinit var codec: CodecUse
        private set
    var samples = 0L
        private set
    val sha: String
    private val cpuMs: Long

    init {
        val sum = MessageDigest.getInstance("SHA-256")
        val before = Process.getElapsedCpuTime()
        decoder { codec = it }.stream(
            Uri.fromFile(file),
            { block, count ->
                val bytes = ByteBuffer.allocate(count * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                bytes.asFloatBuffer().put(block, 0, count)
                sum.update(bytes.array())
                samples += count
            },
            start,
        )
        cpuMs = Process.getElapsedCpuTime() - before
        sha = sum.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    override fun toString() = "${codec.decoder}, batches ${codec.batched}, replays ${codec.replays}, " +
        "buffers in ${codec.inputBuffers} and out ${codec.outputBuffers}, app CPU $cpuMs ms, " +
        "$samples samples, SHA-256 $sha"
}

/** Whether this device decodes [mime] with [decoder], on an Android version where that decoder gets batches. */
internal fun takesBatches(mime: String, decoder: String): Boolean {
    val codec = MediaCodec.createDecoderByType(mime)
    try {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && codec.name == decoder
    } finally {
        codec.release()
    }
}

internal val onEmulator get() = Build.HARDWARE in setOf("ranchu", "goldfish")
