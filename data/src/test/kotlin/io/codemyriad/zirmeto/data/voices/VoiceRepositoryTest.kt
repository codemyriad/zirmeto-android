package io.codemyriad.zirmeto.data.voices

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.NoteVoiceCodec
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Thresholds
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.core.speakers.VoiceCodec
import io.codemyriad.zirmeto.core.speakers.VoiceMatcher
import io.codemyriad.zirmeto.core.speakers.Voiceprints
import io.codemyriad.zirmeto.data.checkpoint.CheckpointRepository
import io.codemyriad.zirmeto.data.checkpoint.noteId
import io.codemyriad.zirmeto.data.db.JobEntity
import io.codemyriad.zirmeto.data.db.cache
import io.codemyriad.zirmeto.data.db.offMain
import io.codemyriad.zirmeto.data.notes.NotesHarness
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.random.Random

abstract class VoiceRepositoryFixture {
    @get:Rule val folder = TemporaryFolder()
    protected lateinit var h: NotesHarness
    protected lateinit var checkpoints: CheckpointRepository
    protected lateinit var voices: VoiceRepository

    protected val sealedId = noteId(1)
    protected val draftId = noteId(2)
    protected val model = ModelCatalog.voiceprintModel.sha256
    protected val luca = voice("voice_luca", "Luca", seed = 1)
    protected val anna = voice("voice_anna", "Anna", seed = 2)

    @Before fun setUp() = runTest {
        h = NotesHarness(folder)
        checkpoints = CheckpointRepository(h.db, h.paths, h.dispatchers, h.locks)
        voices = newRepository()
        h.plainNote(sealedId)
        h.plainNote(draftId)
        // A running job, so the draft's names.json is written.
        h.db.jobs().insert(
            JobEntity(
                noteId = draftId,
                seq = 1,
                kind = JobKind.TRANSCRIBE,
                state = JobState.RUNNING,
                enqueuedAt = 1,
                updatedAt = 1,
            ),
        )
        h.paths.work(draftId).mkdirs()
    }

    @After fun tearDown() = h.close()

    protected fun newRepository() = VoiceRepository(h.db, h.paths, h.dispatchers, checkpoints.names) { h.now }

    protected fun unit(seed: Int, dim: Int = ModelCatalog.VOICEPRINT_DIM): FloatArray {
        val random = Random(seed)
        return requireNotNull(Voiceprints.normalised(FloatArray(dim) { random.nextFloat() - 0.5f }))
    }

    protected fun voice(id: String, name: String, seed: Int, seconds: Double = 30.0, dim: Int = 512) =
        Voice(id, name, model, unit(seed, dim), 1, seconds, createdAt = 1, updatedAt = 1)

    protected fun print(seed: Int, match: Match? = null) = SpeakerPrint(unit(seed), 12.0, match)

    protected fun writePeople(vararg people: Voice) {
        h.paths.people.apply { parentFile!!.mkdirs() }.writeText(VoiceCodec.encode(people.toList()))
    }

    protected fun sealedFile(id: String = sealedId) = File(File(h.paths.voices, "notes"), "$id.json")

    protected fun pendingFile(id: String = draftId) = File(File(h.paths.voices, "pending"), "$id.json")

    protected fun writeSealed(id: String, prints: Map<String, SpeakerPrint>) {
        sealedFile(id).apply { parentFile!!.mkdirs() }.writeText(NoteVoiceCodec.encode(model, prints))
    }

    protected fun sealedPrints(id: String = sealedId) = NoteVoiceCodec.decode(sealedFile(id).readText()).second

    protected suspend fun links(id: String) =
        h.db.voiceLinks().links(id).associate { "${it.variantId}/${it.speakerId}" to it.voiceId }

    protected suspend fun people() = voices.people().first()
}

/** VoiceRepository (architecture 4.5, features.md section 10): forget, generations, pending adopt, broken files. */
@RunWith(RobolectricTestRunner::class)
class VoiceRepositoryTest : VoiceRepositoryFixture() {
    @Test fun recognitionAfterRestartHonoursCorrectionsUnknownSpeakersAndForget() = runTest {
        writePeople(luca)
        val speakers = mapOf("known" to unit(1), "unknown" to unit(97))
        suspend fun match(excluded: Map<String, Set<String>> = emptyMap()): Map<String, Match> {
            val restarted = newRepository()
            val saved = offMain { restarted.peopleBlocking() }
            return VoiceMatcher.match(speakers, saved, model, Thresholds(0.8f, 0.6f, 0.1f), excluded)
        }
        val matches = match()
        assertEquals(setOf("known"), matches.keys)
        assertEquals(luca.id, matches.getValue("known").voiceId)
        assertTrue(match(mapOf("known" to setOf(luca.id))).isEmpty())
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        assertTrue(match().isEmpty())
    }

