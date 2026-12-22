package io.codemyriad.zirmeto.core.format

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.core.speakers.Diarization
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import org.json.JSONObject
import java.util.UUID

/** Derive labels without changing the ASR text, word clock, or an older variant's speaker roster. */
object SpeakerAttribution {
    data class Result(val transcript: Transcript, val processing: JSONObject)
    class Analysis(val turns: List<SpeakerTurn>, val elapsedMs: Long, val threads: Int?)

    fun derive(source: Transcript, turns: List<SpeakerTurn>, previousProcessing: JSONObject?, sourceId: String?,
               elapsedMs: Long, previousAttribution: JSONObject? = null): Result {
        requireUser(turns.isNotEmpty(), Failure.SPEAKERS)
        val words = Diarization.assign(source.words, turns, "diar_${UUID.randomUUID().toString().replace('-', '_')}_")
        requireUser(words.isNotEmpty() && words != source.words, Failure.SPEAKERS)
        return Result(source.copy(words = words), record(words, turns, previousProcessing, sourceId, elapsedMs, previousAttribution))
    }

    fun record(words: List<Word>, turns: List<SpeakerTurn>, previousProcessing: JSONObject?, sourceId: String?,
               elapsedMs: Long, previousAttribution: JSONObject? = null): JSONObject {
        return record(words, Analysis(turns, elapsedMs, threads = 2), previousProcessing, sourceId, previousAttribution)
    }

    fun record(
        words: List<Word>,
        analysis: Analysis,
        previousProcessing: JSONObject?,
        sourceId: String?,
        previousAttribution: JSONObject? = null,
    ): JSONObject {
        val processing = previousProcessing?.let { JSONObject(it.toString()) } ?: JSONObject().put("source", "existing transcript")
        previousAttribution?.let { processing.put("x-sourceAttribution", JSONObject(it.toString())) }
        processing.put("x-derivedFromTranscript", sourceId)
        val backend = "sherpa-onnx 1.13.7 with Sortformer diarization, CPU"
        val detection = JSONObject()
            .put("backend", analysis.threads?.let { "$backend, $it threads" } ?: backend)
            .put("model", "nvidia/Nemotron-3-Diarization INT8")
            .put("modelRevision", ModelCatalog.DIARIZATION_SOURCE_REVISION)
            .put("modelSha256", ModelCatalog.diarizationModel.sha256)
            .put("threshold", Diarization.THRESHOLD.toDouble())
            .put("minDurationOn", Diarization.MIN_DURATION_ON.toDouble())
            .put("minDurationOff", Diarization.MIN_DURATION_OFF.toDouble())
            .put("elapsedMs", analysis.elapsedMs)
            .put("turnCount", analysis.turns.size)
            .put("speakerCount", words.map { it.speaker }.distinct().size)
            .put("assignment", "largest union overlap; nearest turn in gaps; one speaker per word")
            .put("sourceSeparation", false)
        processing.put("x-speakerDiarization", detection)
        return processing
    }
}
