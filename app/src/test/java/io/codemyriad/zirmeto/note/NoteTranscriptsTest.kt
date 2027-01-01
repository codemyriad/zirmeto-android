package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.MomentPreviewIndex
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.data.db.SpeakerEntity
import io.codemyriad.zirmeto.ui.components.SpeakerNameUi
import io.codemyriad.zirmeto.ui.components.SuggestionUi
import io.codemyriad.zirmeto.ui.components.WordRef
import io.codemyriad.zirmeto.ui.components.turnText
import io.codemyriad.zirmeto.ui.note.WordStarts
import io.codemyriad.zirmeto.ui.theme.SpeakerTone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Turns, tints, badges, suggestion cards and the active word (features.md sections 3.1 and 3.3). */
class NoteTranscriptsTest {
    private val words = listOf(
        Word("a", 0, 400, "Hello"),
        Word("a", 500, 900, "everyone."),
        Word("b", 1_000, 1_400, "Morning"),
        Word("c", 2_000, 2_300, "Here"),
        Word("a", 3_000, 3_500, "Good,"),
        Word("a", 3_500, 3_900, "so"),
    )
    private val speakers = listOf(
        speaker("a", 0, "Giulia", placeholder = false),
        speaker("b", 1, "Speaker 2", placeholder = true, number = 2),
        speaker("c", 2, "Paolo Ferri", placeholder = false),
    )
    private val paolo = Voice("paolo", "Paolo Ferri", "m", FloatArray(1), 1, 10.0, 0, 0)
    private val luca = Voice("luca", "Luca", "m", FloatArray(1), 1, 10.0, 0, 0)

    @Test fun namingQuotesUseOnlyTheSelectedSpeakersFirstSpeechInBothTranscriptForms() {
        val sealed = NoteTranscripts.sealed(words, speakers, emptyMap(), emptyList())
        val draft = NoteTranscripts.draft(words, emptyMap(), emptySet(), emptyMap(), null)
        for (shown in listOf(sealed, draft)) {
            assertEquals("Hello everyone.", shown.namingQuote("a"))
            assertEquals("Morning", shown.namingQuote("b"))
            assertEquals("Here", shown.namingQuote("c"))
            assertEquals("", shown.namingQuote("missing"))
        }
    }

    @Test fun namingQuotesBoundLongSpeechAndNeverSplitASurrogatePair() {
        val many = (0..40).map { Word("a", it * 500L, it * 500L + 400, "word") }
        val shown = NoteTranscripts.draft(many, emptyMap(), emptySet(), emptyMap(), null)
        assertEquals(List(40) { "word" }.joinToString(" ") + "…", shown.namingQuote("a"))
        val long = listOf(Word("a", 0, 400, "x".repeat(239) + "😀more"))
        val bounded = NoteTranscripts.draft(long, emptyMap(), emptySet(), emptyMap(), null).namingQuote("a")
        assertEquals("x".repeat(239) + "…", bounded)
        val boundary = listOf(
            Word("a", 0, 200, "x".repeat(238)),
            Word("a", 200, 400, "  "),
            Word("a", 400, 600, "😀more"),
        )
        val noTrailingSpace = NoteTranscripts.draft(boundary, emptyMap(), emptySet(), emptyMap(), null).namingQuote("a")
        assertEquals("x".repeat(238) + "…", noTrailingSpace)
        val large = buildList(100_000) {
            repeat(99_990) { index -> add(Word("early", index * 10L, index * 10L + 5, "alpha")) }
            repeat(10) { index -> add(Word("late", (99_990 + index) * 10L, (99_990 + index) * 10L + 5, "omega$index")) }
        }
        val largeShown = NoteTranscripts.draft(large, emptyMap(), emptySet(), emptyMap(), null)
        assertEquals(List(40) { "alpha" }.joinToString(" ") + "…", largeShown.namingQuote("early"))
        assertEquals((0 until 10).joinToString(" ") { "omega$it" }, largeShown.namingQuote("late"))
        assertEquals("", largeShown.namingQuote("absent"))
        assertEquals("", NoteTranscript.EMPTY.namingQuote("a"))
    }

    @Test fun sealedTonesKeepWideCachedSlotsUntilPaletteReduction() {
        val cached = speakers.map { if (it.speakerId == "a") it.copy(colourIndex = 4294967296L) else it }
        val shown = NoteTranscripts.sealed(words, cached, emptyMap(), emptyList())
        assertEquals(SpeakerTone.Five, shown.speakerMetadata.getValue("a").tone)
    }

