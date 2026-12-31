package io.codemyriad.zirmeto.data.notes

import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.MeetingTime
import io.codemyriad.zirmeto.core.format.markedMoments
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.data.db.JobEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DocumentRecoveryQueriesTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var h: NotesHarness
    private val words = transcript("people can mark moments in a recording")
    private val start = "2026-11-23T14:36:00+01:00"

    @Before fun setUp() {
        h = NotesHarness(folder)
    }

    @After fun tearDown() = h.close()

    @Test fun preselectionKeepsTheSameRowsInEachPass() = runTest {
        val notes = h.db.notes()
        val clean = h.documentNote("clean", words)
        val all = clean.copy(id = "z", titleDirty = true, startedAt = start, momentsDirty = true)
        notes.insert(all)
        notes.insert(all.copy(id = "a", documentState = DocumentState.STALE_AUDIO, trashedAt = 123))
        notes.insert(all.copy(id = "b", audioKind = AudioKind.PLAIN, startedAt = null))
        notes.insert(clean.copy(id = "invalid", startedAt = "invalid"))
        notes.insert(clean.copy(id = "marked", momentsDirty = true))
        notes.insert(clean.copy(id = "renamed", titleDirty = true))
        notes.insert(clean.copy(id = "saved", startedAt = start, recordedAt = "startedAt=$start"))

        suspend fun checkPasses() {
            val rows = notes.all()
            assertEquals(rows.filter { it.titleDirty }, notes.withDirtyTitles())
            assertEquals(rows.filter { it.startedAt != null }, notes.withUserStarts())
            assertEquals(rows.filter { it.momentsDirty }, notes.withDirtyMoments())
            assertEquals(rows.map { it.id }.toSet(), notes.ids().toSet())
        }
        checkPasses()
        notes.update(all.copy(titleDirty = false, startedAt = null, momentsDirty = false))
        notes.update(clean.copy(startedAt = start, momentsDirty = true))
        checkPasses()
    }

    @Test fun eachPassRechecksTheCurrentEditsAndJob() = runTest {
        for (id in listOf("ready", "waiting")) {
            h.documentNote(id, words)
            h.notes.refreshIfStale(id)
            val job = JobEntity(id, 1, JobKind.TRANSCRIBE_AGAIN, JobState.PAUSED, enqueuedAt = 1, updatedAt = 1)
            h.db.jobs().insert(job)
            h.notes.rename(id, "New title")
            h.notes.setStartedAt(id, start)
            assertTrue(h.notes.markMoment(id, 1_000L))
        }
        h.awaitBackground()
        h.db.jobs().delete("ready")
        h.restart()
        assertEquals(listOf("ready"), h.documents.retitleDirty())
        // Job completion between the title and time passes must be observed.
        h.db.jobs().delete("waiting")
        assertEquals(listOf("ready", "waiting"), h.documents.writeDirtyStarts())
        assertEquals(listOf("ready", "waiting"), h.documents.writeDirtyMoments())
        for (id in listOf("ready", "waiting")) {
            val file = h.readFile(id)
            assertEquals(MeetingTime(MeetingTime.STARTED, start), file.meetingTime)
            assertEquals(listOf(1_000L), file.markedMoments.map { it.atMs })
            assertFalse(h.row(id).startNotInDocument())
            assertFalse(h.row(id).momentsDirty)
        }
        assertEquals("New title", h.readFile("ready").title)
        assertTrue(h.documents.writeDirtyStarts().isEmpty())
        assertTrue(h.documents.writeDirtyMoments().isEmpty())
    }
}