    @Test fun forgetScrubsSealedAndPendingFilesLinksAndDrafts() = runTest {
        writePeople(luca, anna)
        writeSealed(
            sealedId,
            mapOf(
                "v1/S1" to print(10, Match(luca.id, 0.8f, Match.State.AUTO)),
                "v1/S2" to print(11, Match(anna.id, 0.9f, Match.State.CONFIRMED)),
            ),
        )
        voices.syncLinks()
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f).rename("S2", "Bruno") }
        offMain {
            val prints = mapOf("d1/S1" to print(12, Match(luca.id, 0.8f, Match.State.CONFIRMED)))
            voices.savePendingBlocking(draftId, prints, 0)
        }
        val choices = JSONObject(pendingFile().readText()).getJSONObject("confirmations")
        assertEquals(luca.id, choices.getJSONObject("S1").getString("voice"))

        assertEquals(VoiceEdit.Done, voices.forget(luca.id))

        assertEquals(listOf(anna.id), people().voices.map { it.id })
        assertNull(sealedPrints().getValue("v1/S1").match)
        assertEquals(anna.id, sealedPrints().getValue("v1/S2").match?.voiceId)
        assertEquals(mapOf("v1/S1" to null, "v1/S2" to anna.id), links(sealedId))
        val pending = JSONObject(pendingFile().readText())
        assertFalse(pending.getJSONObject("speakers").getJSONObject("d1/S1").has("match"))
        assertFalse(pending.has("confirmations"))
        val draft = checkpoints.names.current(draftId)
        assertTrue(draft.live.isEmpty() && draft.remembered.isEmpty() && draft.automatic.isEmpty())
        // Names already given stay.
        assertEquals(mapOf("S1" to "Luca", "S2" to "Bruno"), draft.labels)
        val onDisk = JSONObject(File(h.paths.work(draftId), "names.json").readText())
        assertEquals(0, onDisk.getJSONObject("remembered").length())
        assertEquals(VoiceEdit.NotFound, voices.forget(luca.id))
    }

    @Test fun forgetEveryoneBumpsTheGenerationAndDeletesEveryPrint() = runTest {
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to print(10, Match(luca.id, 0.8f, Match.State.AUTO))))
        File(sealedFile().path + ".corrupt-5").writeText("{")
        voices.syncLinks()
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f) }
        offMain { voices.savePendingBlocking(draftId, mapOf("d1/S1" to print(12)), 0) }
        assertTrue(pendingFile().isFile)

        assertEquals(VoiceEdit.Done, voices.forgetEveryone())

        assertEquals("1", h.paths.generation.readText())
        assertEquals(listOf("generation"), h.paths.voices.list()!!.toList())
        assertTrue(h.db.voiceLinks().all().isEmpty())
        assertTrue(people().voices.isEmpty())
        val draft = checkpoints.names.current(draftId)
        assertTrue(draft.live.isEmpty() && draft.remembered.isEmpty() && draft.automatic.isEmpty())
        assertEquals(1L, draft.generation)
        assertEquals(mapOf("S1" to "Luca"), draft.labels)
        assertEquals(1L, offMain { voices.generationBlocking() })
        // A second run bumps again.
        voices.forgetEveryone()
        assertEquals("2", h.paths.generation.readText())
    }

    @Test fun anAdoptAfterForgetEveryoneKeepsNoPrint() = runTest {
        writePeople(luca)
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f) }
        // The job read the generation when it started matching; the user forgets everyone before it seals.
        val generation = offMain { voices.generationBlocking() }
        voices.forgetEveryone()
        offMain {
            val prints = mapOf("d1/S1" to print(12, Match(luca.id, 0.8f, Match.State.AUTO)))
            voices.savePendingBlocking(draftId, prints, generation)
        }
        assertFalse("the draft choices were cleared", JSONObject(pendingFile().readText()).has("confirmations"))

        assertEquals(PendingOutcome.Discarded, voices.adoptPending(draftId))
        assertFalse(sealedFile(draftId).exists())
        assertFalse(pendingFile().exists())
        assertTrue(links(draftId).isEmpty())
        assertTrue(people().voices.isEmpty())
        assertEquals(PendingOutcome.NothingPending, voices.adoptPending(draftId))
    }

    @Test fun anAdoptWithTheSameGenerationMergesAndEnrolsTheDraftChoices() = runTest {
        writePeople(luca)
        // An earlier transcript's prints stay; the new variant's prints come from pending.
        writeSealed(draftId, mapOf("old/S1" to print(20, Match(luca.id, 0.7f, Match.State.CONFIRMED))))
        checkpoints.names.mutate(draftId) {
            it.confirm("S1", luca.id, "Luca", 0, 0.8f).rename("S3", "Bea").remember("S3", "", 0)
        }
        offMain {
            voices.savePendingBlocking(
                draftId,
                mapOf(
                    "new/S1" to print(21, Match(luca.id, 0.8f, Match.State.CONFIRMED)),
                    "new/S2" to print(22, Match("voice_gone", 0.6f, Match.State.SUGGESTED)),
                    "new/S3" to print(23),
                ),
                0,
            )
        }

        val outcome = voices.adoptPending(draftId) as PendingOutcome.Merged

        assertEquals(3, outcome.prints)
        assertEquals(1, outcome.droppedMatches)
        val prints = sealedPrints(draftId)
        assertEquals(setOf("old/S1", "new/S1", "new/S2", "new/S3"), prints.keys)
        assertNull(prints.getValue("new/S2").match)
        val bea = prints.getValue("new/S3").match!!
        assertEquals(Match.State.CONFIRMED, bea.state)
        assertTrue(bea.voiceId.startsWith("voice_"))
        assertEquals(setOf(luca.id, bea.voiceId), outcome.enrolled.toSet())
        val saved = people().voices.associateBy { it.name }
        assertEquals(setOf("Luca", "Bea"), saved.keys)
        assertEquals(2, saved.getValue("Luca").voice.count)
        assertEquals(bea.voiceId, saved.getValue("Bea").id)
        assertEquals(1, saved.getValue("Bea").voice.count)
        assertEquals(
            mapOf("old/S1" to luca.id, "new/S1" to luca.id, "new/S2" to null, "new/S3" to bea.voiceId),
            links(draftId),
        )
        assertFalse(pendingFile().exists())

        // Running it again does nothing.
        assertEquals(PendingOutcome.NothingPending, voices.adoptPending(draftId))
        assertEquals(2, people().voices.size)
    }

    @Test fun aRepeatedAdoptNeverMakesTheSamePersonTwice() = runTest {
        writePeople(luca)
        checkpoints.names.mutate(draftId) {
            it.confirm("S1", luca.id, "Luca", 0, 0.8f).rename("S2", "Bea").remember("S2", "", 0)
        }
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(21), "new/S2" to print(22)), 0) }
        val pending = pendingFile().readBytes()
        voices.adoptPending(draftId)
        val after = h.paths.people.readText()

        // A crash before the pending file was deleted: the next start adopts again.
        pendingFile().writeBytes(pending)
        voices = newRepository()
        voices.adoptPending(draftId)

        assertEquals(after, h.paths.people.readText())
        assertEquals(1, people().voices.count { it.name == "Bea" })
        assertEquals(2, people().voices.first { it.id == luca.id }.voice.count)
    }

    @Test fun aForgottenVoiceIsNeitherMatchedNorEnrolledAtAdopt() = runTest {
        writePeople(luca, anna)
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f) }
        offMain {
            voices.savePendingBlocking(
                draftId,
                mapOf(
                    "new/S1" to print(21, Match(luca.id, 0.8f, Match.State.CONFIRMED)),
                    "new/S2" to print(22, Match(anna.id, 0.75f, Match.State.AUTO)),
                ),
                0,
            )
        }
        // Forgotten while the job sealed: the pending file was scrubbed.
        voices.forget(luca.id)
        // A voice forgotten before the job wrote its prints: the job's match is stale.
        offMain {
            voices.savePendingBlocking(
                sealedId,
                mapOf("new/S1" to print(23, Match(luca.id, 0.8f, Match.State.AUTO))),
                0,
            )
        }

        val outcome = voices.adoptPending(draftId) as PendingOutcome.Merged
        assertTrue(outcome.enrolled.isEmpty())
        assertNull(sealedPrints(draftId).getValue("new/S1").match)
        assertEquals(anna.id, sealedPrints(draftId).getValue("new/S2").match?.voiceId)
        val stale = voices.adoptPending(sealedId) as PendingOutcome.Merged
        assertEquals(1, stale.droppedMatches)
        assertNull(sealedPrints(sealedId).getValue("new/S1").match)
        assertEquals(listOf(anna.id), people().voices.map { it.id })
    }

    @Test fun anUnreadablePeopleFileIsReadAgainAndAWriteErrorIsAnOutcome() = runTest {
        writePeople(luca)
        assertTrue(h.paths.people.setReadable(false))
        assertEquals(VoiceProblem.UNREADABLE, people().problem)
        assertEquals(VoiceEdit.ReadOnly, voices.rename(luca.id, "Luca B."))

        // The error passed: the next edit reads the file again.
        assertTrue(h.paths.people.setReadable(true))
        // AtomicFile cannot write in a directory that is read-only.
        val directory = checkNotNull(h.paths.people.parentFile)
        assertTrue(directory.setWritable(false))
        try {
            assertEquals(VoiceEdit.Failed(Failure.SAVE), voices.rename(luca.id, "Luca B."))
            assertEquals(VoiceEdit.Failed(Failure.SAVE), voices.forget(luca.id))
        } finally {
            directory.setWritable(true)
        }

        assertEquals(VoiceEdit.Done, voices.rename(luca.id, "Luca B."))
        assertEquals(listOf("Luca B."), people().voices.map { it.name })
    }

    @Test fun aNewerPeopleFileStaysReadOnly() = runTest {
        val newer = """{"version":2,"voices":[{"id":"voice_x","name":"X"}],"extra":true}"""
        h.paths.people.apply { parentFile!!.mkdirs() }.writeText(newer)

        val list = people()
        assertEquals(VoiceProblem.NEWER, list.problem)
        assertTrue(list.readOnly)
        assertEquals(VoiceEdit.ReadOnly, voices.rename("voice_x", "Y"))
        assertEquals(VoiceEdit.ReadOnly, voices.forget("voice_x"))
        assertEquals(VoiceEdit.ReadOnly, voices.forgetEveryone())
        checkpoints.names.mutate(draftId) { it.rename("S1", "Bea").remember("S1", "", 0) }
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(21)), 0) }
        val outcome = voices.adoptPending(draftId) as PendingOutcome.Merged
        assertTrue(outcome.enrolled.isEmpty())

        assertEquals(newer, h.paths.people.readText())
        assertFalse(h.paths.generation.exists())
        assertTrue(offMain { voices.peopleBlocking() }.isEmpty())
    }

    @Test fun aNewerNoteFileIsKeptAndNotWritten() = runTest {
        val newer = """{"version":3,"model":"m","speakers":{}}"""
        sealedFile(draftId).apply { parentFile!!.mkdirs() }.writeText(newer)

        val sync = voices.syncLinks()
        assertEquals(VoiceProblem.NEWER, sync.problems[draftId])
        assertFalse(voices.setMatch(draftId, "v1", "S1", null))
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(21)), 0) }
        assertEquals(PendingOutcome.Kept(VoiceProblem.NEWER), voices.adoptPending(draftId))

        assertEquals(newer, sealedFile(draftId).readText())
        assertTrue("the pending prints wait for a Zirmeto that can merge them", pendingFile().exists())
    }

    @Test fun unparseableFilesAreRenamedNotDeleted() = runTest {
        h.paths.people.apply { parentFile!!.mkdirs() }.writeText("{not json")
        sealedFile().apply { parentFile!!.mkdirs() }.writeText("[]")
        pendingFile().apply { parentFile!!.mkdirs() }.writeText("""{"version":2,"model":"m"}""")

        val list = people()
        assertEquals(VoiceProblem.DAMAGED, list.problem)
        assertTrue(list.readOnly)
        assertTrue(list.canForgetEveryone)
        assertFalse(h.paths.people.exists())
        assertEquals("{not json", File(h.paths.people.path + ".corrupt-${h.now}").readText())
        assertEquals(VoiceProblem.DAMAGED, voices.syncLinks().problems[sealedId])
        assertEquals("[]", File(sealedFile().path + ".corrupt-${h.now}").readText())
        assertEquals(PendingOutcome.NothingPending, voices.adoptPending(draftId))
        assertTrue(File(pendingFile().path + ".corrupt-${h.now}").isFile)

        // A damaged list is read-only: no edit and no enrolment writes a new people.json over it.
        checkpoints.names.mutate(draftId) { it.rename("S1", "Bea").remember("S1", "", 0) }
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(21)), 0) }
        assertTrue((voices.adoptPending(draftId) as PendingOutcome.Merged).enrolled.isEmpty())
        writeSealed(sealedId, mapOf("v1/S1" to print(10)))
        assertNull(voices.enrol(sealedId, "v1", "S1", null, "Bea"))
        assertFalse(h.paths.people.exists())

        // The problem stays after a restart, while the set-aside copy exists.
        assertEquals(VoiceProblem.DAMAGED, newRepository().people().first().problem)

        // "Forget everyone" deletes the copy and starts the list again.
        assertEquals(VoiceEdit.Done, voices.forgetEveryone())
        assertNull(people().problem)
        assertNull(newRepository().people().first().problem)
        assertEquals("1", h.paths.generation.readText())
    }

    @Test fun savedVoicesAreSortedAndMarkedStale() = runTest {
        val old = voice("voice_old", "Old model", seed = 3, seconds = 900.0).copy(model = "another-model")
        val short = voice("voice_short", "Short print", seed = 4, seconds = 600.0, dim = 192)
        writePeople(luca.copy(seconds = 500.0), anna.copy(seconds = 20.0), old, short)
        // Counts follow a readable variant, as they do in a real derived note cache.
        h.db.cache().replaceCache(cache(h.row(sealedId), listOf("v1" to listOf(Word("S1", 0, 400, "Welcome")))))
        writeSealed(sealedId, mapOf("v1/S1" to print(10, Match(anna.id, 0.8f, Match.State.AUTO))))
        voices.syncLinks()

        val list = people().voices
        assertEquals(listOf("Anna", "Old model", "Short print", "Luca"), list.map { it.name })
        assertEquals(listOf(1, 0, 0, 0), list.map { it.notes })
        assertEquals(listOf(false, true, true, false), list.map { it.stale })
        assertEquals(20.0, list.first().confirmedSeconds, 0.0)
    }

    @Test fun renameValidatesAndKeepsTheVoice() = runTest {
        writePeople(luca)
        assertEquals(VoiceEdit.Invalid, voices.rename(luca.id, "  "))
        assertEquals(VoiceEdit.Invalid, voices.rename(luca.id, "x".repeat(81)))
        assertEquals(VoiceEdit.NotFound, voices.rename("voice_nobody", "Ugo"))
        assertEquals(VoiceEdit.Done, voices.rename(luca.id, "  Luca B. "))
        val saved = VoiceCodec.decode(h.paths.people.readText()).single()
        assertEquals("Luca B.", saved.name)
        assertTrue(saved.mean.contentEquals(luca.mean))
    }

    @Test fun deleteForNoteRemovesBothFilesAndTheLinks() = runTest {
        writeSealed(draftId, mapOf("v1/S1" to print(10)))
        File(sealedFile(draftId).path + ".corrupt-3").writeText("{")
        offMain { voices.savePendingBlocking(draftId, mapOf("v2/S1" to print(11)), 0) }
        voices.syncLinks()
        assertEquals(1, links(draftId).size)

        assertTrue(voices.deleteForNote(draftId))

        assertTrue(File(h.paths.voices, "notes").list()!!.isEmpty())
        assertTrue(File(h.paths.voices, "pending").list()!!.isEmpty())
        assertTrue(links(draftId).isEmpty())
        assertTrue(voices.deleteForNote(draftId))
    }

    @Test fun syncLinksDropsTheFilesOfNotesWithoutARow() = runTest {
        val gone = noteId(9)
        writeSealed(gone, mapOf("v1/S1" to print(10)))
        writeSealed(sealedId, mapOf("v1/S1" to print(11), "v1/S2" to print(12)))
        pendingFile(gone).apply { parentFile!!.mkdirs() }.writeText("{}")

        val sync = voices.syncLinks()

        assertEquals(2, sync.links)
        assertEquals(listOf(gone), sync.deleted)
        assertFalse(sealedFile(gone).exists())
        assertFalse(pendingFile(gone).exists())
        assertEquals(2, links(sealedId).size)
    }

    @Test fun pendingChoicesAdvanceThePersistedCounterForEveryNewPerson() = runTest {
        val peopleFile = h.paths.people.apply { parentFile!!.mkdirs() }
        peopleFile.writeText(VoiceCodec.encode(listOf(luca.copy(colourIndex = 0)), 9))
        checkpoints.names.mutate(draftId) {
            it.rename("S1", "Bea").remember("S1", "", 0).rename("S2", "Chris").remember("S2", "", 0)
        }
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(21), "new/S2" to print(22)), 0) }
        assertEquals(2, (voices.adoptPending(draftId) as PendingOutcome.Merged).enrolled.size)
        val saved = people().voices.associate { it.name to it.voice.colourIndex }
        assertEquals(9, saved["Bea"])
        assertEquals(10, saved["Chris"])
        voices = newRepository()
        writeSealed(sealedId, mapOf("v1/S3" to print(23)))
        assertEquals(11, voices.enrol(sealedId, "v1", "S3", null, "Dee")!!.colourIndex)
    }

    @Test fun deletingTheHighestSavedSlotNeverReusesItAcrossReloads() = runTest {
        for (forget in listOf(true, false)) {
            voices.forgetEveryone()
            writeSealed(
                sealedId,
                mapOf("v1/S1" to print(10), "v1/S2" to print(11), "v1/S3" to print(12), "v1/S4" to print(13)),
            )
            assertEquals(0, voices.enrol(sealedId, "v1", "S1", null, "Anna")!!.colourIndex)
            val bruno = voices.enrol(sealedId, "v1", "S2", null, "Bruno")!!
            assertEquals(1, bruno.colourIndex)
            if (forget) {
                assertEquals(VoiceEdit.Done, voices.forget(bruno.id))
            } else {
                assertEquals(UnenrolOutcome.Forgotten, voices.unenrol(sealedId, "v1", "S2"))
            }
            voices = newRepository()
            val chris = voices.enrol(sealedId, "v1", "S3", null, "Chris")!!
            assertEquals(2, chris.colourIndex)
            voices.forget(chris.id)
            voices = newRepository()
            assertEquals(3, voices.enrol(sealedId, "v1", "S4", null, "Dee")!!.colourIndex)
            people().voices.forEach { voices.forget(it.id) }
            voices = newRepository()
            assertEquals(4, voices.enrol(sealedId, "v1", "S1", null, "Still monotonic")!!.colourIndex)
        }
        voices.forgetEveryone()
        voices = newRepository()
        writeSealed(sealedId, mapOf("v1/S1" to print(10)))
        assertEquals(0, voices.enrol(sealedId, "v1", "S1", null, "Reset")!!.colourIndex)
    }

    @Test fun aForgottenTargetNeverBecomesANewPersonOnSealedSave() = runTest {
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to print(10)))
        voices.syncLinks()
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))

        assertNull(voices.enrol(sealedId, "v1", "S1", luca.id, "Luca"))
        assertEquals(listOf(anna.id), people().voices.map { it.id })
        assertNull(sealedPrints().getValue("v1/S1").match)
        assertEquals(mapOf("v1/S1" to null), links(sealedId))

        val fresh = checkNotNull(voices.enrol(sealedId, "v1", "S1", null, "Luca"))
        assertTrue(fresh.id != luca.id)
        assertEquals(setOf(anna.id, fresh.id), people().voices.map { it.id }.toSet())
        assertEquals(fresh.id, sealedPrints().getValue("v1/S1").match?.voiceId)
    }

    @Test fun aLateDraftConfirmationOfAForgottenPersonIsIgnoredAtAdopt() = runTest {
        writePeople(luca)
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f) }
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(10)), 0) }
        val outcome = voices.adoptPending(draftId) as PendingOutcome.Merged
        assertTrue(outcome.enrolled.isEmpty())
        assertTrue(people().voices.isEmpty())
        assertNull(sealedPrints(draftId).getValue("new/S1").match)
    }

    @Test fun sealedNoteEditsKeepFileAndLinksTogether() = runTest {
        writePeople(luca)
        writeSealed(sealedId, mapOf("v1/S1" to print(10), "v1/S2" to print(11)))
        voices.syncLinks()

        val enrolled = voices.enrol(sealedId, "v1", "S1", luca.id, "Luca")
        assertNotNull(enrolled)
        assertEquals(2, enrolled!!.count)
        assertEquals(Match.State.CONFIRMED, voices.prints(sealedId, "v1").getValue("S1").match?.state)
        assertTrue(voices.copyPrints(sealedId, "v1", "m1", without = "S2"))
        assertEquals(Match.State.AUTO, voices.prints(sealedId, "m1").getValue("S1").match?.state)
        assertEquals(setOf("S1"), voices.prints(sealedId, "m1").keys)
        assertEquals(mapOf("v1/S1" to luca.id, "v1/S2" to null, "m1/S1" to luca.id), links(sealedId))

        assertEquals(UnenrolOutcome.Unenrolled, voices.unenrol(sealedId, "v1", "S1"))
        assertEquals(1, people().voices.single().voice.count)
        assertNull(voices.prints(sealedId, "v1").getValue("S1").match)

        val bea = voices.enrol(sealedId, "v1", "S2", null, "Bea")!!
        assertEquals(UnenrolOutcome.Forgotten, voices.unenrol(sealedId, "v1", "S2"))
        assertTrue(people().voices.none { it.id == bea.id })
        assertTrue(voices.setMatch(sealedId, "v1", "S2", Match(luca.id, 0.6f, Match.State.REJECTED)))
        val rejected = h.db.voiceLinks().links(sealedId).first { it.speakerId == "S2" && it.variantId == "v1" }
        assertEquals(Match.State.REJECTED, rejected.state)
    }

    @Test fun aWriteErrorDuringEnrolOrUnenrolCanBeRetried() = runTest {
        writePeople(luca)
        writeSealed(sealedId, mapOf("v1/S1" to print(10), "v1/S2" to print(11)))
        voices.syncLinks()
        val people = checkNotNull(h.paths.people.parentFile)
        val notes = File(h.paths.voices, "notes")
        fun count() = VoiceCodec.decode(h.paths.people.readText()).single { it.id == luca.id }.count

        // people.json is not written: the match is cleared again, so "Not this person" takes nothing back and a retry
        // enrols the print once.
        val before = VoiceCodec.decode(h.paths.people.readText()).single()
        assertTrue(people.setWritable(false))
        try {
            assertNull(voices.enrol(sealedId, "v1", "S1", luca.id, "Luca"))
        } finally {
            people.setWritable(true)
        }
        assertEquals(1, count())
        assertNull(voices.prints(sealedId, "v1").getValue("S1").match)
        assertEquals(mapOf("v1/S1" to null, "v1/S2" to null), links(sealedId))
        assertEquals(UnenrolOutcome.NothingToUndo, voices.unenrol(sealedId, "v1", "S1"))
        val after = VoiceCodec.decode(h.paths.people.readText()).single()
        assertEquals(before.count, after.count)
        assertArrayEquals(before.mean, after.mean, 0f)
        assertEquals(2, voices.enrol(sealedId, "v1", "S1", luca.id, "Luca")?.count)
        assertEquals(2, count())

        // people.json is written, the match is not: the enrolment is put back, so a retry takes it back once.
        assertTrue(notes.setWritable(false))
        try {
            assertEquals(UnenrolOutcome.Failed(Failure.SAVE), voices.unenrol(sealedId, "v1", "S1"))
        } finally {
            notes.setWritable(true)
        }
        assertEquals(2, count())
        assertEquals(Match.State.CONFIRMED, voices.prints(sealedId, "v1").getValue("S1").match?.state)
        assertEquals(UnenrolOutcome.Unenrolled, voices.unenrol(sealedId, "v1", "S1"))
        assertEquals(1, count())

        // A person with one print goes first; a retry finds no person and clears the match.
        val bea = checkNotNull(voices.enrol(sealedId, "v1", "S2", null, "Bea"))
        assertTrue(notes.setWritable(false))
        try {
            assertEquals(UnenrolOutcome.Failed(Failure.SAVE), voices.unenrol(sealedId, "v1", "S2"))
        } finally {
            notes.setWritable(true)
        }
        assertEquals(UnenrolOutcome.Forgotten, voices.unenrol(sealedId, "v1", "S2"))
        assertTrue(people().voices.none { it.id == bea.id })
        assertNull(voices.prints(sealedId, "v1").getValue("S2").match)
        assertEquals(mapOf("v1/S1" to null, "v1/S2" to null), links(sealedId))
    }

    @Test fun anAdoptKeepsThePendingFileWhilePeopleOrGenerationCannotBeRead() = runTest {
        writePeople(luca)
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f) }
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S1" to print(21)), 0) }
        val pending = pendingFile().readText()
        voices.syncLinks()

        // people.json cannot be read now: the Remember choice is not dropped.
        assertTrue(h.paths.people.setReadable(false))
        try {
            assertEquals(PendingOutcome.Kept(VoiceProblem.UNREADABLE), newRepository().adoptPending(draftId))
        } finally {
            h.paths.people.setReadable(true)
        }
        assertEquals(pending, pendingFile().readText())

        // The generation cannot be read now: it says nothing about "Forget everyone", so nothing is discarded.
        h.paths.generation.writeText("0")
        assertTrue(h.paths.generation.setReadable(false))
        try {
            assertEquals(PendingOutcome.Kept(VoiceProblem.UNREADABLE), newRepository().adoptPending(draftId))
        } finally {
            h.paths.generation.setReadable(true)
        }
        assertEquals(pending, pendingFile().readText())

        val merged = newRepository().adoptPending(draftId) as PendingOutcome.Merged
        assertEquals(listOf(luca.id), merged.enrolled)
        assertEquals(2, VoiceCodec.decode(h.paths.people.readText()).single().count)
        assertFalse(pendingFile().exists())
    }

    @Test fun discardPendingKeepsTheSealedPrints() = runTest {
        writeSealed(draftId, mapOf("v1/S1" to print(10)))
        offMain { voices.savePendingBlocking(draftId, mapOf("v2/S1" to print(11)), 0) }
        voices.syncLinks()

        assertTrue(voices.discardPending(draftId))

        assertFalse(pendingFile().exists())
        assertTrue(sealedFile(draftId).isFile)
        assertEquals(1, links(draftId).size)
        assertTrue(voices.discardPending(draftId))
    }

    @Test fun aNoteIdThatIsNotAUuidIsRefused() = runTest {
        val refused = runCatching { voices.adoptPending("../people") }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException)
    }

    @Test fun unenrolWithRollbackRestoresSoleEnrolmentVoiceColourAndMatchesInOtherNotes() = runTest {
        // Luca takes colourIndex 0; Bea is a sole-enrolment voice on sealedId with colourIndex 1.
        writePeople(luca)
        writeSealed(sealedId, mapOf("v1/S1" to print(10)))
        val bea = checkNotNull(voices.enrol(sealedId, "v1", "S1", null, "Bea"))
        assertEquals(1, bea.colourIndex)

        // Another sealed note (draftId) has an AUTO match to Bea, and a draft references Bea in live/automatic/remember.
        val autoInOther = Match(bea.id, 0.82f, Match.State.AUTO)
        writeSealed(draftId, mapOf("v1/S2" to print(11, match = autoInOther)))
        voices.syncLinks()
        checkpoints.names.mutate(draftId) {
            it.applyLive(mapOf("S2" to autoInOther), mapOf(bea.id to "Bea"))
                .remember("S2", bea.id, 0)
        }

        // Unenrol Bea's sole enrolment: Bea is forgotten and matches in the other note and draft are scrubbed.
        val (outcome, rollback) = voices.unenrolWithRollback(sealedId, "v1", "S1")
        assertEquals(UnenrolOutcome.Forgotten, outcome)
        assertNotNull(rollback)
        assertTrue(people().voices.none { it.id == bea.id })
        assertNull(voices.prints(sealedId, "v1").getValue("S1").match)
        assertNull(voices.prints(draftId, "v1").getValue("S2").match)
        assertNull(links(draftId)["v1/S2"])
        assertNull(checkpoints.names.current(draftId).live["S2"])

        // Restore via the dedicated operation: original id, colour, mean, links and matches across notes/drafts return.
        assertTrue(voices.restoreUnenrol(rollback!!))
        val restored = people().voices.single { it.id == bea.id }.voice
        assertEquals(bea.id, restored.id)
        assertEquals(bea.name, restored.name)
        assertEquals(bea.colourIndex, restored.colourIndex)
        assertEquals(bea.count, restored.count)
        assertArrayEquals(bea.mean, restored.mean, 0f)
        assertEquals(Match.State.CONFIRMED, voices.prints(sealedId, "v1").getValue("S1").match?.state)
        assertEquals(bea.id, voices.prints(sealedId, "v1").getValue("S1").match?.voiceId)
        assertEquals(autoInOther, voices.prints(draftId, "v1").getValue("S2").match)
        assertEquals(bea.id, links(draftId)["v1/S2"])
        val draftRestored = checkpoints.names.current(draftId)
        assertEquals(autoInOther, draftRestored.live["S2"])
        assertEquals("Bea", draftRestored.automatic["S2"])
        assertEquals(bea.id, draftRestored.remembered["S2"])
    }

    @Test fun reverseOrderUndoPreservesSharedVoiceCountAndExternalMatchesAcrossMultiSpeakerSave() = runTest {
        writeSealed(sealedId, mapOf("v1/S1" to print(10), "v1/S2" to print(11)))
        val alice = checkNotNull(voices.enrol(sealedId, "v1", "S1", null, "Alice"))
        val bob = checkNotNull(voices.enrol(sealedId, "v1", "S2", null, "Bob"))

        val bobInOther = Match(bob.id, 0.85f, Match.State.AUTO)
        writeSealed(draftId, mapOf("v1/S2" to print(12, match = bobInOther)))
        voices.syncLinks()
        checkpoints.names.mutate(draftId) {
            it.applyLive(mapOf("S2" to bobInOther), mapOf(bob.id to "Bob"))
                .remember("S2", bob.id, 0)
        }

        // One Save: A (Alice) -> Bob, B (Bob) -> new Carol.
        val (_, rollbackA) = voices.unenrolWithRollback(sealedId, "v1", "S1")
        assertNotNull(voices.enrol(sealedId, "v1", "S1", bob.id, "Bob"))
        val (_, rollbackB) = voices.unenrolWithRollback(sealedId, "v1", "S2")
        val carol = checkNotNull(voices.enrol(sealedId, "v1", "S2", null, "Carol"))
        assertEquals(1, people().voices.single { it.voice.id == bob.id }.voice.count)
        assertEquals(1, people().voices.single { it.voice.id == carol.id }.voice.count)

        // Strict reverse order Undo: unenrol B (Carol) -> restore B (Bob) -> unenrol A (Bob) -> restore A (Alice).
        assertEquals(UnenrolOutcome.Forgotten, voices.unenrol(sealedId, "v1", "S2"))
        assertTrue(voices.restoreUnenrol(checkNotNull(rollbackB)))
        assertEquals(UnenrolOutcome.Unenrolled, voices.unenrol(sealedId, "v1", "S1"))
        assertTrue(voices.restoreUnenrol(checkNotNull(rollbackA)))

        val saved = people().voices.associate { it.voice.id to it.voice }
        assertNull(saved[carol.id])
        assertEquals(1, saved[alice.id]?.count)
        assertEquals(1, saved[bob.id]?.count)
        assertEquals(bob.colourIndex, saved[bob.id]?.colourIndex)
        assertEquals(alice.id, voices.prints(sealedId, "v1").getValue("S1").match?.voiceId)
        assertEquals(Match.State.CONFIRMED, voices.prints(sealedId, "v1").getValue("S1").match?.state)
        assertEquals(bob.id, voices.prints(sealedId, "v1").getValue("S2").match?.voiceId)
        assertEquals(Match.State.CONFIRMED, voices.prints(sealedId, "v1").getValue("S2").match?.state)
        assertEquals(bobInOther, voices.prints(draftId, "v1").getValue("S2").match)
        assertEquals(bob.id, links(draftId)["v1/S2"])
        val draftAfter = checkpoints.names.current(draftId)
        assertEquals(bobInOther, draftAfter.live["S2"])
        assertEquals("Bob", draftAfter.automatic["S2"])
        assertEquals(bob.id, draftAfter.remembered["S2"])
    }
}

