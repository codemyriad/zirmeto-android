package io.codemyriad.zirmeto.core.checkpoint

import io.codemyriad.zirmeto.core.asr.IncrementalState
import io.codemyriad.zirmeto.core.asr.IncrementalTranscript
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.speakers.PrintWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerBudget
import io.codemyriad.zirmeto.core.speakers.SpeakerTurn
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** `recognition`: decode time so far and the incremental transcript's window. */
data class RecognitionState(
    val inferenceMs: Long,
    val chunks: IncrementalState,
    val whistle: WhistleResume? = null,
    val cohere: CohereResume? = null,
    /** Absent in older Parakeet checkpoints. Cohere records this in its PCM version. */
    val parakeetOpusImport: Boolean = false,
) {
    val nativeOpusImport: Boolean get() = cohere?.nativeOpusImport ?: parakeetOpusImport

    /** Preserve the decoder across pauses. Only actual imports read by the new decoder need a new marker. */
    fun withOpusImport(native: Boolean): RecognitionState {
        if (nativeOpusImport == native) return this
        return if (cohere == null) {
            copy(parakeetOpusImport = native)
        } else {
            val version = if (native) CohereResume.IMPORT_PCM_VERSION else CohereResume.CURRENT_PCM_VERSION
            copy(cohere = cohere.copy(pcmVersion = version))
        }
    }
}

/** Whistle rebuilds native state from the exact source prefix; [finished] also replays the true EOF flush. */
data class WhistleResume(val pipeline: String, val finished: Boolean, val pcmSha256: String)

/**
 * Cohere resumable finalization progress: finalized group count, completion flag, offline language label, and the
 * canonical PCM decoding pipeline version that produced the checkpointed spans.
 */
data class CohereResume(
    val profile: String,
    val finished: Boolean,
    val completedGroups: Int,
    val language: String,
    val pcmVersion: Int = CURRENT_PCM_VERSION,
    val transcriptStyle: String? = null,
    val gate: SpeechGateState? = null,
) {
    val nativeOpusImport: Boolean get() = pcmVersion == IMPORT_PCM_VERSION
    val knownPcm: Boolean get() = pcmVersion == CURRENT_PCM_VERSION || nativeOpusImport

    companion object {
        /** Checkpoints written before Stage 1 FIR 48 kHz decoding omitted `pcmVersion`. */
        const val LEGACY_PCM_VERSION = 1

        /** Stage 1 canonical PCM decoding pipeline (48 kHz FIR resampler, parity contract D-1357). */
        const val CURRENT_PCM_VERSION = 2

        /** The same FIR after the app's own decoder read an Opus file from another writer. */
        const val IMPORT_PCM_VERSION = 3
    }
}

/**
 * Speech detection right after a closed span, so that a resume need not hear the audio before it again. The gate itself
 * starts over there ([WhistleSpeechGate][io.codemyriad.zirmeto.core.asr.whistle.WhistleSpeechGate]): only the input
 * [filter] and the [detector] carry history. [samples] is the end of the span and [groups] the spans up to it.
 * [detectorModel] is the SHA-256 of the detector's weights: another detector cannot continue from this state.
 */
class SpeechGateState(
    val samples: Long,
    val groups: Int,
    val filter: DoubleArray,
    val detector: FloatArray,
    val detectorModel: String,
) {
    companion object {
        /** The recurrent state (2 x 128) and the 64 samples of context of Silero VAD v6.3. */
        const val DETECTOR_FLOATS = 320
    }
}

/** `encoder`: the Ogg clock, the unencoded tail and the last two encoded frames of the resumable Opus encoder. */
@Suppress("LongParameterList") // One property per checkpoint member.
class EncoderState(
    val history: FloatArray?,
    val frame: FloatArray,
    val samples: Long,
    val pending: Int,
    val length: Long,
    val serial: Int,
    val sequence: Int,
    val granule: Long,
    val packet: ByteArray?,
)

