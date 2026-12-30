package io.codemyriad.zirmeto.adapters

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import io.codemyriad.zirmeto.BuildConfig
import io.codemyriad.zirmeto.PixelEncoderPack
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.CohereRawCache
import io.codemyriad.zirmeto.core.asr.FileCohereRawCache
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.core.requireUser
import io.codemyriad.zirmeto.engine.asr.ParakeetFiles
import io.codemyriad.zirmeto.engine.cohere.CohereReplay
import io.codemyriad.zirmeto.engine.cohere.TranscribeRuntime
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.OpusImport
import io.codemyriad.zirmeto.engine.job.AudioSource
import io.codemyriad.zirmeto.engine.job.CohereRecognizers
import io.codemyriad.zirmeto.engine.job.DecoderAudioSource
import io.codemyriad.zirmeto.engine.job.JobEngines
import io.codemyriad.zirmeto.engine.job.JobEnvironment
import io.codemyriad.zirmeto.engine.job.OpusEncoders
import io.codemyriad.zirmeto.engine.job.ParakeetRecognizers
import io.codemyriad.zirmeto.engine.job.RecognitionCheckpointMismatch
import io.codemyriad.zirmeto.engine.job.RecordingPrintCache
import io.codemyriad.zirmeto.engine.job.SortformerDiarizers
import io.codemyriad.zirmeto.engine.job.VoiceprintPrints
import io.codemyriad.zirmeto.galaxy.galaxyEncoder
import io.codemyriad.zirmeto.inAppLanguage
import java.io.File
import io.codemyriad.zirmeto.ui.R as UiR

/**
 * The native seams of a job over the models installed in [modelRoot] (architecture 2.2 and 5.4). The paths are read
 * when a job opens each seam, so a model installed by the job's own download is used. [check] runs before each seam
 * hands a model to the native runtime. The app's `ModelCheck` checks the speech model's install marker and sizes
 * at each open and hashes the other models once per process.
 */
object InstalledEngines {
    fun of(context: Context, modelRoot: File, cache: File, check: (ModelDescriptor) -> Unit): JobEngines = JobEngines(
        recognizers = ParakeetRecognizers(
            parakeet = {
                check(ModelCatalog.PARAKEET)
                parakeet(modelRoot)
            },
            detector = { detector(modelRoot, check) },
        ),
        diarizers = SortformerDiarizers(
            threads = { speakerThreads(context) },
            // The Pixel experiment keeps the processor free for the speaker model.
            together = { !BuildConfig.PIXEL_APP && speakersDuringWords(context) },
        ) {
            check(ModelCatalog.DIARIZATION)
            only(ModelCatalog.DIARIZATION, modelRoot)
        },
        prints = RecordingPrintCache(
            VoiceprintPrints({
                check(ModelCatalog.VOICEPRINT)
                File(only(ModelCatalog.VOICEPRINT, modelRoot))
            }),
        ),
        audio = DecoderAudioSource(AudioDecoder(context.contentResolver, cache)),
        encoders = OpusEncoders(),
    )

    /**
     * Cohere Transcribe 2 Nano's recognizers (D-1341) over the installed GGUF, with the speech detector when
     * installed. A missing model fails the job as MODEL. The user downloads it again
     * from Settings, never through a job's consent.
     */
    @Suppress("LongParameterList")
    fun cohere(
        modelRoot: File,
        check: (ModelDescriptor) -> Unit,
        replay: CohereReplay? = null,
        scratchDir: File? = null,
        style: TranscriptStyle = TranscriptStyle.CLEAN,
        context: Context? = null,
    ): CohereRecognizers {
        val encoder = if (BuildConfig.GALAXY_APP && context != null) galaxyEncoder(context) else null
        return CohereRecognizers(
            finalRuntime = encoder?.let { it::forSpeech },
            mayDecodeAhead = when {
                BuildConfig.PIXEL_APP && context != null -> pixelProbe(context)
                // A phone with a supported GPU recognizes on the processor too: on battery, or a short recording.
                context != null -> ({ encoder?.readyForOverlap() == true || speakersDuringWords(context) })
                else -> null
            },
            style = style,
            model = {
                check(ModelCatalog.COHERE_NANO)
                requireUser(ModelCatalog.COHERE_NANO.ready(modelRoot), Failure.MODEL)
                only(ModelCatalog.COHERE_NANO, modelRoot)
            },
            // Only this catalog path has the installer's hash check and a fresh readiness check before native open.
            expectedModelSha256 = null,
            detector = { detector(modelRoot, check) },
            warn = { message -> Log.w(TAG, message) },
            cache = { recording -> cohereSegmentCache(scratchDir, style, recording) },
            replay = replay,
            scratchDir = scratchDir,
        )
    }

