package io.codemyriad.zirmeto

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.adapters.InstalledEngines
import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.engine.cohere.SileroFrameVad
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.test.CiSmoke
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Instrumented native parity test for D-1352: exercises the packaged `libzirmeto_silero_vad.so` and
 * `libzirmeto_transcribe.so` JNI libraries against the pinned GNOME `cohere-final-v1` Italian fixture.
 *
 * [nativeLibrariesAndFixturesArePackaged] runs in `@CiSmoke` on every CI emulator (including x86_64) to verify
 * native library loading and fixture packaging. [nativeItalianFixtureMatchesPinnedGnomeOutput] runs end-to-end
 * native inference with the same verified assets on either ABI.
 * It runs `cohere-vad-final-v1`, the single profile since D-1394: the fixture was recorded with the retired
 * `cohere-final-v1` profile, which decoded both spans as one, so only the language and the words' text are compared,
 * not their timings (each span is decoded on its own).
 */
class CohereFinalParityDeviceTest {
    @CiSmoke
    @Test
    fun nativeLibrariesAndFixturesArePackaged() {
        assertTrue("libzirmeto_silero_vad.so must load on every supported ABI", SileroFrameVad.isAvailable())
        assertTrue("libzirmeto_transcribe.so must load on every supported ABI", TranscribeNative.available)
        val root = bundledRoot()
        assertTrue(ModelCatalog.COHERE_NANO.ready(root))
        assertTrue(ModelCatalog.VAD.ready(root))

        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val wavBytes = assets.open(WAV_ASSET).use { it.readBytes() }
        assertTrue("italian.wav fixture must be non-empty", wavBytes.size > WAV_HEADER_BYTES)
        val expected = JSONObject(assets.open(EXPECTED_ASSET).bufferedReader().use { it.readText() })
        val expectedTranscript = expected.getJSONObject("transcript")
        assertEquals("it", expectedTranscript.getString("language"))
        assertTrue(expectedTranscript.getJSONArray("items").length() > 0)
        assertTrue(expected.getJSONArray("segments").length() > 0)
    }

    @Test
    fun nativeItalianFixtureMatchesPinnedGnomeOutput() {
        val modelRoot = bundledRoot()

        val testContext = InstrumentationRegistry.getInstrumentation().context
        val pcm = readWavAsset(testContext, WAV_ASSET)
        val expected = JSONObject(testContext.assets.open(EXPECTED_ASSET).bufferedReader().use { it.readText() })
        val expectedTranscript = expected.getJSONObject("transcript")
        val expectedLang = expectedTranscript.getString("language")
        val expectedItems = expectedTranscript.getJSONArray("items")
        val durationMs = pcm.size * MILLIS_PER_SECOND / CohereFinal.RATE

        // Use the app's installed-model path. Without a scratch directory the segment cache is disabled.
        val checks = ModelCheck()
        val factory = InstalledEngines.cohere(
            modelRoot = modelRoot,
            check = { checks.require(it, modelRoot) },
            style = TranscriptStyle.VERBATIM,
        )
        val callbacks = Recognizer.Callbacks(
            onChunk = { _, _, words ->
                words.copy(words = words.words.map { it.copy(speaker = "source") })
            },
            onStage = { _, _, _ -> },
            onProgress = {},
        )
        val transcript = factory.open(null, callbacks).use { rec ->
            rec.accept(pcm, pcm.size)
            rec.finish(durationMs)
        }

        assertEquals(expectedLang, transcript.language)
        assertEquals(parseExpectedWords(expectedItems).map { it.first() }, transcript.words.map { it.text })
    }

    private fun bundledRoot() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val graph = (context.applicationContext as ZirmetoApplication).graph
        graph.ready.await()
        graph.paths.modelRoot
    }

    private fun parseExpectedWords(expectedItems: JSONArray): List<List<String>> = buildList {
        for (i in 0 until expectedItems.length()) {
            val word = expectedItems.getJSONObject(i)
            val row = listOf(
                word.getString("text"),
                word.getLong("startMs").toString(),
                word.getLong("endMs").toString(),
                word.optString("speaker", "source"),
            )
            add(row)
        }
    }

    private fun readWavAsset(context: Context, assetPath: String): FloatArray {
        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val pcmBytes = bytes.size - WAV_HEADER_BYTES
        val count = pcmBytes / Short.SIZE_BYTES
        val buf = ByteBuffer.wrap(bytes, WAV_HEADER_BYTES, pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(count) { buf.short.toFloat() / PCM16_SCALE }
    }

    private companion object {
        const val WAV_ASSET = "cohere-final-v1/italian.wav"
        const val EXPECTED_ASSET = "cohere-final-v1/italian-final.json"
        const val WAV_HEADER_BYTES = 44
        const val PCM16_SCALE = 32_768f
        const val MILLIS_PER_SECOND = 1_000L
    }
}
