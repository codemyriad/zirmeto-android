package io.codemyriad.zirmeto.engine.asr

import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.format.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Test

class IncrementalRecognizerTest {
    /** The speaker model may load and run from the first [IncrementalRecognizer] audio on, so Parakeet is loaded first. */
    @Test fun theAudioOfEachWindowIsReportedOnceBetweenLoadingAndDecoding() {
        val calls = mutableListOf<String>()
        val decoder = object : NativeWordDecoder {
            override fun decode(audio: PcmAudio, start: Int, length: Int, headPad: Int, tailPad: Int): List<TimedWord> {
                if (calls.last() != "decode") calls += "decode"
                return emptyList()
            }

            override fun close() {
                calls += "close"
            }
        }
        val recognizer = IncrementalRecognizer(
            openDecoder = { decoder.also { calls += "open" } },
            detectorModel = null,
            onChunk = { _, startMs, transcript -> transcript.also { calls += "words $startMs" } },
            onProgress = {},
            onAudio = { audio, startMs -> calls += "audio $startMs+${audio.durationMs}" },
        )
        recognizer.use {
            val block = FloatArray(Limits.ASR_RATE) { i -> if (i % 2 == 0) LEVEL else -LEVEL }
            repeat(SECONDS) { _ -> it.accept(block, block.size) }
            it.finish(SECONDS * 1000L)
        }
        assertEquals(
            listOf(
                "open", "audio 0+27000", "decode", "words 0",
                "audio 25000+15000", "decode", "words 25000",
                "close",
            ),
            calls,
        )
    }

    private companion object {
        const val SECONDS = 40
        const val LEVEL = 0.1f
    }
}
