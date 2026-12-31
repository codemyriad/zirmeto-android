package io.codemyriad.zirmeto.data.checkpoint

import android.util.Log
import androidx.annotation.WorkerThread
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.checkpoint.CheckpointOrigin
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.CommittedPrefix
import io.codemyriad.zirmeto.core.checkpoint.PrefixDecision
import io.codemyriad.zirmeto.core.format.OggOpusPrefixScanner
import io.codemyriad.zirmeto.core.format.SpeakerMerges
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.speakersByFirstSpeech
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.speakers.DefaultLabels
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.NoteIds
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.Threads
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import io.codemyriad.zirmeto.data.notes.NoteFiles
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The resumable state of a note's transcription in `notes/<id>/work/` (docs/architecture.md, sections 3.5, 3.6 and
 * 4.4): `checkpoint.json` and `names.json` written through `AtomicFile`, the append-only `audio.opus.part` and
 * `clips.pcm` that the job writes itself, and the `sealed.opus` + `sealed` marker of a finished job.
 *
 * Every write holds the note's lock from [NoteLocks]. The `…Blocking` entry points are for the inference thread: they
 * refuse the main thread and take the lock directly. The suspend ones take the same lock inside the IO dispatcher and
 * never suspend while they hold it.
 *
 * The checkpoint commits the lengths of the append-only files, so [saveBlocking] fsyncs them before it writes
 * `checkpoint.json`: after a crash the files are at least as long as the checkpoint says. The third append-only file,
 * `words.log`, holds the settled words of checkpoint version 2 ([WordLogFile]); the checkpoint holds only the rest.
 */