    @Test
    fun sealedTurnsFollowTheSpeakersWithTintsAndPlaceholders() {
        val transcript = NoteTranscripts.sealed(words, speakers, emptyMap(), emptyList())
        val turns = transcript.turns
        assertEquals(listOf("w0", "w2", "w3", "w4"), turns.map { it.id })
        assertEquals(listOf("a", "b", "c", "a"), turns.map { it.speakerId })
        assertEquals(SpeakerNameUi.Named("Giulia"), turns[0].name)
        assertEquals(SpeakerNameUi.Placeholder(2, "Speaker 2"), turns[1].name)
        // Unnamed hides slot 2; Paolo retains slot 3 before and after naming that speaker.
        val tones = listOf(SpeakerTone.One, SpeakerTone.Unnamed, SpeakerTone.Three, SpeakerTone.One)
        assertEquals(tones, turns.map { it.tone })
        assertEquals("Hello everyone.", turnText(turns[0].words))
        assertEquals(500L, turns[0].words[1].startMs)
        assertEquals(listOf("a", "b", "c"), transcript.speakers)
        assertEquals(transcript.speakers, transcript.meetingSpeakers.map { it.id })
        assertEquals(SpeakerNameUi.Placeholder(2, "Speaker 2"), transcript.meetingSpeakers[1].name)
        assertEquals(SpeakerTone.Unnamed, transcript.meetingSpeakers[1].tone)
    }

    @Test fun namingOrMergingDoesNotReassignOtherSpeakersStoredSlots() {
        val named = speakers.map { if (it.speakerId == "b") it.copy(label = "Ben", isPlaceholder = false) else it }
        val renamed = NoteTranscripts.sealed(words, named, emptyMap(), emptyList())
        assertEquals(SpeakerTone.Two, renamed.speakerMetadata.getValue("b").tone)
        assertEquals(SpeakerTone.Three, renamed.speakerMetadata.getValue("c").tone)
        val merged = words.map { if (it.speaker == "a") it.copy(speaker = "b") else it }
        val shown = NoteTranscripts.sealed(merged, named.reversed(), emptyMap(), emptyList())
        assertEquals(SpeakerTone.Two, shown.speakerMetadata.getValue("b").tone)
        assertEquals(SpeakerTone.Three, shown.speakerMetadata.getValue("c").tone)
    }

    @Test
    fun autoBadgeAndSuggestionComeFromTheMatches() {
        val prints = mapOf(
            "c" to SpeakerPrint(FloatArray(1), 5.0, Match("paolo", 0.8f, Match.State.AUTO)),
            "b" to SpeakerPrint(FloatArray(1), 5.0, Match("luca", 0.6f, Match.State.SUGGESTED)),
        )
        val turns = NoteTranscripts.sealed(words, speakers, prints, listOf(paolo, luca)).turns
        assertTrue("Paolo's label equals his AUTO voice", turns[2].auto)
        assertFalse(turns[0].auto)
        assertEquals(SuggestionUi("luca", "Luca"), turns[1].suggestion)
        assertTrue(turns.filter { it.speakerId != "b" }.all { it.suggestion == null })
    }

    @Test
    fun aSuggestionToAForgottenVoiceIsNotShown() {
        val prints = mapOf("b" to SpeakerPrint(FloatArray(1), 5.0, Match("gone", 0.6f, Match.State.SUGGESTED)))
        assertNull(NoteTranscripts.sealed(words, speakers, prints, emptyList()).turns[1].suggestion)
    }

    @Test
    fun theActiveWordIsTheLastWordThatStarted() {
        val transcript = NoteTranscripts.sealed(words, speakers, emptyMap(), emptyList())
        assertEquals(WordRef("w0", 0), transcript.activeWord(0))
        assertEquals(WordRef("w0", 0), transcript.activeWord(450))
        assertEquals(WordRef("w0", 1), transcript.activeWord(500))
        assertEquals(WordRef("w3", 0), transcript.activeWord(2_900))
        assertEquals("the word that starts at the position plays", WordRef("w4", 1), transcript.activeWord(3_500))
        assertEquals(WordRef("w4", 1), transcript.activeWord(99_000))
        val late = NoteTranscripts.sealed(listOf(Word("a", 100, 200, "x")), speakers, emptyMap(), emptyList())
        assertNull(late.activeWord(50))
        assertEquals(3_000L, transcript.turnStart("w4"))
        assertEquals(3_500L, transcript.wordStart(WordRef("w4", 1)))
    }

