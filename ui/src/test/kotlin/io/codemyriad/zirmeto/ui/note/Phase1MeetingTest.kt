package io.codemyriad.zirmeto.ui.note

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.TranscriptFixtures
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.fixtures.BoardFixtures
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.screens.assertSevenSpeakerWordsInk
import io.codemyriad.zirmeto.ui.theme.ZirmetoColors
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class Phase1MeetingTest {
    @get:Rule val rule = createComposeRule()

    private val turns = (0 until 20).map { index ->
        BoardFixtures.readGiulia.copy(
            id = "turn-$index",
            startMs = index * 10_000L,
            words = TranscriptFixtures.words(List(150) { "paragraph$index" }.joinToString(" "), index * 10_000L),
        )
    }.toImmutableList()

    @Test fun metadataScrollsAwayWhileTheNativeTitleAndActionsStayPinned() {
        val state = BoardFixtures.readAndListen.copy(turns = turns, playback = null)
        show(state)
        rule.onNodeWithTag("meeting-date").assertIsDisplayed()
        val bar = rule.onNodeWithTag("meeting-app-bar").getBoundsInRoot()
        rule.onNodeWithTag("transcript-list").performScrollToIndex(15)
        rule.onNodeWithTag("meeting-date").assertIsNotDisplayed()
        assertEquals(bar, rule.onNodeWithTag("meeting-app-bar").getBoundsInRoot())
        rule.onNodeWithTag("meeting-scrolled-edge").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back to all meetings").assertIsDisplayed()
        rule.onNodeWithContentDescription("Search in transcript").assertIsDisplayed()
        rule.onNodeWithContentDescription("Share Zirmeto file").assertIsDisplayed()
    }

    @Test fun inlineNamesAndAllTopActionsKeepTheirExistingEvents() {
        val base = BoardFixtures.readAndListen
        val events = mutableListOf<NoteEvent>()
        show(base.copy(playback = null), onEvent = { events += it })
        val speaker = base.turns.first()
        rule.onNodeWithTag("meeting-speaker-${speaker.speakerId}").performClick()
        rule.onNodeWithContentDescription("Share Zirmeto file").performClick()
        rule.onNodeWithContentDescription("Search in transcript").performClick()
        rule.onNodeWithContentDescription("More actions").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(
                    NoteEvent.SpeakerTap(speaker.speakerId),
                    NoteEvent.SheetAction(NoteAction.SHARE_DOCUMENT),
                    NoteEvent.OpenSearch,
                    NoteEvent.More,
                ),
                events,
            )
        }
    }

    @Test fun tappingTheMeetingTitleAsksToRenameInBothReadingAndProcessing() {
        var state by mutableStateOf(BoardFixtures.readAndListen.copy(playback = null))
        val events = mutableListOf<NoteEvent>()
        rule.setContent {
            ZirmetoTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) { NoteScreen(state, onEvent = { events += it }) }
            }
        }
        val title = rule.onNodeWithTag("meeting-title")
        title.assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val bounds = title.getBoundsInRoot()
        val height = bounds.bottom - bounds.top
        assertTrue("Title touch target height $height < 48 dp", height >= 48.dp)
        title.performClick()
        rule.runOnIdle { state = BoardFixtures.transcribing }
        rule.onNodeWithTag("meeting-title").assertIsDisplayed().performClick()
        rule.runOnIdle {
            assertEquals(
                listOf(NoteEvent.SheetAction(NoteAction.RENAME), NoteEvent.SheetAction(NoteAction.RENAME)),
                events,
            )
        }
    }

    @Test fun tappingThePinnedTitleAfterScrollingAsksToRenameInBothReadingAndProcessing() {
        var state by mutableStateOf(BoardFixtures.readAndListen.copy(turns = turns, playback = null))
        val events = mutableListOf<NoteEvent>()
        rule.setContent {
            ZirmetoTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) { NoteScreen(state, onEvent = { events += it }) }
            }
        }
        rule.onNodeWithTag("transcript-list").performScrollToIndex(15)
        val readingPinned = rule.onNodeWithTag("meeting-pinned-title")
        readingPinned.assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val readingBounds = readingPinned.getBoundsInRoot()
        assertTrue(
            "Pinned title width ${readingBounds.right - readingBounds.left} < 48 dp",
            readingBounds.right - readingBounds.left >= 48.dp,
        )
        assertTrue(
            "Pinned title height ${readingBounds.bottom - readingBounds.top} < 48 dp",
            readingBounds.bottom - readingBounds.top >= 48.dp,
        )
        readingPinned.performClick()

        rule.runOnIdle { state = BoardFixtures.transcribing.copy(turns = turns) }
        rule.onNodeWithTag("transcribing-draft").performScrollToIndex(15)
        val processingPinned = rule.onNodeWithTag("meeting-pinned-title")
        processingPinned.assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val processingBounds = processingPinned.getBoundsInRoot()
        assertTrue(
            "Pinned title width ${processingBounds.right - processingBounds.left} < 48 dp",
            processingBounds.right - processingBounds.left >= 48.dp,
        )
        assertTrue(
            "Pinned title height ${processingBounds.bottom - processingBounds.top} < 48 dp",
            processingBounds.bottom - processingBounds.top >= 48.dp,
        )
        processingPinned.performClick()

        rule.runOnIdle {
            assertEquals(
                listOf(NoteEvent.SheetAction(NoteAction.RENAME), NoteEvent.SheetAction(NoteAction.RENAME)),
                events,
            )
        }
    }

    @Test fun aStoredUnnamedLabelWinsInTheHeaderAndKeepsItsNamingTarget() {
        val base = BoardFixtures.readAndListen
        val unnamed = base.turns.last()
        val speakers = base.turns.map {
            MeetingSpeakerUi(
                it.speakerId,
                if (it == unnamed) SpeakerNameUi.Placeholder(3, "Voce originale") else it.name,
                it.tone,
                it.auto,
            )
        }.toImmutableList()
        val events = mutableListOf<NoteEvent>()
        show(base.copy(meetingSpeakers = speakers, playback = null), onEvent = { events += it })
        rule.onNodeWithTag("meeting-speaker-${unnamed.speakerId}")
            .assert(hasContentDescription("Voce originale", substring = true)).performClick()
        rule.onNodeWithText("Voce originale", useUnmergedTree = true).assertIsDisplayed()
        rule.runOnIdle { assertEquals(listOf(NoteEvent.SpeakerTap(unnamed.speakerId)), events) }
    }

    @Test fun everySpeakerParagraphKeepsNeutralInkAfterMetadataScrolls() {
        show(BoardFixtures.sevenSpeakers)
        rule.assertSevenSpeakerWordsInk(dark = false)
    }

    @Test fun queuedAndFailedDocumentsDoNotRepeatTheExistingBarDate() {
        var state by mutableStateOf(BoardFixtures.readAndListen.copy(mode = NoteMode.Failed(overDocument = true)))
        rule.setContent {
            ZirmetoTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) { NoteScreen(state, onEvent = {}) }
            }
        }
        rule.onNodeWithTag("meeting-date").assertDoesNotExist()
        rule.onAllNodesWithText("Yesterday, 15:10 · 23:50").assertCountEquals(1)
        rule.runOnIdle { state = state.copy(mode = NoteMode.Queued(ahead = 0, overDocument = true)) }
        rule.onNodeWithTag("meeting-date").assertDoesNotExist()
        rule.onAllNodesWithText("Yesterday, 15:10 · 23:50").assertCountEquals(1)
    }

    @Test fun findUsesTheWholeTranscriptViewportWithoutTheMeetingMetadata() {
        val base = BoardFixtures.readAndListen
        val match = TranscriptMatch(base.turns[1].id, 0..3)
        show(base.copy(playback = null, search = TranscriptSearchUi("Yes", persistentListOf(match), 0)))
        rule.onNodeWithTag("meeting-header").assertDoesNotExist()
        rule.onNodeWithContentDescription("Close search").assertIsDisplayed()
    }

    @Test fun theFindFieldCannotAcknowledgeThatBackHasClosedFind() {
        val base = BoardFixtures.readAndListen.copy(playback = null)
        var state by mutableStateOf(base.copy(search = TranscriptSearchUi("Yes", persistentListOf(), 0)))
        rule.setContent {
            ZirmetoTheme { ProvideFixedFormat(locale = Locale.ENGLISH) { NoteScreen(state, onEvent = {}) } }
        }
        val label = hasContentDescription("Search in transcript")
        val button = label and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        // While a Back acknowledgement is pending, the field is still present with this same accessible label.
        rule.onNode(label).assertIsDisplayed()
        rule.onNode(button).assertDoesNotExist()
        rule.runOnIdle { state = base }
        rule.onNode(button).assertIsDisplayed()
        rule.onNodeWithContentDescription("Close search").assertDoesNotExist()
    }

    @Test fun inlineSpeakersReplaceOnlyTheReadingCountAndKeepTrustAndVersionActions() {
        var state by mutableStateOf(BoardFixtures.readAndListen.copy(activeWord = null, playback = null))
        val events = mutableListOf<NoteEvent>()
        rule.setContent {
            ZirmetoTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) {
                    NoteScreen(state, onEvent = { events += it })
                }
            }
        }
        rule.onAllNodesWithText("3 speakers").assertCountEquals(0)
        // QA 25 Nov: a verified meeting shows no "Verified" tag; a trust problem keeps its chip and banner toggle.
        rule.onAllNodesWithText("Verified").assertCountEquals(0)
        rule.onNode(hasText("Version 2 of 2", substring = true)).performClick()
        rule.runOnIdle { state = state.copy(chips = state.chips?.copy(trust = TrustUi.AUDIO_CHANGED)) }
        rule.onNode(hasText("Audio changed", substring = true)).performClick()
        rule.runOnIdle { assertEquals(listOf(NoteEvent.OpenVersions, NoteEvent.TrustChip), events) }
        rule.runOnIdle { state = state.copy(mode = NoteMode.Queued(ahead = 0, overDocument = true)) }
        rule.onAllNodesWithText("3 speakers").assertCountEquals(1)
    }

    @Test fun restingBarAndHeaderAreContinuousGroundInLightMode() = continuousGround(dark = false)

    @Test fun restingBarAndHeaderAreContinuousGroundInDarkMode() = continuousGround(dark = true)

    private fun continuousGround(dark: Boolean) {
        lateinit var colors: ZirmetoColors
        var density = 0f
        rule.setContent {
            ZirmetoTheme(darkTheme = dark) {
                colors = ZirmetoTheme.colors
                density = LocalDensity.current.density
                ProvideFixedFormat(locale = Locale.ENGLISH) {
                    NoteScreen(BoardFixtures.readAndListen.copy(activeWord = null, playback = null), onEvent = {})
                }
            }
        }
        val bar = rule.onNodeWithTag("meeting-app-bar").getBoundsInRoot()
        val header = rule.onNodeWithTag("meeting-header").getBoundsInRoot()
        assertEquals("No exposed transcript surface between ground blocks", bar.bottom, header.top)
        rule.onNodeWithTag("meeting-scrolled-edge").assertDoesNotExist()
        val divider = rule.onNodeWithTag("meeting-header-divider").getBoundsInRoot()
        assertEquals(1.dp, divider.bottom - divider.top)
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        for (y in ((bar.bottom.value - 2) * density).roundToInt()..((header.top.value + 4) * density).roundToInt()) {
            assertEquals("Continuous ground at y=$y, dark=$dark", colors.bg, pixels[(2 * density).roundToInt(), y])
        }
        assertEquals(colors.line, pixels[(2 * density).roundToInt(), (divider.top.value * density).roundToInt()])
    }

    @Test fun searchJumpsPastTheHeaderToTheActualMatchedTurn() = jump(searching = true)

    @Test fun playbackFollowJumpsPastTheHeaderToTheActualActiveTurn() = jump(searching = false)

    private fun show(state: NoteUiState, onEvent: (NoteEvent) -> Unit = {}) {
        rule.setContent {
            ZirmetoTheme {
                ProvideFixedFormat(locale = Locale.ENGLISH) { NoteScreen(state, onEvent) }
            }
        }
    }

    private fun jump(searching: Boolean) {
        lateinit var list: LazyListState
        var word by mutableStateOf<WordRef?>(null)
        var search by mutableStateOf<TranscriptSearchUi?>(null)
        rule.setContent {
            ZirmetoTheme {
                list = rememberLazyListState()
                Box(Modifier.height(240.dp)) {
                    TranscriptPane(
                        turns = turns,
                        activeWord = word,
                        search = search,
                        following = !searching,
                        followPaused = false,
                        listState = list,
                        onEvent = {},
                        header = { Box(Modifier.height(180.dp)) },
                    )
                }
            }
        }
        rule.runOnIdle {
            if (searching) {
                search = TranscriptSearchUi("paragraph19", persistentListOf(TranscriptMatch(turns.last().id, 0..10)), 0)
            } else {
                word = WordRef(turns.last().id, 0)
            }
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertTrue(
                "actual target turn must be in view",
                list.layoutInfo.visibleItemsInfo.any { it.key == turns.last().id },
            )
        }
    }
}
