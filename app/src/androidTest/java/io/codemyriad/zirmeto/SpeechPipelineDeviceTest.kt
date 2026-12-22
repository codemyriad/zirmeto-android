package io.codemyriad.zirmeto

import android.net.Uri
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.engine.cohere.TranscribeNative
import io.codemyriad.zirmeto.engine.cohere.WeightVerification
import io.codemyriad.zirmeto.engine.job.NativeBudget
import io.codemyriad.zirmeto.engine.speakers.SortformerStream
import io.codemyriad.zirmeto.test.Manual
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** Opt-in packaged runtime test. Uses only the public Italian fixture and verified local weights. */
class SpeechPipelineDeviceTest {
    @Manual
    @Test
    fun timedWordsAndStreamingSpeakers() {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        val root = File(context.cacheDir, "speech-bench")
        val model = File(ModelCatalog.COHERE_NANO.path(root, ModelCatalog.COHERE_NANO_FILE))
        val speakers = File(root, "model.int8.onnx")
        WeightVerification.verifyFileSha256(model, ModelCatalog.COHERE_NANO_REVISION, "Cohere")
        WeightVerification.verifyFileSha256(speakers, ModelCatalog.diarizationModel.sha256, "Sortformer")
        val file = File(root, "fixture.wav")
        test.context.assets.open("fleurs-it-short.wav").use { input -> file.outputStream().use { input.copyTo(it) } }
        val audio = audioDecoder(context).decode(Uri.fromFile(file))
        val threads = InstrumentationRegistry.getArguments().getString("threads", "4").toInt()
        require(threads in 1..8)
        NativeBudget.holding {
            TranscribeNative.open(model.path, threads).use { asr ->
                SortformerStream(speakers.path).use { stream ->
                    var expected: List<Triple<String, Long, Long>>? = null
                    repeat(6) { pass ->
                        val start = System.nanoTime()
                        check(asr.run(audio.samples, audio.samples.size, null, false) == 0)
                        val words = asr.words()
                        val split = System.nanoTime()
                        stream.process(audio, pass * audio.durationMs, overlapping = false)
                        val end = System.nanoTime()
                        val state = stream.checkpoint()
                        val snapshot = System.nanoTime()
                        val restored = CheckpointState.diarizer(CheckpointState.json(state))
                        val roundTrip = System.nanoTime()
                        check(words.texts.isNotEmpty() && state.turns.isNotEmpty())
                        val result = words.texts.indices.map {
                            Triple(words.texts[it], words.startsMs[it], words.endsMs[it])
                        }
                        if (expected == null) expected = result else assertEquals(expected, result)
                        check(restored.cache.contentEquals(state.cache) && restored.turns == state.turns)
                        val row = JSONObject().put("pass", pass).put("samples", audio.samples.size)
                            .put("threads", threads).put("words", result.size)
                            .put("asrUs", (split - start) / 1000).put("speakersUs", (end - split) / 1000)
                            .put("snapshotUs", (snapshot - end) / 1000)
                            .put("roundTripUs", (roundTrip - snapshot) / 1000)
                        test.sendStatus(0, Bundle().apply { putString("speech", row.toString()) })
                        if (pass == 5) {
                            val next = 6 * audio.durationMs
                            val continued = stream.process(audio, next, overlapping = false)
                            SortformerStream(speakers.path, restored).use { resumed ->
                                assertEquals(continued, resumed.process(audio, next, overlapping = false))
                                assertEquals(stream.turns, resumed.turns)
                            }
                        }
                    }
                }
            }
        }
    }
}
