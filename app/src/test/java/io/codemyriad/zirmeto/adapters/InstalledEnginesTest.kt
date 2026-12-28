package io.codemyriad.zirmeto.adapters

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.engine.job.AudioSource
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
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

    @Test fun replayPrefixStartsAtBaseSampleAndForwardsReadingProgress() {
        val requestedStarts = mutableListOf<Long>()
        val source = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                requestedStarts += startSample
                onProgress(500L, 4_000L)
                onProgress(1_000L, 4_000L)
                onSamples(FloatArray(5_000) { (startSample + it).toFloat() }, 5_000)
                onProgress(1_500L, 4_000L)
                onSamples(FloatArray(5_000) { (startSample + 5_000 + it).toFloat() }, 5_000)
                error("replayPrefix must stop at endSample")
            }
        }
        val received = mutableListOf<Float>()
        val progress = mutableListOf<Pair<Long, Long?>>()
        replayPrefix(
            source = source,
            file = folder.newFile("capture.opus"),
            startSample = 16_000L,
            endSample = 24_000L,
            sink = { block, count -> for (i in 0 until count) received += block[i] },
            onProgress = { readMs, totalMs -> progress += readMs to totalMs },
        )
        assertEquals(listOf(16_000L), requestedStarts)
        assertEquals(8_000, received.size)
        assertEquals(16_000f, received.first(), 0f)
        assertEquals(23_999f, received.last(), 0f)
        assertEquals(listOf(500L to 4_000L, 1_000L to 4_000L, 1_500L to 4_000L), progress)
    }

    @Test fun replayPrefixRejectsTruncatedSource() {
        val source = object : AudioSource {
            override fun stream(
                file: File,
                startSample: Long,
                onSamples: (FloatArray, Int) -> Unit,
                onProgress: (Long, Long?) -> Unit,
            ): Long {
                onSamples(FloatArray(1_000), 1_000)
                return 1_000L
            }
        }
        assertThrows(RecognitionCheckpointMismatch::class.java) {
            replayPrefix(
                source = source,
                file = folder.newFile("short.opus"),
                startSample = 16_000L,
                endSample = 24_000L,
                sink = { _, _ -> },
            )
        }
    }
}