/** `diarizer`: the Sortformer streaming cache, its compute time and the speaker turns so far. */
class DiarizerState(
    val cache: FloatArray,
    val elapsedMs: Long,
    val turns: List<SpeakerTurn>,
    /** Absent in older checkpoints and when different sessions used different worker counts. */
    val threads: Int? = null,
    /** How far the cache has followed the whole track, ahead of the words. Absent when it followed speech windows. */
    val trackSamples: Long? = null,
    /** Some speaker calls covered one speech window each, as in live audio, before any that followed the track. */
    val speechWindows: Boolean = trackSamples == null,
) {
    companion object {
        /** Metadata only. A resumed session always chooses its own worker count from current conditions. */
        fun consistentThreads(restored: DiarizerState?, current: Int): Int? =
            current.takeIf { restored == null || restored.threads == current }
    }
}

/**
 * `work/checkpoint.json`, version 2: the members of the 0.1.0 checkpoint in its order, then `wordLog` ([WordLogRef]).
 * The words of the settled windows are in `work/words.log` ([WordLog]), and `recognition.chunks.words` holds only the
 * words after them (Android's org.json keeps insertion order; the JVM jar does not, so JVM tests compare members, not
 * bytes). The in-memory state always holds every word. Version 1, which kept every word inline, came only from 0.1.0
 * and early 0.2 development builds; it is not read (coordination decision D51), so such a checkpoint does not resume.
 */