    @Test
    fun oneLongSpeakerIsSplitIntoParagraphs() {
        val long = (0 until 450).map { i -> Word("a", i * 100L, i * 100L + 90, if (i == 129) "end." else "w$i") }
        val turns = NoteTranscripts.sealed(long, emptyList(), emptyMap(), emptyList()).turns
        val sizes = turns.map { it.words.size }
        assertEquals("the viewer readable blocks, not Android word caps", listOf(130, 140, 140, 40), sizes)
        assertEquals(listOf("w0", "w130", "w270", "w410"), turns.map { it.id })
        assertTrue(turns.all { it.speakerId == "a" })
    }

    @Test
    fun theDraftNumbersPlaceholdersByFirstWordAndMarksUnsettledWords() {
        val draft = NoteTranscripts.draft(
            words = words,
            labels = mapOf("a" to "Speaker 1", "c" to "Paolo Ferri"),
            automatic = setOf("c"),
            suggestions = mapOf("a" to SuggestionUi("luca", "Luca")),
            tentativeFromMs = 3_600,
        )
        val turns = draft.turns
        assertEquals(SpeakerNameUi.Placeholder(1, "Speaker 1"), turns[0].name)
        assertEquals("no label yet: Speaker N by first word", SpeakerNameUi.Placeholder(2), turns[1].name)
        assertEquals(SpeakerNameUi.Named("Paolo Ferri"), turns[2].name)
        assertTrue(turns[2].auto)
        assertNull("the card sits at the speaker's most recent turn", turns[0].suggestion)
        assertEquals(SuggestionUi("luca", "Luca"), turns[3].suggestion)
        assertEquals("so ends after 3.6 s", 1, turns[3].unsettledFrom)
        assertNull(turns[0].unsettledFrom)
        assertEquals(WordRef("w4", 0), draft.activeWord(3_100))
    }

    @Test
    fun aStoredPlaceholderShowsVerbatimInAnyUiLanguage() {
        // D47: an Italian writer stored "Voce 2"; an English UI still shows "Voce 2", never "Speaker 2".
        val italian = listOf(
            speaker("a", 0, "Giulia", placeholder = false),
            speaker("b", 1, "Voce 2", placeholder = true, number = 2),
            speaker("c", 2, "Hablante 7", placeholder = true, number = 7),
        )
        val turns = NoteTranscripts.sealed(words, italian, emptyMap(), emptyList()).turns
        assertEquals(SpeakerNameUi.Placeholder(2, "Voce 2"), turns[1].name)
        val spanish = SpeakerNameUi.Placeholder(7, "Hablante 7")
        assertEquals("the number comes from the stored label", spanish, turns[2].name)
        assertEquals("a stored placeholder stays amber", SpeakerTone.Unnamed, turns[1].tone)

        val draft = NoteTranscripts.draft(words, mapOf("a" to "Voce 1"), emptySet(), emptyMap(), null).turns
        assertEquals(SpeakerNameUi.Placeholder(1, "Voce 1"), draft[0].name)
    }

    @Test
    fun aSpeakerWithoutAStoredLabelIsSpeakerNByFirstSpeakingOrderNeverItsId() {
        // D53.3: a missing, blank or raw-id label falls back to "Speaker N"; the id is never shown.
        val unlabelled = listOf(
            speaker("a", 0, "a", placeholder = true),
            speaker("b", 1, " ", placeholder = true),
        )
        val turns = NoteTranscripts.sealed(words, unlabelled, emptyMap(), emptyList()).turns
        assertEquals(SpeakerNameUi.Placeholder(1), turns[0].name)
        assertEquals(SpeakerNameUi.Placeholder(2), turns[1].name)
        assertEquals("not in speakers[]: numbered by first word", SpeakerNameUi.Placeholder(3), turns[2].name)
    }

    @Test fun acknowledgmentKeepsChipWordsSeekableAndSearchable() {
        val vector = fixture("acknowledgment")
        val transcript = NoteTranscripts.sealed(vector, vectorSpeakers, emptyMap(), emptyList())
        val row = transcript.turns.single()
        assertEquals(
            "The release candidate is ready for testing, (Ben: Sounds good.) " +
                "and I will send the download link after this call.",
            turnText(row.words),
        )
        assertEquals("", row.over)
        assertEquals(listOf("ada", "ben"), transcript.speakers)
        assertEquals(SpeakerNameUi.Named("Ben"), transcript.speakerMetadata.getValue("ben").name)
        assertEquals(row.words[7].interjectionTone, transcript.speakerMetadata.getValue("ben").tone)
        val active = transcript.activeWord(3200)!!
        assertEquals(WordRef(row.id, 7), active)
        assertEquals("Sounds", row.words[active.index].text)
        assertEquals(3050L, transcript.wordStart(active))
        assertEquals(1, TranscriptSearch.matches(transcript.turns, "Sounds good.").size)
    }