    /**
     * [engines] with Cohere Transcribe 2 Nano recognizing the words (D-1341 / D-1352) over [audio], which should be the
     * canonical decoder of zirmeto-ux `TRANSCRIPTION-PARITY.md` Stage 1 (`AudioDecoder(included = true)`: 48 kHz goes
     * through the desktop `zirmeto-fir-48k-16k-v1` FIR, as for Whistle, D-1357); the other seams stay Parakeet's.
     */
    @Suppress("LongParameterList")
    fun withCohere(
        context: Context,
        engines: JobEngines,
        modelRoot: File,
        check: (ModelDescriptor) -> Unit,
        audioFile: File? = null,
        scratchDir: File? = null,
        audio: AudioSource = engines.audio,
        style: TranscriptStyle = TranscriptStyle.CLEAN,
    ): JobEngines = JobEngines(
        recognizers = cohere(
            context = context,
            style = style,
            modelRoot = modelRoot,
            check = check,
            replay = audioFile?.let { file ->
                CohereReplay { startSample, endSample, sink, onProgress, nativeOpusImport ->
                    val source = audio.withOpusImport(OpusImport(nativeOpusImport))
                    replayPrefix(source, file, startSample, endSample, sink, onProgress)
                }
            },
            scratchDir = scratchDir,
        ),
        diarizers = engines.diarizers,
        prints = engines.prints,
        audio = audio,
        encoders = engines.encoders,
    )

    /** Parakeet's four files, as 0.1.0 `InstalledModels.parakeet` named them. */
    fun parakeet(modelRoot: File): ParakeetFiles = ModelCatalog.PARAKEET.let {
        ParakeetFiles(
            encoder = it.path(modelRoot, "encoder.int8.onnx"),
            decoder = it.path(modelRoot, "decoder.int8.onnx"),
            joiner = it.path(modelRoot, "joiner.int8.onnx"),
            tokens = it.path(modelRoot, "tokens.txt"),
        )
    }

    /**
     * The speech detector when it is installed and intact; without it recordings are cut at quiet points. It is
     * optional, so a damaged copy is deleted by [check] and the job goes on without it, as when it is missing.
     */
    fun detector(modelRoot: File, check: (ModelDescriptor) -> Unit = {}): String? {
        val vad = ModelCatalog.VAD.takeIf { it.ready(modelRoot) } ?: return null
        val intact = try {
            check(vad)
            true
        } catch (damaged: UserFacingException) {
            if (damaged.failure == Failure.CANCELLED) throw damaged
            Log.w(TAG, "The speech detector is damaged and was removed; going on without it", damaged)
            false
        }
        return if (intact) only(vad, modelRoot) else null
    }

    private fun only(model: ModelDescriptor, modelRoot: File): String =
        model.path(modelRoot, model.artifacts.single().name)

    /**
     * The app's part of a job: the localized placeholder label ("Speaker 2"), the memory preflight hint
     * (architecture 5.7) and the log.
     */
    fun environment(context: Context): JobEnvironment {
        val app = context.applicationContext
        return JobEnvironment(
            placeholderLabel = { number -> speakerLabel(app, number) },
            lowMemory = { durationMs -> lowMemory(app, durationMs) },
            warn = { message, error -> Log.w(TAG, message, error) },
            runAtBackgroundPriority = ::runAtBackgroundPriority,
        )
    }

