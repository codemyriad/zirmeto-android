package io.codemyriad.zirmeto.ui.screens

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import io.codemyriad.zirmeto.ui.fixtures.BoardFixtures
import io.codemyriad.zirmeto.ui.fixtures.VariantFixtures
import io.codemyriad.zirmeto.ui.format.FIXED_ZONE
import io.codemyriad.zirmeto.ui.format.ModelPartUi
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.licenses.LicenseEntry
import io.codemyriad.zirmeto.ui.licenses.LicensesBackTo
import io.codemyriad.zirmeto.ui.licenses.LicensesEvent
import io.codemyriad.zirmeto.ui.licenses.LicensesScreen
import io.codemyriad.zirmeto.ui.models.ModelDownloadEvent
import io.codemyriad.zirmeto.ui.models.ModelDownloadScreen
import io.codemyriad.zirmeto.ui.note.DocumentInfoDialogContent
import io.codemyriad.zirmeto.ui.settings.LanguageChoice
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import io.codemyriad.zirmeto.ui.settings.SettingsEvent
import io.codemyriad.zirmeto.ui.settings.SettingsPage
import io.codemyriad.zirmeto.ui.settings.SettingsScreen
import io.codemyriad.zirmeto.ui.settings.SpeechModelUi
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.trash.TrashBackTo
import io.codemyriad.zirmeto.ui.trash.TrashEvent
import io.codemyriad.zirmeto.ui.trash.TrashScreen
import io.codemyriad.zirmeto.ui.voices.SavedVoicesEvent
import io.codemyriad.zirmeto.ui.voices.SavedVoicesScreen
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * What Model download, Settings, Saved voices, Trash and Licenses send (features.md sections 5, 8, 10 and 11): each
 * control's event, the rows that are buttons and the ones that are not, the person menu, and back in the licence text.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class SettingsBehaviourTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var back: OnBackPressedDispatcher

    private fun setThemed(content: @Composable () -> Unit) {
        rule.setContent {
            back = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE, content = content)
            }
        }
    }

    @Test fun modelDownloadControlsSendTheirEvents() {
        val events = mutableListOf<ModelDownloadEvent>()
        setThemed { ModelDownloadScreen(BoardFixtures.modelDownload, onEvent = { events += it }) }
        rule.onNodeWithContentDescription("Close").performClick()
        rule.onNodeWithText("What can I download?").performFirstLinkClick()
        rule.onNodeWithText("Model credits and file details", substring = true).performFirstLinkClick()
        rule.onNodeWithText("Download and transcribe").performClick()
        rule.onNodeWithText("Not now — keep the audio").performClick()
        rule.onAllNodesWithText("Your recording is kept either way.").assertCountEquals(0)
        // The figure keeps its unit on its line with a no-break space (rounded up once in decimal MB).
        rule.onNodeWithText("766 MB left to download", substring = true).assertExists()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    ModelDownloadEvent.Close,
                    ModelDownloadEvent.OpenGuide,
                    ModelDownloadEvent.OpenSources,
                    ModelDownloadEvent.Download,
                    ModelDownloadEvent.NotNow,
                ),
                events,
            )
        }
    }

    /** D106 (L-61): No Zirmeto mark on Model download; the title leads. */
    @Test fun modelDownloadOmitsAboutMark() {
        setThemed { ModelDownloadScreen(BoardFixtures.modelDownload, onEvent = {}) }
        rule.onNodeWithTag("about-mark", useUnmergedTree = true).assertDoesNotExist()
    }

    /** D-1662: remaining bytes round up once in decimal MB, dynamically from the missing components. */
    @Test fun modelDownloadRoundsTheActualRemainingBytes() {
        val state = VariantFixtures.modelDownload.getValue("models-speech-speakers")
        setThemed { ModelDownloadScreen(state, onEvent = {}) }
        rule.onNodeWithText("671 MB").assertExists()
        rule.onNodeWithText("65 MB").assertExists()
        rule.onNodeWithText("736 MB left to download", substring = true).assertExists()
    }

    @Test fun modelDownloadWithoutANoteOnlyDownloads() {
        setThemed { ModelDownloadScreen(VariantFixtures.modelDownload.getValue("models-without-note"), onEvent = {}) }
        rule.onNodeWithText("Download 766 MB").assertExists()
        rule.onAllNodesWithText("Download and transcribe").assertCountEquals(0)
    }

    /** D103 (L-61): one body for any set of missing parts; the single-part wording is gone. */
    @Test fun speakerPartExplainsOfflineUse() {
        val sample = VariantFixtures.modelDownload.getValue("models-without-note")
        val state = sample.copy(parts = persistentListOf(sample.parts.last()))
        setThemed { ModelDownloadScreen(state, onEvent = {}) }
        rule.onNodeWithText("Once installed, this works offline.", substring = true).assertExists()
        rule.onAllNodesWithText("Optional download", substring = true).assertCountEquals(0)
    }

    @Test fun pendingOptionalRowsHaveAnActionButAnActiveParakeetDoesNot() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(
            models = BoardFixtures.settings.models.map { row ->
                val status = if (row.part == ModelPartUi.SPEECH) {
                    ModelStatusUi.Downloading(10)
                } else {
                    ModelStatusUi.Pending
                }
                row.copy(status = status)
            }.toImmutableList(),
            speechChecking = false,
        )
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Parakeet Ultra").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Back to settings").performClick()
        rule.onNodeWithText("Speakers").performClick()
        rule.onNodeWithText("Telling speakers apart").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.OpenModel(ModelPartUi.SPEAKERS)), events) }
    }

    @Test fun removeIsALowProminenceMenuItemThatOnlyOpensConfirmation6() {
        // D117 step 1: the downloaded speaker model's options menu has "Remove…"; it asks, never deletes.
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(speechChecking = false)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.SPEAKERS) }
        // Not downloaded: nothing to remove.
        rule.onAllNodesWithContentDescription("Options for Recognising saved voices").assertCountEquals(0)
        rule.onNodeWithContentDescription("Options for Telling speakers apart").performScrollTo().performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.runOnIdle { assertEquals(listOf<SettingsEvent>(SettingsEvent.RemoveModel(ModelPartUi.SPEAKERS)), events) }
    }

    @Test fun downloadedSpeechModelsHaveRemove() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(speechChecking = false, speechModel = SpeechModelUi.PARAKEET)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithContentDescription("Options for Cohere Transcribe 2 Nano").assertExists()
        rule.onNodeWithContentDescription("Options for Parakeet Ultra").performClick()
        rule.onNodeWithText("Remove…").performClick()
        rule.runOnIdle { assertEquals(listOf<SettingsEvent>(SettingsEvent.RemoveModel(ModelPartUi.SPEECH)), events) }
    }

    @Test fun confirmation6CancelKeepsAndOnlyRemoveConfirms() {
        // D117 step 2: HARMONY §7 confirmation 6 with the manifest size; Cancel dismisses, Remove confirms.
        val events = mutableListOf<SettingsEvent>()
        val speech = BoardFixtures.settings.models.first { it.part == ModelPartUi.SPEECH }
        val state = BoardFixtures.settings.copy(speechChecking = false, removeConfirm = speech)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Remove Parakeet Ultra?").assertExists()
        rule.onNodeWithText("Its files (440 MB) are deleted. You can download it again later.").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertEquals(listOf<SettingsEvent>(SettingsEvent.DismissRemoveModel), events) }
        rule.onNodeWithText("Remove").performClick()
        rule.runOnIdle {
            assertEquals(listOf(SettingsEvent.DismissRemoveModel, SettingsEvent.ConfirmRemoveModel), events)
        }
    }

    @Test fun unavailableWhistleHasNoActionAndParakeetCanBeSelected() {
        val events = mutableListOf<SettingsEvent>()
        val state = VariantFixtures.settings.getValue("settings-included-unavailable")
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Whistle").assertDoesNotExist()
        rule.onNodeWithText("Parakeet Ultra").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(SettingsEvent.ChooseSpeech(io.codemyriad.zirmeto.ui.settings.SpeechModelUi.PARAKEET)),
                events,
            )
        }
    }

    @Test fun settingsLanguageRowsAndLinkSendTheirEvents() {
        val events = mutableListOf<SettingsEvent>()
        val state = VariantFixtures.settings.getValue("settings-model-statuses").copy(notificationsOff = true)
        setThemed { SettingsScreen(state, onEvent = { events += it }) }
        // The App language row names the choice and opens the sheet; a pick closes it.
        rule.onNode(hasText("Phone") and hasClickAction()).performClick()
        rule.onNode(hasText("Phone") and isSelectable()).assertIsSelected()
        rule.onNodeWithText("Italiano").performClick()
        rule.onAllNodes(isSelectable()).assertCountEquals(0)
        rule.onNodeWithText("Turn on").performScrollTo().performClick()
        rule.onNodeWithText("Saved voices").performScrollTo().performClick()
        rule.onNodeWithText("Trash").performScrollTo().performClick()
        rule.onNodeWithText("About, privacy and help").performScrollTo().performClick()
        rule.onNodeWithText("Licences and notices").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Back to settings").performClick()
        rule.onNodeWithContentDescription("Back to all meetings").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    SettingsEvent.Language(LanguageChoice.ITALIAN),
                    SettingsEvent.TurnOnNotifications,
                    SettingsEvent.OpenVoices,
                    SettingsEvent.OpenTrash,
                    SettingsEvent.OpenLicenses,
                    SettingsEvent.Back,
                ),
                events,
            )
        }
    }

    /** The row names a language set in Android's per-app setting in its own language ("Français"). */
    @Test fun theRowNamesTheChoiceInItsOwnLanguage() {
        val state = BoardFixtures.settings.copy(language = LanguageChoice.PORTUGUESE_PORTUGAL)
        setThemed { SettingsScreen(state, onEvent = {}) }
        rule.onNode(hasText("Português (Portugal)") and hasClickAction()).assertExists()
    }

    /** The sheet offers Phone and the six app languages, each named in its own language, and selects the current one. */
    @Test fun theSheetOffersEveryAppLanguage() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(language = LanguageChoice.SPANISH)
        setThemed { SettingsScreen(state, onEvent = { events += it }) }
        rule.onNode(hasText("Español") and hasClickAction()).performClick()
        val names = listOf(
            "Phone",
            "English",
            "Italiano",
            "Français",
            "Español",
            "Português (Brasil)",
            "Português (Portugal)",
        )
        val languageOptions = isSelectable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        rule.onAllNodes(languageOptions).assertCountEquals(names.size)
        for (name in names) {
            val row = rule.onNode(hasText(name) and isSelectable())
            if (name == "Español") row.assertIsSelected() else row.assertIsNotSelected()
        }
        rule.onNode(hasText("Português (Brasil)") and isSelectable()).performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.Language(LanguageChoice.PORTUGUESE_BRAZIL)), events) }
    }

    /** A language that is not an app language (German, set with adb) selects no choice; Phone still works. */
    @Test fun anotherLanguageSelectsNoChoice() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(language = LanguageChoice.OTHER)
        setThemed { SettingsScreen(state, onEvent = { events += it }) }
        rule.onNode(hasText("English (United States)") and hasClickAction()).performClick()
        val languageOptions = isSelectable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        rule.onAllNodes(languageOptions).assertCountEquals(LanguageChoice.offered.size)
        for (choice in LanguageChoice.offered) rule.onAllNodes(languageOptions)[choice.ordinal].assertIsNotSelected()
        rule.onNode(hasText("Phone") and isSelectable()).performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.Language(LanguageChoice.PHONE)), events) }
    }

    @Test fun documentInfoShowsTheSavedStyle() {
        setThemed { DocumentInfoDialogContent(VariantFixtures.info.copy(verbatim = true), onDismiss = {}) }
        rule.onNodeWithText("Verbatim").assertExists()
        rule.onNodeWithText("Clean").assertDoesNotExist()
    }

    @Test fun styleFollowsCohereAndSendsAnExplicitChoice() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(
            speechModel = SpeechModelUi.COHERE_NANO,
            cohereNano = ModelStatusUi.Ready,
        )
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Verbatim").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.ChooseStyle(true)), events) }
    }

    @Test fun cohereNanoIsUnavailableWhereThePhoneCannotRunIt() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(cohereNano = null)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNode(hasText("Cohere Transcribe 2 Nano") and hasText("Unavailable")).assertIsNotEnabled()
    }

    @Test fun cohereRemoveConfirmsBeforeSendingTheEvent() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(cohereNano = ModelStatusUi.Ready)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        fun openConfirmation() {
            rule.onNodeWithContentDescription("Options for Cohere Transcribe 2 Nano").performScrollTo().performClick()
            rule.onNodeWithText("Remove…").performClick()
            rule.onNodeWithText("Remove Cohere Transcribe 2 Nano?").assertExists()
        }
        openConfirmation()
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { assertEquals(emptyList<SettingsEvent>(), events) }
        openConfirmation()
        rule.onNodeWithText("Remove").performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.RemoveCohereNano), events) }
    }

    @Test fun cohereDownloadCanBeCancelledFromItsRow() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(cohereNano = ModelStatusUi.Downloading(42))
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.CancelCohereNano), events) }
    }

    @Test fun failedCohereDownloadOffersRetry() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(cohereNano = ModelStatusUi.Failed)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Cohere Transcribe 2 Nano").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.ChooseSpeech(SpeechModelUi.COHERE_NANO)), events) }
    }

    @Test fun anInstalledCohereNanoCanBeChosen() {
        val events = mutableListOf<SettingsEvent>()
        val state = BoardFixtures.settings.copy(cohereNano = ModelStatusUi.Ready)
        setThemed { SettingsScreen(state, onEvent = { events += it }, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNodeWithText("Cohere Transcribe 2 Nano").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(SettingsEvent.ChooseSpeech(SpeechModelUi.COHERE_NANO)), events) }
    }

    @Test fun aModelRowReadsItsStatusWithItsName() {
        setThemed { SettingsScreen(BoardFixtures.settings, onEvent = {}, initialPage = SettingsPage.TRANSCRIPTION) }
        rule.onNode(hasText("Cohere Transcribe 2 Nano") and hasText("Ready")).assertExists()
    }

    @Test fun theOptionsMenuRenamesAndForgets() {
        val events = mutableListOf<SavedVoicesEvent>()
        setThemed {
            SavedVoicesScreen(VariantFixtures.savedVoices.getValue("voices-menu"), onEvent = { events += it })
        }
        rule.onNodeWithText("Rename…").performClick()
        rule.onNodeWithText("Forget…").performClick()
        rule.onNodeWithContentDescription("Options for Giulia").performClick()
        rule.onNodeWithText("Forget everyone…").performClick()
        rule.onNodeWithContentDescription("Back to settings").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    SavedVoicesEvent.Rename("anna"),
                    SavedVoicesEvent.Forget("anna"),
                    SavedVoicesEvent.OpenMenu("giulia"),
                    SavedVoicesEvent.ForgetEveryone,
                    SavedVoicesEvent.Back,
                ),
                events,
            )
        }
    }

    @Test fun readOnlyVoicesCannotBeEdited() {
        setThemed { SavedVoicesScreen(VariantFixtures.savedVoices.getValue("voices-error"), onEvent = {}) }
        rule.onNodeWithText("Saved voices can’t be read").assertExists()
        rule.onNodeWithContentDescription("Options for Giulia").assertIsNotEnabled()
        rule.onNodeWithText("Forget everyone…").assertIsNotEnabled()
    }

    @Test fun noSavedVoicesHidesForgetEveryone() {
        setThemed { SavedVoicesScreen(VariantFixtures.savedVoices.getValue("voices-empty"), onEvent = {}) }
        rule.onNodeWithText("No saved voices yet").assertExists()
        rule.onNodeWithText(
            "Name a speaker in a meeting and keep “Remember this voice” on. Next time, Zirmeto names them for you.",
        ).assertExists()
        rule.onNodeWithText("Voiceprints are made on this phone.").assertExists()
        rule.onNodeWithText("Exports and shares include names only.").assertExists()
        rule.onAllNodesWithText("Forget everyone…").assertCountEquals(0)
    }

    @Test fun savedVoicesShowsPeopleCountStaleNoticeAndPill() {
        setThemed { SavedVoicesScreen(BoardFixtures.savedVoices, onEvent = {}) }
        rule.onNodeWithText("4 people").assertExists()
        rule.onNodeWithText("1 voice needs naming again").assertExists()
        // QA 25 Nov: the banner names nobody; Luca's row and its tag show who.
        rule.onAllNodesWithText("Luca", substring = true).assertCountEquals(1)
        rule.onNodeWithText("Needs naming again").assertExists()
        rule.onNodeWithText("Voiceprints are made on this phone.").assertExists()
        rule.onNodeWithText("Exports and shares include names only.").assertExists()
    }

    @Test fun twoStaleVoicesKeepPluralHeadingRowPillsAndAskToNameEachPerson() {
        setThemed { SavedVoicesScreen(VariantFixtures.savedVoices.getValue("voices-stale"), onEvent = {}) }
        rule.onNodeWithText("2 voices need naming again").assertExists()
        rule.onNodeWithText(
            "Voice recognition was updated, and voices saved before the update can’t be recognised. " +
                "Name each person again in a meeting to save their voice.",
        ).assertExists()
        rule.onAllNodesWithText("Needs naming again").assertCountEquals(2)
    }

    @Test fun forgetVoiceDialogUsesForgetWording() {
        setThemed { SavedVoicesScreen(VariantFixtures.savedVoices.getValue("voices-forget"), onEvent = {}) }
        rule.onNodeWithText("Forget Giulia’s voice?").assertExists()
        rule.onNodeWithText(
            "Zirmeto will no longer recognise Giulia in new meetings. Names already in transcripts stay.",
        ).assertExists()
        rule.onNodeWithText("Forget").assertExists()
    }

    @Test fun trashCardsAndHeaderSendTheirEvents() {
        val events = mutableListOf<TrashEvent>()
        setThemed { TrashScreen(BoardFixtures.trash, onEvent = { events += it }) }
        rule.onAllNodesWithText("Restore")[1].performClick()
        rule.onAllNodesWithText("Delete now")[0].performClick()
        rule.onNodeWithText("Empty").performClick()
        rule.onNodeWithText("Undo").performClick()
        rule.onNodeWithContentDescription("Back to all meetings").performClick()
        // The duration is read in words.
        rule.onNodeWithContentDescription("18 seconds", substring = true).assertExists()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    TrashEvent.Restore("recovered"),
                    TrashEvent.DeleteNow("test-recording"),
                    TrashEvent.Empty,
                    TrashEvent.Undo,
                    TrashEvent.Back,
                ),
                events,
            )
        }
    }

    @Test fun anEmptyTrashHasNoEmptyButton() {
        setThemed {
            TrashScreen(VariantFixtures.trash.getValue("trash-empty").copy(backTo = TrashBackTo.SETTINGS), {})
        }
        rule.onNodeWithText("Trash is empty").assertExists()
        rule.onAllNodesWithText("Empty").assertCountEquals(0)
        rule.onNodeWithContentDescription("Back to settings").assertExists()
    }

    @Test fun licenceRowsOpenAndBackClosesTheText() {
        val events = mutableListOf<LicensesEvent>()
        setThemed { LicensesScreen(VariantFixtures.licenses.getValue("licenses"), onEvent = { events += it }) }
        rule.onNodeWithText("Zirmeto").performClick()
        rule.onNodeWithText("Source code on GitHub").assertDoesNotExist()
        rule.onNodeWithText("Privacy").assertDoesNotExist()
        rule.onNodeWithContentDescription("Back to settings").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    LicensesEvent.Open(LicenseEntry.ZIRMETO),
                    LicensesEvent.Back,
                ),
                events,
            )
        }
    }

    @Test fun backInTheLicenceTextClosesIt() {
        val events = mutableListOf<LicensesEvent>()
        setThemed { LicensesScreen(VariantFixtures.licenses.getValue("licenses-text"), onEvent = { events += it }) }
        rule.onNodeWithText("Zirmeto").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        rule.runOnIdle { back.onBackPressed() }
        rule.onNodeWithContentDescription("Back").performClick()
        rule.runOnIdle { assertEquals(listOf(LicensesEvent.CloseText, LicensesEvent.CloseText), events) }
    }

    /** Licenses opened from Model download does not name Settings as the back destination. */
    @Test fun licensesFromModelDownloadSaysBack() {
        val state = VariantFixtures.licenses.getValue("licenses").copy(backTo = LicensesBackTo.MODEL_DOWNLOAD)
        setThemed { LicensesScreen(state, onEvent = {}) }
        rule.onNodeWithContentDescription("Back").assertExists()
        rule.onNodeWithContentDescription("Back to settings").assertDoesNotExist()
    }
}