data class CheckpointState(
    val source: String,
    val signature: String,
    val model: String,
    val speakers: String,
    val recognition: RecognitionState,
    val encoder: EncoderState?,
    val diarizer: DiarizerState?,
    val speakerPrefix: String,
    val speakerFailure: Boolean,
    val clipSamples: Int,
    val voiceClips: Map<String, List<PrintWindow>>?,
    val positionSamples: Long,
    val doneMs: Long,
    val durationMs: Long,
    val elapsedMs: Long,
    val version: Int = VERSION,
    val origin: CheckpointOrigin = CheckpointOrigin.BATCH,
    val committedPrefix: CommittedPrefix? = null,
) {
    /** What a checkpoint must match to be resumed: the same source file, models and on-disk lengths. */
    @Suppress("LongParameterList") // One value for each file and identity member that a checkpoint names.
    class Expected(
        val source: String,
        val signature: String,
        val modelRevision: String,
        val speakersSha256: String,
        /** Bytes in `clips.pcm`. */
        val clipsBytes: Long,
        /** Bytes in `audio.opus.part`. */
        val audioBytes: Long,
        /** Bytes in `words.log`. */
        val wordLogBytes: Long = 0,
        /** Container prefix kind of the finalized audio file (e.g. `oggOpusCommittedBytes` or `aacM4a`). */
        val prefixKind: String? = null,
        /** Total container units of the finalized audio file (file byte length for Ogg Opus). */
        val finalizedUnitCount: Long? = null,
        /** SHA-256 of the finalized file's prefix bytes matching `committedPrefix.committedUnitCount`. */
        val prefixSha256: String? = null,
        /** Optional SHA-256 of the decoded 16 kHz mono PCM prefix (Whistle resume cross-check). */
        val decodedPcmSha256: String? = null,
        /** When true, decoded PCM prefix verification is deferred to the recognizer's replay pass. */
        val deferDecodedPcmCheck: Boolean = false,
    )

    /** One decode and one encode function per member type. */
    @Suppress("TooManyFunctions")
    companion object {
        /** The version [encode] writes and [validate] accepts. */
        const val VERSION = 2
        const val HISTORY_FLOATS = 640
        const val FRAME_FLOATS = 320
        private const val FLOAT_BYTES = 4L
        const val MAX_CLIP_SAMPLES = SpeakerBudget.MAX_SPEAKERS * SpeakerBudget.SECONDS_PER_SPEAKER * Limits.ASR_RATE

        private const val WORD_LOG = "wordLog"
        private const val ORIGIN = "origin"
        private const val COMMITTED_PREFIX = "committedPrefix"

        /** Every member [encode] writes: those of the 0.1.0 checkpoint, then `wordLog`. */
        val KEYS = setOf(
            "version", "source", "signature", "model", "speakers", "recognition", "encoder", "diarizer", "speakerPrefix",
            "speakerFailure", "clipSamples", "voiceClips", "positionSamples", "doneMs", "durationMs", "elapsedMs",
            WORD_LOG,
        )

        /** The `wordLog` member of [json]. */
        fun wordLog(json: JSONObject): WordLogRef = WordLogRef.of(json.getJSONObject(WORD_LOG))

        /** The checkpoint directory name: the SHA-256 of the stored source uri string, never re-derived from a file. */
        fun key(source: String): String = OggOpus.hex(MessageDigest.getInstance("SHA-256").digest(source.toByteArray()))

        /** `length:mtime` of the source file; `null:null` when the source is not a file uri. */
        fun signature(file: File?): String = "${file?.length()}:${file?.lastModified()}"

        /**
         * The rules that the checkpoint loader applies before a checkpoint is resumed. Throws
         * [IllegalArgumentException] (or org.json's exception for a missing member) when one fails.
         */
        fun validate(json: JSONObject, expected: Expected) {
            val result = validateWithResult(json, expected)
            require(result.decision == PrefixDecision.RESUME) {
                "Checkpoint validation failed: ${result.reason?.token}"
            }
        }

        fun validate(state: CheckpointState, expected: Expected) {
            val result = validateWithResult(state, expected)
            require(result.decision == PrefixDecision.RESUME) {
                "Checkpoint validation failed: ${result.reason?.token}"
            }
        }

        /**
         * Validates [json] against [expected] and returns the structured D109 disposition:
         * `PRECOMPUTE` failures always yield [PrefixDecision.DISCARD_AND_FULL_DECODE];
         * `BATCH` failures yield [PrefixDecision.REJECT_BATCH_CHECKPOINT].
         */
        fun validateWithResult(json: JSONObject, expected: Expected): PrefixValidationResult {
            val origin = CheckpointOrigin.of(json.opt(ORIGIN))
            val result = validateFields(
                version = json.getInt("version"),
                source = json.getString("source"),
                signature = json.getString("signature"),
                model = json.getString("model"),
                speakers = json.getString("speakers"),
                clipSamples = json.getInt("clipSamples"),
                positionSamples = json.getLong("positionSamples"),
                doneMs = json.getLong("doneMs"),
                encoderLength = json.optJSONObject("encoder")?.getLong("length"),
                origin = origin,
                committedPrefix = json.opt(COMMITTED_PREFIX) as? JSONObject,
                expected = expected,
            )
            if (result.decision != PrefixDecision.RESUME) return result
            val log = wordLog(json)
            return if (log.bytes <= expected.wordLogBytes) {
                result
            } else {
                failValidation(origin, PrefixReason.WORK_FILE_TRUNCATED)
            }
        }

        fun validateWithResult(state: CheckpointState, expected: Expected): PrefixValidationResult = validateFields(
            version = state.version,
            source = state.source,
            signature = state.signature,
            model = state.model,
            speakers = state.speakers,
            clipSamples = state.clipSamples,
            positionSamples = state.positionSamples,
            doneMs = state.doneMs,
            encoderLength = state.encoder?.length,
            origin = state.origin,
            committedPrefix = state.committedPrefix?.json(),
            expected = expected,
        )

        @Suppress("CyclomaticComplexMethod", "LongParameterList", "ReturnCount")
        private fun validateFields(
            version: Int,
            source: String,
            signature: String,
            model: String,
            speakers: String,
            clipSamples: Int,
            positionSamples: Long,
            doneMs: Long,
            encoderLength: Long?,
            origin: CheckpointOrigin,
            committedPrefix: JSONObject?,
            expected: Expected,
        ): PrefixValidationResult {
            if (version != VERSION) return failValidation(origin, PrefixReason.VERSION_MISMATCH)
            if (source != expected.source) return failValidation(origin, PrefixReason.SOURCE_MISMATCH)
            if (model != expected.modelRevision) return failValidation(origin, PrefixReason.MODEL_MISMATCH)
            if (speakers != expected.speakersSha256) return failValidation(origin, PrefixReason.SPEAKERS_MISMATCH)

            val matchMode = if (signature == expected.signature) {
                PrefixMatchMode.WHOLE_FILE
            } else {
                val prefixFailure = PrefixCheckpointValidator.validatePrefixDescriptor(
                    prefix = committedPrefix,
                    expectedPrefixKind = expected.prefixKind,
                    expectedFinalizedUnitCount = expected.finalizedUnitCount,
                    expectedPrefixSha256 = expected.prefixSha256,
                    expectedDecodedPcmSha256 = expected.decodedPcmSha256,
                    deferDecodedPcmCheck = expected.deferDecodedPcmCheck,
                    doneMs = doneMs,
                    maxTranscribeMs = Limits.MAX_TRANSCRIBE_MS,
                )
                if (prefixFailure != null) return failValidation(origin, prefixFailure)
                PrefixMatchMode.COMMITTED_PREFIX
            }

            if (clipSamples !in 0..MAX_CLIP_SAMPLES || expected.clipsBytes < clipSamples * FLOAT_BYTES) {
                return failValidation(origin, PrefixReason.WORK_FILE_TRUNCATED)
            }
            if (positionSamples !in 0..Limits.MAX_SAMPLES || doneMs !in 0..Limits.MAX_TRANSCRIBE_MS) {
                return failValidation(origin, PrefixReason.INVALID_COUNTERS)
            }
            if (encoderLength != null && (encoderLength < 0L || expected.audioBytes < encoderLength)) {
                return failValidation(origin, PrefixReason.WORK_FILE_TRUNCATED)
            }
            return PrefixValidationResult(PrefixDecision.RESUME, matchMode = matchMode, reason = null)
        }

        private fun failValidation(origin: CheckpointOrigin, reason: PrefixReason): PrefixValidationResult {
            val decision = if (origin == CheckpointOrigin.PRECOMPUTE) {
                PrefixDecision.DISCARD_AND_FULL_DECODE
            } else {
                PrefixDecision.REJECT_BATCH_CHECKPOINT
            }
            return PrefixValidationResult(decision, matchMode = null, reason = reason)
        }

        /**
         * The state of [json]. [logged] are the words of its `wordLog` prefix, which the caller read from `words.log`;
         * they come before the inline words.
         */
        fun decode(json: JSONObject, logged: List<Word> = emptyList()) = CheckpointState(
            source = json.getString("source"),
            signature = json.getString("signature"),
            model = json.getString("model"),
            speakers = json.getString("speakers"),
            recognition = recognition(json.getJSONObject("recognition")).let { inline ->
                require(logged.size == wordLog(json).count) { "Word log does not match the checkpoint" }
                if (logged.isEmpty()) {
                    inline
                } else {
                    inline.copy(chunks = inline.chunks.withWords(logged + inline.chunks.words))
                }
            },
            encoder = json.optJSONObject("encoder")?.let(::encoder),
            diarizer = json.optJSONObject("diarizer")?.let(::diarizer),
            speakerPrefix = json.getString("speakerPrefix"),
            speakerFailure = json.optBoolean("speakerFailure"),
            clipSamples = json.getInt("clipSamples"),
            voiceClips = json.optJSONObject("voiceClips")?.let(::voiceClips),
            positionSamples = json.getLong("positionSamples"),
            doneMs = json.getLong("doneMs"),
            durationMs = json.getLong("durationMs"),
            elapsedMs = json.getLong("elapsedMs"),
            version = json.getInt("version"),
            origin = CheckpointOrigin.of(json.opt(ORIGIN)),
            committedPrefix = json.optJSONObject(COMMITTED_PREFIX)?.let(CommittedPrefix::fromJson),
        )

        /**
         * The JSON of version 2: the job's members in the order of 0.1.0, then the identity members `save` adds, then
         * [log]. The first `log.count` words are in `words.log`, so `chunks.words` holds only the words after them.
         * Batch checkpoints without a committed prefix omit `origin` and `committedPrefix` to keep the v2 key set.
         */
        fun encode(state: CheckpointState, log: WordLogRef = WordLogRef.EMPTY): JSONObject =
            encode(state, log, state.diarizer?.let(::json))

        /** The same bytes as [encode], without a large Base64 string or a JSON object for every speaker turn. */
        fun encodeBytes(state: CheckpointState, log: WordLogRef = WordLogRef.EMPTY): ByteArray {
            val speakers = state.diarizer
            if (speakers != null && speakers.cache.size >= SpeakerCacheBytes.MIN_FLOATS) {
                val direct = speakers.turns.takeIf { it.size >= SpeakerCacheBytes.MIN_TURNS }
                val data = json(speakers, cache = "", includeTurns = direct == null)
                val template = encode(state, log, data).toString()
                SpeakerCacheBytes.fill(template, speakers.cache, direct.orEmpty())?.let { return it }
            }
            return encode(state, log).toString().toByteArray(Charsets.UTF_8)
        }

        private fun encode(state: CheckpointState, log: WordLogRef, diarizer: JSONObject?): JSONObject = JSONObject()
            .put("recognition", json(state.recognition, log.count))
            .put("encoder", state.encoder?.let(::json))
            .put("diarizer", diarizer)
            .put("speakerPrefix", state.speakerPrefix)
            .put("speakerFailure", state.speakerFailure)
            .put("clipSamples", state.clipSamples)
            .put("voiceClips", state.voiceClips?.let(::json))
            .put("positionSamples", state.positionSamples)
            .put("doneMs", state.doneMs)
            .put("durationMs", state.durationMs)
            .put("elapsedMs", state.elapsedMs)
            .put("version", VERSION)
            .put("source", state.source)
            .put("signature", state.signature)
            .put("model", state.model)
            .put("speakers", state.speakers)
            .put(WORD_LOG, log.json())
            .apply {
                if (state.origin != CheckpointOrigin.BATCH) put(ORIGIN, state.origin.token)
                state.committedPrefix?.let { put(COMMITTED_PREFIX, it.json()) }
            }

        fun recognition(json: JSONObject) = RecognitionState(
            json.optLong("inferenceMs"),
            incremental(json.getJSONObject("chunks")),
            if (json.has("whistle")) {
                json.getJSONObject("whistle").let {
                    WhistleResume(it.getString("pipeline"), it.getBoolean("finished"), it.getString("pcmSha256"))
                }
            } else {
                null
            },
            if (json.has("cohere")) {
                json.getJSONObject("cohere").let {
                    CohereResume(
                        it.getString("profile"),
                        it.getBoolean("finished"),
                        it.getInt("completedGroups"),
                        it.getString("language"),
                        it.optInt("pcmVersion", CohereResume.LEGACY_PCM_VERSION),
                        it.opt("transcriptStyle") as? String,
                        it.optJSONObject("gate")?.let(::gate),
                    )
                }
            } else {
                null
            },
            parakeetOpusImport = json.optBoolean("parakeetOpusImport"),
        )

        /** `recognition`, without its first [logged] words, which are in `words.log`. */
        fun json(recognition: RecognitionState, logged: Int = 0): JSONObject {
            val chunks = recognition.chunks
            require(logged in 0..chunks.words.size) { "More logged words than words" }
            val inline = if (logged == 0) chunks else chunks.withWords(chunks.words.subList(logged, chunks.words.size))
            return JSONObject().put("inferenceMs", recognition.inferenceMs).put("chunks", json(inline)).apply {
                if (recognition.parakeetOpusImport) put("parakeetOpusImport", true)
                recognition.whistle?.let {
                    val marker = JSONObject()
                        .put("pipeline", it.pipeline)
                        .put("finished", it.finished)
                        .put("pcmSha256", it.pcmSha256)
                    put("whistle", marker)
                }
                recognition.cohere?.let {
                    val marker = JSONObject()
                        .put("profile", it.profile)
                        .put("finished", it.finished)
                        .put("completedGroups", it.completedGroups)
                        .put("language", it.language)
                        .put("pcmVersion", it.pcmVersion)
                        .put("transcriptStyle", it.transcriptStyle)
                    it.gate?.let { gate -> marker.put("gate", json(gate)) }
                    put("cohere", marker)
                }
            }
        }

        /** The filter's values are written as their bits, so that they come back exactly. */
        fun gate(json: JSONObject): SpeechGateState {
            val filter = json.getJSONArray("filter")
            return SpeechGateState(
                samples = json.getLong("samples"),
                groups = json.getInt("groups"),
                filter = DoubleArray(filter.length()) { Double.fromBits(filter.getString(it).toLong()) },
                detector = CheckpointData.floats(json.getString("detector"), SpeechGateState.DETECTOR_FLOATS),
                detectorModel = json.getString("detectorModel"),
            )
        }

        fun json(gate: SpeechGateState): JSONObject = JSONObject()
            .put("samples", gate.samples)
            .put("groups", gate.groups)
            .put("filter", JSONArray(gate.filter.map { it.toRawBits().toString() }))
            .put("detector", CheckpointData.floats(gate.detector))
            .put("detectorModel", gate.detectorModel)

        fun incremental(json: JSONObject) = IncrementalState(
            json.getLong("start"),
            json.getLong("end"),
            CheckpointData.floats(json.getString("window"), IncrementalTranscript.LEGACY_WINDOW_SAMPLES),
            Transcript.fromJson(json.getJSONObject("words").toString()).words,
        )

        fun json(state: IncrementalState): JSONObject = JSONObject().put("start", state.start).put("end", state.end)
            .put("window", CheckpointData.floats(state.window)).put("words", JSONObject(Transcript(state.words).json()))

        fun encoder(json: JSONObject) = EncoderState(
            history = json.optString(
                "history"
            ).takeIf(String::isNotEmpty)?.let { CheckpointData.floats(it, HISTORY_FLOATS) },
            frame = CheckpointData.floats(json.getString("frame"), FRAME_FLOATS),
            samples = json.getLong("samples"),
            pending = json.getInt("pending"),
            length = json.getLong("length"),
            serial = json.getInt("serial"),
            sequence = json.getInt("sequence"),
            granule = json.getLong("granule"),
            packet = json.optString("packet").takeIf(String::isNotEmpty)?.let(CheckpointData::bytes),
        )

        fun json(encoder: EncoderState): JSONObject = JSONObject()
            .put("history", encoder.history?.let(CheckpointData::floats) ?: "")
            .put("frame", CheckpointData.floats(encoder.frame))
            .put("samples", encoder.samples).put("pending", encoder.pending).put("length", encoder.length)
            .put("serial", encoder.serial).put("sequence", encoder.sequence).put("granule", encoder.granule)
            .put("packet", encoder.packet?.let(CheckpointData::bytes) ?: "")

        fun diarizer(json: JSONObject): DiarizerState {
            val turns = json.getJSONArray("turns")
            return DiarizerState(
                CheckpointData.floats(json.getString("cache"), SpeakerBudget.DIARIZER_STATE_FLOATS),
                json.getLong("elapsedMs"),
                (0 until turns.length()).map { i ->
                    val turn = turns.getJSONArray(i)
                    SpeakerTurn(turn.getLong(0), turn.getLong(1), turn.getInt(2))
                },
                json.optInt("threads").takeIf { it > 0 },
                json.optLong("trackSamples", -1).takeIf { it >= 0 },
                json.optBoolean("speechWindows", !json.has("trackSamples")),
            )
        }

        fun json(diarizer: DiarizerState): JSONObject =
            json(diarizer, CheckpointData.floats(diarizer.cache), includeTurns = true)

        private fun json(diarizer: DiarizerState, cache: String, includeTurns: Boolean): JSONObject = JSONObject()
            .put("cache", cache)
            .put("elapsedMs", diarizer.elapsedMs)
            .put("threads", diarizer.threads)
            .put("trackSamples", diarizer.trackSamples)
            .put("speechWindows", if (diarizer.trackSamples != null && diarizer.speechWindows) true else null)
            .put("turns", if (includeTurns) turnsJson(diarizer.turns) else JSONArray())

        private fun turnsJson(turns: List<SpeakerTurn>) =
            JSONArray(turns.map { JSONArray(listOf(it.startMs, it.endMs, it.speaker)) })

        fun voiceClips(json: JSONObject): Map<String, List<PrintWindow>> = json.keys().asSequence().associateWith { id ->
            val list = json.getJSONArray(id)
            (0 until list.length()).map { i -> list.getJSONArray(i).let { PrintWindow(it.getInt(0), it.getInt(1)) } }
        }

        fun json(voiceClips: Map<String, List<PrintWindow>>): JSONObject = JSONObject().also { json ->
            voiceClips.forEach { (id, list) ->
                json.put(
                    id,
                    JSONArray(list.map { JSONArray(listOf(it.startSample, it.endSample)) })
                )
            }
        }
    }
}

private fun IncrementalState.withWords(words: List<Word>) = IncrementalState(start, end, window, words)
