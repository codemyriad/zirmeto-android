package io.codemyriad.zirmeto.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import io.codemyriad.zirmeto.ui.BoardTest
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.models.GuideModel
import io.codemyriad.zirmeto.ui.models.GuideState
import io.codemyriad.zirmeto.ui.models.ModelGuide
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

private val guide = GuideState(
    whistle = null,
    parakeet = GuideModel(R.string.ui_model_parakeet, ModelStatusUi.NotDownloaded, 467_000_000),
    nano = GuideModel(R.string.ui_model_cohere_nano, ModelStatusUi.Ready, 0, selected = true),
    speakers = GuideModel(R.string.ui_speakers_tell_apart, ModelStatusUi.Ready, 0),
    voices = GuideModel(R.string.ui_speakers_recognise, ModelStatusUi.NotDownloaded, 27_000_000),
    tellApart = true,
    search = GuideModel(R.string.ui_semantic_name, ModelStatusUi.Downloading(50), 144_000_000),
    title = null,
    pending = true,
)

class GuideScreenshotTest : BoardTest() {
    @Test fun light() = board("light", "model-guide") { ModelGuide(guide, {}, {}) }

    @Test
    @Config(qualifiers = "+night")
    fun dark() = board("dark", "model-guide", dark = true) { ModelGuide(guide, {}, {}) }

    @Test fun unavailableModelsAndComparisonsAreAbsent() {
        val limited = guide.copy(whistle = null, nano = null, tellApart = false, pending = false)
        var details = false
        show { ModelGuide(limited, {}, { details = true }) }
        rule.mainClock.autoAdvance = true
        rule.onNodeWithText("Whistle", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Chinese", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Compared with", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Can I wait for Wi-Fi?").assertDoesNotExist()
        rule.onNodeWithText("Needs “Tell speakers apart” first").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Model credits and file details").performScrollTo().performFirstLinkClick()
        rule.runOnIdle { assertTrue(details) }
    }
}

@Config(qualifiers = "+fr", fontScale = 1.5f)
class LargeGuideScreenshotTest : BoardTest() {
    override val locale: Locale = Locale.FRENCH
    override val fontScale = 1.5f

    @Test fun french() = board("fontscale", "model-guide-fr") { ModelGuide(guide, {}, {}) }

    @Test
    @Config(qualifiers = "+fr-night", fontScale = 1.5f)
    fun frenchDark() = board("fontscale-dark", "model-guide-fr", dark = true) { ModelGuide(guide, {}, {}) }
}
