package io.codemyriad.zirmeto.models

import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.ui.models.OptionalModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OptionalOfferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun titleDownloadRequiresExperimentalUnlockAndTitleMode() {
        assertEquals(false, showTitleDownload(unlocked = false, summaryPreview = false))
        assertEquals(true, showTitleDownload(unlocked = true, summaryPreview = false))
        assertEquals(false, showTitleDownload(unlocked = true, summaryPreview = true))
        assertEquals(false, showTitleDownload(unlocked = false, summaryPreview = true))
    }

    @Test fun titleDeductsKeptBytesFromSpaceButSearchUsesTheFullPeak() {
        val title = ModelCatalog.TITLE_REFINEMENT
        val search = ModelCatalog.SEMANTIC_SEARCH
        for (model in listOf(title, search)) {
            val home = model.directory(folder.root).apply { mkdirs() }
            File(home, "${model.artifacts.first().download!!.name}.part").writeBytes(ByteArray(1024))
        }
        val offer = checkNotNull(optionalOffer(OptionalModel.TITLE, folder.root))
        assertEquals(title.downloadBytes - 1024, offer.optionalBytes)
        assertEquals(title.installBytes + ArtifactFetcher.SLACK_BYTES - 1024, offer.requiredFreeBytes)
        val meaning = checkNotNull(optionalOffer(OptionalModel.SEARCH, folder.root))
        assertEquals(search.downloadBytes - 1024, meaning.optionalBytes)
        assertEquals(search.installBytes + ArtifactFetcher.SLACK_BYTES, meaning.requiredFreeBytes)
    }
}
