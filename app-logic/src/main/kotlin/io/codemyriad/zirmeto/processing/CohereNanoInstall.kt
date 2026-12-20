package io.codemyriad.zirmeto.processing

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** Cohere Transcribe 2 Nano's row in Settings (D-1341). */
sealed interface CohereNanoStatus {
    /** Not read yet. */
    data object Checking : CohereNanoStatus

    /** The phone cannot run it: no arm64 transcribe.cpp runtime in this build. Nothing is offered. */
    data object Unavailable : CohereNanoStatus

    data object NotDownloaded : CohereNanoStatus

    data class Downloading(val percent: Int) : CohereNanoStatus

    data class Verifying(val percent: Int) : CohereNanoStatus

    data object Ready : CohereNanoStatus

    /** The last install failed with [failure]; the row offers Download again. */
    data class Failed(val failure: Failure) : CohereNanoStatus
}

/** The files and runtime [CohereNanoInstall] works with; `:app` implements it over `ModelRepository`. Blocking, IO. */
interface CohereNanoStore {
    /** Whether the arm64 transcribe.cpp library loads in this process. */
    val runtimeAvailable: Boolean

    fun ready(model: ModelDescriptor): Boolean

    /** Free bytes where the models are installed. */
    fun usableBytes(): Long

    /** Installs [model] verified (its compressed and decoded SHA-256), as `ModelRepository.installModelBlocking`. */
    fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit)

    /** One install run as one download session (one manifest read). */
    fun <T> session(block: () -> T): T = block()
}

/** The production store streams bundled assets. Serialize first use across startup and new jobs. */
class CohereNanoInstall(
    private val store: CohereNanoStore,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val bundled: Boolean = false,
    private val warn: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val state = MutableStateFlow<CohereNanoStatus>(CohereNanoStatus.Checking)
    val status: StateFlow<CohereNanoStatus> = state.asStateFlow()

    @Volatile private var running: Job? = null

    /** Reads the installed state again; an install in flight keeps its progress. */
    suspend fun refresh(): CohereNanoStatus = refreshLock.withLock {
        val result = refreshState()
        if (bundled && (result == CohereNanoStatus.NotDownloaded || result is CohereNanoStatus.Failed)) {
            install()?.join()
        }
        state.value
    }

    private val refreshLock = Mutex()

    private suspend fun refreshState(): CohereNanoStatus {
        val read = withContext(io) { readState() }
        if (running?.isCompleted != false) {
            // A failure stays shown until a new install, unless the model turns out to be installed.
            val shown = state.value
            if (shown !is CohereNanoStatus.Failed || read == CohereNanoStatus.Ready) state.value = read
        }
        return state.value
    }

    /** Whether new meetings may use the model: runtime, GGUF, and Silero VAD are all ready. Blocking, IO. */
    fun readyBlocking(): Boolean =
        store.runtimeAvailable && store.ready(ModelCatalog.COHERE_NANO) && store.ready(ModelCatalog.VAD)

    /** Starts the download unless it is running, done or impossible on this phone. Returns the install, if any. */
    fun install(): Job? {
        val current = running
        val shown = state.value
        return when {
            current?.isCompleted == false -> current
            shown == CohereNanoStatus.Unavailable || shown == CohereNanoStatus.Ready -> null
            else -> start()
        }
    }

    private fun start(): Job {
        state.value = CohereNanoStatus.Downloading(0)
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                runInterruptible(io) { store.session { installBlocking() } }
                state.value = withContext(io) { readState() }
            } catch (cancelled: CancellationException) {
                restoreState()
                throw cancelled
            } catch (failed: UserFacingException) {
                finishFailure(failed) { failed.failure }
            } catch (failed: IOException) {
                finishFailure(failed) {
                    if (ArtifactFetcher.localFailure(failed) == Failure.SPACE) Failure.SPACE else Failure.DOWNLOAD
                }
            }
        }.also { running = it }
    }

    private suspend fun finishFailure(error: Exception, classify: () -> Failure) {
        val failure = if (currentCoroutineContext().isActive) classify() else Failure.CANCELLED
        if (failure == Failure.CANCELLED) {
            restoreState()
        } else {
            warn("Cohere Transcribe 2 Nano install failed: $failure", error)
            state.value = CohereNanoStatus.Failed(failure)
        }
    }

    private suspend fun restoreState() {
        withContext(io + NonCancellable) { state.value = readState() }
    }

    /** Stops a download in flight; its verified `.part` progress is kept for the next one. */
    fun cancel() {
        running?.cancel()
    }

    private fun readState(): CohereNanoStatus = when {
        !store.runtimeAvailable -> CohereNanoStatus.Unavailable
        store.ready(ModelCatalog.COHERE_NANO) && store.ready(ModelCatalog.VAD) -> CohereNanoStatus.Ready
        else -> CohereNanoStatus.NotDownloaded
    }

    private fun installBlocking() {
        val missing = listOf(ModelCatalog.VAD, ModelCatalog.COHERE_NANO).filterNot(store::ready)
        if (missing.isEmpty()) return
        val needed = missing.sumOf { if (bundled) it.artifactBytes else it.installBytes } + ArtifactFetcher.SLACK_BYTES
        if (store.usableBytes() < needed) throw UserFacingException(Failure.SPACE, "needs $needed bytes")
        val total = missing.sumOf { it.downloadBytes }.coerceAtLeast(1)
        var completed = 0L
        for (model in missing) {
            val done = completed
            store.installBlocking(model) { bytes, verifying ->
                val percent = ((done + bytes).coerceIn(0, total) * PERCENT / total).toInt()
                state.value = if (verifying) {
                    CohereNanoStatus.Verifying(percent)
                } else {
                    CohereNanoStatus.Downloading(percent)
                }
            }
            completed += model.downloadBytes
        }
    }

    private companion object {
        const val PERCENT = 100L
    }
}
