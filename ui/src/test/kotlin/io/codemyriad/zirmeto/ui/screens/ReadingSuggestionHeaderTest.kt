package io.codemyriad.zirmeto.ui.screens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.SuggestionUi
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WordUi
import io.codemyriad.zirmeto.ui.format.FIXED_ZONE
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.note.NoteEvent
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteScreen
import io.codemyriad.zirmeto.ui.note.NoteUiState
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Actual Note branches on the JVM: no application, device, screenshot or saved Library. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w390dp-h844dp-xhdpi")
class ReadingSuggestionHeaderTest {
    @get:Rule val rule = createComposeRule()

    @Test fun readerSuggestionKeepsTheReadingHeaderAndNamingActions() = check(NoteMode.Reading)

    @Test fun draftSuggestionKeepsTheReadingHeaderAndNamingActions() =
        check(NoteMode.Paused(doneMs = 1000, totalMs = 2000, hasCheckpoint = true))

    private fun check(mode: NoteMode) {
        val events = ArrayList<NoteEvent>()
        val turn = TurnUi(
            id = "turn",
            speakerId = "ben",
            name = SpeakerNameUi.Placeholder(2, "Speaker 2"),
            tone = SpeakerTone.Two,
            startMs = 0,
            words = persistentListOf(WordUi("Agreed.", 0)),
            suggestion = SuggestionUi("voice", "Benjamin"),
            continuation = true,
            over = "(over Ada)",
            crosstalk = true,
        )
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(
                        NoteUiState("note", "Test transcript", mode = mode, turns = persistentListOf(turn)),
                        onEvent = { events += it },
                    )
                }
            }
        }
        rule.onAllNodes(hasContentDescription("(over Ada)", substring = true)).assertCountEquals(1)
        rule.onAllNodes(hasContentDescription("Probably crosstalk", substring = true)).assertCountEquals(1)
        val inTurn = hasAnyAncestor(hasTestTag("transcript-turn-${turn.id}"))
        rule.onAllNodes(hasText("Speaker 2") and inTurn, useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("Speaker 2", useUnmergedTree = true).assertCountEquals(1)
        rule.onNodeWithText("(over Ada)", useUnmergedTree = true).assertIsDisplayed()
        val answer = if (mode == NoteMode.Reading) hasText("Yes, Benjamin") else hasContentDescription("Yes, Benjamin")
        rule.onNode(answer).performClick()
        rule.runOnIdle { assertEquals(listOf(NoteEvent.AcceptSuggestion("ben", "voice")), events) }
    }
}
