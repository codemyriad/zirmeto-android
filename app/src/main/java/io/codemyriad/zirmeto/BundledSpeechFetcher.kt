package io.codemyriad.zirmeto

import android.content.res.AssetManager
import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.data.models.ModelFetcher
import java.io.File

/** Share the detector and install markers with Parakeet. Never retry a damaged APK asset over the network. */
internal class BundledSpeechFetcher(
    private val assets: AssetManager,
    private val network: ModelFetcher,
) : ModelFetcher by network {
    override fun fetch(model: ModelDescriptor, directory: File, progress: (Long, Boolean) -> Unit) {
        if (model != ModelCatalog.COHERE_NANO && model != ModelCatalog.VAD) {
            return network.fetch(model, directory, progress)
        }
        val artifact = model.artifacts.single()
        ArtifactFetcher.decompressStream(
            { assets.open("speech/${artifact.name}.zst", AssetManager.ACCESS_STREAMING) },
            artifact,
            directory,
        ) { progress(it * model.downloadBytes / (2 * artifact.size), true) }
    }
}
