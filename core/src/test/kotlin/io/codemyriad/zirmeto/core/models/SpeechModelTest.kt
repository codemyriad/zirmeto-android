package io.codemyriad.zirmeto.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechModelTest {
    @Test fun newJobsKeepTheirFallbacksWhenCohereIsUnavailable() {
        assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(null, true))
        // Without Whistle (retired), a fresh install recommends Cohere Transcribe 2 Nano.
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.chosen(null, false))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(null, false, parakeetReady = true))
        assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(SpeechModel.PARAKEET, true))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(SpeechModel.PARAKEET, true, parakeetReady = true))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(null, true, parakeetReady = true))
        assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(SpeechModel.INCLUDED, true, parakeetReady = true))
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.chosen(SpeechModel.INCLUDED, false))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(SpeechModel.INCLUDED, false, parakeetReady = true))
    }

    @Test fun verifiedCohereNanoIsTheDefaultForNewJobs() {
        for (included in listOf(false, true)) {
            for (parakeetReady in listOf(false, true)) {
                val chosen = SpeechModel.chosen(null, included, parakeetReady, cohereReady = true)
                assertEquals(SpeechModel.COHERE_NANO, chosen)
            }
        }
    }

    @Test fun explicitChoicesTakePrecedenceOverAutomaticCohereSelection() {
        for (model in SpeechModel.entries) {
            assertEquals(model, SpeechModel.chosen(model, true, parakeetReady = true, cohereReady = true))
        }
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.chosen(SpeechModel.COHERE_NANO, true, cohereReady = true))
        assertEquals(
            SpeechModel.COHERE_NANO,
            SpeechModel.chosen(SpeechModel.COHERE_NANO, false, parakeetReady = true, cohereReady = true),
        )
        assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(SpeechModel.INCLUDED, true, cohereReady = true))
        assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(SpeechModel.PARAKEET, true, cohereReady = true))
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.chosen(SpeechModel.INCLUDED, false, cohereReady = true))
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.chosen(SpeechModel.PARAKEET, false, cohereReady = true))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(SpeechModel.PARAKEET, false, true, true))
        // Removed or damaged: where Whistle is supported, fall back to Whistle or installed Parakeet;
        // without Whistle, keep Cohere as the default download target.
        assertEquals(SpeechModel.INCLUDED, SpeechModel.chosen(SpeechModel.COHERE_NANO, true))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(SpeechModel.COHERE_NANO, true, parakeetReady = true))
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.chosen(SpeechModel.COHERE_NANO, false))
        assertEquals(SpeechModel.PARAKEET, SpeechModel.chosen(SpeechModel.PARAKEET, false))
    }

    @Test fun cohereNanoHasItsOwnSettingAndJobIdentity() {
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.setting("cohere-nano"))
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.identity(SpeechModel.COHERE_NANO.identity))
        assertTrue(ModelCatalog.COHERE_NANO_REVISION in SpeechModel.COHERE_NANO.identity)
        assertTrue(ModelCatalog.TRANSCRIBE_CPP_REVISION in SpeechModel.COHERE_NANO.identity)
        assertEquals(listOf(SpeechModel.PARAKEET), SpeechModel.entries.filter { it.needsParakeet })
        assertEquals(SpeechModel.entries.size, SpeechModel.entries.map { it.identity }.toSet().size)
    }

    @Test fun unknownJobPinsDoNotFallBackToAnotherEngine() {
        assertThrows(IllegalArgumentException::class.java) { SpeechModel.identity("unknown-model") }
        assertEquals(SpeechModel.INCLUDED, SpeechModel.identity(SpeechModel.INCLUDED.identity))
    }

    @Test fun aJobQueuedUnderTheSileroV621PipelineRunsOnIncludedWithThisBuildsIdentity() {
        val v63 = "vad=f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31;"
        assertTrue(v63 in SpeechModel.INCLUDED.identity)
        val retired = SpeechModel.RETIRED_INCLUDED.single()
        assertTrue("vad=1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3;" in retired)
        assertEquals(SpeechModel.INCLUDED, SpeechModel.identity(retired))
        assertEquals(SpeechModel.INCLUDED.identity, SpeechModel.current(retired))
        assertEquals(SpeechModel.PARAKEET.identity, SpeechModel.current(SpeechModel.PARAKEET.identity))
        assertEquals("unknown-model", SpeechModel.current("unknown-model"))
        assertNull(SpeechModel.identityOrNull("unknown-model"))
    }

    @Test fun aCohereJobQueuedUnderTheUnpatchedRuntimeRunsOnCohereWithThisBuildsIdentity() {
        // D-1483: the patched word grouping changes raw results, so neither saved progress nor cached raw runs of the
        // unpatched runtime may match the current identity, while the queued job itself keeps its engine.
        val retired = SpeechModel.RETIRED_COHERE_NANO.single()
        assertTrue("align=mixed-script-1" in SpeechModel.COHERE_NANO.identity)
        assertTrue(retired != SpeechModel.COHERE_NANO.identity && "align=" !in retired)
        assertEquals(SpeechModel.COHERE_NANO, SpeechModel.identity(retired))
        assertEquals(SpeechModel.COHERE_NANO.identity, SpeechModel.current(retired))
        assertEquals(SpeechModel.COHERE_NANO.identity, SpeechModel.current(SpeechModel.COHERE_NANO.identity))
    }
}
