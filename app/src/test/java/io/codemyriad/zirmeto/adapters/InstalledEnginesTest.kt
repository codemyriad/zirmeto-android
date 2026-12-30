package io.codemyriad.zirmeto.adapters

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
}
