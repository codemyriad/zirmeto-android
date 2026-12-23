package io.codemyriad.zirmeto.galaxy

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.system.Os
import androidx.annotation.RequiresApi
import io.codemyriad.zirmeto.BuildConfig

/**
 * One client, one model, one recording. The native driver can abort the process or block inside a submitted
 * graph. Control stays on the main looper so the service can exit even when native inference cannot return.
 */
@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
class GalaxyEncoderService : Service() {
    private lateinit var worker: Handler
    private var client: IBinder? = null
    private var next = 1
    private var handle = 0L

    override fun onBind(intent: Intent): IBinder? {
        if (!isWorker() || ::worker.isInitialized) return null
        val thread = HandlerThread("Galaxy speech")
        thread.start()
        worker = Handler(thread.looper)
        return Messenger(Handler(Looper.getMainLooper(), ::receive)).binder
    }

    private fun receive(message: Message): Boolean {
        if (message.sendingUid == Process.myUid()) {
            when (message.what) {
                EncoderMessages.FINISH -> finishWorker()
                EncoderMessages.DECODE -> enqueue(message)
            }
        }
        return true
    }

    private fun enqueue(message: Message) {
        val receiver = message.replyTo
        val data = message.data
        val audio = data.getParcelable(EncoderMessages.AUDIO, SharedMemory::class.java) ?: return finishWorker()
        val id = message.arg1
        if (receiver == null || id != next || !claim(receiver.binder)) {
            audio.close()
            return finishWorker()
        }
        next++
        val accepted = worker.post {
            val reply = audio.use { decode(data, it) }
            try {
                receiver.send(EncoderMessages.result(id, reply))
            } catch (_: RemoteException) {
                finishWorker()
            }
        }
        if (!accepted) {
            audio.close()
            finishWorker()
        }
    }

    private fun claim(binder: IBinder): Boolean {
        if (client != null) return client == binder
        return try {
            binder.linkToDeath({ finishWorker() }, 0)
            client = binder
            true
        } catch (_: RemoteException) {
            false
        }
    }

    private fun decode(data: Bundle, audio: SharedMemory): EncoderReply? = try {
        if (handle == 0L) {
            if (packagedGpu == GalaxyGpu.ADRENO) {
                val directory = EncoderAttempt.programCache(codeCacheDir)
                check(directory.mkdirs() || directory.isDirectory)
                Os.setenv("GGML_OPENCL_KERNEL_CACHE_DIR", directory.absolutePath, true)
            }
            handle = GalaxyNative.open(checkNotNull(data.getString(EncoderMessages.MODEL)), data.getInt(EncoderMessages.THREADS))
        }
        GalaxyNative.decode(
            handle,
            EncoderMessages.samples(audio),
            data.getString(EncoderMessages.LANGUAGE),
            data.getBoolean(EncoderMessages.VERBATIM),
        )
    } catch (_: LinkageError) {
        null
    } catch (_: Exception) {
        null
    }

    override fun onUnbind(intent: Intent?): Boolean {
        finishWorker()
        return false
    }

    private fun isWorker() = BuildConfig.GALAXY_APP && Application.getProcessName() == "$packageName:galaxy"

    // Target only our own dedicated process. A numeric PID passed back to the host could be recycled.
    private fun finishWorker() {
        if (isWorker()) Process.killProcess(Process.myPid())
    }
}