// Manual DI: the repositories take their collaborators explicitly; one API per area of the work directory.
@Suppress("TooManyFunctions")
class CheckpointRepository(
    private val database: ZirmetoDatabase,
    private val paths: AppPaths,
    private val dispatchers: ZirmetoDispatchers,
    private val locks: NoteLocks,
    /** Flushes a file to the disk; a seam for the test of the order in [saveBlocking]. */
    private val syncFile: (File) -> Unit = NoteFiles::syncFile,
) {
    private val notes = database.notes()
    private val wordLog = WordLogFile()

    /** The owner of every draft's names (architecture 3.6). */
    val names = NamesStore(paths, dispatchers, locks, database.jobs())

    /** The draft names of [noteId]; `names.json` is loaded once per process. */
    fun draftNames(noteId: String): DraftNames = DraftNames(noteId, names)

    /** `work/audio.opus.part`: the libopus output for a non-Opus source, appended by the job. */
    fun audioPart(noteId: String): File = File(work(noteId), WorkFiles.AUDIO_PART)

    /** `work/clips.pcm`: the selected voice clips, raw 16 kHz f32le, appended by the job. */
    fun clips(noteId: String): File = File(work(noteId), WorkFiles.CLIPS)

    /** `work/whistle-segments.json`: verified per-segment Whistle recognition cache (D-1124). */
    fun whistleSegments(noteId: String): File = File(work(noteId), WorkFiles.WHISTLE_SEGMENTS)

    /** Creates `work/` for a job that starts. The caller has created the job row first (architecture 5.3). */
    @WorkerThread
    fun openWorkBlocking(noteId: String): File {
        Threads.assertOffMain("CheckpointRepository.openWorkBlocking")
        return locks.withNoteLockBlocking(noteId) { openWorkLocked(noteId) }
    }

    private fun openWorkLocked(noteId: String): File = work(noteId).also { directory ->
        directory.mkdirs()
        names.bindWorkLocked(noteId, directory)
    }

    /** Loads and validates the checkpoint of [noteId] against [expected] and the on-disk file lengths. */
    @WorkerThread
    fun loadBlocking(noteId: String, expected: CheckpointIdentity): CheckpointLoad {
        Threads.assertOffMain("CheckpointRepository.loadBlocking")
        return locks.withNoteLockBlocking(noteId) { loadLocked(noteId, expected) }
    }

    /** [loadBlocking] with the identity built from the note row; [CheckpointLoad.Missing] when the row is gone. */
    suspend fun load(noteId: String): CheckpointLoad {
        val identity = identity(noteId) ?: return CheckpointLoad.Missing
        return locks.withNoteLock(noteId, dispatchers.io) { loadLocked(noteId, identity) }
    }

    /** The identity a checkpoint of [noteId] must have now: the row's audio file and this build's models. */
    suspend fun identity(noteId: String): CheckpointIdentity? = withContext(dispatchers.io) {
        notes.note(noteId)?.let {
            val job = database.jobs().job(noteId)
            val saved = if (job == null) savedModel(noteId) else null
            val model = SpeechModel.current(job?.speechIdentity ?: requireNotNull(saved))
            CheckpointIdentity.of(paths.note(noteId), it.audioFile).copy(modelRevision = model)
        }
    }

    private fun savedModel(noteId: String): String {
        val file = File(work(noteId), WorkFiles.CHECKPOINT)
        val saved = try {
            if (WorkFiles.exists(file)) JSONObject(WorkFiles.read(file)).optString("model") else null
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            Log.w("ZirmetoCheckpoint", "Cannot read saved model identity", error)
            null // The full checkpoint validator reports corruption; it never opens an engine.
        }
        // A known engine's identity (Whistle, Cohere Transcribe 2 Nano or Parakeet) stays; anything else is Parakeet's.
        return if (saved != null && SpeechModel.identityOrNull(saved) != null) {
            SpeechModel.current(saved)
        } else {
            ModelCatalog.PARAKEET_REVISION
        }
    }

    /**
     * Commits [state] as the checkpoint of [noteId]: fsyncs `audio.opus.part` and `clips.pcm` (whose lengths the
     * state commits), appends the newly settled words to `words.log` and fsyncs it, then writes `checkpoint.json`
     * atomically with the words that are not in the log.
     */
    @WorkerThread
    fun saveBlocking(noteId: String, state: CheckpointState) {
        Threads.assertOffMain("CheckpointRepository.saveBlocking")
        require(state.version == CheckpointState.VERSION) { "Checkpoint version ${state.version}" }
        locks.withNoteLockBlocking(noteId) {
            val work = openWorkLocked(noteId)
            listOf(WorkFiles.AUDIO_PART, WorkFiles.CLIPS).map { File(work, it) }.filter { it.isFile }
                .forEach(syncFile)
            val log = wordLog.save(noteId, work, state)
            val file = File(work, WorkFiles.CHECKPOINT)
            if (state.diarizer == null) {
                WorkFiles.write(file, CheckpointState.encode(state, log.ref))
            } else {
                WorkFiles.write(file) { CheckpointState.encodeBytes(state, log.ref) }
            }
            // Only a checkpoint on the disk moves the cursor: after a failed write, the next save writes over the log.
            wordLog.commit(noteId, log)
        }
    }

    /**
     * Deletes the whole work directory of [noteId] (checkpoint, names, clips, audio part and any sealed output) and
     * forgets its draft names in memory: "Start over", the end of a cancelled job, and purge. `voices/pending/` is
     * `VoiceRepository`'s: the caller also runs `VoiceRepository.discardPending` (architecture 5.2 rule 8).
     *
     * The `sealed` marker goes first and durably: a marker without `sealed.opus` means "the rename happened" to adopt,
     * so a crash after `sealed.opus` went but before the marker went would install the old document as the output.
     */
    suspend fun discard(noteId: String) {
        require(NoteIds.isValid(noteId)) { "Not a note id: $noteId" }
        locks.withNoteLock(noteId, dispatchers.io) { discardLocked(noteId) }
    }

    /** [discard] for the inference thread (e.g. silent fallback on a rejected precompute checkpoint). */
    @WorkerThread
    fun discardBlocking(noteId: String) {
        Threads.assertOffMain("CheckpointRepository.discardBlocking")
        require(NoteIds.isValid(noteId)) { "Not a note id: $noteId" }
        locks.withNoteLockBlocking(noteId) { discardLocked(noteId) }
    }

    private fun discardLocked(noteId: String) {
        names.releaseLocked(noteId)
        wordLog.forget(noteId)
        val work = work(noteId)
        if (File(work, WorkFiles.SEALED_MARKER).delete()) NoteFiles.syncDirectory(work)
        work.deleteRecursively()
    }

    /**
     * Drops a sealed output that was not adopted and keeps the job's progress: "Stop and keep progress" after the seal
     * step (architecture 5.2 rule 5). The `sealed` marker goes first and durably, then `sealed.opus`; the checkpoint,
     * `names.json`, `clips.pcm` and `audio.opus.part` stay. In the other order, a crash between the two deletes would
     * leave a marker without `sealed.opus`, which adopt reads as "the rename happened". True when both files are gone.
     */
    suspend fun dropSealed(noteId: String): Boolean =
        locks.withNoteLock(noteId, dispatchers.io) { dropSealedLocked(noteId) }

    /** [dropSealed] for the inference thread. */
    @WorkerThread
    fun dropSealedBlocking(noteId: String): Boolean {
        Threads.assertOffMain("CheckpointRepository.dropSealedBlocking")
        return locks.withNoteLockBlocking(noteId) { dropSealedLocked(noteId) }
    }

    private fun dropSealedLocked(noteId: String): Boolean {
        val work = work(noteId)
        val marker = File(work, WorkFiles.SEALED_MARKER)
        val sealed = File(work, WorkFiles.SEALED)
        if (marker.delete()) NoteFiles.syncDirectory(work)
        return !marker.exists() && (!sealed.exists() || sealed.delete())
    }

    /**
     * Forgets the in-memory draft names and word log state of [noteId] after `work/` went: `JobRepository` calls it
     * after it finished an adopt or deleted an orphan `work/`. The adopt of a job (`SealedAdopter`) releases only
     * the draft names. A word log state that stays is harmless: the next save of the note finds that the log does not
     * continue it and writes the log again.
     */
    suspend fun release(noteId: String) {
        wordLog.forget(noteId)
        names.release(noteId)
    }

    /** Whether `work/sealed` marks a finished `sealed.opus` that waits for adopt. */
    suspend fun sealedMarker(noteId: String): Boolean =
        withContext(dispatchers.io) { File(work(noteId), WorkFiles.SEALED_MARKER).isFile }

    /** What the work directory of [noteId] holds: a sealed output, a resumable checkpoint, a mismatch, or nothing. */
    suspend fun status(noteId: String): CheckpointStatus {
        val identity = identity(noteId)
        return when {
            sealedMarker(noteId) -> CheckpointStatus.SealedAwaitingAdopt
            identity == null -> CheckpointStatus.NoNote
            else -> when (val load = locks.withNoteLock(noteId, dispatchers.io) { loadLocked(noteId, identity) }) {
                CheckpointLoad.Missing -> CheckpointStatus.None
                is CheckpointLoad.Mismatch -> CheckpointStatus.Mismatch(load.reason)
                is CheckpointLoad.Valid -> CheckpointStatus.Saved(
                    load.state.doneMs,
                    load.state.durationMs,
                    load.state.recognition.chunks.words.size,
                )
            }
        }
    }

    /**
     * The saved words of a paused note with its draft names: the speakers with the merges resolved, and the labels.
     * Null without a checkpoint that decodes. It does not validate the checkpoint: the words are shown, not resumed.
     */
    suspend fun loadDraft(noteId: String): DraftTranscript? {
        val state = locks.withNoteLock(noteId, dispatchers.io) { decodeLocked(noteId) } ?: return null
        val names = names.current(noteId)
        val words = SpeakerMerges.apply(Transcript(state.recognition.chunks.words), names.merges).words
        // A stored placeholder ("Speaker 2", "Voce 2") is not a name: the screen shows its own localized placeholder.
        val labels = words.map { it.speaker }.distinct().mapNotNull { id ->
            listOfNotNull(names.labels[id], names.automatic[id])
                .firstOrNull { !DefaultLabels.isDefault(id, it) }
                ?.let { id to it }
        }.toMap()
        val slots = state.recognition.chunks.words.speakersByFirstSpeech().withIndex().associate { it.value to it.index }
        return DraftTranscript(words, labels, names, state.doneMs, state.durationMs, slots)
    }

    private fun work(noteId: String): File {
        require(NoteIds.isValid(noteId)) { "Not a note id: $noteId" }
        return paths.work(noteId)
    }

    private fun decodeLocked(noteId: String): CheckpointState? {
        val work = work(noteId)
        val file = File(work, WorkFiles.CHECKPOINT)
        if (!WorkFiles.exists(file)) return null
        return try {
            val json = JSONObject(WorkFiles.read(file))
            CheckpointState.decode(json, WordLogFile.read(work, json))
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun loadLocked(noteId: String, identity: CheckpointIdentity): CheckpointLoad {
        val work = work(noteId)
        val file = File(work, WorkFiles.CHECKPOINT)
        return if (WorkFiles.exists(file)) validate(noteId, work, file, identity) else CheckpointLoad.Missing
    }

    private fun expected(work: File, identity: CheckpointIdentity, json: JSONObject): CheckpointState.Expected {
        var prefixKind: String? = null
        var finalizedUnitCount: Long? = null
        var prefixSha256: String? = null
        val prefixJson = json.optJSONObject("committedPrefix")
        if (prefixJson != null && json.optString("signature") != identity.signature) {
            val audioFile = identity.audioFile
            if (audioFile != null && audioFile.isFile) {
                val isOpus = OggOpusPrefixScanner.isOggOpusFile(audioFile)
                prefixKind = if (isOpus) CommittedPrefix.KIND_OGG_OPUS_BYTES else CommittedPrefix.KIND_AAC_M4A
                finalizedUnitCount = audioFile.length()
                val committedUnits = prefixJson.optLong("committedUnitCount", -1L)
                if (isOpus && committedUnits > 0L && finalizedUnitCount >= committedUnits) {
                    prefixSha256 = OggOpusPrefixScanner.sha256Prefix(audioFile, committedUnits)
                }
            }
        }
        return CheckpointState.Expected(
            source = identity.source,
            signature = identity.signature,
            modelRevision = identity.modelRevision,
            speakersSha256 = identity.speakersSha256,
            clipsBytes = File(work, WorkFiles.CLIPS).length(),
            audioBytes = File(work, WorkFiles.AUDIO_PART).length(),
            wordLogBytes = WordLogFile.length(work),
            prefixKind = prefixKind,
            finalizedUnitCount = finalizedUnitCount,
            prefixSha256 = prefixSha256,
            deferDecodedPcmCheck = true,
        )
    }

    /**
     * Reads [file] and its word log and checks them with `CheckpointState.validateWithResult`.
     * Stale or invalid recording-time precompute checkpoints are silently discarded (`Missing`) so post-Stop
     * batch transcription runs cleanly from frame 0 without ever failing with `CHECKPOINT_MISMATCH` (D109 §5.2).
     */
    private fun validate(noteId: String, work: File, file: File, identity: CheckpointIdentity): CheckpointLoad = try {
        val json = JSONObject(WorkFiles.read(file))
        val origin = CheckpointOrigin.of(json.opt("origin"))
        val expected = expected(work, identity, json)
        try {
            val result = CheckpointState.validateWithResult(json, expected)
            when (result.decision) {
                PrefixDecision.RESUME ->
                    CheckpointLoad.Valid(CheckpointState.decode(json, WordLogFile.read(work, json)))
                PrefixDecision.DISCARD_AND_FULL_DECODE -> {
                    discardLocked(noteId)
                    CheckpointLoad.Missing
                }
                PrefixDecision.REJECT_BATCH_CHECKPOINT ->
                    CheckpointLoad.Mismatch(reason(json, expected), result.reason?.token)
            }
        } catch (error: IllegalArgumentException) {
            if (origin == CheckpointOrigin.PRECOMPUTE) {
                discardLocked(noteId)
                CheckpointLoad.Missing
            } else {
                CheckpointLoad.Mismatch(reason(json, expected), error.message)
            }
        } catch (error: JSONException) {
            if (origin == CheckpointOrigin.PRECOMPUTE) {
                discardLocked(noteId)
                CheckpointLoad.Missing
            } else {
                CheckpointLoad.Mismatch(MismatchReason.UNREADABLE, error.message)
            }
        } catch (error: IOException) {
            if (origin == CheckpointOrigin.PRECOMPUTE) {
                discardLocked(noteId)
                CheckpointLoad.Missing
            } else {
                CheckpointLoad.Mismatch(MismatchReason.UNREADABLE, error.message)
            }
        }
    } catch (error: IOException) {
        CheckpointLoad.Mismatch(MismatchReason.UNREADABLE, error.message)
    } catch (error: JSONException) {
        CheckpointLoad.Mismatch(MismatchReason.UNREADABLE, error.message)
    }

    /**
     * Which rule of `CheckpointState.validate` failed, checked in its order. Validate stays the authority on whether a
     * checkpoint resumes; this only names the reason for diagnostics and tests.
     */
    @Suppress("CyclomaticComplexMethod")
    private fun reason(json: JSONObject, expected: CheckpointState.Expected): MismatchReason {
        val clipSamples = json.optLong("clipSamples", -1)
        val encoderLength = json.optJSONObject("encoder")?.optLong("length", -1)
        return when {
            json.optInt("version", -1) != CheckpointState.VERSION -> MismatchReason.VERSION
            json.optString("source") != expected.source -> MismatchReason.SOURCE
            json.optString("signature") != expected.signature -> MismatchReason.SIGNATURE
            json.optString("model") != expected.modelRevision -> MismatchReason.MODEL
            json.optString("speakers") != expected.speakersSha256 -> MismatchReason.SPEAKERS
            clipSamples !in 0L..CheckpointState.MAX_CLIP_SAMPLES.toLong() ||
                expected.clipsBytes < clipSamples * Float.SIZE_BYTES -> MismatchReason.CLIPS
            json.optLong("positionSamples", -1) !in 0L..Limits.MAX_SAMPLES.toLong() ||
                json.optLong("doneMs", -1) !in 0..Limits.MAX_TRANSCRIBE_MS -> MismatchReason.RANGE
            encoderLength != null && (encoderLength < 0 || expected.audioBytes < encoderLength) -> MismatchReason.AUDIO
            json.has("wordLog") -> MismatchReason.WORDS
            else -> MismatchReason.UNREADABLE
        }
    }
}