    private fun runAtBackgroundPriority(block: () -> Unit) {
        val previous = try {
            Process.getThreadPriority(Process.myTid())
        } catch (_: RuntimeException) {
            null
        }
        try {
            if (previous != null) Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            block()
        } finally {
            if (previous != null) {
                try {
                    Process.setThreadPriority(previous)
                } catch (_: RuntimeException) {
                    // Best-effort restore.
                }
            }
        }
    }

    /**
     * "Speaker 2" in the app language: `ui_speaker_label` of :ui, the label that the transcript shows. It is read at
     * each call, so it follows a language change, and it comes from [inAppLanguage] because the application context
     * does not always have the app language.
     */
    fun speakerLabel(context: Context, number: Int): String =
        context.inAppLanguage().getString(UiR.string.ui_speaker_label, number)

    /**
     * `MemoryInfo.lowMemory`, a low-RAM device, or a known [durationMs] whose PCM does not fit the free heap
     * (`Limits.memoryAllows`, architecture 5.7). The Pixel experiment also checks system pressure before overlapping work.
     */
    fun lowMemory(context: Context, durationMs: Long?, availableBytes: Long = Limits.availableHeap()): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java)
        val info = manager?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo) }
        val system = info?.lowMemory == true || manager?.isLowRamDevice == true
        val heap = durationMs != null && !Limits.memoryAllows(durationMs, availableBytes)
        return system || heap
    }

    private const val TAG = "ZirmetoJob"
}

/** A final pass may overlap the next decode only after a successful hardware result. */
internal interface FinalEncoder : TranscribeRuntime {
    fun forSpeech(remainingSamples: Long): TranscribeRuntime?
    fun readyForOverlap(): Boolean
}

private fun pixelProbe(context: Context): (() -> Boolean)? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    val power = context.getSystemService(PowerManager::class.java)
    return PixelEncoderPack.probe(System.getenv("ZIRMETO_PIXEL_ENCODER"))?.let { probe ->
        {
            probe() && power != null && !power.isPowerSaveMode &&
                power.currentThermalStatus == PowerManager.THERMAL_STATUS_NONE && !InstalledEngines.lowMemory(context, null)
        }
    }
}

/** Check at recognizer open. Batch can read late entries in an existing directory. Only recording writes it. */
internal fun cohereSegmentCache(
    scratchDir: File?,
    style: TranscriptStyle,
    recording: Boolean,
): CohereRawCache = scratchDir?.resolve(
    if (BuildConfig.PIXEL_APP) PixelEncoderPack.segmentDirectory(System.getenv("ZIRMETO_PIXEL_ENCODER")) else "cohere-segments",
)
    ?.takeIf { recording || it.isDirectory }
    ?.let { FileCohereRawCache(it, recording, style) }
    ?: CohereRawCache.Empty

@Suppress("LongParameterList")
internal fun replayPrefix(
    source: AudioSource,
    file: File,
    startSample: Long,
    endSample: Long,
    sink: (FloatArray, Int) -> Unit,
    onProgress: (Long, Long?) -> Unit = { _, _ -> },
) {
    require(startSample >= 0L && endSample >= startSample) {
        "Invalid Cohere replay range [$startSample, $endSample)"
    }
    var remaining = endSample - startSample
    if (remaining == 0L) return
    try {
        source.stream(
            file,
            startSample,
            { block, count ->
                val size = minOf(remaining, count.toLong()).toInt()
                if (size > 0) {
                    sink(block, size)
                    remaining -= size
                }
                if (remaining == 0L) throw PrefixComplete()
            },
            onProgress,
        )
    } catch (_: PrefixComplete) {
        // Reached the saved sample boundary.
    }
    if (remaining != 0L) throw RecognitionCheckpointMismatch("Source ended before saved Cohere progress")
}

private class PrefixComplete : RuntimeException()
