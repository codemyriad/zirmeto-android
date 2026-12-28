package io.codemyriad.zirmeto.recorder

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.ProcessingPaused
import io.codemyriad.zirmeto.core.audio.DecoderResampler
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.PcmFile
import io.codemyriad.zirmeto.core.checkpoint.CheckpointState
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.engine.job.JobEngines
import io.codemyriad.zirmeto.engine.job.JobEnvironment
import io.codemyriad.zirmeto.engine.job.JobStorage
import io.codemyriad.zirmeto.engine.job.JobVoices
import io.codemyriad.zirmeto.engine.job.LivePrecomputePipeline
import io.codemyriad.zirmeto.engine.job.ModelAccess
import io.codemyriad.zirmeto.engine.job.NativeBudget
import io.codemyriad.zirmeto.engine.job.OpusSink
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import io.codemyriad.zirmeto.engine.job.Recognizer
import io.codemyriad.zirmeto.engine.job.RecordingInference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Incrementally decodes and resamples a growing 16-bit PCM WAV file into 16 kHz mono blocks.
 *
 * Reads only the bytes already flushed to [file]. Header `data` chunk length is ignored so a WAV
 * whose size grows as chunks arrive over Bluetooth can be consumed ahead of its final header update.
 */
internal class StreamingWavPrefixReader(
    private val file: File,
    private val included: Boolean,
    private val startSample: Long = 0L,
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "r") },
) : AutoCloseable {
    class WavHeader(val sampleRate: Int, val channels: Int, val dataOffset: Long)

    var corrupt: Boolean = false
        private set
    var sampleRate: Int = 0
        private set
    var channels: Int = 0
        private set
    var dataOffset: Long = 0L
        private set
    val frameBytes: Int
        get() = BYTES_PER_SAMPLE * channels

    private var input: RandomAccessFile? = null
    private var closed = false
    private var headerReady = false
    private var nextByteOffset = 0L
    private var resampler: DecoderResampler? = null
    private var currentSink: ((FloatArray, Int) -> Unit)? = null
    private val block = ByteArray(READ_BLOCK_BYTES)
    private val mono = FloatArray(READ_BLOCK_BYTES / BYTES_PER_SAMPLE)

    fun poll(sink: (FloatArray, Int) -> Unit): Int =
        readyInput()?.let { readNextBlock(it, sink) } ?: 0

    @Suppress("ReturnCount") // Bounds and I/O guards return early with zero frames read.
    private fun readNextBlock(raf: RandomAccessFile, sink: (FloatArray, Int) -> Unit): Int {
        val read = try {
            val available = minOf(block.size.toLong(), raf.length() - nextByteOffset)
            if (available < frameBytes) return 0
            val want = available.toInt() / frameBytes * frameBytes
            raf.seek(nextByteOffset)
            raf.readFully(block, 0, want)
            want
        } catch (_: IOException) {
            return 0
        }
        nextByteOffset += read
        val count = read / frameBytes
        val buf = ByteBuffer.wrap(block, 0, read).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            var sum = 0f
            repeat(channels) { sum += buf.short / PCM_SCALE }
            mono[i] = sum / channels
        }
        currentSink = sink
        try {
            requireNotNull(resampler).push(mono, 0, count)
        } finally {
            currentSink = null
        }
        return count
    }

    private fun readyInput(): RandomAccessFile? {
        if (closed || corrupt) return null
        return try {
            val raf = input ?: openFile(file).also { input = it }
            raf.takeIf { headerReady || parseHeader(it, it.length()) }
        } catch (_: IOException) {
            null
        }
    }

    @Suppress("ReturnCount") // Validates RIFF/fmt/data framing and waits on incomplete prefix.
    private fun parseHeader(raf: RandomAccessFile, len: Long): Boolean {
        if (len < WAV_HEADER_BYTES) return false
        // A previous poll may have stopped halfway through a chunk or before the resume position.
        raf.seek(0)
        val riff = ByteArray(RIFF_HEADER_BYTES)
        raf.readFully(riff)
        val isWave = String(riff, 0, CHUNK_ID_BYTES, Charsets.US_ASCII) == "RIFF" &&
            String(riff, WAVE_ID_OFFSET, CHUNK_ID_BYTES, Charsets.US_ASCII) == "WAVE"
        if (!isWave) {
            corrupt = true
            return false
        }
        var foundRate = 0
        var foundChannels = 0
        while (raf.filePointer + CHUNK_HEADER_BYTES <= len) {
            val id = ByteArray(CHUNK_ID_BYTES).also(raf::readFully).toString(Charsets.US_ASCII)
            val size = Integer.reverseBytes(raf.readInt()).toLong() and UINT32_MASK
            val payloadOffset = raf.filePointer
            if (id == "fmt ") {
                if (size < FMT_MIN_BYTES || payloadOffset + FMT_MIN_BYTES > len) return false
                val format = java.lang.Short.reverseBytes(raf.readShort()).toInt() and UINT16_MASK
                foundChannels = java.lang.Short.reverseBytes(raf.readShort()).toInt() and UINT16_MASK
                foundRate = Integer.reverseBytes(raf.readInt())
                raf.skipBytes(FMT_BYTE_RATE_SKIP_BYTES)
                val bits = java.lang.Short.reverseBytes(raf.readShort()).toInt() and UINT16_MASK
                val validPcm = format == PCM_FORMAT && bits == BITS_PER_SAMPLE
                val validShape = foundChannels in 1..MAX_CHANNELS && foundRate in SAMPLE_RATE_MIN..SAMPLE_RATE_MAX
                if (!validPcm || !validShape) {
                    corrupt = true
                    return false
                }
            } else if (id == "data") {
                return initDataReader(foundRate, foundChannels, payloadOffset, len)
            }
            val nextChunk = payloadOffset + size + (size and 1L)
            if (nextChunk > len) return false
            raf.seek(nextChunk)
        }
        return false
    }

    private fun initDataReader(foundRate: Int, foundChannels: Int, payloadOffset: Long, len: Long): Boolean {
        var ready = false
        if (foundRate == 0) {
            corrupt = true
        } else {
            val seekFrame = (startSample * foundRate / Limits.ASR_RATE - foundRate).coerceAtLeast(0L)
            val initialFrame = if (included) 0L else seekFrame
            val startByte = payloadOffset + initialFrame * BYTES_PER_SAMPLE * foundChannels
            if (startByte <= len) {
                sampleRate = foundRate
                channels = foundChannels
                dataOffset = payloadOffset
                nextByteOffset = startByte
                resampler = DecoderResampler(
                    sampleRate,
                    initialFrame = initialFrame,
                    firstOutput = startSample,
                    included = included,
                ) { s, n -> currentSink?.invoke(s, n) }
                headerReady = true
                ready = true
            }
        }
        return ready
    }

    /** Flushes any buffered tail samples when the caller knows EOF has been reached (used in parity tests). */
    fun finish(sink: (FloatArray, Int) -> Unit) {
        if (!closed && !corrupt && headerReady) {
            currentSink = sink
            try {
                resampler?.finish()
            } finally {
                currentSink = null
            }
        }
    }

    override fun close() {
        closed = true
        currentSink = null
        input?.close()
        input = null
    }

    companion object {
        private const val WAV_HEADER_BYTES = 44L
        private const val RIFF_HEADER_BYTES = 12
        private const val CHUNK_HEADER_BYTES = 8L
        private const val CHUNK_ID_BYTES = 4
        private const val WAVE_ID_OFFSET = 8
        private const val FMT_MIN_BYTES = 16L
        private const val FMT_BYTE_RATE_SKIP_BYTES = 6
        private const val PCM_FORMAT = 1
        private const val BITS_PER_SAMPLE = 16
        private const val BYTES_PER_SAMPLE = 2
        private const val MAX_CHANNELS = 2
        private const val SAMPLE_RATE_MIN = 8000
        private const val SAMPLE_RATE_MAX = 96000
        private const val READ_BLOCK_BYTES = 64 * 1024
        private const val PCM_SCALE = 32768f
        private const val UINT32_MASK = 0xffffffffL
        private const val UINT16_MASK = 0xffff

        fun inspectHeader(file: File): WavHeader? = StreamingWavPrefixReader(file, included = false).use { reader ->
            if (reader.readyInput() == null) {
                null
            } else {
                WavHeader(reader.sampleRate, reader.channels, reader.dataOffset)
            }
        }
    }
}

