package io.codemyriad.zirmeto.adapters

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.engine.job.AudioSource
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** The app's part of a job (architecture 5.7): the memory preflight and the placeholder label. */
@RunWith(RobolectricTestRunner::class)
class InstalledEnginesTest {
    @get:Rule val folder = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun coldBatchSkipsTheCacheAndAnExistingDirectoryCanReceiveLateEntries() {
        fun open(recording: Boolean) = cohereSegmentCache(folder.root, TranscriptStyle.CLEAN, recording)
        val directory = folder.root.resolve("cohere-segments")
        assertSame(CohereRawCache.Empty, open(false))
        assertFalse(directory.exists())
        val recording = open(true)
        assertTrue(directory.mkdir())
        val batch = open(false)
        val hash = "a".repeat(64)
        val words = listOf(Word("source", 0, 100, "Hello"))
        batch.put("model", hash, 16_000, words)
        assertNull(batch.get("model", hash, 16_000))
        recording.put("model", hash, 16_000, words)
        assertEquals(words, batch.get("model", hash, 16_000))
    }

    @Test fun aLongClipThatDoesNotFitTheHeapGivesTheLowMemoryHint() {
        val hour = 60 * 60 * 1000L
        // One hour of 16 kHz float PCM plus 30% is about 300 MB.
        assertTrue(InstalledEngines.lowMemory(context, hour, availableBytes = 100L shl 20))
        assertFalse(InstalledEngines.lowMemory(context, hour, availableBytes = 400L shl 20))
        assertFalse("an unknown duration adds no hint", InstalledEngines.lowMemory(context, null, availableBytes = 0))
        assertTrue(InstalledEngines.environment(context).lowMemory(Long.MAX_VALUE / 100_000))
    }

    @Test fun thePlaceholderLabelUsesTheAppStrings() {
        assertEquals("Speaker 2", InstalledEngines.environment(context).placeholderLabel(2))
    }

    @Test fun replayPrefixStartsFromBaseSampleAndForwardsReadingProgress() {
        val track = FloatArray(32_000) { it.toFloat() }
        var observedStart = -1L
        val source = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                observedStart = startSample
                onProgress(startSample * 1000L / 16_000L, 2_000L)
                var pos = startSample.toInt()
                while (pos < track.size) {
                    val chunk = minOf(3_000, track.size - pos)
                    onProgress((pos + chunk) * 1000L / 16_000L, 2_000L)
                    onSamples(track.copyOfRange(pos, pos + chunk), chunk)
                    pos += chunk
                }
                return 2_000L
            }
        }
        val received = ArrayList<Float>()
        val progress = ArrayList<Pair<Long, Long?>>()
        replayPrefix(
            source = source,
            file = File("note.opus"),
            startSample = 16_000L,
            endSample = 24_000L,
            sink = { block, count -> for (i in 0 until count) received += block[i] },
            onProgress = { readMs, totalMs -> progress += readMs to totalMs },
        )

        assertEquals(16_000L, observedStart)
        assertArrayEquals(track.copyOfRange(16_000, 24_000), received.toFloatArray(), 0f)
        assertTrue("Expected reading progress to be forwarded during replay", progress.isNotEmpty())
        assertEquals(1_000L to 2_000L, progress.first())
        assertEquals(1_562L to 2_000L, progress.last())

        assertThrows(RecognitionCheckpointMismatch::class.java) {
            replayPrefix(
                source = source,
                file = File("note.opus"),
                startSample = 16_000L,
                endSample = 40_000L,
                sink = { _, _ -> },
            )
        }
    }
}