@RunWith(RobolectricTestRunner::class)
class VoiceBindingTest : VoiceRepositoryFixture() {
    private val source = print(1, Match(luca.id, 0.9f, Match.State.CONFIRMED))
    private val other = print(2, Match(anna.id, 0.8f, Match.State.CONFIRMED))

    private fun transfer(to: SpeakerPrint) = listOf(
        VoiceBinding("S1", source, null),
        VoiceBinding("S2", to, source.match),
    )

    @Test fun anEarlierSoleRemovalScrubbedTheRecipientBeforeTheMoveAndUndoRestoresIt() = runTest {
        val recipient = print(3, Match(anna.id, 0.8f, Match.State.AUTO))
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to recipient, "v1/S3" to other))
        val rollback = checkNotNull(voices.unenrolWithRollback(sealedId, "v1", "S3").second)
        assertNull(sealedPrints().getValue("v1/S2").match)
        val move = transfer(recipient)
        val applied = checkNotNull(voices.moveEnrolments(sealedId, "v1", move))
        assertNull(applied.single { it.speakerId == "S2" }.before.match)
        assertEquals(source.match, sealedPrints().getValue("v1/S2").match)
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", applied.map { it.reversed() })?.size)
        assertNull(sealedPrints().getValue("v1/S2").match)
        assertTrue(voices.restoreUnenrol(rollback))
        val prints = sealedPrints()
        assertEquals(source.match, prints.getValue("v1/S1").match)
        assertEquals(recipient.match, prints.getValue("v1/S2").match)
        assertEquals(other.match, prints.getValue("v1/S3").match)
    }

    @Test fun undoStillMovesTheLivePersonWhenTheOldSuggestionWasForgotten() = runTest {
        val recipient = print(3, Match(anna.id, 0.8f, Match.State.SUGGESTED))
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to recipient))
        val move = transfer(recipient)
        val applied = checkNotNull(voices.moveEnrolments(sealedId, "v1", move))
        assertEquals(VoiceEdit.Done, voices.forget(anna.id))
        val reversed = checkNotNull(voices.moveEnrolments(sealedId, "v1", applied.map { it.reversed() }))
        assertNull(reversed.single { it.speakerId == "S2" }.after)
        assertEquals(source.match, sealedPrints().getValue("v1/S1").match)
        assertNull(sealedPrints().getValue("v1/S2").match)
        assertEquals(listOf(luca.id), newRepository().people().first().voices.map { it.id })
    }

    @Test fun aSwapAfterOnePersonWasForgottenMovesOnlyTheSurvivor() = runTest {
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to other))
        val swap = listOf(VoiceBinding("S1", source, other.match), VoiceBinding("S2", other, source.match))
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        val applied = checkNotNull(voices.moveEnrolments(sealedId, "v1", swap))
        assertNull(applied.single { it.speakerId == "S1" }.before.match)
        assertNull(applied.single { it.speakerId == "S2" }.after)
        assertEquals(mapOf("v1/S1" to anna.id, "v1/S2" to null), links(sealedId))
        assertArrayEquals(source.embedding, people().voices.single().voice.mean, 0.00001f)
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", applied.map { it.reversed() })?.size)
        assertEquals(mapOf("v1/S1" to null, "v1/S2" to anna.id), links(sealedId))
        assertEquals(listOf(anna.id), newRepository().people().first().voices.map { it.id })
    }

    @Test fun aFullyScrubbedMoveSucceedsWithoutWritingOrBlockingANewPerson() = runTest {
        val recipient = print(3, Match(anna.id, 0.8f, Match.State.REJECTED))
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to recipient))
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        val before = sealedFile().readText()
        assertEquals(emptyList<VoiceBinding>(), voices.moveEnrolments(sealedId, "v1", transfer(recipient)))
        assertEquals(before, sealedFile().readText())
        val newPerson = checkNotNull(voices.enrol(sealedId, "v1", "S1", null, "Marco"))
        assertEquals(newPerson.id, sealedPrints().getValue("v1/S1").match?.voiceId)
        assertEquals(setOf(anna.id, newPerson.id), people().voices.map { it.id }.toSet())
    }

    @Test fun onlyChangedSlotsAreRecordedWhenOneTransferOutOfTwoWasScrubbed() = runTest {
        val recipient = print(3, Match(anna.id, 0.7f, Match.State.REJECTED))
        val target = print(4)
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to recipient, "v1/S3" to other, "v1/S4" to target))
        val moves = transfer(recipient) + listOf(
            VoiceBinding("S3", other, null),
            VoiceBinding("S4", target, other.match),
        )
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        val applied = checkNotNull(voices.moveEnrolments(sealedId, "v1", moves))
        assertEquals(listOf("S3", "S4"), applied.map { it.speakerId })
        assertEquals(recipient.match, sealedPrints().getValue("v1/S2").match)
        assertEquals(other.match, sealedPrints().getValue("v1/S4").match)
        val newer = checkNotNull(voices.enrol(sealedId, "v1", "S1", null, "Marco"))
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", applied.map { it.reversed() })?.size)
        assertEquals(newer.id, sealedPrints().getValue("v1/S1").match?.voiceId)
        assertEquals(other.match, sealedPrints().getValue("v1/S3").match)
    }

    @Test fun aScrubbedMoveStillRequiresBalancedDistinctBindingsAndUnchangedPrints() = runTest {
        val recipient = print(3)
        writePeople(luca, anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to recipient, "v1/S3" to recipient))
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        val move = transfer(recipient)
        val (from, to) = move
        val before = sealedFile().readText()
        val invalid = listOf(
            emptyList(),
            listOf(from),
            listOf(to),
            move + to,
            move + to.copy(speakerId = "S3"),
            move + from.copy(speakerId = "S3", before = recipient.copy(match = source.match)),
            listOf(from, to.copy(speakerId = "missing")),
            listOf(from, to.copy(after = other.match)),
            listOf(from, to.copy(before = recipient.copy(seconds = 5.0))),
            listOf(from.copy(before = print(5, source.match)), to),
        )
        for (request in invalid) assertNull(voices.moveEnrolments(sealedId, "v1", request))
        assertEquals(before, sealedFile().readText())
        val newer = checkNotNull(voices.enrol(sealedId, "v1", "S1", anna.id, anna.name))
        assertNull(voices.moveEnrolments(sealedId, "v1", move))
        assertEquals(newer.id, sealedPrints().getValue("v1/S1").match?.voiceId)
        assertEquals(2, people().voices.single().voice.count)
    }

    @Test fun anUnreleasedSourceOrAClearedLiveSuggestionCannotBeMistakenForForget() = runTest {
        val recipient = print(3, Match(anna.id, 0.8f, Match.State.SUGGESTED))
        writePeople(anna)
        writeSealed(sealedId, mapOf("v1/S1" to source, "v1/S2" to recipient))
        assertNull(voices.moveEnrolments(sealedId, "v1", transfer(recipient)))
        assertEquals(source.match, sealedPrints().getValue("v1/S1").match)

        writePeople(luca, anna)
        voices = newRepository()
        assertTrue(voices.setMatch(sealedId, "v1", "S2", null))
        assertNull(voices.moveEnrolments(sealedId, "v1", transfer(recipient)))
        assertNull(sealedPrints().getValue("v1/S2").match)
        assertEquals(source.match, sealedPrints().getValue("v1/S1").match)
    }

    @Test fun confirmingAnotherSpeakerDoesNotUndoAnExplicitRenameOfTheSamePerson() = runTest {
        writePeople(luca)
        writeSealed(sealedId, mapOf("v1/S2" to print(2)))
        assertEquals(VoiceEdit.Done, voices.rename(luca.id, "Luca Rossi"))
        // S2 picked Luca while S1 answered Yes to renaming the saved voice, in the same Save.
        val saved = checkNotNull(voices.enrol(sealedId, "v1", "S2", luca.id, "Luca"))
        assertEquals("Luca Rossi", saved.name)
        assertEquals(2, saved.count)
    }

    @Test fun aDraftConfirmationDoesNotRenameTheSamePersonBackAtAdopt() = runTest {
        writePeople(luca)
        checkpoints.names.mutate(draftId) { it.confirm("S2", luca.id, "Luca", 0, 0.8f) }
        assertEquals(VoiceEdit.Done, voices.rename(luca.id, "Luca Rossi"))
        offMain { voices.savePendingBlocking(draftId, mapOf("new/S2" to print(2)), 0) }
        val merged = voices.adoptPending(draftId) as PendingOutcome.Merged
        assertEquals(listOf(luca.id), merged.enrolled)
        assertEquals("Luca Rossi", people().voices.single().name)
    }

    @Test fun aSwapMovesTheActualPrintsWithoutForgettingEitherPersonAndCanBeUndone() = runTest {
        val first = print(1, Match(luca.id, 0.9f, Match.State.CONFIRMED))
        val second = print(2, Match(anna.id, 0.8f, Match.State.CONFIRMED))
        val other = Match(luca.id, 0.7f, Match.State.AUTO)
        writePeople(
            luca.copy(seconds = first.seconds, colourIndex = 4),
            anna.copy(seconds = second.seconds, colourIndex = 5),
        )
        writeSealed(sealedId, mapOf("v1/S1" to first, "v1/S2" to second, "v2/S1" to print(3, other)))
        checkpoints.names.mutate(draftId) { it.confirm("S1", luca.id, "Luca", 0, 0.8f) }
        val swap = listOf(VoiceBinding("S1", first, second.match), VoiceBinding("S2", second, first.match))
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", swap)?.size)
        assertEquals(mapOf("v1/S1" to anna.id, "v1/S2" to luca.id, "v2/S1" to luca.id), links(sealedId))
        val saved = people().voices.associate { it.id to it.voice }
        assertEquals(4, saved.getValue(luca.id).colourIndex)
        assertEquals(5, saved.getValue(anna.id).colourIndex)
        assertTrue(saved.values.all { it.count == 1 && it.seconds == 12.0 })
        assertArrayEquals(second.embedding, saved.getValue(luca.id).mean, 0.00001f)
        assertArrayEquals(first.embedding, saved.getValue(anna.id).mean, 0.00001f)
        assertEquals(other, sealedPrints().getValue("v2/S1").match)
        assertEquals(luca.id, checkpoints.names.current(draftId).remembered["S1"])
        assertNull("a stale source is no longer confirmed", voices.moveEnrolments(sealedId, "v1", swap))
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", swap.map { it.reversed() })?.size)
        assertEquals(first.match, sealedPrints().getValue("v1/S1").match)
        assertEquals(second.match, sealedPrints().getValue("v1/S2").match)
        assertArrayEquals(first.embedding, people().voices.single { it.id == luca.id }.voice.mean, 0.00001f)
    }

    @Test fun aTransferReplacesOnlyThisSpeakersContributionToAMultiPrintVoice() = runTest {
        writePeople(luca)
        val first = print(2)
        val second = print(3).copy(seconds = 7.0)
        writeSealed(sealedId, mapOf("v1/S1" to first, "v1/S2" to second))
        val original = checkNotNull(voices.enrol(sealedId, "v1", "S1", luca.id, luca.name))
        val enrolled = sealedPrints().getValue("v1/S1")
        val transfer = listOf(VoiceBinding("S1", enrolled, null), VoiceBinding("S2", second, enrolled.match))
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", transfer)?.size)
        val actual = people().voices.single().voice
        val expected = VoiceCodec.enrol(listOf(luca), luca.id, luca.name, model, second.embedding, second.seconds, 1)
        assertEquals(2, actual.count)
        assertEquals(luca.seconds + second.seconds, actual.seconds, 0.00001)
        assertArrayEquals(expected.second.mean, actual.mean, 0.00001f)
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", transfer.map { it.reversed() })?.size)
        val restored = people().voices.single().voice
        assertEquals(original.seconds, restored.seconds, 0.00001)
        assertArrayEquals(original.mean, restored.mean, 0.00001f)
    }

    @Test fun aTransferRequiresTheSamePersonAndPrintAndRollsBackARefusedWrite() = runTest {
        val first = print(1, Match(luca.id, 0.9f, Match.State.CONFIRMED))
        val second = print(2)
        writePeople(luca)
        writeSealed(sealedId, mapOf("v1/S1" to first, "v1/S2" to second))
        voices.syncLinks()
        val transfer = listOf(VoiceBinding("S1", first, null), VoiceBinding("S2", second, first.match))
        val stale = transfer.first().copy(before = print(3, first.match))
        assertNull(voices.moveEnrolments(sealedId, "v1", listOf(stale, transfer.last())))
        val directory = checkNotNull(h.paths.people.parentFile)
        assertTrue(directory.setWritable(false))
        try {
            assertNull(voices.moveEnrolments(sealedId, "v1", transfer))
        } finally {
            directory.setWritable(true)
        }
        assertEquals(mapOf("v1/S1" to luca.id, "v1/S2" to null), links(sealedId))
        assertEquals(first.match, sealedPrints().getValue("v1/S1").match)
        assertNull(sealedPrints().getValue("v1/S2").match)
        assertEquals(2, voices.moveEnrolments(sealedId, "v1", transfer)?.size)
        assertEquals(VoiceEdit.Done, voices.forget(luca.id))
        assertEquals(emptyList<VoiceBinding>(), voices.moveEnrolments(sealedId, "v1", transfer.map { it.reversed() }))
        assertTrue(people().voices.isEmpty())
        assertTrue(sealedPrints().values.all { it.match == null })
    }
}
