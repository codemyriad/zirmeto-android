package io.codemyriad.zirmeto.adapters

import android.util.Log
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.data.models.ModelRepository
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.cohere.TranscribeRuntime
import io.codemyriad.zirmeto.processing.CohereNanoInstall
import io.codemyriad.zirmeto.processing.CohereNanoStore
import java.io.File

/**
 * The APK supplies both assets. ModelRepository verifies and publishes them for transcribe.cpp.
 */
class RepositoryCohereNanoStore(
    private val models: ModelRepository,
    private val modelRoot: File,
    private val runtime: TranscribeRuntime = TranscribeNative,
) : CohereNanoStore {
    override val runtimeAvailable: Boolean get() = runtime.available

    override fun ready(model: ModelDescriptor): Boolean = model.ready(modelRoot)

    override fun usableBytes(): Long = modelRoot.usableModelBytes()

    override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) =
        models.installModelBlocking(model, progress)

    override fun <T> session(block: () -> T): T = models.installSession(ModelCatalog.COHERE_NANO, block)

    companion object {
        /** The app's [CohereNanoInstall] over [store], or over [models] when null (tests pass a fake store). */
        fun install(store: CohereNanoStore?, graph: AppGraph): CohereNanoInstall {
            val files = store ?: RepositoryCohereNanoStore(graph.models, graph.paths.modelRoot)
            return CohereNanoInstall(
                files,
                graph.appScope,
                graph.dispatchers.io,
                bundled = store == null,
            ) { message, error ->
                Log.w(TAG, message, error)
            }
        }

        private const val TAG = "CohereNano"
    }
}
