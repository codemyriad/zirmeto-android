package io.codemyriad.zirmeto

import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.adapters.InstalledEngines
import io.codemyriad.zirmeto.adapters.speakerThreads
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.core.speakers.Diarization
import io.codemyriad.zirmeto.engine.cohere.CohereFinalPipeline
import io.codemyriad.zirmeto.engine.cohere.SileroFrameVad
import io.codemyriad.zirmeto.engine.cohere.WeightVerification
import io.codemyriad.zirmeto.engine.job.CohereRecognizers
import io.codemyriad.zirmeto.engine.job.NativeBudget
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.SortformerDiarizers
import io.codemyriad.zirmeto.engine.speakers.SortformerStream
import io.codemyriad.zirmeto.engine.speakers.TrackSpeakers
import io.codemyriad.zirmeto.test.Manual
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MeetingInferenceDeviceTest {
    @Manual
    @Test
    fun speakerThreads() {
        val test = InstrumentationRegistry.getInstrumentation()
        val root = File(test.targetContext.cacheDir, "speech-bench")
        val model = File(root, "model.int8.onnx")
        WeightVerification.verifyFileSha256(model, ModelCatalog.diarizationModel.sha256, "Sortformer")
        val vad = ModelCatalog.VAD.path(root, "silero_vad.onnx")
        NativeBudget.holding {
            for ((id, order) in listOf("EN2001a" to listOf(2, 4), "ES2002a" to listOf(4, 2))) {
                val data = File(root, "$id.pcm").readBytes()
                val pcm = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val samples = FloatArray(pcm.remaining()) { pcm.get() / 32768f }
                val spans = SileroFrameVad(vad).use { CohereFinalPipeline.detectSpans(samples, it) }
                val results = order.map { threads ->
                    SortformerStream(model.path, threads = threads).use { stream ->
                        val cpu = android.os.Process.getElapsedCpuTime()
                        val turns = spans.map { span ->
                            val audio = samples.copyOfRange(span.startSample.toInt(), span.endSample.toInt())
                            val startMs = span.startSample / 16
                            stream.process(PcmAudio(audio, 16000), startMs, overlapping = false)
                        }
                        val row = JSONObject().put("id", id).put("threads", threads).put("windows", spans.size)
                            .put("wallMs", stream.elapsedMs).put("cpuMs", android.os.Process.getElapsedCpuTime() - cpu)
                        test.sendStatus(0, Bundle().apply { putString("speakerTiming", row.toString()) })
                        val absolute = turns.flatMapIndexed { index, window ->
                            val startMs = spans[index].startSample / 16
                            window.map { it.copy(startMs = startMs + it.startMs, endMs = startMs + it.endMs) }
                        }
                        check(stream.turns == absolute)
                        turns
                    }
                }
                check(results.first().any { it.isNotEmpty() } && results.first() == results.last())
            }
        }
    }

    @Manual
    @Test
    fun meetings() {
        val test = InstrumentationRegistry.getInstrumentation()
        val root = File(test.targetContext.cacheDir, "speech-bench")
        val speakers = File(root, "model.int8.onnx")
        WeightVerification.verifyFileSha256(speakers, ModelCatalog.diarizationModel.sha256, "Sortformer")
        val factory = meetingRecognizers(root, test.targetContext)
        for (id in listOf("EN2001a", "ES2002a")) {
            val file = File(root, "$id.pcm")
            check(file.length() == 300L * 16000 * 2)
            val pcm = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val block = FloatArray(4096)
            val start = SystemClock.elapsedRealtime()
            NativeBudget.holding {
                val threads = speakerThreads(test.targetContext)
                SortformerDiarizers({ threads }) { speakers.path }.open(null).use { stream ->
                    var follower: TrackSpeakers? = null
                    var windows = 0
                    var snapshotNs = 0L
                    val comparison = windowComparison()
                    val callbacks = Recognizer.Callbacks(
                        onChunk = { chunk, offset, transcript ->
                            comparison?.record(chunk.samples.size)
                            val found = follower?.window(chunk, offset)
                                ?: stream.process(chunk, offset, overlapping = false)
                            val assigned = Diarization.assign(transcript.words, found, stableIds = true)
                            val before = System.nanoTime()
                            val state = stream.checkpoint()
                            CheckpointState.json(state)
                            snapshotNs += System.nanoTime() - before
                            windows++
                            transcript.copy(words = assigned)
                        },
                        onStage = { _, _, _ -> },
                        onProgress = {},
                        onTrack = { track -> if (!speakerWindows()) follower = TrackSpeakers(track, stream) },
                    )
                    factory.open(null, callbacks).use { rec ->
                        comparison?.recognizer = rec
                        feedMeeting(rec, pcm, block)
                        val output = rec.finish(300_000L)
                        val elapsed = SystemClock.elapsedRealtime() - start
                        check(output.words.isNotEmpty() && stream.turns.isNotEmpty())
                        val result = JSONObject().put("id", id).put("elapsedMs", elapsed)
                            .put("threads", threads)
                            .put("asrMs", rec.inferenceMs).put("diarizationMs", stream.elapsedMs)
                            .put("snapshotMs", snapshotNs / 1_000_000).put("windows", windows)
                            .put("words", output.words.size)
                            .put("speakers", stream.turns.map { it.speaker }.distinct().size)
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            val power = test.targetContext.getSystemService(PowerManager::class.java)
                            result.put("thermal", power.currentThermalStatus)
                        }
                        comparison?.save(root, id, output.json())
                        test.sendStatus(0, Bundle().apply { putString("meeting", result.toString()) })
                    }
                }
            }
        }
    }

    private fun feedMeeting(rec: Recognizer, pcm: java.nio.ShortBuffer, block: FloatArray) {
        while (pcm.hasRemaining()) {
            val count = minOf(pcm.remaining(), block.size)
            for (i in 0 until count) block[i] = pcm.get() / 32768f
            rec.accept(block, count)
        }
    }

    private fun meetingRecognizers(root: File, context: android.content.Context): CohereRecognizers {
        check(ModelCatalog.VAD.ready(root))
        val checks = ModelCheck()
        return InstalledEngines.cohere(modelRoot = root, check = { checks.require(it, root) }, context = context)
    }

    /** `-e speakerWindows true` times the former one model call per speech window. */
    private fun speakerWindows() = InstrumentationRegistry.getArguments().getString("speakerWindows") == "true"

    private fun windowComparison(): WindowComparison? =
        if (InstrumentationRegistry.getArguments().getString("compareWindows") == "true") WindowComparison() else null

    private class WindowComparison {
        lateinit var recognizer: Recognizer
        private val timings = JSONArray()
        private var previousMs = 0L

        fun record(samples: Int) {
            val currentMs = recognizer.inferenceMs
            timings.put(JSONArray().put(samples).put(currentMs - previousMs))
            previousMs = currentMs
        }

        fun save(root: File, id: String, words: String) {
            File(root, "$id.windows.json").writeText(timings.toString())
            File(root, "$id.words.json").writeText(words)
        }
    }
}