    @Test fun twoWordAcknowledgementAcrossTwoHostFragmentsStaysInlineAndSeekable() {
        val words = listOf(
            Word("ada", 287, 367, "it"),
            Word("ada", 617, 927, "and,"),
            Word("ben", 1019, 1289, "Ja,"),
            Word("ada", 1087, 1337, "uh,"),
            Word("ada", 1417, 1637, "because"),
            Word("ben", 1519, 1979, "oké."),
            Word("ada", 1637, 1747, "of"),
            Word("ada", 1997, 2457, "conflicts."),
        )
        val transcript = NoteTranscripts.sealed(words, vectorSpeakers, emptyMap(), emptyList())
        val row = transcript.turns.single()
        assertEquals("it and, (Ben: Ja, oké.) uh, because of conflicts.", turnText(row.words))
        assertEquals("", row.over)
        val benTone = transcript.speakerMetadata.getValue("ben").tone
        assertEquals(benTone, row.words[2].interjectionTone)
        assertEquals(benTone, row.words[3].interjectionTone)
        assertEquals(2, row.words[2].canonicalIndex)
        assertEquals(5, row.words[3].canonicalIndex)
        val firstChip = transcript.activeWord(1019)!!
        val secondChip = transcript.activeWord(1519)!!
        assertEquals(WordRef(row.id, 2), firstChip)
        assertEquals(WordRef(row.id, 3), secondChip)
        assertEquals(1019L, transcript.wordStart(firstChip))
        assertEquals(1519L, transcript.wordStart(secondChip))
    }

    @Test fun competingWordsKeepCanonicalSeekIndicesAndWholeSentences() {
        val vector = fixture("competing")
        val transcript = NoteTranscripts.sealed(vector, vectorSpeakers, emptyMap(), emptyList())
        assertEquals(2, transcript.turns.size)
        assertEquals(listOf("(over Ben)", "(over Ada)"), transcript.turns.map { it.over })
        assertTrue(transcript.turns.none { it.continuation })
        assertEquals("I can check the Linux build and report any problems today.", turnText(transcript.turns[0].words))
        assertEquals(1, TranscriptSearch.matches(transcript.turns, "Linux build").size)
        for ((canonical, word) in vector.withIndex()) {
            val ref = transcript.activeWord(word.startMs)!!
            val atom = transcript.turns.first { it.id == ref.turnId }.words[ref.index]
            assertEquals(canonical, atom.canonicalIndex)
            assertEquals(word.startMs, transcript.wordStart(ref))
        }
    }

    @Test fun draftWithoutSuggestionsKeepsAutomaticNamesAndRenamePolicy() {
        val vector = fixture("acknowledgment")
        val labels = mapOf("ada" to "Ada", "ben" to "Ben")
        val draft = NoteTranscripts.draft(
            vector,
            labels,
            labels.keys,
            emptyMap(),
            null,
            renamable = false,
        )
        val host = draft.turns.single()
        assertTrue(host.auto)
        assertFalse(host.renamable)
        assertTrue(host.words.none { it.unsettled })
        assertNull(host.unsettledFrom)
        assertTrue(draft.speakerMetadata.getValue("ben").auto)
        assertTrue(host.inlineSuggestions.isEmpty())
        assertTrue(checkNotNull(draft.momentPreviews?.at(0)).text.contains("(Ben: Sounds good.)"))
    }

    @Test fun draftCutoffUsesEachOriginalEndEvenWhenDisplayTimesAreShorter() {
        val original = listOf(Word("a", 0, 4_000, "Held."), Word("a", 400, 900, "next"))
        for (cut in listOf(2_000L, 4_000L)) {
            val draft = NoteTranscripts.draft(original, emptyMap(), emptySet(), emptyMap(), cut)
            val row = draft.turns.single()
            assertEquals(1_000L, row.words.first().endMs)
            assertEquals(listOf(cut < 4_000L, false), row.words.map { it.unsettled })
            assertEquals(if (cut < 4_000L) 0 else null, row.unsettledFrom)
            assertTrue(row.renamable)
        }
    }

