package io.codemyriad.zirmeto.engine.job

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.ProcessingPaused
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereFinalProfile
import io.codemyriad.zirmeto.core.asr.TranscriptionProgress.Stage
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.checkpoint.CheckpointNames
import io.codemyriad.zirmeto.core.checkpoint.CheckpointOrigin
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.checkpoint.DiarizerState
import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.format.QuotePairing
import io.codemyriad.zirmeto.core.format.SpeakerAttribution
import io.codemyriad.zirmeto.core.format.SpeakerMerges
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.format.WordBodyBudget
import io.codemyriad.zirmeto.core.format.WritingDownFacts
import io.codemyriad.zirmeto.core.format.ZirmetoDocument
import io.codemyriad.zirmeto.core.format.markedMoments
import io.codemyriad.zirmeto.core.library.PauseReason
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.core.speakers.DefaultLabels
import io.codemyriad.zirmeto.core.speakers.Diarization
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.PrintWindow
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.core.speakers.VoiceClipCache
import io.codemyriad.zirmeto.core.speakers.VoiceMatcher
import io.codemyriad.zirmeto.core.speakers.Voiceprints
import io.codemyriad.zirmeto.engine.decode.OpusImport
import io.codemyriad.zirmeto.engine.speakers.TrackSpeakers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicReference

/**
 * One run of the transcription pipeline for one note: 0.1.0 `MainActivity.transcribe()` as named steps over the ports
 * (JobPorts.kt) and seams (JobSeams.kt), architecture section 5.4.
 *
 * | # | Step | Thread |
 * |---|---|---|
 * | 1 | [prepare]: checkpoint, voices, memory preflight | IO |
 * | 2 | [installModels]: consent, then the missing models | IO |
 * | 3 | [restore]: names, clips, encoder, diarizer | inference |
 * | 4 | [decodeLoop], with [onWindow] for each window and a checkpoint after it | inference, [SpeakerWorker] |
 * | 5 | [finish]: last window, final checkpoint, encoder end | inference |
 * | 6 | [attribute]: close naming, merges, diarization record | inference |
 * | 7 | [matchVoices]: final prints and matches | inference |
 * | 8 | [labels] and `x-speakerIdentification` | inference |
 * | 9 | [seal] into `work/sealed.opus`, pending prints, the marker | inference |
 * | 10 | [adopt] | IO, NonCancellable |
 *
 * Native and file work runs in `runInterruptible(inference)`: the loop blocks, calls the blocking port functions
 * directly, never uses `runBlocking`, and sends [events] with `trySend`. [stop] sets a flag the loop checks at each
 * sample block: the job saves a checkpoint (once a window is done) and ends [JobOutcome.Paused]; after the decode a
 * stop keeps the final checkpoint and is honoured at the next check. Cancelling the coroutine that runs [run]
 * interrupts the inference thread and asks Cohere to abort. After any native call returns, the job releases its
 * handles and ends [JobOutcome.Cancelled] with the previous checkpoint. A Java OutOfMemoryError ends
 * `Paused(MEMORY)` with the checkpoint intact.
 *
 * The job writes only in `work/`, `voices/pending/` and through [JobStorage.mutateNames]; never `document.opus`.
 *
 * Length limits (docs/architecture.md section 3.7): audio longer than [JobEnvironment.maxDurationMs] (36 h) fails
 * with `Failure.LONG` before any work. The words of one transcript must fit the word body of the format code
 * ([JobEnvironment.maxBodyBytes], about 11 h of continuous speech): the job counts them after each window and fails
 * with `Failure.LONG` as soon as they do not fit, not hours later at the seal.
 */