/**
 * Best-effort head-start precomputation worker attached while [RecorderLiveTailer] streams an active
 * recorder `.wav` into a `.part` file. Persists durable checkpoints via [RecorderLivePrecomputeStore] so
 * progress survives Bluetooth disconnects, preemptions, and post-Stop reconnects.
 */
@Suppress("TooManyFunctions") // Stage/preflight/inference/install steps each stay single-purpose.
class RecorderLivePrecomputer(
    private val parts: Parts,
) : LivePrecomputeSession {
    /** Collaborators and gates for a [RecorderLivePrecomputer] run. */
    @Suppress("LongParameterList") // One seam per collaborator, matching RecordingPrecomputer.
    class Parts(
        val scope: CoroutineScope,
        val partFile: File,
        val stagingDir: File,
        val speechModel: SpeechModel,
        val models: ModelAccess,
        val engines: JobEngines,
        val env: JobEnvironment,
        val storage: JobStorage,
        val voices: JobVoices,
        val speakerPrefix: () -> String = env.speakerPrefix,
        val shouldContinue: () -> Boolean = { true },
        val canInstallBlocking: (String) -> Boolean = { true },
        val runWithPriority: (() -> Unit) -> Unit = { it() },
        val onCheckpointed: (Long) -> Unit = {},
        /** The provisional words up to a time (ms), on the inference thread, for the live transcript (D-1275). */
        val inference: () -> RecordingInference = { RecordingInference.DIARIZATION },
        val autoName: Boolean = true,
        val onWords: (doneMs: Long, words: List<Word>, labels: Map<String, String>) -> Unit = { _, _, _ -> },
        val deleteStaging: (File) -> Unit = { it.deleteRecursively() },
    )

    internal val stagingDir: File get() = parts.stagingDir

    private val allowed = AtomicBoolean(true)
    private val installing = AtomicBoolean(false)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    // A job counts as completed before its completion handlers run, so joining [worker] alone does not wait for a
    // discard's deletion. [stopped] completes only after the worker has finished and any discard requested by then
    // has deleted the staging directory; [lifecycle] serializes that deletion with a discard that arrives later.
    private val lifecycle = Any()
    private var workerDone = false // Guarded by lifecycle.
    private var discardRequested = false // Guarded by lifecycle.
    private val stopped = CompletableDeferred<Unit>()
    private val worker: Job = parts.scope.launch { runWorker() }.also { job ->
        job.invokeOnCompletion { onWorkerFinished() }
    }

    override val isActive: Boolean
        get() = allowed.get() && worker.isActive

    override fun onBytesAvailable(bytes: Long) {
        if (bytes > 0L && allowed.get()) {
            wakeups.trySend(Unit)
        }
    }

    /** Stops precomputation immediately without deleting staged progress until [finishAndInstall]. */
    fun preempt() {
        allowed.set(false)
        wakeups.trySend(Unit)
    }

    override suspend fun awaitStopped() {
        allowed.set(false)
        wakeups.trySend(Unit)
        joinStopped()
    }

    override suspend fun finishAndInstall(noteId: String) {
        installing.set(true)
        allowed.set(false)
        wakeups.trySend(Unit)
        joinStopped()
        RecorderLivePrecomputeStore.installIntoNote(
            noteId = noteId,
            partFile = parts.partFile,
            stagingDir = parts.stagingDir,
            speechModel = parts.speechModel,
            models = parts.models,
            storage = parts.storage,
            voices = parts.voices,
            env = parts.env,
            canInstallBlocking = parts.canInstallBlocking,
        )
    }

    override fun close() {
        if (installing.get()) return
        allowed.set(false)
        wakeups.trySend(Unit)
        worker.cancel()
    }

    /**
     * Stops the worker and removes its staging directory once the worker has stopped writing to it. Deleting the
     * directory right away could race a checkpoint that the cancelled worker is still saving. [awaitStopped],
     * [finishAndInstall] and [invokeOnStopped] wait for that deletion to finish, so a replacement worker over the same
     * staging directory never opens files this discard is still removing.
     */
    fun discard() {
        if (installing.get()) return
        close()
        synchronized(lifecycle) {
            if (discardRequested) return
            discardRequested = true
            // Once the worker has finished, delete here, under the lock that awaitStopped also takes.
            if (workerDone) parts.deleteStaging(parts.stagingDir)
        }
    }

    /** Runs [handler] once the worker has stopped and any discard deletion has finished. */
    fun invokeOnStopped(handler: () -> Unit) {
        stopped.invokeOnCompletion { handler() }
    }

    private fun onWorkerFinished() {
        try {
            synchronized(lifecycle) {
                workerDone = true
                if (discardRequested) parts.deleteStaging(parts.stagingDir)
            }
        } finally {
            stopped.complete(Unit)
        }
    }

    private suspend fun joinStopped() {
        worker.cancelAndJoin()
        stopped.await()
        // A discard that arrived after the worker finished deletes under the lock: wait for it to release.
        withContext(NonCancellable + parts.env.io) { synchronized(lifecycle) {} }
    }

    @Suppress("TooGenericExceptionCaught") // Strictly best-effort: never throw into Bluetooth sync or UI.
    private suspend fun runWorker() {
        try {
            if (!preflightOk()) return
            NativeBudget.withBudget { runUnderBudget() }
        } catch (_: OutOfMemoryError) {
            parts.env.warn("Live recorder precompute stopped on OOM", OutOfMemoryError())
        } catch (_: CancellationException) {
            // Expected on stop/preempt/close.
        } catch (_: ProcessingPaused) {
            // Yielded cleanly.
        } catch (error: Exception) {
            parts.env.warn("Live recorder precompute stopped cleanly", error)
        }
    }

    private suspend fun preflightOk(): Boolean {
        if (!parts.shouldContinue() || !allowed.get() || parts.env.lowMemory(null)) return false
        val ready = withContext(parts.env.io) {
            parts.speechModel == SpeechModel.INCLUDED ||
                (parts.speechModel.needsParakeet && parts.models.ready(ModelPart.SPEECH))
        }
        return ready && parts.shouldContinue() && allowed.get() && !parts.env.lowMemory(null)
    }

    private suspend fun runUnderBudget() {
        if (!checkActiveBool()) return
        val owned = AtomicReference<Session?>(null)
        try {
            val session = onInference { openSession(owned) }
            driveLoop(session)
        } finally {
            owned.getAndSet(null)?.let { session ->
                withContext(NonCancellable + parts.env.inference) { runCatching { session.close() } }
            }
        }
    }

    private suspend fun driveLoop(session: Session) {
        while (currentCoroutineContext().isActive && checkActiveBool() && !parts.env.lowMemory(null)) {
            val status = onPriorityInference { step(session) }
            when (status) {
                StepStatus.PROGRESSED -> Unit
                StepStatus.IDLE -> {
                    wakeups.receive()
                    if (!checkActiveBool()) return
                }
                StepStatus.STOP -> return
            }
        }
    }

    private fun openSession(owned: AtomicReference<Session?>): Session {
        val resumed = RecorderLivePrecomputeStore.loadStaged(
            partFile = parts.partFile,
            stagingDir = parts.stagingDir,
            speechModel = parts.speechModel,
            models = parts.models,
        )
        if (!parts.stagingDir.mkdirs() && !parts.stagingDir.isDirectory) {
            throw IOException("Cannot create live precompute staging directory ${parts.stagingDir}")
        }
        return if (resumed != null) {
            try {
                openSessionWithState(owned, resumed)
            } catch (_: RecognitionCheckpointMismatch) {
                RecorderLivePrecomputeStore.clearStagingFiles(parts.stagingDir)
                openSessionWithState(owned, null)
            }
        } else {
            RecorderLivePrecomputeStore.clearStagingFiles(parts.stagingDir)
            openSessionWithState(owned, null)
        }
    }

    private fun openSessionWithState(owned: AtomicReference<Session?>, resumed: CheckpointState?): Session {
        val audioFile = File(parts.stagingDir, RecorderLivePrecomputeStore.WORK_AUDIO_PART)
        val clipsFile = File(parts.stagingDir, RecorderLivePrecomputeStore.WORK_CLIPS)
        val clips = PcmFile(clipsFile, deleteOnClose = false)
        var reader: StreamingWavPrefixReader? = null
        var encoder: OpusSink? = null
        var pipeline: LivePrecomputePipeline? = null
        var session: Session? = null
        try {
            resumed?.let { clips.truncate(it.clipSamples) }
            reader = StreamingWavPrefixReader(
                parts.partFile,
                parts.speechModel == SpeechModel.INCLUDED,
                startSample = resumed?.positionSamples ?: 0L,
            )
            encoder = parts.engines.encoders.open(audioFile, resumed?.encoder)
            pipeline = LivePrecomputePipeline(
                speechModel = parts.speechModel,
                engines = parts.engines,
                env = parts.env,
                models = parts.models,
                voices = parts.voices,
                clips = clips,
                resumed = resumed,
                inference = parts.inference,
                autoName = parts.autoName,
                checkActive = ::checkActive,
                newSpeakerPrefix = parts.speakerPrefix,
            )
            val state = Session(
                reader = reader,
                encoder = encoder,
                clipsFile = clipsFile,
                clips = clips,
                pipeline = pipeline,
                wordLog = StagedWordLog(parts.stagingDir),
                previousSaved = resumed?.doneMs ?: -1L,
            )
            state.recognizer = parts.engines.recognizers.open(resumed?.recognition, pipeline.callbacks(parts.onWords))
            owned.set(state)
            session = state
            return state
        } finally {
            if (session == null) closePartial(encoder, reader, pipeline, clips)
        }
    }

    private fun step(session: Session): StepStatus {
        checkActive()
        if (session.reader.corrupt) return StepStatus.STOP
        val recognizer = requireNotNull(session.recognizer)
        val count = session.reader.poll { samples, n ->
            checkActive()
            session.encoder.accept(samples, n)
            recognizer.accept(samples, n)
            if (session.pipeline.shouldCheckpoint(recognizer.doneMs, session.previousSaved)) {
                captureSnapshot(session, recognizer)
            }
        }
        return when {
            !checkActiveBool() || session.reader.corrupt -> StepStatus.STOP
            count > 0 -> StepStatus.PROGRESSED
            else -> StepStatus.IDLE
        }
    }

    private fun captureSnapshot(session: Session, recognizer: Recognizer) {
        parts.env.syncFile(session.clipsFile) { session.clips.sync() }
        val snapshot = session.pipeline.checkpoint(recognizer, parts.partFile, encoder = session.encoder.checkpoint())
        RecorderLivePrecomputeStore.saveStaged(
            partFile = parts.partFile,
            stagingDir = parts.stagingDir,
            wordLog = session.wordLog,
            snapshot = snapshot,
            sampleRate = session.reader.sampleRate,
            channels = session.reader.channels,
            dataOffset = session.reader.dataOffset,
        )
        session.previousSaved = recognizer.doneMs
        parts.onCheckpointed(recognizer.doneMs)
    }

    private fun checkActive() {
        if (!checkActiveBool()) throw ProcessingPaused()
        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
    }

    private fun checkActiveBool(): Boolean = allowed.get() && parts.shouldContinue()

    private suspend fun <T> onInference(block: () -> T): T = runInterruptible(parts.env.inference) {
        block()
    }

    private suspend fun <T> onPriorityInference(block: () -> T): T = runInterruptible(parts.env.inference) {
        var result: Any? = null
        parts.runWithPriority { result = block() }
        @Suppress("UNCHECKED_CAST")
        result as T
    }

    private fun closePartial(
        encoder: OpusSink?,
        reader: StreamingWavPrefixReader?,
        pipeline: LivePrecomputePipeline?,
        clips: PcmFile,
    ) {
        val _ = runCatching { encoder?.close() }
        val _ = runCatching { reader?.close() }
        val _ = runCatching { pipeline?.close() }
        clips.close()
    }

    private enum class StepStatus { PROGRESSED, IDLE, STOP }

    @Suppress("LongParameterList") // Holds open native handles & session metadata for teardown.
    private class Session(
        val reader: StreamingWavPrefixReader,
        val encoder: OpusSink,
        val clipsFile: File,
        val clips: PcmFile,
        val pipeline: LivePrecomputePipeline,
        val wordLog: StagedWordLog,
        var previousSaved: Long,
    ) : AutoCloseable {
        var recognizer: Recognizer? = null

        override fun close() {
            val _ = runCatching { recognizer?.close() }
            val _ = runCatching { pipeline.close() }
            val _ = runCatching { encoder.close() }
            val _ = runCatching { reader.close() }
            clips.close()
        }
    }
}