    @Test fun aSuggestionTiedAcrossTwoParagraphsKeepsTheFirstOccurrence() {
        val repeated = List(150) { index ->
            val start = minOf(index, 139) * 100L
            Word("a", start, start + 90, "word")
        }
        val offer = SuggestionUi("voice", "Ada")
        val turns = NoteTranscripts.draft(repeated, emptyMap(), emptySet(), mapOf("a" to offer), null).turns
        assertEquals(listOf(140, 10), turns.map { it.words.size })
        assertEquals(listOf(offer, null), turns.map { it.suggestion })
    }

    @Test fun draftUnsettledFlagsAndSuggestionFollowChipIndices() {
        val vector = fixture("acknowledgment")
        val draft = NoteTranscripts.draft(
            vector,
            mapOf("ada" to "Ada"),
            emptySet(),
            mapOf("ben" to SuggestionUi("voice", "Ben")),
            3400,
        )
        val row = draft.turns.single()
        assertFalse(row.words[7].unsettled)
        assertTrue(row.words[8].unsettled)
        assertEquals("ben", row.inlineSuggestions.single().speakerId)
        assertTrue("overlap-only speaker remains in the meeting header", draft.meetingSpeakers.any { it.id == "ben" })
        assertEquals(WordRef(row.id, 8), draft.activeWord(3400))
    }

    @Test fun automaticOverlapOnlySpeakersKeepTheirHeaderMetadataInSealedAndDraftViews() {
        val vector = fixture("acknowledgment")
        val ben = Voice("ben-voice", "Ben", "m", FloatArray(1), 1, 10.0, 0, 0)
        val prints = mapOf("ben" to SpeakerPrint(FloatArray(1), 5.0, Match(ben.id, 0.8f, Match.State.AUTO)))
        val sealed = NoteTranscripts.sealed(vector, vectorSpeakers, prints, listOf(ben))
        val draft = NoteTranscripts.draft(vector, mapOf("ada" to "Ada", "ben" to "Ben"), setOf("ben"), emptyMap(), null)
        for (shown in listOf(sealed, draft)) {
            assertTrue("Ben occurs only in an inline chip", shown.turns.none { it.speakerId == "ben" })
            assertEquals("Sounds good.", shown.namingQuote("ben"))
            assertTrue(shown.speakerMetadata.getValue("ben").auto)
            val header = shown.meetingSpeakers.single { it.id == "ben" }
            assertTrue(header.auto)
            assertEquals(vector.filter { it.speaker == "ben" }.minOf { it.startMs }, header.startMs)
        }
    }

    @Test fun tiedAndSilentWordsKeepTheirCanonicalHighlightAndDisplaySpeakerOrder() {
        val words = listOf(
            Word("a", 900, 920, "late"),
            Word("c", 100, 150, "first"),
            Word("b", 600, 650, "tied"),
            Word("a", 100, 100, "silent"),
            Word("c", 600, 700, "other"),
            Word("b", 900, 900, "last"),
        )
        val sealed = NoteTranscripts.sealed(words, speakers, emptyMap(), emptyList())
        val draft = NoteTranscripts.draft(words, emptyMap(), emptySet(), emptyMap(), 600L)
        for (shown in listOf(sealed, draft)) {
            val ids = shown.turns.flatMap { it.words }.map { it.speakerId }.distinct()
            assertEquals(ids, shown.speakers)
            assertEquals(ids, shown.meetingSpeakers.map { it.id })
            for (speaker in shown.meetingSpeakers) {
                assertEquals(words.filter { it.speaker == speaker.id }.minOf { it.startMs }, speaker.startMs)
            }
            assertNull(shown.activeWord(99))
            val indices = listOf(100L to 3, 599L to 3, 600L to 4, 899L to 4, 900L to 5, 2000L to 5)
            for ((time, canonical) in indices) {
                val ref = checkNotNull(shown.activeWord(time))
                val word = shown.turns.single { it.id == ref.turnId }.words[ref.index]
                assertEquals(canonical, word.canonicalIndex)
                assertEquals(words[canonical].startMs, shown.wordStart(ref))
            }
        }
    }

    @Test fun canonicalOrderMayDifferFromPlaybackOrder() {
        val transcript = NoteTranscripts.sealed(
            listOf(Word("a", 1000, 1100, "later"), Word("b", 0, 100, "earlier")),
            emptyList(),
            emptyMap(),
            emptyList(),
        )
        assertEquals(0L, transcript.wordStart(transcript.activeWord(50)!!))
        assertEquals(1000L, transcript.wordStart(transcript.activeWord(1000)!!))
    }

