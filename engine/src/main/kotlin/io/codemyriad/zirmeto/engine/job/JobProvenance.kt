package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.format.SpeakerAttribution
import io.codemyriad.zirmeto.core.format.SpeakerMerges
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.Voiceprints
import org.json.JSONObject

/** How much of a recording `TrackSpeakers` followed. A job resumed from live audio has speech windows first. */
enum class FollowedTrack {
    NONE,
    AFTER_SPEECH_WINDOWS,
    WHOLE,
    ;

    companion object {
        fun of(diarizer: StreamingDiarizer): FollowedTrack = when {
            diarizer.trackSamples == null -> NONE
            diarizer.speechWindows -> AFTER_SPEECH_WINDOWS
            else -> WHOLE
        }
    }
}

/**
 * The `provenance.speechToText.<variant>` record of a transcription, with the keys and values that 0.1.x
 * `MainActivity.transcribe()` wrote after commit ed73e73 (no fixed "it" language). The key order is not part of the
 * contract and the golden test does not check it. Machine-readable, independent of the UI language. The keys `x-inferenceMs`,
 * `x-segmentation`, `x-resumedFromMs`, `x-speakerDiarization`, `x-incrementalDiarization`, `x-speakerMerges` and
 * `x-speakerIdentification` are a contract with the desktop pipeline and the Room cache: never rename them.
 */
object JobProvenance {
    /** The voiceprint model's SHA-256, the `model` of every print and saved voice. */
    val PRINT_MODEL: String = ModelCatalog.voiceprintModel.sha256

    /** The recognition record: the engine, then `x-inferenceMs`, `x-segmentation` and `x-resumedFromMs`. */
    @Suppress("LongParameterList")
    fun recognition(
        language: String,
        inferenceMs: Long,
        segmentation: String,
        resumedFromMs: Long,
        speechModel: SpeechModel = SpeechModel.PARAKEET,
        recognitionProfile: CohereFinalProfile? = null,
    ): JSONObject =
        processing(speechModel).put("language", language)
            .put("x-inferenceMs", inferenceMs).put("x-segmentation", segmentation)
            .put("x-resumedFromMs", resumedFromMs)
            .apply { if (recognitionProfile != null) put("x-recognitionProfile", recognitionProfile.id) }

    /** [recognition] plus `x-speakerDiarization` (SpeakerAttribution.record) and `x-incrementalDiarization`. */
    fun diarization(
        words: List<Word>,
        analysis: SpeakerAttribution.Analysis,
        recognition: JSONObject,
        speechModel: SpeechModel = SpeechModel.PARAKEET,
        followedTrack: FollowedTrack = FollowedTrack.NONE,
    ): JSONObject =
        SpeakerAttribution.record(words, analysis, recognition, null)
            .put(
                "x-incrementalDiarization",
                when {
                    followedTrack == FollowedTrack.WHOLE -> TRACK_DIARIZATION
                    followedTrack == FollowedTrack.AFTER_SPEECH_WINDOWS -> WINDOWS_THEN_TRACK_DIARIZATION
                    speechModel.overlappingWindows -> INCREMENTAL_DIARIZATION
                    else -> SPEECH_GATE_DIARIZATION
                },
            )

    /**
     * `x-speakerIdentification`: counts only, so which person a voice resembles never enters the document. [prints]
     * are the speakers with a print and the print length, [matches] their raw matches (note-local voices included)
     * and [names] the voice names the job matched against.
     */
    fun identification(prints: Map<String, Int>, matches: Map<String, Match>, names: Map<String, String>): JSONObject {
        val thresholds = Voiceprints.THRESHOLDS.getValue(PRINT_MODEL)
        return JSONObject()
            .put("model", PRINT_MODEL_NAME).put("sha256", PRINT_MODEL)
            .put("dim", prints.values.firstOrNull() ?: ModelCatalog.VOICEPRINT_DIM)
            .put("metric", "cosine").put("autoThreshold", thresholds.auto.toDouble())
            .put("suggestThreshold", thresholds.suggest.toDouble()).put("margin", thresholds.margin.toDouble())
            .put("speakersWithPrints", prints.size)
            .put("autoApplied", prints.keys.count { automatic(matches[it], names) })
            .put("suggested", prints.keys.count { matches[it]?.state == Match.State.SUGGESTED })
    }

    /** The record sealed into the document: [processing] with `x-speakerMerges` when the user merged speakers. */
    fun sealed(processing: JSONObject, merges: Map<String, String>): JSONObject =
        if (merges.isEmpty()) processing else SpeakerMerges.processing(processing, merges)

    private fun automatic(match: Match?, names: Map<String, String>) =
        match?.state == Match.State.AUTO && match.voiceId in names

    private fun processing(speechModel: SpeechModel): JSONObject = if (speechModel == SpeechModel.INCLUDED) {
        JSONObject().put("backend", "needle").put("engine", "Whistle")
            .put("model", "whistle").put("device", "Android CPU").put("source", "recording")
            .put(
                "version",
                "needle 3.3.0; engine revision 93e88ede867e4311c39151285e74df513e4b835b; " +
                    "model revision ca5287601bef25af26dcf2e1b2bdc0843a7c19e5",
            )
    } else if (speechModel == SpeechModel.COHERE_NANO) {
        cohereNano()
    } else {
        parakeet()
    }

    private fun cohereNano(): JSONObject = JSONObject()
        .put("backend", "transcribe.cpp").put("engine", "Cohere Transcribe 2")
        .put("model", "${ModelCatalog.COHERE_NANO_MODEL_ID} ${ModelCatalog.COHERE_NANO_PRECISION}")
        .put("device", "Android CPU")
        .put("source", "recording")
        .put(
            "version",
            "transcribe.cpp ${ModelCatalog.TRANSCRIBE_CPP_VERSION} (${ModelCatalog.TRANSCRIBE_CPP_REVISION}); " +
                "model revision ${ModelCatalog.COHERE_NANO_REVISION}",
        )

    private fun parakeet(): JSONObject = JSONObject()
        .put("backend", "sherpa-onnx").put("engine", "Parakeet TDT")
        .put("model", "${ModelCatalog.PARAKEET_MODEL_ID} ${ModelCatalog.PARAKEET_PRECISION}")
        .put("device", "Android CPU")
        .put("source", "recording")
        .put("version", "sherpa-onnx 1.13.7; model revision ${ModelCatalog.PARAKEET_REVISION}")

    private const val TRACK_DIARIZATION =
        "24 s track steps with 3.2 s look-ahead, persistent Sortformer speaker cache"

    private const val WINDOWS_THEN_TRACK_DIARIZATION =
        "desktop Silero SpeechGate segments, then 24 s track steps with 3.2 s look-ahead, " +
            "persistent Sortformer speaker cache"

    private const val SPEECH_GATE_DIARIZATION = "desktop Silero SpeechGate segments, persistent Sortformer speaker cache"
    private const val PRINT_MODEL_NAME = "3dspeaker_speech_campplus_sv_en_voxceleb_16k"
    private const val INCREMENTAL_DIARIZATION = "28 s windows with 2 s overlap, persistent Sortformer speaker cache"
}
