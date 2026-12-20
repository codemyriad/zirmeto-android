package io.codemyriad.zirmeto.flows

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import io.codemyriad.zirmeto.MainActivity
import io.codemyriad.zirmeto.ZirmetoTestRunner
import io.codemyriad.zirmeto.flows.Flows.awaitUi
import io.codemyriad.zirmeto.test.Manual
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import io.codemyriad.zirmeto.ui.R as UiR

/**
 * Settings, Model download and Licenses on an empty model root (features.md sections 5 and 11): the missing Parakeet
 * row opens speech-only consent, its guide opens file details, and "Not now" goes back to
 * Settings. Nothing is downloaded. Run it with `-e emptyModelRoot true`; without that argument it is skipped, so it is
 * Manual (docs/development.md, Device flow tests).
 */
@Manual
class ModelDownloadFlowTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun text(id: Int): String = compose.activity.getString(id)

    private fun shows(text: String): Boolean = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Before
    fun needsAnEmptyModelRoot() = assumeTrue(ZirmetoTestRunner.emptyModelRoot)

    @Test
    fun notDownloadedRowOpensTheConsentAndNotNowGoesBack() {
        compose.onNodeWithContentDescription(text(UiR.string.ui_library_settings)).performClick()
        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_transcription_title)) }
        compose.onNodeWithText(text(UiR.string.ui_transcription_title)).performClick()
        val speech = hasText("Parakeet Ultra") and hasClickAction()
        compose.awaitUi(TIMEOUT_MS) { compose.onAllNodes(speech).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(speech).performClick()

        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_models_title)) }
        compose.onNodeWithText(text(UiR.string.ui_models_download), substring = true).assertIsDisplayed()
        compose.onNodeWithText(text(UiR.string.ui_part_speech)).assertIsDisplayed()
        compose.onNodeWithText(text(UiR.string.ui_part_speakers)).assertDoesNotExist()

        compose.onNodeWithText(text(UiR.string.ui_offer_guide_link)).performFirstLinkClick()
        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_guide_speech_question)) }
        compose.onNodeWithText(text(UiR.string.ui_guide_details)).performScrollTo().performFirstLinkClick()
        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_guide_details_source)) }
        compose.onNodeWithContentDescription(text(UiR.string.ui_back)).performClick()
        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_guide_speech_question)) }
        compose.onNodeWithContentDescription(text(UiR.string.ui_back)).performClick()

        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_models_not_now)) }
        compose.onNodeWithText(text(UiR.string.ui_models_not_now)).performClick()
        compose.awaitUi(TIMEOUT_MS) { shows(text(UiR.string.ui_guide_entry)) }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