    @Test fun measuredWordEndsAreNotRepairedInTheNote() {
        val words = listOf(Word("a", 0, 4000, "held."))
        val transcript = NoteTranscripts.sealed(words, emptyList(), emptyMap(), emptyList(), endsBoundedByAudio = true)
        assertEquals(4000L, transcript.turns.single().words.single().endMs)
    }

    // Timeout only guards against hangs; scaling uses calling-thread CPU time (D87 #1, D88).
    @Test(timeout = 300_000L)
    fun elevenHourDraftBuildsLinearlyInThreadCpuTime() {
        // Android's compile boot classpath lacks java.management; the test runs on the host JDK.
        val type = Class.forName("java.lang.management.ThreadMXBean")
        val clock = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        assertEquals(true, type.getMethod("isCurrentThreadCpuTimeSupported").invoke(clock))
        val setEnabled = type.getMethod("setThreadCpuTimeEnabled", Boolean::class.javaPrimitiveType)
        val wasEnabled = type.getMethod("isThreadCpuTimeEnabled").invoke(clock) as Boolean
        if (!wasEnabled) setEnabled.invoke(clock, true)
        val readCpu = type.getMethod("getCurrentThreadCpuTime")
        fun cpuNs(): Long = readCpu.invoke(clock) as Long
        try {
            val fullWords = (0 until 100_000).map { i ->
                val start = i * 396L
                Word("s${(i / 25) % 4}", start, start + 320L, if (i % 18 == 17) "end." else "w$i")
            }
            val halfWords = fullWords.subList(0, 50_000)
            val labels = mapOf("s0" to "Ada", "s2" to "Cy")
            NoteTranscripts.draft(halfWords, labels, setOf("s2"), emptyMap(), halfWords.last().startMs)
            val halfCpu = ArrayList<Long>()
            val fullCpu = ArrayList<Long>()
            var turns = 0
            repeat(3) { round ->
                val order = if (round % 2 == 0) listOf(halfWords, fullWords) else listOf(fullWords, halfWords)
                for (input in order) {
                    val began = cpuNs()
                    val draft = NoteTranscripts.draft(input, labels, setOf("s2"), emptyMap(), input.last().startMs)
                    val cpu = cpuNs() - began
                    if (input === fullWords) {
                        fullCpu += cpu
                        turns = draft.turns.size
                    } else {
                        halfCpu += cpu
                    }
                }
            }
            val small = halfCpu.sorted()[1]
            val large = fullCpu.sorted()[1]
            assertTrue("11-hour draft must produce turns", turns > 500)
            assertTrue("Draft CPU ns: N=$small, 2N=$large", large <= small * 3 + 100_000_000L)
        } finally {
            if (!wasEnabled) setEnabled.invoke(clock, false)
        }
    }

    @Test fun everyViewerVectorKeepsTheSameSealedAndDraftRowMapping() {
        val labels = mapOf("ada" to "Ada", "ben" to "Ben", "cy" to "Cy")
        val speakers = vectorSpeakers + speaker("cy", 2, "Cy", false)
        val fixtures = listOf(
            "acknowledgment",
            "competing",
            "monologue",
            "overlapping-turns",
            "brief-reply",
            "seam-gap",
        )
        for (name in fixtures) {
            val words = fixture(name)
            val previews = MomentPreviewIndex.build(words, labels)
            val expected = JSONObject(vectorFile("$name.expected.json")).getJSONArray("rows")
            val sealed = NoteTranscripts.sealed(words, speakers, emptyMap(), emptyList())
            val draft = NoteTranscripts.draft(words, labels, emptySet(), emptyMap(), null)
            for (transcript in listOf(sealed, draft)) {
                val marks = checkNotNull(transcript.momentPreviews)
                for (word in words) {
                    assertEquals(name, previews.at(word.startMs), marks.at(word.startMs))
                    assertEquals(name, previews.at(word.endMs, false), marks.at(word.endMs, false))
                }
                val frame = WordStarts(transcript.turns)
                for (word in words) {
                    assertEquals(name, transcript.activeWord(word.startMs), frame.ref(frame.indexAt(word.startMs)))
                }
                assertEquals(name, expected.length(), transcript.turns.size)
                transcript.turns.forEachIndexed { index, turn ->
                    val row = expected.getJSONObject(index)
                    assertEquals(name, row.getString("speaker"), turn.speakerId)
                    assertEquals(name, row.getLong("startMs"), turn.startMs)
                    assertEquals(name, row.getBoolean("continuation"), turn.continuation)
                    assertEquals(name, row.getBoolean("crosstalk"), turn.crosstalk)
                    val members = row.getJSONArray("members")
                    val canonical = (0 until members.length()).flatMap { member ->
                        val indices = members.getJSONObject(member).getJSONArray("wordIndices")
                        (0 until indices.length()).map(indices::getInt)
                    }
                    assertEquals(name, canonical, turn.words.map { it.canonicalIndex })
                    assertEquals(name, canonical.map { words[it].text }, turn.words.map { it.text })
                }
            }
        }
    }

