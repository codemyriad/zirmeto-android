package io.codemyriad.zirmeto.adapters

import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.data.models.ModelRepository
import io.codemyriad.zirmeto.engine.job.DownloadProgress
import io.codemyriad.zirmeto.engine.job.InstallOutcome
import io.codemyriad.zirmeto.engine.job.ModelAccess
import io.codemyriad.zirmeto.engine.job.ModelStore
import io.codemyriad.zirmeto.processing.ModelInstallOwner
import java.io.File

/**
 * [ModelAccess] for the job: `ModelRepository` for status and consent, [owner] for every install (architecture
 * 5.6).
 */
class RepositoryModelAccess(
    private val models: ModelRepository,
    private val modelRoot: File,
    private val owner: ModelInstallOwner,
    private val network: NetworkCheck,
) : ModelAccess {
    override suspend fun consented(): Boolean = models.cohereConsented() || models.speechConsented()

    override fun ready(part: ModelPart): Boolean = models.readyBlocking(part)

    override fun plan(): ModelPlan = ModelPlan(
        ModelPlan.of(modelRoot).missing.filter { item ->
            item.part.isSpeech || models.optionalDownloadsConsented(item.part)
        },
    )

    override fun detectorReady(): Boolean = ModelCatalog.VAD.ready(modelRoot)

    override fun hasValidatedNetwork(): Boolean = network.validated()

    override suspend fun install(parts: Set<ModelPart>, onProgress: (DownloadProgress) -> Unit): InstallOutcome =
        owner.install(parts, onProgress)
}

/**
 * [ModelStore] for `ModelInstaller` over `ModelRepository` (architecture 4.6). [consented] is read by the install
 * owner before the install starts, because DataStore is read with a suspend call and the store's functions block.
 */
class RepositoryModelStore(
    private val models: ModelRepository,
    private val modelRoot: File,
    private val network: NetworkCheck,
    private val consented: Boolean,
) : ModelStore {
    override fun consented(): Boolean = consented

    override fun hasValidatedNetwork(): Boolean = network.validated()

    override fun ready(model: ModelDescriptor): Boolean = model.ready(modelRoot)

    override fun usableBytes(): Long = modelRoot.usableModelBytes()

    override fun installBlocking(model: ModelDescriptor, progress: (Long, Boolean) -> Unit) =
        models.installModelBlocking(model, progress)

    override fun <T> session(parts: Set<ModelPart>, block: () -> T): T =
        models.installSession(parts.firstOrNull { it.isSpeech }?.primary, block)
}

/** Before first install the model root may not exist, so query its nearest existing parent. */
internal fun File.usableModelBytes(): Long =
    generateSequence(absoluteFile) { it.parentFile }.firstOrNull { it.exists() }?.usableSpace ?: 0L
