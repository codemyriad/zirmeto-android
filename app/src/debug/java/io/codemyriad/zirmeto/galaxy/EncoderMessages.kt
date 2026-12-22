package io.codemyriad.zirmeto.galaxy

import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SharedMemory
import android.system.OsConstants
import androidx.annotation.RequiresApi
import io.codemyriad.zirmeto.core.asr.CohereFinal
import java.nio.ByteOrder

/** The transcript fits in a small Binder reply. A span of float samples can exceed Binder's transaction limit. */
@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
internal object EncoderMessages {
    const val DECODE = 1
    const val FINISH = 2
    const val MODEL = "model"
    const val THREADS = "threads"
    const val LANGUAGE = "language"
    const val VERBATIM = "verbatim"
    const val AUDIO = "audio"
    const val MAX_SAMPLES = 40 * CohereFinal.RATE

    fun sendAudio(pcm: FloatArray, count: Int, send: (SharedMemory) -> Unit) {
        require(count in 1..minOf(MAX_SAMPLES, pcm.size))
        SharedMemory.create("Zirmeto", count * Float.SIZE_BYTES).use { audio ->
            val view = audio.mapReadWrite()
            try {
                view.order(ByteOrder.nativeOrder()).asFloatBuffer().put(pcm, 0, count)
            } finally {
                SharedMemory.unmap(view)
            }
            check(audio.setProtect(OsConstants.PROT_READ))
            send(audio)
        }
    }

    fun samples(audio: SharedMemory): FloatArray {
        require(audio.size in Float.SIZE_BYTES..(MAX_SAMPLES * Float.SIZE_BYTES) && audio.size % Float.SIZE_BYTES == 0)
        val view = audio.mapReadOnly()
        return try {
            FloatArray(audio.size / Float.SIZE_BYTES).also {
                view.order(ByteOrder.nativeOrder()).asFloatBuffer().get(it)
            }
        } finally {
            SharedMemory.unmap(view)
        }
    }

    fun result(id: Int, reply: EncoderReply?): Message = Message.obtain(null, DECODE, id, 0).apply {
        if (reply != null) {
            data = Bundle().apply {
                putString("text", reply.text)
                putStringArray("words", reply.words.texts)
                putLongArray("starts", reply.words.startsMs)
                putLongArray("ends", reply.words.endsMs)
            }
        }
    }

    fun unpack(data: Bundle) = EncoderReply.unpack(
        data.getString("text"),
        data.getStringArray("words"),
        data.getLongArray("starts"),
        data.getLongArray("ends"),
    )
}