    @Test fun repeatedRepliesSharePlaceholderLookupsOnlyWithinOneTranscript() {
        val vector = fixture("acknowledgment")
        val words = (0 until 24).flatMap { n ->
            val gap = n * 30_000L
            vector.map { it.copy(startMs = it.startMs + gap, endMs = it.endMs + gap) }
        }
        for (prefix in listOf("Speaker", "Voce")) {
            val lookups = mutableListOf<Int>()
            val label = { number: Int ->
                lookups.add(number)
                "$prefix $number"
            }
            val saved = NoteTranscripts.sealed(words, emptyList(), emptyMap(), emptyList(), label)
            assertEquals(listOf(1, 2), lookups.sorted())
            assertEquals(24, saved.turns.size)
            for (turn in saved.turns) assertEquals("($prefix 2: ", turn.words[7].prefix)
            // At 3500 ms the host word has ended and the reply is still audible.
            assertEquals("$prefix 2", checkNotNull(saved.momentPreviews).at(3500)!!.speakerLabel)
            assertEquals(24, TranscriptSearch.matches(saved.turns, "Sounds good.").size)
            assertEquals(WordRef(saved.turns.last().id, 7), saved.activeWord(23 * 30_000L + 3200))

            lookups.clear()
            val draft = NoteTranscripts.draft(
                words,
                emptyMap(),
                emptySet(),
                mapOf("ben" to SuggestionUi("voice", "Ben")),
                null,
                label,
            )
            assertEquals(listOf(1, 2), lookups.sorted())
            assertEquals(saved.turns.map { it.words }, draft.turns.map { it.words })
            assertEquals(checkNotNull(saved.momentPreviews).at(0), checkNotNull(draft.momentPreviews).at(0))
            assertEquals("$prefix 2", draft.turns.flatMap { it.inlineSuggestions }.single().name)
            assertEquals(draft.turns.last().id, draft.turns.single { it.inlineSuggestions.isNotEmpty() }.id)
        }
    }

    @Test fun storedAndEditedReplyLabelsBypassTheFormatter() {
        val vector = fixture("acknowledgment")
        val speakers = listOf(speaker("ada", 0, "Ada", false), speaker("ben", 1, "Voce 7", true, 7))
        val saved = NoteTranscripts.sealed(vector, speakers, emptyMap(), emptyList(), { error("stored names") })
        val draft = NoteTranscripts.draft(
            vector,
            mapOf("ada" to "Ada", "ben" to "Ben"),
            setOf("ben"),
            emptyMap(),
            null,
            placeholderLabel = { error("edited names") },
        )
        assertEquals("(Voce 7: ", saved.turns.single().words[7].prefix)
        assertEquals("(Ben: ", draft.turns.single().words[7].prefix)
        assertEquals("Voce 7", checkNotNull(saved.momentPreviews).at(3500)!!.speakerLabel)
        assertEquals("Ben", checkNotNull(draft.momentPreviews).at(3500)!!.speakerLabel)
        assertEquals(saved.activeWord(3200), draft.activeWord(3200))
    }

    @Test fun markedRepliesUseTheCurrentLabelAndCloseWhenCut() {
        val vector = fixture("acknowledgment")
        val label = "B".repeat(63)
        val draft = NoteTranscripts.draft(
            vector,
            mapOf("ada" to "Ada", "ben" to label),
            emptySet(),
            emptyMap(),
            tentativeFromMs = 3_400L,
        )
        val preview = checkNotNull(draft.momentPreviews?.at(0))
        assertEquals("The release candidate is ready for testing, ($label: Sounds)", preview.text)
    }

