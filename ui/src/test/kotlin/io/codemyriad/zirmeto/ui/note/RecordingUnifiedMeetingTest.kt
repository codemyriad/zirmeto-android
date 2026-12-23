package io.codemyriad.zirmeto.ui.note

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import io.codemyriad.zirmeto.ui.banner.BannerAction
import io.codemyriad.zirmeto.ui.banner.BannerKind
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.ProcessingCardUi
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.components.WordUi
import io.codemyriad.zirmeto.ui.format.BatteryUi
import io.codemyriad.zirmeto.ui.format.FIXED_ZONE
import io.codemyriad.zirmeto.ui.format.ProgressHeadline
import io.codemyriad.zirmeto.ui.format.ProvideFixedFormat
import io.codemyriad.zirmeto.ui.format.StageUi
import io.codemyriad.zirmeto.ui.format.TimeLeftUi
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import io.codemyriad.zirmeto.ui.theme.DarkColors
import io.codemyriad.zirmeto.ui.theme.LightColors
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import kotlinx.collections.immutable.ImmutableList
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

/**
 * Compose UI tests for D-1692 PR 2 (D130): unified Meeting screen across Recording and Transcribing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w390dp-h844dp-xhdpi")
class RecordingUnifiedMeetingTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun recordingToTranscribingKeepsLightCanvasAndScrollPositionWithoutFlash() {
        val turns = makeTurns(count = 24)
        var state by mutableStateOf(recordingState(turns = turns))
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }
        // Light canvas while recording — no dark->light flash on Stop.
        assertEquals(LightColors.bg, rule.onRoot().captureToImage().toPixelMap()[0, 0])
        rule.onNodeWithTag("recording-status-strip").assertIsDisplayed()
        rule.onNodeWithTag("recording-dock").assertIsDisplayed()

        // Scroll mid-transcript during Recording (pinned top bar switches to meetingSurface).
        rule.onNodeWithTag("transcribing-draft").performScrollToNode(hasTestTag("transcript-turn-t12"))
        rule.onNodeWithTag("transcript-turn-t12").assertIsDisplayed()
        assertEquals(LightColors.meetingSurface, rule.onRoot().captureToImage().toPixelMap()[0, 0])

        // Transition directly into Transcribing on the same NoteScreen.
        rule.runOnIdle {
            state = state.copy(mode = NoteMode.Processing(processingCard()))
        }
        rule.waitForIdle()

        assertEquals(LightColors.meetingSurface, rule.onRoot().captureToImage().toPixelMap()[0, 0])
        rule.onNodeWithTag("transcribing-status").assertIsDisplayed()
        rule.onAllNodesWithTag("recording-dock").assertCountEquals(0)
        // Reader's scroll position is preserved across Recording -> Transcribing.
        rule.onNodeWithTag("transcript-turn-t12").assertIsDisplayed()
    }

    @Test
    fun liveMarkedMomentsCoveredScrollsAndShowsFollowLiveWhileUncoveredStaysInert() {
        val turns = makeTurns(count = 24)
        val moments = persistentListOf(
            MarkedMomentUi(
                id = "m-covered",
                atMs = 20_500L,
                speakerLabel = "Speaker 1",
                previewText = "Turn 10 spoken words",
            ),
            MarkedMomentUi(
                id = "m-uncovered",
                atMs = 120_000L,
                label = "Follow up later",
            ),
        )
        val state = recordingState(turns = turns, moments = moments)
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }

        // Count badge on Mark a moment pill shows live moment count.
        rule.onNodeWithTag("recording-mark-moment-count", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("2", useUnmergedTree = true).assertIsDisplayed()

        // Covered moment is clickable; uncovered moment beyond frontier is inert while keeping explicit label.
        rule.onNodeWithTag("marked-moment-content-m-covered").assert(hasClickAction())
        rule.onNodeWithTag("marked-moment-content-m-uncovered").assert(!hasClickAction())
        rule.onNodeWithText("Follow up later", useUnmergedTree = true).assertIsDisplayed()

        // Tapping covered moment scrolls to its turn, disengages auto-follow, and exposes Follow live pill.
        rule.onNodeWithTag("marked-moment-content-m-covered").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("transcript-turn-t10").assertIsDisplayed()
        rule.onNodeWithTag("follow-live-chip").assertIsDisplayed()
    }

    @Test
    fun tapToRenameWorksFromHeaderAndPinnedTitleDuringRecording() {
        val events = mutableListOf<NoteEvent>()
        val state = recordingState(turns = makeTurns(count = 24))
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = events::add)
                }
            }
        }

        rule.onNodeWithTag("meeting-title").assertIsDisplayed().performClick()
        rule.onNodeWithTag("transcribing-draft").performScrollToNode(hasTestTag("transcript-turn-t15"))
        val pinned = rule.onNodeWithTag("meeting-pinned-title").assertIsDisplayed()
        val bounds = pinned.getUnclippedBoundsInRoot()
        assertTrue("Pinned title meets 48dp touch target", bounds.bottom - bounds.top >= 48.dp)
        pinned.performClick()

        rule.runOnIdle {
            assertEquals(
                listOf(
                    NoteEvent.SheetAction(NoteAction.RENAME),
                    NoteEvent.SheetAction(NoteAction.RENAME),
                ),
                events,
            )
        }
    }

    @Test
    fun searchIsDisabledAtZeroWordsAndEnabledOnceLiveTurnsArrive() {
        var state by mutableStateOf(recordingState(turns = persistentListOf()))
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }
        rule.onNodeWithTag("recording-listening").assertIsDisplayed()
        rule.onNodeWithContentDescription("Search in transcript").assertIsNotEnabled()

        rule.runOnIdle { state = state.copy(turns = makeTurns(count = 3)) }
        rule.waitForIdle()

        rule.onAllNodesWithTag("recording-listening").assertCountEquals(0)
        rule.onNodeWithContentDescription("Search in transcript").assertIsEnabled()
        // Share is hidden during active recording.
        rule.onAllNodesWithTag("meeting-app-bar").assertCountEquals(1)
        rule.onNode(hasText("Share", substring = true)).assertDoesNotExist()
    }

    @Test
    fun recordingToTranscribingRestoresAnchorWhenTurnsReplaceWithNewIds() {
        var state by mutableStateOf(recordingState(turns = makeTurns(count = 24, prefix = "live-")))
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }
        rule.onNodeWithTag("transcribing-draft").performScrollToNode(hasTestTag("transcript-turn-live-12"))
        rule.onNodeWithTag("transcript-turn-live-12").assertIsDisplayed()

        // Replacement processing draft arrives with new turn IDs at matching timestamps.
        rule.runOnIdle {
            state = state.copy(
                mode = NoteMode.Processing(processingCard()),
                turns = makeTurns(count = 24, prefix = "proc-"),
            )
        }
        rule.waitForIdle()

        rule.onNodeWithTag("transcript-turn-proc-12").assertIsDisplayed()
    }

    @Test
    fun recordingWarningBannerStaysVisibleDuringInMeetingSearch() {
        val state = recordingState(turns = makeTurns(count = 10)).copy(
            banners = persistentListOf(BannerSpec(BannerKind.REC_STORAGE_LOW)),
            search = TranscriptSearchUi(query = "Turn"),
        )
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }
        rule.onNode(hasText("Storage almost full", substring = true)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w780dp-h360dp-xhdpi")
    fun compactHeightKeepsMarkMomentSearchAndMoreReachable() {
        val events = mutableListOf<NoteEvent>()
        val state = recordingState(turns = makeTurns(count = 4))
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = events::add)
                }
            }
        }
        rule.onNodeWithTag("recording-mark-moment").assertIsDisplayed().assertIsEnabled().performClick()
        rule.onNodeWithContentDescription("Search in transcript").assertIsDisplayed().assertIsEnabled().performClick()
        rule.onNodeWithContentDescription("More actions").assertIsDisplayed().assertIsEnabled().performClick()

        rule.runOnIdle {
            assertEquals(
                listOf(NoteEvent.RecordingMarkMoment, NoteEvent.OpenSearch, NoteEvent.More),
                events,
            )
        }
    }

    @Test
    @Config(qualifiers = "fr-rFR-w390dp-h360dp-xhdpi", fontScale = 2f)
    fun narrowCompactLargeTextFrenchKeepsAllThreeCompactActionsClickable() {
        val events = mutableListOf<NoteEvent>()
        val state = recordingState(turns = makeTurns(count = 4))
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.FRENCH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = events::add)
                }
            }
        }
        rule.onNodeWithTag("recording-compact-actions").assertIsDisplayed()
        rule.onNodeWithTag("recording-mark-moment").assertIsDisplayed().assertIsEnabled().performClick()
        rule.onNodeWithContentDescription("Rechercher dans la transcription")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        rule.onNodeWithContentDescription("Plus d’actions")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

        rule.runOnIdle {
            assertEquals(
                listOf(NoteEvent.RecordingMarkMoment, NoteEvent.OpenSearch, NoteEvent.More),
                events,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w780dp-h360dp-xhdpi")
    fun compactWindowKeepsUrgentWarningVisibleWhileFollowingAndDuringSearch() {
        var state by mutableStateOf(
            recordingState(turns = makeTurns(count = 24)).copy(
                banners = persistentListOf(BannerSpec(BannerKind.REC_STORAGE_LOW)),
            ),
        )
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }
        rule.onNodeWithTag("transcribing-draft").performScrollToNode(hasTestTag("transcript-turn-t20"))
        rule.onNode(hasText("Storage almost full", substring = true)).assertIsDisplayed()

        rule.runOnIdle { state = state.copy(search = TranscriptSearchUi(query = "Turn")) }
        rule.waitForIdle()
        rule.onNode(hasText("Storage almost full", substring = true)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "fr-rFR-w360dp-h844dp-xhdpi")
    fun narrowFrenchRecordingMeterRendersNewestFreshSampleInLightAndDark() {
        val newestSpike = WaveformLevels(
            bars = (List(55) { 0f } + listOf(1f)).toImmutableList(),
            capturedMs = 1_000L,
        )
        val state = recordingState(turns = persistentListOf(), levels = newestSpike)
        var dark by mutableStateOf(false)
        rule.setContent {
            ZirmetoTheme(darkTheme = dark) {
                ProvideFixedFormat(locale = Locale.FRENCH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = {})
                }
            }
        }
        assertTrue(
            "Newest fresh bar must be drawn in light mode on narrow French screen",
            meterHasColor(LightColors.recordInk),
        )

        rule.runOnIdle { dark = true }
        rule.waitForIdle()
        assertTrue(
            "Newest fresh bar must be drawn in dark mode on narrow French screen",
            meterHasColor(DarkColors.recordInk),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w390dp-h430dp-xhdpi", fontScale = 2f)
    fun largeTextJustAboveCompactThresholdKeepsOpenSettingsBannerReachable() {
        val events = mutableListOf<NoteEvent>()
        val state = recordingState(turns = persistentListOf()).copy(
            mode = NoteMode.Recording(
                RecordingBarUi(phase = RecordingPhase.NeedsPermission, elapsedMs = 0L),
            ),
            banners = persistentListOf(BannerSpec(BannerKind.REC_MIC_OFF)),
        )
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = events::add)
                }
            }
        }
        rule.onNodeWithText("Open settings").performScrollTo().assertIsDisplayed().performClick()

        rule.runOnIdle {
            assertEquals(
                listOf(NoteEvent.BannerAction(BannerKind.REC_MIC_OFF.name, BannerAction.OPEN_SETTINGS)),
                events,
            )
        }
    }

    @Test
    fun retainedProvisionalSpeakerChipsStayReadOnlyUntilEditableDraftArrives() {
        val events = mutableListOf<NoteEvent>()
        var state by mutableStateOf(
            recordingState(turns = makeTurns(count = 2)).copy(
                mode = NoteMode.Queued(ahead = 0, overDocument = false),
            ),
        )
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(state = state, onEvent = events::add)
                }
            }
        }
        // Retained recordingLive turns have renamable=false: header speaker chip must not be clickable.
        rule.onNodeWithTag("meeting-speaker-s1").assert(!hasClickAction())

        // Once editable processing draft arrives (renamable=true), speaker chip becomes clickable.
        rule.runOnIdle {
            state = state.copy(
                mode = NoteMode.Processing(processingCard()),
                turns = makeTurns(count = 2, renamable = true),
            )
        }
        rule.waitForIdle()
        rule.onNodeWithTag("meeting-speaker-s1").assert(hasClickAction()).performClick()
        rule.runOnIdle {
            assertEquals(listOf(NoteEvent.SpeakerTap("s1")), events)
        }
    }

    @Test
    fun nonCapturePhasesDoNotReportRecordingOrPausedStatus() {
        var phase by mutableStateOf(RecordingPhase.NeedsPermission)
        rule.setContent {
            ZirmetoTheme(darkTheme = false) {
                ProvideFixedFormat(locale = Locale.ENGLISH, is24Hour = true, zone = FIXED_ZONE) {
                    NoteScreen(
                        state = recordingState(turns = persistentListOf()).copy(
                            mode = NoteMode.Recording(RecordingBarUi(phase = phase, elapsedMs = 0L)),
                        ),
                        onEvent = {},
                    )
                }
            }
        }
        rule.onNodeWithText("Recording").assertDoesNotExist()
        rule.onNodeWithContentDescription("Recording status").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Microphone access is off"),
        )

        rule.runOnIdle { phase = RecordingPhase.Starting }
        rule.waitForIdle()
        rule.onNodeWithText("Recording").assertDoesNotExist()
        rule.onNodeWithText("Starting the microphone…").assertIsDisplayed()

        rule.runOnIdle { phase = RecordingPhase.Stopping }
        rule.waitForIdle()
        rule.onNodeWithText("Recording").assertDoesNotExist()
        rule.onNodeWithText("Saving the recording…").assertIsDisplayed()
    }

    private fun meterHasColor(target: Color): Boolean {
        val map = rule.onNodeWithTag("recording-levels").captureToImage().toPixelMap()
        for (x in 0 until map.width) {
            for (y in 0 until map.height) {
                if (map[x, y] == target) return true
            }
        }
        return false
    }

    private fun recordingState(
        turns: ImmutableList<TurnUi>,
        moments: ImmutableList<MarkedMomentUi> = persistentListOf(),
        levels: WaveformLevels = WaveformLevels.Empty,
    ): NoteUiState = NoteUiState(
        noteId = "rec-1",
        title = "Weekly sync",
        mode = NoteMode.Recording(
            RecordingBarUi(
                phase = RecordingPhase.Recording,
                elapsedMs = 45_000L,
                levels = levels,
            ),
        ),
        turns = turns,
        moments = moments,
    )

    private fun makeTurns(
        count: Int,
        prefix: String = "t",
        renamable: Boolean = false,
    ): ImmutableList<TurnUi> = (0 until count).map { i ->
        val start = i * 2_000L
        TurnUi(
            id = "$prefix$i",
            speakerId = "s1",
            name = SpeakerNameUi.Placeholder(1, "Speaker 1"),
            tone = SpeakerTone.One,
            startMs = start,
            endMs = start + 1_500L,
            words = persistentListOf(
                WordUi("Turn", start, endMs = start + 400L),
                WordUi("$i", start + 450L, endMs = start + 900L),
                WordUi("spoken", start + 950L, endMs = start + 1_200L),
                WordUi("words", start + 1_250L, endMs = start + 1_500L),
            ),
            renamable = renamable,
        )
    }.toImmutableList()

    private fun processingCard() = ProcessingCardUi(
        headline = ProgressHeadline.FINDING_WORDS,
        rangeStartMs = 0L,
        rangeEndMs = 48_000L,
        percent = 40,
        stage = StageUi.WORDS_AND_VOICES,
        skippedMatching = false,
        timeLeft = TimeLeftUi.Range(60_000L, 120_000L),
        doneMs = 20_000L,
        totalMs = 48_000L,
        battery = BatteryUi.Hidden,
        words = 96,
        lowMemory = false,
    )
}
