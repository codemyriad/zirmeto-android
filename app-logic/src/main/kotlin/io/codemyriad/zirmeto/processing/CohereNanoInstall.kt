package io.codemyriad.zirmeto.processing

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Cohere Transcribe 2 Nano's row in Settings (D-1341). */
sealed interface CohereNanoStatus {
    /** Not read yet. */
    data object Checking : CohereNanoStatus

    /** The phone cannot run it: no transcribe.cpp runtime in this build. Nothing is offered. */
    data object Unavailable : CohereNanoStatus

    data object NotDownloaded : CohereNanoStatus

    data class Downloading(val percent: Int) : CohereNanoStatus

    data class Verifying(val percent: Int) : CohereNanoStatus

    data object Ready : CohereNanoStatus

    /** The last install failed with [failure]; the row offers Download again. */
    data class Failed(val failure: Failure) : CohereNanoStatus
}

/** The files and runtime [CohereNanoInstall] observes; `:app` implements it over `ModelRepository`. Blocking, IO. */
interface CohereNanoStore {
    /** Whether the transcribe.cpp library loads in this process. */
    val runtimeAvailable: Boolean

    fun ready(model: ModelDescriptor): Boolean

    /** Free bytes where the models are installed. */
    fun usableBytes(): Long

    /** Installs [model] verified (its compressed and decoded SHA-256), as `ModelRepository.installModelBlocking`. */
    fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit)

    /** One install run as one download session (one manifest read). */
    fun <T> session(block: () -> T): T = block()
}

/**
 * Observational readiness probe for Cohere Transcribe 2 Nano (runtime availability + verified GGUF and Silero VAD).
 * All downloads are owned exclusively by `ModelInstallOwner` via `ModelPart.COHERE`; this class never downloads.
 */
class CohereNanoInstall(
    private val store: CohereNanoStore,
    private val io: CoroutineDispatcher,
) {
    private val state = MutableStateFlow<CohereNanoStatus>(CohereNanoStatus.Checking)
    val status: StateFlow<CohereNanoStatus> = state.asStateFlow()

    private val refreshLock = Mutex()

    /** Reads the installed state from disk without initiating any transfer. */
    suspend fun refresh(): CohereNanoStatus = refreshLock.withLock {
        val read = withContext(io) { readState() }
        state.value = read
        read
    }

    /** Whether new meetings may use the model: runtime, GGUF, and Silero VAD are all ready. Blocking, IO. */
    fun readyBlocking(): Boolean =
        store.runtimeAvailable && store.ready(ModelCatalog.COHERE_NANO) && store.ready(ModelCatalog.VAD)

    private fun readState(): CohereNanoStatus = when {
        !store.runtimeAvailable -> CohereNanoStatus.Unavailable
        store.ready(ModelCatalog.COHERE_NANO) && store.ready(ModelCatalog.VAD) -> CohereNanoStatus.Ready
        else -> CohereNanoStatus.NotDownloaded
    }
}
