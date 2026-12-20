package io.codemyriad.zirmeto

import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BundledSpeechTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun packagedObjectsDecodeToTheCatalogPinsWithoutACompressedStagingCopy() {
        val assets = File(checkNotNull(System.getProperty("zirmeto.speech")))
        for (model in listOf(ModelCatalog.COHERE_NANO, ModelCatalog.VAD)) {
            val artifact = model.artifacts.single()
            val source = assets.resolve("${artifact.name}.zst")
            val target = folder.newFolder()
            assertEquals(checkNotNull(artifact.download).sha256, ArtifactFetcher.digest(source))
            ArtifactFetcher.decompressStream(source::inputStream, artifact, target)
            val decoded = checkNotNull(target.listFiles()).single()
            assertEquals(artifact.name, decoded.name)
            assertEquals(artifact.size, decoded.length())
            assertEquals(artifact.sha256, ArtifactFetcher.digest(decoded))
        }
    }
}
