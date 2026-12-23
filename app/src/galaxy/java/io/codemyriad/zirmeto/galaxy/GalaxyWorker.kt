package io.codemyriad.zirmeto.galaxy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.system.ErrnoException
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One connection and one reply endpoint per recording. Cancellation can wake either wait without blocking the UI. */
@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
internal class GalaxyWorker(
    private val context: Context,
    private val model: String,
    private val threads: Int,
    private val ready: () -> Boolean,
) : EncoderWorker {
    private sealed interface Event {
        class Connected(val binder: IBinder) : Event
        class Answer(val id: Int, val bundle: Bundle) : Event
        data object Stopped : Event
    }

    private val events = LinkedBlockingQueue<Event>()
    private val died = CountDownLatch(1)
    private val replies = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            if (message.what == EncoderMessages.DECODE && message.sendingUid == Process.myUid()) {
                events.offer(Event.Answer(message.arg1, message.data))
            }
            true
        },
    )
    private var bound = false
    private var remote: Messenger? = null
    private var issued = 0
    private val attempt = EncoderAttempt(context.codeCacheDir, packagedGpu)
    private var answered = false
    private var failed = false

    @Volatile private var cancelled = false

    private val connection = object : ServiceConnection, IBinder.DeathRecipient {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            events.offer(Event.Connected(binder))
        }

        override fun onNullBinding(name: ComponentName) = stop()
        override fun onServiceDisconnected(name: ComponentName) = stop()
        override fun onBindingDied(name: ComponentName) = stop()

        override fun binderDied() {
            died.countDown()
            stop()
        }
    }

    private fun stop() {
        events.offer(Event.Stopped)
    }

    override fun cancel() {
        cancelled = true
        stop()
    }

    private fun bind(): Boolean {
        if (!attempt.start()) return false
        val intent = Intent(context, GalaxyEncoderService::class.java)
        bound = true
        // The app is synchronously waiting on this process for the next words.
        // Match the client's importance only while the recording is bound.
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        return context.bindService(intent, connection, flags)
    }

    private fun connect(): Messenger? {
        if (!bind()) return null
        val event = events.poll(BIND_SECONDS, TimeUnit.SECONDS) as? Event.Connected
        return event?.binder?.let { binder ->
            binder.linkToDeath(connection, 0)
            Messenger(binder).also { remote = it }
        }
    }

    override fun decode(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): EncoderReply? {
        if (cancelled || count !in 1..minOf(pcm.size, EncoderMessages.MAX_SAMPLES) || !ready()) {
            if (!cancelled) Log.i(TAG, "CPU selected for size or device pressure")
            return null
        }
        answered = false
        val reply = try {
            exchange(pcm, count, language, verbatim)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            cancel()
            null
        } catch (_: RemoteException) {
            null
        } catch (_: ErrnoException) {
            null
        } catch (_: java.io.IOException) {
            null
        } catch (_: RuntimeException) {
            // A missing binding, invalid bundle or failed read-only mapping must not lose the recording.
            null
        }
        failed = !cancelled && !answered
        if (!cancelled && reply == null) {
            val reason = if (answered) "Worker result rejected" else "Worker unavailable"
            Log.i(TAG, "$reason, switching to CPU")
        }
        return reply
    }

    private fun exchange(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): EncoderReply? {
        val target = remote ?: connect()
        if (target == null || cancelled) return null
        val id = ++issued
        EncoderMessages.sendAudio(pcm, count) { memory ->
            val request = Message.obtain(null, EncoderMessages.DECODE, id, 0)
            request.replyTo = replies
            request.data = Bundle().apply {
                if (id == 1) {
                    putString(EncoderMessages.MODEL, model)
                    putInt(EncoderMessages.THREADS, threads)
                }
                putParcelable(EncoderMessages.AUDIO, memory)
                putString(EncoderMessages.LANGUAGE, language)
                putBoolean(EncoderMessages.VERBATIM, verbatim)
            }
            target.send(request)
        }
        val seconds = if (id == 1) FIRST_SECONDS else NEXT_SECONDS
        return receive(id, seconds, count)
    }

    private fun receive(id: Int, seconds: Long, count: Int): EncoderReply? {
        val answer = events.poll(seconds, TimeUnit.SECONDS) as? Event.Answer
        if (answer == null || answer.id != id || cancelled) return null
        val decoded = EncoderMessages.unpack(answer.bundle)
        answered = true
        return decoded?.takeIf { it.valid(count) }
    }

    override fun close() {
        var disconnected = false
        try {
            disconnect()
            disconnected = true
        } finally {
            attempt.finish(interrupted = failed || !disconnected)
        }
    }

    private fun requestExit(peer: Messenger) {
        try {
            peer.send(Message.obtain(null, EncoderMessages.FINISH))
        } catch (_: RemoteException) {
            // The worker can already be gone after unbinding. Confirm via Binder.
        }
    }

    private fun disconnect() {
        if (bound) {
            bound = false
            // Unbind first. Android would otherwise automatically restart a dead worker.
            try {
                context.unbindService(connection)
            } catch (_: IllegalArgumentException) {
                // A failed bind can have already released the connection.
            }
        }
        remote?.let { peer ->
            remote = null
            requestExit(peer)
            // Keep the proxy reachable until the wait ends. Android can unlink
            // the death notification once the last local reference is gone.
            val exited = awaitWorkerExit(died, DEATH_MS) {
                // isBinderAlive can be stale. Repeat the one-way shutdown message
                // to detect a dead process without blocking on the GPU driver.
                requestExit(peer)
                peer.binder.isBinderAlive
            }
            if (!exited) failed = true
        }
    }

    private companion object {
        const val TAG = "GalaxyEncoder"
        const val BIND_SECONDS = 5L
        const val FIRST_SECONDS = 45L
        const val NEXT_SECONDS = 10L
        const val DEATH_MS = 1_000L
    }
}

// A callback can still be queued when the deadline expires. A dead Binder also
// confirms shutdown. If neither signal arrives, keep the interrupted marker.
internal fun awaitWorkerExit(died: CountDownLatch, timeoutMs: Long, isAlive: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    var interrupted = Thread.interrupted()
    try {
        var remaining = deadline - System.nanoTime()
        while (remaining > 0 && died.count != 0L) {
            try {
                died.await(remaining, TimeUnit.NANOSECONDS)
                break
            } catch (_: InterruptedException) {
                interrupted = true
                remaining = deadline - System.nanoTime()
            }
        }
        return died.count == 0L || !isAlive()
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
