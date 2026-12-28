package io.codemyriad.zirmeto.recorder

import io.codemyriad.zirmeto.core.asr.IncrementalState
import io.codemyriad.zirmeto.core.checkpoint.CheckpointOrigin
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.RecognitionState
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.engine.job.JobEnvironment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RecorderLivePrecomputeStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val env = JobEnvironment(placeholderLabel = { error("No labels during installation") })

    @Test fun failedWordLogAndCheckpointRenamesPreserveTheTargetAndCleanUp() {
        val samples = 26 * 16_000
        val part = temp.newFile("live.wav.part").apply { writeBytes(buildPcmWav(16_000, 1, samples)) }
        val words = listOf(Word("live_1", 0L, 500L, "settled"))
        val chunks = IncrementalState(samples.toLong(), samples.toLong(), floatArrayOf(), words)
        val snapshot = CheckpointState(
            source = part.name,
            signature = CheckpointState.signature(part),
            model = SpeechModel.PARAKEET.identity,
            speakers = ModelCatalog.diarizationModel.sha256,
            recognition = RecognitionState(0, chunks),
            encoder = null,
            diarizer = null,
            speakerPrefix = "live_",
            speakerFailure = true,
            clipSamples = 0,
            voiceClips = null,
            positionSamples = samples.toLong(),
            doneMs = 26_000L,
            durationMs = 0L,
            elapsedMs = 0L,
            origin = CheckpointOrigin.PRECOMPUTE,
        )
        for (file in listOf("words.log", "checkpoint.json")) {
            val stage = temp.newFolder()
            val blocked = File(stage, file).apply { assertTrue(mkdir()) }
            assertThrows(IOException::class.java) {
                RecorderLivePrecomputeStore.saveStaged(part, stage, StagedWordLog(stage), snapshot, 16_000, 1, 44L)
            }
            assertTrue(blocked.isDirectory)
            assertNoTemps(stage)
        }
    }

    @Test fun moveAndCopyReplaceOnlyAfterSyncAndKeepExactlyTheCommittedBytes() {
        val bytes = ByteArray(100_000) { it.toByte() }
        val destination = temp.newFile("audio.opus.part")
        for (src in listOf(temp.newFile("move"), copyOnlyFile())) {
            src.writeBytes(bytes)
            destination.writeText("previous")
            val synced = mutableListOf<File>()
            val observing = JobEnvironment(
                placeholderLabel = env.placeholderLabel,
                syncFile = { file, sync ->
                    sync()
                    synced += file
                    assertEquals("previous", destination.readText())
                },
            )
            RecorderLivePrecomputeStore.installArtifact(src, destination, observing, 70_001L)
            assertEquals(listOf(destination), synced)
            assertArrayEquals(bytes.copyOf(70_001), destination.readBytes())
            assertNoTemps()
        }
    }

    @Test fun shortMoveAndCopyCannotPadOrReplaceAnExistingFile() {
        val destination = temp.newFile("clips.pcm").apply { writeText("previous") }
        for (src in listOf(temp.newFile("move"), copyOnlyFile())) {
            src.writeBytes(ByteArray(40_000))
            assertThrows(IOException::class.java) {
                RecorderLivePrecomputeStore.installArtifact(src, destination, env, 40_001L)
            }
            assertEquals("previous", destination.readText())
            assertNoTemps()
        }
    }

    @Test fun wholeCacheReplacesAnExistingFileAndFailedRenameKeepsTheDestination() {
        val src = copyOnlyFile().apply { writeText("new cache") }
        val destination = temp.newFile("whistle-segments.json").apply { writeText("old cache") }
        RecorderLivePrecomputeStore.installArtifact(src, destination, env)
        assertEquals("new cache", destination.readText())

        // An empty directory is deletable. A delete-and-retry fallback would silently remove it.
        val blocked = temp.newFolder("blocked")
        assertThrows(IOException::class.java) { RecorderLivePrecomputeStore.installArtifact(src, blocked, env) }
        assertTrue(blocked.isDirectory)
        assertNoTemps()
    }

    /** Exercise the cross-filesystem path without requiring a second mount. */
    private fun copyOnlyFile(): File = object : File(temp.root, "copy") {
        override fun renameTo(dest: File): Boolean = false
    }

    private fun assertNoTemps(directory: File = temp.root) {
        assertTrue(directory.listFiles()!!.none { it.name.endsWith(".tmp") })
    }
}