    @Test fun markedMomentsRegroupAfterHidingAnInlineVoice() {
        val vector = fixture("acknowledgment")
        val audible = vector.filter { it.speaker != "ben" }
        val labels = mapOf("ada" to "Ada")
        val hidden = vectorSpeakers.map { it.copy(background = it.speakerId == "ben") }
        for (bounded in listOf(false, true)) {
            val sealed = NoteTranscripts.sealed(
                vector,
                hidden,
                emptyMap(),
                emptyList(),
                endsBoundedByAudio = bounded,
            )
            val marks = checkNotNull(sealed.momentPreviews)
            val expected = MomentPreviewIndex.build(audible, labels, bounded)
            for (word in vector) {
                assertEquals(expected.at(word.startMs), marks.at(word.startMs))
                assertEquals(expected.at(word.endMs, false), marks.at(word.endMs, false))
            }
            assertEquals("Sounds good.", sealed.namingQuote("ben"))
        }
        val allHidden = vectorSpeakers.map { it.copy(background = true) }
        val silent = NoteTranscripts.sealed(vector, allHidden, emptyMap(), emptyList())
        assertNull(checkNotNull(silent.momentPreviews).at(0))
    }

    @Test fun searchExcludesSyntheticInlineSpeakerLabelsAndMapsRenderedOffsets() {
        val vector = fixture("acknowledgment")
        val sealed = NoteTranscripts.sealed(vector, vectorSpeakers, emptyMap(), emptyList())
        val draft = NoteTranscripts.draft(
            vector,
            mapOf("ada" to "Ada", "ben" to "Ben"),
            emptySet(),
            emptyMap(),
            tentativeFromMs = 3_400L,
        )
        for (transcript in listOf(draft, sealed)) {
            val row = transcript.turns.single()
            val rendered = turnText(row.words)
            assertTrue(rendered.contains("(Ben: Sounds good.)"))
            assertTrue(
                "synthetic speaker label must not match",
                TranscriptSearch.matches(transcript.turns, "Ben").isEmpty(),
            )
            assertTrue(TranscriptSearch.matches(transcript.turns, "(").isEmpty())
            assertTrue(TranscriptSearch.matches(transcript.turns, ")").isEmpty())
            val reply = TranscriptSearch.matches(transcript.turns, "Sounds good.").single()
            assertEquals("Sounds good.", rendered.substring(reply.range))
            val after = TranscriptSearch.matches(transcript.turns, "download link").single()
            assertEquals("download link", rendered.substring(after.range))
        }
    }

    @Test fun backgroundVoicesFlagTheirTurnsAndLeaveTheHeaderNamesAndTheSearch() {
        val words = listOf(
            Word("a", 0, 900, "Allora partiamo."),
            Word("b", 2_000, 2_900, "End of the month."),
            Word("x", 4_000, 4_900, "by the window"),
            Word("y", 6_000, 6_900, "the other one"),
            Word("c", 8_000, 8_900, "Then the window."),
        )
        val speakers = listOf(
            speaker("a", 0, "Silvio", false),
            speaker("b", 1, "Ruurd", false),
            speaker("x", 2, "Speaker 3", true, 3).copy(background = true),
            speaker("y", 3, "Speaker 4", true, 4).copy(background = true),
            speaker("c", 4, "Marta", false),
        )
        val transcript = NoteTranscripts.sealed(words, speakers, emptyMap(), emptyList())
        assertEquals(listOf(false, false, true, true, false), transcript.turns.map { it.background })
        assertEquals(listOf("a", "b", "c"), transcript.meetingSpeakers.map { it.id })
        // The Name sheet's row keeps every speaker, in the same order, with its flag.
        assertEquals(listOf("a", "b", "x", "y", "c"), transcript.rowSpeakers.map { it.speakerId })
        assertEquals(listOf("x", "y"), transcript.rowSpeakers.filter { it.background }.map { it.speakerId })
        // Find in the transcript skips them; playback still knows their words.
        val hits = TranscriptSearch.matches(transcript.turns, "window")
        assertEquals(listOf(transcript.turns.last().id), hits.map { it.turnId })
        assertTrue(transcript.activeWord(4_100) != null)
    }

    private val vectorSpeakers = listOf(speaker("ada", 0, "Ada", false), speaker("ben", 1, "Ben", false))
    private fun vectorFile(name: String): String =
        java.io.File(checkNotNull(System.getProperty("zirmeto.interjections")), name).readText()
    private fun fixture(name: String): List<Word> = Transcript.fromJson(
        vectorFile("$name.words.json"),
    ).words

    private fun speaker(id: String, ordinal: Int, label: String, placeholder: Boolean, number: Int? = null) =
        SpeakerEntity(
            noteId = "n",
            variantId = "v1",
            speakerId = id,
            ordinal = ordinal,
            label = label,
            isPlaceholder = placeholder,
            placeholderNumber = number,
        )
}