// One function per named step and one pinned model choice (architecture section 5.4).
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList")
class TranscriptionJob(
    val noteId: String,
    private val storage: JobStorage,
    private val voices: JobVoices,
    private val models: ModelAccess,
    private val engines: JobEngines,
    private val env: JobEnvironment,
    private val speechModel: SpeechModel = SpeechModel.PARAKEET,
    private val autoNameVoices: Boolean = true,
    private val style: TranscriptStyle = TranscriptStyle.CLEAN,
) {
    private val channel = Channel<JobEvent>(Channel.UNLIMITED)
    private val stopReason = AtomicReference<PauseReason?>(null)

    @Volatile private var download: Job? = null

    /** Set after the final checkpoint: from then on a stop is honoured at the next check, not at a sample block. */
    @Volatile private var finishing = false

    /** Set when adopt starts: from then on the note's draft names belong to adopt. */
    @Volatile private var adopting = false

    /** The open work files of this run, owned by the job so they close on every path (also a late cancel). */
    @Volatile private var current: Run? = null

    /** What the job tells its `ProgressTracker`, in order; closed after [JobEvent.Ended]. */
    val events: ReceiveChannel<JobEvent> get() = channel

    /**
     * "Stop and keep progress": the job ends `Paused(reason)`. During the decode it saves a checkpoint at its next
     * sample block when at least one window is done (before that it leaves none). After the decode the final
     * checkpoint stays and the stop counts at the next check. A stop during the download stops waiting for it (the
     * `.part` files stay). A stop after the seal deletes `work/sealed.opus` and keeps the complete checkpoint. Any
     * thread; only the first call counts.
     */
    fun stop(reason: PauseReason = PauseReason.USER) {
        if (!stopReason.compareAndSet(null, reason)) return
        emit(JobEvent.Stopping)
        download?.cancel()
    }

    /**
     * Runs the job to its end. Call once. An [Error] other than OutOfMemoryError (for example an UnsatisfiedLinkError)
     * is thrown on; [events] closes on every path, so the tracker always ends.
     */
    suspend fun run(): JobOutcome {
        try {
            val outcome = try {
                pipeline()
            } catch (error: OutOfMemoryError) {
                env.warn("Not enough memory", error)
                JobOutcome.Paused(PauseReason.MEMORY)
            } catch (
                @Suppress("TooGenericExceptionCaught") // the job boundary: every failure becomes an outcome
                error: Exception,
            ) {
                outcomeOf(error)
            }
            emit(JobEvent.Ended(outcome))
            return outcome
        } finally {
            channel.close()
        }
    }

    private suspend fun pipeline(): JobOutcome {
        val prepared = prepare() ?: return JobOutcome.Failed(JobFailure.CheckpointMismatch)
        return installModels() ?: transcribe(prepared)
    }

    private suspend fun transcribe(prepared: Prepared): JobOutcome {
        var decodeDone = false
        try {
            val decoded = decode(prepared)
            decodeDone = true
            val began = env.nanoTime()
            val draft = onInference { attribute(decoded) }
            val matched = matchVoices(prepared, decoded, draft)
            val sealed = onInference { seal(prepared, decoded, draft, matched) }
            return adopt(sealed, began)
        } finally {
            // The inference block has ended here (withContext waits for it), so closing the clips cannot race it.
            current?.clips?.close()
            if (decodeDone && !adopting) reopenNames()
        }
    }

    /** Naming stays open while the note is paused (features section 3.2): step 6 closed it, and no adopt follows. */
    private suspend fun reopenNames() = withContext(NonCancellable + env.io) {
        bestEffort("Could not open naming again", Unit) { storage.openNames(noteId) }
    }

    // Step 1 ----------------------------------------------------------------------------------------------------

    /** Loads the checkpoint and the voices. Null when the checkpoint no longer matches. */
    private suspend fun prepare(): Prepared? = withContext(env.io) {
        val resumed = when (val load = storage.loadCheckpoint(noteId)) {
            CheckpointLoad.Missing -> null
            is CheckpointLoad.Valid -> load.state
            is CheckpointLoad.Mismatch -> return@withContext null
        }
        // The generation first: a "Forget everyone" in between makes adopt drop these matches, never keep them.
        val generation = voices.generationBlocking()
        val saved = voices.peopleBlocking()
        val knownMs = storage.knownDurationMs(noteId)?.takeIf { it > 0 }
        // Too long to transcribe: stop before the download, the model load and any decode.
        requireUser(knownMs == null || knownMs <= env.maxDurationMs, Failure.LONG)
        resumed?.let { requireWordsFit(it.recognition.chunks.words) }
        // Transcribe again over a document that can neither take a version nor be replaced stops here, before any work.
        val existing = storage.existingDocumentBlocking(noteId)?.also(::requireReplaceable)?.takeIf(::extendable)
        val (noteVoices, carriedVoiceIds) = existing?.let { carryOver(it, saved) } ?: (emptyList<Voice>() to emptySet())
        Prepared(
            resumed,
            storage.audioFile(noteId),
            noteVoices,
            carriedVoiceIds,
            generation,
            knownMs,
            env.lowMemory(knownMs),
        )
    }

    /**
     * Established identities of the note's sealed transcript: note-local voices ([CheckpointNames.NOTE_VOICE_PREFIX])
     * for speakers not bound to a saved person, plus saved voice ids that already carried identity in that version,
     * so Transcribe again preserves them even when [autoNameVoices] is off (0.1.0 `voicesForRecognition`). Only an `ok`
     * [document] counts: any other state gets a fresh document, whose names start over.
     */
    private fun carryOver(document: ZirmetoDocument, saved: List<Voice>): Pair<List<Voice>, Set<String>> {
        val savedIds = saved.mapTo(HashSet()) { it.id }
        val noteVoices = ArrayList<Voice>()
        val carriedIds = HashSet<String>()
        for ((id, print) in voices.noteVoicesBlocking(noteId)) {
            val label = document.speakerLabel(id)
            val named = label != null && !DefaultLabels.isDefault(id, label)
            val match = print.match
            if (!named || match?.state == Match.State.REJECTED) continue
            val voiceId = match?.voiceId
            if (voiceId != null && voiceId in savedIds) {
                if (match.state == Match.State.AUTO || match.state == Match.State.CONFIRMED) {
                    carriedIds += voiceId
                }
            } else {
                noteVoices += Voice(
                    CheckpointNames.NOTE_VOICE_PREFIX + id,
                    label,
                    JobProvenance.PRINT_MODEL,
                    print.embedding,
                    1,
                    print.seconds,
                    0,
                    0,
                )
            }
        }
        return noteVoices to carriedIds
    }

    // Step 2 ----------------------------------------------------------------------------------------------------

    /**
     * Installs the missing models; null when the job can go on. Consent is checked again here (section 5.6). A
     * Parakeet without its speech detector asks for SPEECH again while online, so the installer fetches the detector
     * alone (best effort), as 0.1.0 retried it at every start. Whistle and Cohere Transcribe 2 Nano need neither
     * Parakeet nor its consent: Cohere was downloaded from Settings, and its recognizer fails as MODEL without it.
     */
    private suspend fun installModels(): JobOutcome? = withContext(env.io) {
        val speechPart = speechModel.speechPart
        val included = speechPart == null
        val plan = models.plan().let { available ->
            ModelPlan(available.missing.filterNot { it.part.isSpeech && it.part != speechPart })
        }
        val missing = plan.parts.toSet()
        val detector = speechPart != null && speechPart !in missing && !models.detectorReady() && models.hasValidatedNetwork()
        val request = if (detector) missing + speechPart else missing
        when {
            request.isEmpty() -> null
            !included && !models.consented() -> JobOutcome.NeedsConsent(plan.totalBytes)
            else -> when (val outcome = download(request)) {
                is InstallOutcome.Installed -> null
                is InstallOutcome.Failed ->
                    JobOutcome.Failed(JobFailure.Download(outcome.error, outcome.part, outcome.requiredFreeBytes))
                is InstallOutcome.NeedsConsent -> JobOutcome.NeedsConsent(outcome.missingBytes)
            }
        }
    }

    /** Waits for the shared install; [stop] cancels the wait only, and the job pauses. */
    private suspend fun download(parts: Set<ModelPart>): InstallOutcome = coroutineScope {
        if (stopReason.get() != null) throw ProcessingPaused()
        emit(JobEvent.Downloading(null))
        val task = async { models.install(parts) { emit(JobEvent.Downloading(it)) } }
        download = task
        if (stopReason.get() != null) task.cancel()
        try {
            task.await()
        } catch (cancelled: CancellationException) {
            ensureActive()
            throw ProcessingPaused().apply { initCause(cancelled) }
        } finally {
            download = null
        }
    }

    // Steps 3 to 5 ----------------------------------------------------------------------------------------------

    /** Steps 3 to 5 while holding [NativeBudget]; every native handle is released before it returns. */
    private suspend fun decode(prepared: Prepared): Decoded {
        if (NativeBudget.isHeld) emit(JobEvent.WaitingForPrevious)
        val worker = currentCoroutineContext().job
        return NativeBudget.withBudget { onInference { restoreAndDecode(prepared, worker) } }
    }

    private fun restoreAndDecode(prepared: Prepared, worker: Job): Decoded {
        val candidate = validatePrecomputeCompatibility(discardIncompatibleCohereProgress(prepared))
        return try {
            runDecodeAttempt(candidate, worker)
        } catch (error: RecognitionCheckpointMismatch) {
            if (candidate.resumed?.origin != CheckpointOrigin.PRECOMPUTE) throw error
            // D109 §5.2 rule 4: a precompute checkpoint mismatch MUST silently discard and fall back to full batch decode.
            env.warn("Precompute checkpoint rejected at replay; falling back to full batch decode", error)
            bestEffort("Could not discard stale precompute work", Unit) { storage.discardWorkBlocking(noteId) }
            runDecodeAttempt(candidate.withoutResume(), worker)
        }
    }

    /**
     * Unknown or different styles cannot reuse words. The retired `cohere-final-v1` profile planned joined groups that
     * the single `cohere-vad-final-v1` path cannot continue. It is discarded so the note is transcribed again from the
     * start, instead of failing with "Saved progress no longer matches".
     */
    private fun discardIncompatibleCohereProgress(prepared: Prepared): Prepared {
        val cohere = prepared.resumed?.recognition?.cohere
        val profile = cohere?.profile
        val compatible = cohere != null && cohere.transcriptStyle == style.wire && CohereFinalProfile.of(cohere.profile) != null
        if (prepared.resumed == null || speechModel != SpeechModel.COHERE_NANO || compatible) return prepared
        env.warn(
            "Saved Cohere progress has an incompatible profile or style ($profile); transcribing from the start",
            RecognitionCheckpointMismatch("Incompatible Cohere progress: $profile"),
        )
        bestEffort("Could not discard incompatible Cohere progress", Unit) { storage.discardWorkBlocking(noteId) }
        return prepared.withoutResume()
    }

    /**
     * Validates that a recording-time precompute checkpoint matches post-Stop batch model availability
     * (after [installModels] has run). Missing speaker/voice models during recording must never degrade
     * the final transcript once batch processing has installed them.
     */
    private fun validatePrecomputeCompatibility(prepared: Prepared): Prepared {
        val resumed = prepared.resumed?.takeIf { it.origin == CheckpointOrigin.PRECOMPUTE }
        val compatible = resumed == null || (
            resumed.model == speechModel.identity &&
                models.ready(ModelPart.SPEAKERS) == !resumed.speakerFailure &&
                (!models.ready(ModelPart.VOICES) || resumed.voiceClips != null)
            )
        return if (compatible) {
            prepared
        } else {
            env.warn(
                "Precompute checkpoint model state differs from batch run; discarding and recomputing",
                RecognitionCheckpointMismatch("Precompute model availability differs from batch run"),
            )
            // Cohere's words do not depend on the speaker models: keep its verified segments. The first checkpoint of
            // the fresh run replaces this one, and until then this check rejects it again.
            if (speechModel != SpeechModel.COHERE_NANO) {
                bestEffort("Could not discard stale precompute work", Unit) { storage.discardWorkBlocking(noteId) }
            }
            prepared.withoutResume()
        }
    }

    private fun runDecodeAttempt(prepared: Prepared, worker: Job): Decoded {
        val run = openRun(prepared)
        var decoded: Decoded? = null
        try {
            restore(run)
            var activeRecognizer: Recognizer? = null
            val callbacks = callbacks(run, worker) { activeRecognizer?.let { saveCheckpoint(run, it) } }
            decoded = engines.recognizers.open(run.resumed?.recognition, callbacks).use { recognizer ->
                activeRecognizer = recognizer
                finish(run, recognizer, decodeLoop(run, recognizer))
            }
            return decoded
        } finally {
            release(run, keepClips = decoded != null)
        }
    }

    /** The work files: a fresh run starts them empty, a resumed one truncates them to the checkpoint. */
    private fun openRun(prepared: Prepared): Run {
        val resumed = prepared.resumed
        val files = writing { storage.workFiles(noteId) }
        if (resumed == null) {
            files.encodedAudio.delete()
            files.clips.delete()
        }
        val clips = writing { PcmFile(files.clips, deleteOnClose = false) }
        var run: Run? = null
        try {
            resumed?.let { writing { clips.truncate(it.clipSamples) } }
            val opus = isOpus(prepared.audioFile)
            run = Run(
                prepared = prepared,
                clips = clips,
                files = files,
                sealAudio = if (opus) prepared.audioFile else files.encodedAudio,
                speakerPrefix = resumed?.speakerPrefix ?: env.speakerPrefix(),
                began = env.nanoTime() - (resumed?.elapsedMs ?: 0L) * NANOS_PER_MS,
            )
            run.printsReady = models.ready(ModelPart.VOICES)
            current = run
            return run
        } finally {
            if (run == null) clips.close()
        }
    }

    /** Step 3: draft names, encoder and diarizer state. */
    private fun restore(run: Run) {
        val resumed = run.resumed
        // Every run, fresh or resumed, starts with naming open (0.1.0 `draftNamingOpen = true`).
        writing { storage.openNames(noteId) }
        if (resumed == null) {
            // A fresh run starts with no draft names (0.1.0); there are no words yet that the user could have named.
            val generation = run.prepared.generation
            writing { storage.mutateNames(noteId) { CheckpointNames(emptyMap(), emptyMap(), generation = generation) } }
        } else if (resumed.origin == CheckpointOrigin.PRECOMPUTE) {
            // Precomputation ran during capture with no user edits; align names generation with the post-Stop run.
            val generation = run.prepared.generation
            writing {
                storage.mutateNames(noteId) { current ->
                    if (current.labels.isEmpty() && current.merges.isEmpty() && current.remembered.isEmpty()) {
                        current.copy(generation = generation)
                    } else {
                        current
                    }
                }
            }
        }
        if (run.sealAudio != run.prepared.audioFile) {
            run.encoder = writing { engines.encoders.open(run.sealAudio, resumed?.encoder) }
        }
        run.speakerFailure = resumed?.speakerFailure ?: !models.ready(ModelPart.SPEAKERS)
        run.previousSaved = resumed?.doneMs ?: -1L
        resumed?.diarizer?.let { restoreSpeakers(run, it) }
        val restored = resumed?.let {
            JobEvent.Restored(it.doneMs, it.durationMs, it.recognition.chunks.words, it.elapsedMs)
        }
        val speakers = !run.speakerFailure
        // A diarizer restored from the checkpoint has turns, so matching can run even after an earlier failure.
        val matching = run.printsReady && (speakers || run.diarizer != null)
        val lowMemory = run.prepared.lowMemory
        emit(JobEvent.Started(run.initialTotalMs, restored, speakers, run.printsReady, lowMemory, matching))
    }

    /** A resume must restore this exact state, even if it ends without decoding another word. */
    private fun restoreSpeakers(run: Run, saved: DiarizerState) {
        if (speechModel != SpeechModel.COHERE_NANO || run.speakerFailure || run.prepared.lowMemory) {
            run.diarizer = newDiarizer(saved)
            return
        }
        val factory = engines.diarizers
        if (!factory.duringWords) {
            run.diarizer = factory.open(saved)
            return
        }
        val started = bestEffort("Could not start speaker restore", false) {
            val worker = SpeakerWorker().also { run.speakerWorker = it }
            worker.load { factory.openBesideWords(saved) }
            true
        }
        if (!started) run.diarizer = factory.openBesideWords(saved)
    }

    /** Join outside the fallback for a failed speaker window. A bad checkpoint must still fail the resume. */
    private fun awaitSpeakerRestore(run: Run) {
        if (run.diarizer != null || run.resumed?.diarizer == null) return
        val worker = checkNotNull(run.speakerWorker)
        worker.take()
        run.diarizer = checkNotNull(worker.takeLoaded())
    }

    private fun callbacks(run: Run, worker: Job, onCheckpoint: () -> Unit): Recognizer.Callbacks {
        val checkProgress = env.progressLimit(speechModel)
        return Recognizer.Callbacks(
            cancellationJob = worker,
            noteId = noteId,
            checkReplayActive = {
                checkActive()
                if (stopReason.get() != null) throw ProcessingPaused()
            },
            onChunk = { chunk, startMs, words -> onWindow(run, chunk, startMs, words) },
            onStage = { startMs, endMs, loading ->
                checkActive()
                emit(JobEvent.StageChanged(if (loading) Stage.PREPARING else Stage.WORDS, startMs, endMs))
            },
            onProgress = { progress ->
                checkActive()
                awaitSpeakerRestore(run)
                checkProgress(progress.words)
                emit(JobEvent.WindowDone(progress.doneMs, progress.totalMs, progress.words))
            },
            onCheckpoint = onCheckpoint,
            onTrack = { run.track = it },
            speakersReady = { index ->
                // Until the worker joins, use the same cursor it is restoring.
                val position = run.diarizer?.trackSamples ?: run.resumed?.diarizer?.trackSamples
                run.speakerFailure || checkNotNull(run.track).hasSpeakerAudio(index, position)
            },
            onAudio = { audio, startMs -> startSpeakers(run, audio, startMs) },
            loadSpeakers = { bestEffort("Could not start speaker setup", Unit) { loadSpeakers(run) } },
        )
    }

    /**
     * Step 4: streams the audio into the encoder and the recognizer. After each sample block that completed a window,
     * and at a stop once a window is done, the checkpoint is saved; a stop then ends the run. Returns the decoded
     * duration.
     */
    private fun decodeLoop(run: Run, recognizer: Recognizer): Long {
        recognizer.totalMs = run.initialTotalMs
        return reading { decodeAudio(run, recognizer) }
    }

    private fun decodeAudio(run: Run, recognizer: Recognizer): Long {
        val startSample = run.resumed?.positionSamples ?: 0L
        var skippingPrefix = startSample > 0L
        checkPrefixSkipActive(skippingPrefix)
        val replay = recognizer.replay
        val accept: (FloatArray, Int) -> Unit = { samples, count ->
            if (count > 0) skippingPrefix = false
            acceptAudio(run, recognizer, samples, count)
        }
        val duration = engines.audio.withOpusImport(run.opusImport).stream(
            run.prepared.audioFile,
            replay?.startFor(startSample) ?: startSample,
            { samples, count ->
                checkActive()
                writing {
                    if (replay == null) accept(samples, count) else replay.accept(samples, count, accept)
                }
            },
        ) { readMs, totalMs ->
            checkPrefixSkipActive(skippingPrefix)
            reportReading(run, readMs, totalMs, recognizer)
        }
        replay?.requireComplete()
        return duration
    }

    private fun acceptAudio(run: Run, recognizer: Recognizer, samples: FloatArray, count: Int) {
        run.encoder?.accept(samples, count)
        recognizer.accept(samples, count)
        val stopping = stopReason.get() != null
        // No checkpoint before the first window is done: a stop then leaves none ("Paused before any words").
        val progressed = recognizer.doneMs > maxOf(run.previousSaved, 0L)
        if (progressed || (stopping && recognizer.doneMs > 0L)) saveCheckpoint(run, recognizer)
        if (stopping) throw ProcessingPaused()
    }

    private fun checkPrefixSkipActive(skippingPrefix: Boolean) {
        checkActive()
        if (skippingPrefix && stopReason.get() != null) throw ProcessingPaused()
    }

    private fun reportReading(run: Run, readMs: Long, totalMs: Long?, recognizer: Recognizer) {
        checkActive()
        totalMs?.let {
            requireUser(it <= env.maxDurationMs, Failure.LONG)
            recognizer.totalMs = it
        }
        val now = env.nanoTime()
        if (now - run.lastReading >= READING_INTERVAL_NS) {
            run.lastReading = now
            val knownTotal = totalMs
                ?: recognizer.totalMs.takeIf { it > 0 }
                ?: run.initialTotalMs.takeIf { it > 0 }
            emit(JobEvent.Reading(readMs, knownTotal))
        }
    }

    /** Step 4, per window: starts Sortformer beside the recognizer when the phone allows it. [onWindow] takes the turns. */
    private fun startSpeakers(run: Run, audio: PcmAudio, startMs: Long) {
        if (run.speakerFailure || run.track != null || !engines.diarizers.duringWords) return
        val worker = run.speakerWorker ?: SpeakerWorker().also { run.speakerWorker = it }
        worker.start { openDiarizer(run).process(audio, startMs, speechModel.overlappingWindows) }
    }

    /** Load only the model. The first closed span still has to wait for the full speaker window. */
    private fun loadSpeakers(run: Run) {
        if (run.speakerFailure || run.resumed != null || run.diarizer != null) return
        if (run.track == null || run.speakerWorker != null || !engines.diarizers.duringWords) return
        val worker = SpeakerWorker().also { run.speakerWorker = it }
        worker.load {
            // A failed attempt here must not leave the whole note with one speaker. Let the usual
            // first window try again, with the current thread policy. Stops and memory errors still propagate.
            bestEffort("Could not prepare speaker model", null) {
                if (engines.diarizers.duringWords) engines.diarizers.openBesideWords(null) else null
            }
        }
    }

    private fun openDiarizer(run: Run) = run.diarizer ?: newDiarizer(null).also { run.diarizer = it }

    /** Whistle always takes turns. The other models can recognize while the speakers are found. */
    private fun newDiarizer(restored: DiarizerState?): StreamingDiarizer {
        val besideWords = speechModel != SpeechModel.INCLUDED && engines.diarizers.duringWords
        return engines.diarizers.run { if (besideWords) openBesideWords(restored) else open(restored) }
    }

    /**
     * Step 4, per window: Sortformer, word assignment, the clip cache and live voice matching. Telling speakers apart
     * is best effort: a failure gives every later word one voice (Failure.SPEAKERS degrades, never fails the job).
     * The windows before the failure keep their speakers, as in 0.1.0: the seal still records
     * `x-speakerDiarization`, and matching runs on their clips. So `speakersSeparated = false` follows only from a
     * failure at the first window (no turns). This is a deliberate choice: the earlier speakers and their draft names
     * stay.
     */
    private fun onWindow(run: Run, chunk: PcmAudio, startMs: Long, words: Transcript): Transcript {
        checkActive()
        awaitSpeakerRestore(run)
        checkActive()
        if (run.speakerFailure) return oneVoice(run, words)
        return try {
            emit(JobEvent.StageChanged(Stage.SPEAKERS, startMs, startMs + chunk.durationMs))
            val ready = run.speakerWorker?.take()
            checkActive()
            if (run.diarizer == null) run.diarizer = run.speakerWorker?.takeLoaded()
            val diarizer = openDiarizer(run)
            val overlapping = speechModel.overlappingWindows
            val speakers = run.trackSpeakers ?: run.track?.let { TrackSpeakers(it, diarizer) }.also { run.trackSpeakers = it }
            val found = ready ?: speakers?.window(chunk, startMs, ::checkActive)
                ?: diarizer.process(chunk, startMs, overlapping)
            val assigned = if (found.isEmpty()) {
                oneVoice(run, words).words
            } else {
                Diarization.assign(words.words, found, run.speakerPrefix, stableIds = true)
            }
            if (run.printsReady) run.clipCache.accept(chunk, found, assigned, startMs, overlapping)
            matchLive(run)
            words.copy(words = assigned)
        } catch (
            @Suppress("TooGenericExceptionCaught") // 0.1.0: any diarizer failure degrades to one voice
            error: Exception,
        ) {
            rethrowStop(error)
            run.speakerFailure = true
            env.warn("Incremental speakers unavailable", error)
            emit(JobEvent.SpeakersUnavailable)
            oneVoice(run, words)
        }
    }

    /**
     * Live voice matching for the speakers with at least 4 s of clips and 10 s more than at the last try, skipping
     * speakers with a CONFIRMED match or a user label. Rejected voices are excluded. The voices are read again after
     * the prints, so a person forgotten during the run is not matched again. The result goes through the `applyLive`
     * reducer, which re-checks the current names, so a "Not Luca" made meanwhile is never undone.
     */
    private fun matchLive(run: Run) {
        if (!run.printsReady) return
        val names = storage.names(noteId).get()
        val windows = SpeakerMerges.windows(run.clipCache.windows, names.merges)
        run.livePrints.keys.retainAll(windows.keys)
        val pending = windows.filter { (id, spans) -> names.openForLive(id) && liveDue(run, id, spans) }
        if (pending.isEmpty()) return
        bestEffort("Live voice matching unavailable", Unit) {
            if (people(run.prepared).voices.isEmpty()) return@bestEffort
            engines.prints.compute(run.clips, pending) { checkActive() }.forEach { (id, print) ->
                run.liveAttempts[id] = print.second
                run.livePrints[id] = print.first
            }
            val open = run.livePrints.filterKeys(names::openForLive)
            val baseThresholds = Voiceprints.THRESHOLDS.getValue(JobProvenance.PRINT_MODEL)
            val thresholds = if (autoNameVoices) baseThresholds else baseThresholds.copy(auto = Float.POSITIVE_INFINITY)
            val excluded = names.excluded(open.keys)
            val people = people(run.prepared)
            val matches = VoiceMatcher.match(open, people.voices, JobProvenance.PRINT_MODEL, thresholds, excluded)
            storage.mutateNames(noteId) { it.applyLive(matches, people.names) }
        }
    }

    /**
     * The voices to match against now: the saved people as they are now (a Forget during the run removes a person, a
     * rename gives the new name), none of them when "Forget everyone" changed the generation since step 1, and the
     * note-local voices of step 1. Blocking.
     */
    private fun people(prepared: Prepared): People {
        val saved = if (voices.generationBlocking() == prepared.generation) voices.peopleBlocking() else emptyList()
        return People(saved + prepared.noteVoices)
    }

    /** [people] for the final match and labels; a failed read gives no voices ("Speaker N"), never a failed job. */
    private fun savedVoices(prepared: Prepared): People =
        bestEffort("Could not read the saved voices", People.NONE) { people(prepared) }

    private fun liveDue(run: Run, id: String, spans: List<PrintWindow>): Boolean {
        val seconds = spans.sumOf { it.endSample - it.startSample }.toDouble() / Limits.ASR_RATE
        val attempted = run.liveAttempts[id] ?: 0.0
        return seconds >= LIVE_MIN_SECONDS && (attempted == 0.0 || seconds >= attempted + LIVE_STEP_SECONDS)
    }

    /** Step 4e: the clips and the encoded audio are fsynced before the checkpoint that counts them is written. */
    private fun saveCheckpoint(run: Run, recognizer: Recognizer) {
        awaitSpeakerRestore(run)
        writing { env.syncFile(run.files.clips) { run.clips.sync() } }
        val audio = run.prepared.audioFile
        val signature = CheckpointState.signature(audio)
        val state = writing { checkpointState(run, recognizer, audio.name, signature) }
        writing { storage.saveCheckpoint(noteId, state) }
        run.previousSaved = recognizer.doneMs
        emit(JobEvent.Checkpointed(recognizer.doneMs))
    }

    /** The checkpoint of [recognizer]'s position; reading the encoder state fsyncs `audio.opus.part`. */
    private fun checkpointState(run: Run, recognizer: Recognizer, source: String, signature: String) =
        CheckpointState(
            source = source,
            signature = signature,
            model = speechModel.identity,
            speakers = ModelCatalog.diarizationModel.sha256,
            recognition = recognizer.checkpoint().withOpusImport(run.opusImport.native),
            encoder = run.encoder?.checkpoint(),
            diarizer = run.diarizer?.checkpoint(),
            speakerPrefix = run.speakerPrefix,
            speakerFailure = run.speakerFailure,
            clipSamples = run.clips.sampleCount,
            voiceClips = CheckpointState.voiceClips(run.clipCache.checkpoint()),
            positionSamples = recognizer.positionSamples,
            doneMs = recognizer.doneMs,
            durationMs = recognizer.totalMs,
            elapsedMs = (env.nanoTime() - run.began) / NANOS_PER_MS,
        )

    /** Step 5: the last partial window, the final (complete) checkpoint, then the end of the Opus stream. */
    private fun finish(run: Run, recognizer: Recognizer, durationMs: Long): Decoded {
        requireUser(durationMs >= MIN_DURATION_MS, Failure.SHORT)
        val transcript = recognizer.finish(durationMs)
        val inferenceMs = recognizer.inferenceMs
        saveCheckpoint(run, recognizer)
        finishing = true
        checkActive()
        run.encoder?.let {
            writing { it.finish() }
            it.close()
        }
        val analysis = run.diarizer?.let { SpeakerAttribution.Analysis(it.turns, it.elapsedMs, it.reportedThreads) }
        val followedTrack = run.diarizer?.let(FollowedTrack::of) ?: FollowedTrack.NONE
        return Decoded(run, transcript, inferenceMs, recognizer.segmentation, analysis, followedTrack)
    }

    private fun release(run: Run, keepClips: Boolean) {
        try {
            run.encoder?.close()
        } finally {
            try {
                releaseSpeakers(run)
            } finally {
                if (!keepClips) run.clips.close()
            }
        }
    }

    /** The speaker worker first: a cancelled run can leave it inside a call on the diarizer. */
    private fun releaseSpeakers(run: Run) {
        try {
            run.speakerWorker?.close()
        } finally {
            run.diarizer?.close()
        }
    }

    // Steps 6 to 8 ----------------------------------------------------------------------------------------------

    /**
     * Step 6: closes naming and applies the draft merges; builds the recognition and diarization records. The
     * diarization record is kept when the diarizer failed after some windows (0.1.0): those words were told apart.
     */
    private fun attribute(decoded: Decoded): Draft {
        checkActive()
        val names = storage.closeNames(noteId)
        // D47 quote pairing runs at write time on the final speaker runs, after the recognizer's language label
        // (zirmeto-ux TRANSCRIPTION-PARITY.md section 4.3, Stage 6).
        val transcript = QuotePairing.apply(SpeakerMerges.apply(decoded.transcript, names.merges))
        val analysis = decoded.analysis
        checkActive()
        val recognitionProfile = CohereFinalProfile.VAD_FINAL.takeIf { speechModel == SpeechModel.COHERE_NANO }
        val recognition = JobProvenance.recognition(
            transcript.language,
            decoded.inferenceMs,
            decoded.segmentation,
            decoded.run.resumed?.doneMs ?: 0L,
            speechModel,
            recognitionProfile,
        )
        val diarization = if (analysis == null || analysis.turns.isEmpty() || transcript.words.isEmpty()) {
            null
        } else {
            JobProvenance.diarization(transcript.words, analysis, recognition, speechModel, decoded.followedTrack)
        }
        checkActive()
        val matching = diarization != null && decoded.run.printsReady
        emit(JobEvent.NamingClosed(matching))
        return Draft(names, transcript, recognition, diarization, matching)
    }

    /**
     * Step 7: one print per speaker (draft merges applied) and `VoiceMatcher.match` against the saved voices as they
     * are now and the note-local voices, rejected voices excluded. Best effort: any failure keeps "Speaker N".
     */
    private suspend fun matchVoices(prepared: Prepared, decoded: Decoded, draft: Draft): Matched {
        val run = decoded.run
        if (!draft.matching) return Matched.NONE
        emit(JobEvent.StageChanged(Stage.MATCHING))
        val windows = SpeakerMerges.windows(run.clipCache.windows, draft.names.merges)
        val computed = try {
            bestEffort("Voiceprints failed", emptyMap()) {
                NativeBudget.withBudget { onInference { engines.prints.compute(run.clips, windows) { checkActive() } } }
            }
        } catch (error: OutOfMemoryError) {
            env.warn("Voiceprints failed", error)
            emptyMap()
        }
        onInference { checkActive() }
        val thresholds = Voiceprints.THRESHOLDS.getValue(JobProvenance.PRINT_MODEL)
        val embeddings = computed.mapValues { it.value.first }
        val excluded = draft.names.excluded(computed.keys)
        val people = withContext(env.io) { savedVoices(prepared) }
        val rawMatches = VoiceMatcher.match(embeddings, people.voices, JobProvenance.PRINT_MODEL, thresholds, excluded)
        val matches = if (autoNameVoices) {
            rawMatches
        } else {
            rawMatches.mapValues { (_, match) ->
                if (match.state == Match.State.AUTO && !prepared.carriesIdentity(match.voiceId)) {
                    match.copy(state = Match.State.SUGGESTED)
                } else {
                    match
                }
            }
        }
        return Matched(computed, matches)
    }

    /**
     * Step 8: the shown label of each speaker: the draft name, else the AUTO match's name, else the placeholder. An
     * AUTO match counts only while its voice is in [names] (the voices as they are at the seal).
     */
    private fun labels(draft: Draft, matched: Matched, names: Map<String, String>): Map<String, String> {
        return draft.transcript.words.map { it.speaker }.distinct().mapIndexed { index, id ->
            val automatic = matched.matches[id]?.takeIf { it.state == Match.State.AUTO }?.let { names[it.voiceId] }
            id to (draft.names.labels[id] ?: automatic ?: env.placeholderLabel(index + 1))
        }.toMap()
    }

    /** The record sealed into the document, with `x-speakerIdentification` when prints could run. */
    private fun provenance(decoded: Decoded, draft: Draft, matched: Matched, names: Map<String, String>): JSONObject {
        val diarization = draft.diarization
        if (diarization != null && decoded.run.printsReady) {
            val prints = matched.prints.mapValues { it.value.first.size }
            val identification = JobProvenance.identification(prints, matched.matches, names)
            diarization.put("x-speakerIdentification", identification)
        }
        return JobProvenance.sealed(diarization ?: draft.recognition, draft.names.merges)
    }

    // Step 9 ----------------------------------------------------------------------------------------------------

    /**
     * Step 9: seals into `work/sealed.opus` (never `document.opus`) while holding the note's lock, re-reading the
     * existing document and the title under it. Only an `ok` document gets a new variant; a STALE_AUDIO,
     * INVALID_METADATA or UNREADABLE document is replaced by a fresh one over the same audio, without its old Zirmeto
     * tags but with its manifest's `x` (D53.2), and any other state is refused ([requireReplaceable]). `ZirmetoDocument.create`
     * verifies the written file; the job fsyncs it, saves the pending prints (or deletes an older pending file when
     * there are none), then writes the marker. A stop or a failure before the marker deletes the sealed file and keeps
     * the checkpoint.
     */
    private fun seal(prepared: Prepared, decoded: Decoded, draft: Draft, matched: Matched): Sealed {
        checkActive()
        val names = savedVoices(prepared).names
        val labels = labels(draft, matched, names)
        val processing = provenance(decoded, draft, matched, names)
        emit(JobEvent.StageChanged(Stage.SAVING))
        val target = storage.sealTarget(noteId)
        var marked = false
        try {
            val document = storage.withNoteLockBlocking(noteId) {
                val current = storage.existingDocumentBlocking(noteId)?.also(::requireReplaceable)
                val existing = current?.takeIf(::extendable)
                val title = storage.titleBlocking(noteId)
                val audio = if (existing == null) freshAudio(decoded.run, target) else decoded.run.sealAudio
                // A fresh document keeps the `x` of the one it replaces, notes included (D53.2): never dropped.
                val extensions = if (existing == null) current?.manifest?.opt("x") else null
                requireSpace(target, audio.length())
                val start = if (current == null || existing != null) storage.recordedAtUtcBlocking(noteId) else null
                val storedMoments = storage.momentsBlocking(noteId)
                ZirmetoDocument.create(
                    audio,
                    draft.transcript,
                    title,
                    processing,
                    existing,
                    labels,
                    target,
                    extensions,
                    recordedAtUtc = start,
                    colourIndices = speakerSlotsForRun(
                        existing,
                        decoded.transcript.words,
                        draft.names,
                        matched.matches,
                        voices.noteVoicesBlocking(noteId),
                    ),
                    moments = storedMoments.takeIf { it.isNotEmpty() || current?.markedMoments?.isNotEmpty() == true },
                    writingDown = cohereWritingDown(decoded, draft, labels.size),
                    clearCohereWritingDown = speechModel != SpeechModel.COHERE_NANO,
                )
            }
            env.syncFile(target) { sync(target) }
            val variant = document.defaultId
            val prints = matched.pending()
            if (prints.isNotEmpty() && variant != null) {
                voices.savePendingBlocking(noteId, variant, JobProvenance.PRINT_MODEL, prints, prepared.generation)
            } else {
                // A pending file from an earlier run that never adopted must not reach this adopt.
                voices.discardPendingBlocking(noteId)
            }
            if (stopReason.get() != null) throw ProcessingPaused()
            checkActive()
            storage.markSealedBlocking(noteId, document)
            marked = true
        } finally {
            if (!marked) storage.discardSealedBlocking(noteId)
        }
        return Sealed(labels, draft.names)
    }

    private fun cohereWritingDown(decoded: Decoded, draft: Draft, speakersFound: Int): WritingDownFacts? =
        if (speechModel == SpeechModel.COHERE_NANO) {
            WritingDownFacts(
                wallDurationMs = ((env.nanoTime() - decoded.run.began) / NANOS_PER_MS).coerceAtLeast(0L),
                resumed = decoded.run.resumed != null,
                recognitionProfile = CohereFinalProfile.VAD_FINAL,
                transcriptStyle = style,
                diarizationRan = draft.diarization != null,
                speakersFound = speakersFound,
                diarizationFailed = decoded.run.speakerFailure && models.ready(ModelPart.SPEAKERS),
            )
        } else {
            null
        }

    // Step 10 ---------------------------------------------------------------------------------------------------

    /**
     * Step 10: installs the sealed document. A stop that came after the marker still pauses: the sealed file goes,
     * the complete checkpoint stays. Once adopt starts it runs to its end ([NonCancellable]). A failed adopt ends
     * [JobOutcome.AdoptPending], never Failed: the marker and the sealed file stay for the coordinator (section 5.3).
     */
    private suspend fun adopt(sealed: Sealed, began: Long): JobOutcome {
        if (stopReason.get() != null) {
            withContext(env.io) { storage.discardSealedBlocking(noteId) }
            throw ProcessingPaused()
        }
        currentCoroutineContext().ensureActive()
        val finalizationMs = (env.nanoTime() - began) / NANOS_PER_MS
        val adoption = Adoption(sealed.labels, sealed.names.remembered, sealed.names.generation, finalizationMs)
        adopting = true
        return withContext(NonCancellable + env.io) {
            try {
                storage.adopt(noteId, adoption)
                JobOutcome.Done
            } catch (
                @Suppress("TooGenericExceptionCaught") // any adopt failure leaves an adoptable marker
                error: Exception,
            ) {
                env.warn("Adopt failed; the sealed document waits for the next try", error)
                JobOutcome.AdoptPending
            }
        }
    }

    /**
     * The audio of a fresh seal: the seal audio itself, or, when it carries Zirmeto tags (the `document.opus` of a
     * document that is not `ok`), a copy in `work/` with every `ZIRMETO_*` tag removed, packet for packet. The old
     * transcript bodies must not stay beside the new ones.
     */
    private fun freshAudio(run: Run, target: File): File {
        val audio = run.sealAudio
        val copy = run.files.encodedAudio
        // The re-encode of a non-Opus source is written by the job and has no Zirmeto tags.
        val comments = if (audio == copy) emptyList() else tags(audio)
        if (comments.none(::isZirmetoTag)) return audio
        requireSpace(target, 2 * audio.length())
        OggOpus.rewrite(audio, ZirmetoDocument.tagsPacket(comments.filterNot(::isZirmetoTag)), copy)
        return copy
    }

    private fun tags(audio: File): List<String> =
        audio.inputStream().buffered().use { ZirmetoDocument.readComments(OggOpus.headers(it).second) }

    private fun requireSpace(target: File, bytes: Long) {
        val space = target.absoluteFile.parentFile?.usableSpace ?: 0L
        requireUser(space >= bytes + Limits.MIN_FREE_BYTES, Failure.SPACE)
    }

    // Helpers ---------------------------------------------------------------------------------------------------

    private suspend fun <T> onInference(block: () -> T): T = runInterruptible(env.inference, block)

    /** The word body of [words] fits the format code; else the job ends with `Failure.LONG`. */
    private fun requireWordsFit(words: List<Word>) =
        requireUser(WordBodyBudget.bytes(words) <= env.maxBodyBytes, Failure.LONG)

    /**
     * Runs a write to the work files. An IOException there is SPACE when `work/` is low on space, else SAVE; only
     * reading the audio gives OPEN.
     */
    private inline fun <T> writing(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        env.warn("Could not write the work files", error)
        throw UserFacingException(writeFailure()).apply { initCause(error) }
    }

    /** Runs the read of the note's audio: an IOException there is OPEN ("couldn't open the audio"). */
    private inline fun <T> reading(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        env.warn("Could not read the audio", error)
        throw UserFacingException(Failure.OPEN).apply { initCause(error) }
    }

    /** SPACE when `work/` is low on space, else SAVE. */
    private fun writeFailure(): Failure {
        val free = storage.sealTarget(noteId).absoluteFile.parentFile?.usableSpace ?: 0L
        return if (free < Limits.MIN_FREE_BYTES) Failure.SPACE else Failure.SAVE
    }

    private fun emit(event: JobEvent) {
        channel.trySend(event)
    }

    /** Cancellation is an interrupt; a stop counts here only once the decode is complete (0.1.0 `checkActive`). */
    private fun checkActive() {
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
        if (finishing && stopReason.get() != null) throw ProcessingPaused()
    }

    /** Runs [block]; a failure is logged and gives [fallback], except a cancellation or a stop. */
    private inline fun <T> bestEffort(what: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (
        @Suppress("TooGenericExceptionCaught") // best effort, as 0.1.0: any failure keeps the transcript unchanged
        error: Exception,
    ) {
        rethrowStop(error)
        env.warn(what, error)
        fallback
    }

    private fun rethrowStop(error: Exception) {
        val cancelled = error is InterruptedException ||
            (error is UserFacingException && error.failure == Failure.CANCELLED)
        if (cancelled) throw UserFacingException(Failure.CANCELLED).apply { initCause(error) }
        if (error is CancellationException || error is ProcessingPaused) throw error
    }

    private suspend fun outcomeOf(error: Exception): JobOutcome {
        val cancelled = !currentCoroutineContext().isActive ||
            (error is UserFacingException && error.failure == Failure.CANCELLED) ||
            (error is CancellationException && stopReason.get() == null)
        return when {
            cancelled -> JobOutcome.Cancelled
            error is RecognitionCheckpointMismatch -> JobOutcome.Failed(JobFailure.CheckpointMismatch)
            error is DocumentRefusal -> JobOutcome.Failed(JobFailure.DocumentRefused(error.state))
            error is ProcessingPaused || error is CancellationException ->
                JobOutcome.Paused(stopReason.get() ?: PauseReason.USER)
            error is UserFacingException -> JobOutcome.Failed(JobFailure.Processing(error.failure))
            // The audio read maps its own IOException to OPEN ([reading]); any other is the note's files or names.
            error is IOException -> {
                env.warn("Transcription I/O failed", error)
                JobOutcome.Failed(JobFailure.Processing(writeFailure()))
            }
            else -> {
                env.warn("Transcription failed", error)
                JobOutcome.Failed(JobFailure.Processing(Failure.UNKNOWN))
            }
        }
    }

    private fun oneVoice(run: Run, words: Transcript) =
        words.copy(words = words.words.map { it.copy(speaker = "${run.speakerPrefix}1") })

    // State shared by the steps -----------------------------------------------------------------------------------

    /**
     * What step 1 found. [noteVoices] are the note-local voices of a Transcribe again; the saved voices are read again
     * at each match ([people]). [knownMs] is the row's duration, when known.
     */
    private class Prepared(
        val resumed: CheckpointState?,
        val audioFile: File,
        val noteVoices: List<Voice>,
        val carriedVoiceIds: Set<String>,
        val generation: Long,
        val knownMs: Long?,
        val lowMemory: Boolean,
    ) {
        fun carriesIdentity(voiceId: String): Boolean =
            voiceId.startsWith(CheckpointNames.NOTE_VOICE_PREFIX) || voiceId in carriedVoiceIds

        fun withoutResume(): Prepared = Prepared(
            resumed = null,
            audioFile = audioFile,
            noteVoices = noteVoices,
            carriedVoiceIds = carriedVoiceIds,
            generation = generation,
            knownMs = knownMs,
            lowMemory = lowMemory,
        )
    }

    /** The voices one match runs against, and their names by voice id. */
    private class People(val voices: List<Voice>) {
        val names: Map<String, String> = voices.associate { it.id to it.name }

        companion object {
            val NONE = People(emptyList())
        }
    }

    /**
     * One run's work files and native state, confined to the inference thread. Only [diarizer] is shared: between
     * [startSpeakers] and the [SpeakerWorker.take] of [onWindow] it belongs to the speaker worker.
     */
    private class Run(
        val prepared: Prepared,
        val clips: PcmFile,
        /** `audio.opus.part` (the re-encode, or for an Ogg Opus source the [freshAudio] copy) and `clips.pcm`. */
        val files: WorkFiles,
        /** The audio the seal packages: the note's Ogg Opus file, or `work/audio.opus.part` for any other source. */
        val sealAudio: File,
        val speakerPrefix: String,
        /** [JobEnvironment.nanoTime] at the start, minus the checkpoint's elapsed time. */
        val began: Long,
    ) {
        /** The voiceprint model is installed: clips are kept and voices matched. */
        var printsReady = false
        val resumed: CheckpointState? get() = prepared.resumed
        val opusImport = OpusImport(resumed?.recognition?.nativeOpusImport)

        /** The selected voice clips in [clips], restored from the checkpoint on a resume. */
        val clipCache = VoiceClipCache(clips, resumed?.voiceClips?.let(CheckpointState::json))

        /** The length progress starts from: the checkpoint's, else the row's, else unknown (0). */
        val initialTotalMs: Long get() = resumed?.durationMs?.takeIf { it > 0 } ?: prepared.knownMs ?: 0L
        var encoder: OpusSink? = null

        /** Opened by [speakerWorker] or the inference thread, which waits for the worker before it reads this. */
        @Volatile var diarizer: StreamingDiarizer? = null
        var speakerWorker: SpeakerWorker? = null
        var track: SpeechTrack? = null
        var trackSpeakers: TrackSpeakers? = null
        var speakerFailure = false
        var previousSaved = -1L
        var lastReading = Long.MIN_VALUE / 2
        val livePrints = HashMap<String, FloatArray>()
        val liveAttempts = HashMap<String, Double>()
    }

    /** What steps 3 to 5 produced. [analysis] is null without a diarizer. */
    private class Decoded(
        val run: Run,
        val transcript: Transcript,
        val inferenceMs: Long,
        val segmentation: String,
        val analysis: SpeakerAttribution.Analysis?,
        val followedTrack: FollowedTrack,
    )

    /** Step 6: the closed names, the merged transcript and its provenance records. */
    private class Draft(
        val names: CheckpointNames,
        val transcript: Transcript,
        val recognition: JSONObject,
        val diarization: JSONObject?,
        /** Step 7 runs: a diarizer, a diarization record and the voiceprint model. */
        val matching: Boolean,
    )

    /** Step 7: the final prints and their raw matches (note-local voices included). */
    private class Matched(val prints: Map<String, ExtractedPrint>, val matches: Map<String, Match>) {
        /** The prints for `voices/pending/`: a match to a note-local voice is stored as no match. */
        fun pending(): Map<String, SpeakerPrint> = prints.mapValues { (id, print) ->
            val match = matches[id]?.takeUnless { it.voiceId.startsWith(CheckpointNames.NOTE_VOICE_PREFIX) }
            SpeakerPrint(print.first, print.second, match)
        }

        companion object {
            val NONE = Matched(emptyMap(), emptyMap())
        }
    }

    private class Sealed(val labels: Map<String, String>, val names: CheckpointNames)

    /** Transcribe again over a document in [state], which the job must not replace (features.md section 6). */
    private class DocumentRefusal(val state: DocumentState) : RuntimeException("Document is ${state.code}")

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val READING_INTERVAL_NS = 250_000_000L
        const val MIN_DURATION_MS = 200L
        const val LIVE_MIN_SECONDS = 4.0
        const val LIVE_STEP_SECONDS = 10.0

        /** Any header that does not read as Ogg Opus means "re-encode", as in the 0.1.0 document store. */
        @Suppress("TooGenericExceptionCaught", "SwallowedException")
        fun isOpus(file: File): Boolean = try {
            file.inputStream().use { OggOpus.headers(it) }
            true
        } catch (error: Exception) {
            false
        }

        /** Flushes the sealed file to disk before the marker that says it is complete. */
        fun sync(file: File) = RandomAccessFile(file, "rw").use { it.fd.sync() }

        /** Only an `ok` document takes a new variant (`ZirmetoDocument.create` refuses any other state). */
        fun extendable(document: ZirmetoDocument) = document.state == DocumentState.OK.code

        /**
         * The states that get a fresh document (features.md section 6, "Transcribe again"), plus plain audio, which has
         * no transcript to lose.
         */
        val REPLACEABLE = setOf(
            DocumentState.PLAIN_AUDIO,
            DocumentState.STALE_AUDIO,
            DocumentState.INVALID_METADATA,
            DocumentState.UNREADABLE,
        )

        /**
         * Refuses an UNVERIFIED or UNKNOWN_FORMAT document: it can not take a new variant, and the spec does not let a
         * fresh document drop its versions (0.1.0 refused every state but `ok`).
         */
        fun requireReplaceable(document: ZirmetoDocument) {
            val state = document.documentState
            if (state != DocumentState.OK && state !in REPLACEABLE) throw DocumentRefusal(state)
        }

        fun isZirmetoTag(comment: String) =
            ZirmetoDocument.isPortableTag(comment)
    }
}
