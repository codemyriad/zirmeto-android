package io.codemyriad.zirmeto

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import io.codemyriad.zirmeto.adapters.InstalledEngines
import io.codemyriad.zirmeto.adapters.NamingGate
import io.codemyriad.zirmeto.adapters.NetworkCheck
import io.codemyriad.zirmeto.adapters.RepositoryCohereNanoStore
import io.codemyriad.zirmeto.adapters.RepositoryJobStorage
import io.codemyriad.zirmeto.adapters.RepositoryJobVoices
import io.codemyriad.zirmeto.adapters.RepositoryModelAccess
import io.codemyriad.zirmeto.adapters.RepositoryModelInstallBackend
import io.codemyriad.zirmeto.adapters.SelectedModelAccess
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.asr.TranscriptionMode
import io.codemyriad.zirmeto.core.format.Word
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.models.ModelCheck
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.core.models.ParakeetSuggestion
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.TranscriptStyle
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.NoteLocks
import io.codemyriad.zirmeto.data.ZirmetoDispatchers
import io.codemyriad.zirmeto.data.backup.BackupChoicesStore
import io.codemyriad.zirmeto.data.backup.LibraryBackup
import io.codemyriad.zirmeto.data.checkpoint.CheckpointRepository
import io.codemyriad.zirmeto.data.db.ZirmetoDatabase
import io.codemyriad.zirmeto.data.db.ZirmetoDatabaseOpener
import io.codemyriad.zirmeto.data.jobs.JobRepository
import io.codemyriad.zirmeto.data.jobs.ReconcileReport
import io.codemyriad.zirmeto.data.jobs.RunningJobCanceller
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.data.models.ModelRepository
import io.codemyriad.zirmeto.data.notes.CatalogueRepository
import io.codemyriad.zirmeto.data.notes.DocumentRepository
import io.codemyriad.zirmeto.data.notes.ImportOutcome
import io.codemyriad.zirmeto.data.notes.ImportRepository
import io.codemyriad.zirmeto.data.notes.ImportSource
import io.codemyriad.zirmeto.data.notes.NoteRepository
import io.codemyriad.zirmeto.data.notes.RebuildReport
import io.codemyriad.zirmeto.data.notes.RecoveryRepository
import io.codemyriad.zirmeto.data.notes.SealedAdopter
import io.codemyriad.zirmeto.data.notes.SweepReport
import io.codemyriad.zirmeto.data.recorder.RecorderStore
import io.codemyriad.zirmeto.data.search.InferenceGuard
import io.codemyriad.zirmeto.data.search.PassageEmbedders
import io.codemyriad.zirmeto.data.search.PassageIndex
import io.codemyriad.zirmeto.data.search.PassageSearch
import io.codemyriad.zirmeto.data.settings.ExperimentalChoices
import io.codemyriad.zirmeto.data.settings.SettingsRepository
import io.codemyriad.zirmeto.data.voices.VoiceRepository
import io.codemyriad.zirmeto.engine.asr.ParakeetStop
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.job.BatterySource
import io.codemyriad.zirmeto.engine.job.DecoderAudioSource
import io.codemyriad.zirmeto.engine.job.JobEngines
import io.codemyriad.zirmeto.engine.job.JobEnvironment
import io.codemyriad.zirmeto.engine.job.JobStorage
import io.codemyriad.zirmeto.engine.job.JobVoices
import io.codemyriad.zirmeto.engine.job.ModelAccess
import io.codemyriad.zirmeto.engine.job.PrecomputeStopReason
import io.codemyriad.zirmeto.engine.job.RecordingInference
import io.codemyriad.zirmeto.engine.job.RecordingPrecomputer
import io.codemyriad.zirmeto.engine.search.EmbeddingNative
import io.codemyriad.zirmeto.engine.search.EmbeddingRuntime
import io.codemyriad.zirmeto.models.LocalLlmTierProbe
import io.codemyriad.zirmeto.models.ParakeetRecommendation
import io.codemyriad.zirmeto.models.SpeechSelection
import io.codemyriad.zirmeto.nav.ViewedImports
import io.codemyriad.zirmeto.note.RecentWords
import io.codemyriad.zirmeto.notices.ImportFailure
import io.codemyriad.zirmeto.notices.ImportTracker
import io.codemyriad.zirmeto.notices.NoticeCenter
import io.codemyriad.zirmeto.notices.TrashUndo
import io.codemyriad.zirmeto.playback.AndroidPlaybackPlatform
import io.codemyriad.zirmeto.playback.AudioPlayer
import io.codemyriad.zirmeto.playback.ExoAudioPlayer
import io.codemyriad.zirmeto.playback.PlaybackController
import io.codemyriad.zirmeto.playback.PlaybackService
import io.codemyriad.zirmeto.playback.RepositoryPositionStore
import io.codemyriad.zirmeto.playback.SessionPlayer
import io.codemyriad.zirmeto.playback.SettingsSpeedStore
import io.codemyriad.zirmeto.processing.AndroidThermalMonitor
import io.codemyriad.zirmeto.processing.AppVisibility
import io.codemyriad.zirmeto.processing.CohereNanoStore
import io.codemyriad.zirmeto.processing.ForegroundServiceStarter
import io.codemyriad.zirmeto.processing.ModelInstallOwner
import io.codemyriad.zirmeto.processing.ProcessVisibility
import io.codemyriad.zirmeto.processing.ProcessingCoordinator
import io.codemyriad.zirmeto.processing.ProcessingJobFactory
import io.codemyriad.zirmeto.processing.ProcessingNotices
import io.codemyriad.zirmeto.processing.ProcessingNotifications
import io.codemyriad.zirmeto.processing.RecordingPrecomputeController
import io.codemyriad.zirmeto.processing.RecordingResourceGuard
import io.codemyriad.zirmeto.processing.ServiceStarter
import io.codemyriad.zirmeto.processing.ThermalMonitor
import io.codemyriad.zirmeto.processing.TranscriptionJobFactory
import io.codemyriad.zirmeto.recorder.LivePrecomputeSession
import io.codemyriad.zirmeto.recorder.RecorderFeature
import io.codemyriad.zirmeto.recorder.RecorderLivePrecomputeStore
import io.codemyriad.zirmeto.recorder.RecorderLivePrecomputer
import io.codemyriad.zirmeto.recording.AndroidRecordingPlatform
import io.codemyriad.zirmeto.recording.CaptureSource
import io.codemyriad.zirmeto.recording.FactoryCaptureSource
import io.codemyriad.zirmeto.recording.ProcessingHandoff
import io.codemyriad.zirmeto.recording.RecordingConsent
import io.codemyriad.zirmeto.recording.RecordingController
import io.codemyriad.zirmeto.recording.RecordingLiveBoard
import io.codemyriad.zirmeto.recording.RecordingNotes
import io.codemyriad.zirmeto.recording.RecordingPlatform
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.RepositoryRecordingNotes
import io.codemyriad.zirmeto.recording.SettingsConsent
import io.codemyriad.zirmeto.recording.TranscriptionHandoff
import io.codemyriad.zirmeto.search.InstalledPassageEmbedders
import io.codemyriad.zirmeto.search.PassageIndexing
import io.codemyriad.zirmeto.search.SemanticModelDownload
import io.codemyriad.zirmeto.ui.format.Dates
import io.codemyriad.zirmeto.ui.format.FormatSettings
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * The app's manual dependency graph (architecture 2.5): one instance per process, created by [ZirmetoApplication]
 * at the first ON_START or at the first service start. Tests and the instrumentation runner build one on a scratch [Config.paths].
 *
 * The parts that need no database exist at once: paths, dispatchers, locks, settings, models and the install owner,
 * the engine seams. The parts over Room are in [Catalogue], which exists once the database is open ([catalogue]).
 * The startup work of architecture 4.8 starts on IO when the graph is created; [ready] completes after it. Starting a
 * job, an import or a recording awaits [ready]. When the database cannot be opened (a full disk, an I/O, lock or
 * permission error; architecture 3.3) both complete with that error, the file stays, and the next start tries again.
 */
@Suppress("LargeClass", "TooManyFunctions") // wiring: one property or binding per component of architecture 5.1
class AppGraph(context: Context, val config: Config) {
    /**
     * What a graph is built from. [fetcher] fetches model files (tests and the download screen checks pass a scripted
     * one, so nothing is downloaded); [network] answers the validated-network check (null: the connectivity
     * service); [onStartupStep] sees the name of each startup step before it runs, for tests. [processing] and
     * [recording] replace parts of the coordinator and the recording controller in tests. [cohereStore] replaces the
     * Cohere Transcribe 2 Nano files and runtime (D-1341), so JVM tests never load the native library.
     * [passageIndexing] runs the background D119 passage indexing (the app sets it; tests opt in), and
     * [passageEmbedders] overrides the installed EmbeddingGemma 2 model in tests.
     */
    data class Config(
        val paths: AppPaths,
        val backupDirectory: File = File(paths.cache, "device-backup"),
        val dispatchers: ZirmetoDispatchers = ZirmetoDispatchers(),
        val fetcher: ModelFetcher = ModelFetcher.network(MODEL_USER_AGENT),
        val network: NetworkCheck? = null,
        val clock: () -> Long = System::currentTimeMillis,
        val zone: () -> ZoneId = ZoneId::systemDefault,
        val onStartupStep: (String) -> Unit = {},
        val processing: ProcessingHooks = ProcessingHooks(),
        val recording: RecordingHooks = RecordingHooks(),
        val recorder: ((Context, AppGraph) -> RecorderFeature)? = null,
        val audioPlayer: (Context) -> AudioPlayer = ::ExoAudioPlayer,
        val cohereStore: ((AppGraph) -> CohereNanoStore)? = null,
        val modelCheck: ModelCheck = ModelCheck(),
        val embeddingRuntime: () -> EmbeddingRuntime = { EmbeddingNative },
        val summaryPreview: Boolean = BuildConfig.SUMMARY_PREVIEW,
        val summaryDelay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        val passageIndexing: Boolean = false,
        val passageEmbedders: PassageEmbedders? = null,
    )

    /**
     * The seams of [ProcessingCoordinator] for tests: the job each claim runs, how the service starts, the results
     * notifications, the app's visibility, the battery reading and the API level. Null means the app's implementation.
     */
    data class ProcessingHooks(
        val jobs: ((AppGraph) -> ProcessingJobFactory)? = null,
        val starter: ((AppGraph) -> ServiceStarter)? = null,
        val notices: ProcessingNotices? = null,
        val visibility: AppVisibility? = null,
        val battery: BatterySource? = null,
        val sdkInt: Int = Build.VERSION.SDK_INT,
        val thermal: ThermalMonitor? = null,
        val environment: ((JobEnvironment) -> JobEnvironment)? = null,
        val engines: ((SpeechModel, JobEngines, Boolean) -> JobEngines)? = null,
        val onTranscribed: (suspend (String) -> Unit)? = null,
        val onPrecomputeCheckpointed: ((String, Long) -> Unit)? = null,
        val onPrecomputeStopped: ((String, PrecomputeStopReason) -> Unit)? = null,
    )

    /**
     * The seams of [RecordingController] for tests: the capture, the Android services, the rows, the hand-off, the
     * consent and the intervals. Null means the app's implementation.
     */
    data class RecordingHooks(
        val capture: CaptureSource? = null,
        val platform: RecordingPlatform? = null,
        val notes: ((Catalogue) -> RecordingNotes)? = null,
        val handoff: ((AppGraph) -> TranscriptionHandoff)? = null,
        val consent: RecordingConsent? = null,
        val timing: RecordingController.Timing = RecordingController.Timing(),
    )

    private val app: Context = context.applicationContext

    /** The application scope: lives as long as the process (or until [close] in tests). */
    val appScope = CoroutineScope(SupervisorJob() + config.dispatchers.default)

    val paths: AppPaths = config.paths
    val dispatchers: ZirmetoDispatchers = config.dispatchers
    val locks = NoteLocks()

    val transfers by lazy { io.codemyriad.zirmeto.transfer.BulkTransfers(app, this) }
    val network: NetworkCheck = config.network ?: NetworkCheck.of(app)

    val backupChoices = BackupChoicesStore(File(config.backupDirectory, "choices.json"), dispatchers.io)

    val settings: SettingsRepository =
        SettingsRepository.create(paths, CoroutineScope(appScope.coroutineContext + dispatchers.io))
    val models = ModelRepository(paths, settings, dispatchers, config.fetcher, config.clock)

    /** Cohere is downloaded once on explicit user consent and persisted across app updates. */
    val cohere = RepositoryCohereNanoStore.install(config.cohereStore?.invoke(this), this)
    val semantic: SemanticModelDownload = SemanticModelDownload(
        models,
        paths.modelRoot,
        appScope,
        dispatchers.io,
        network::validated,
    ) { installedPassages.retire() }

    /**
     * Check downloaded speech model sizes at each open and other models' hashes once per process.
     * A damaged model loses its marker and files. Refresh the list so the app shows it missing.
     */
    val modelCheck = config.modelCheck

    internal val installedPassages = InstalledPassageEmbedders(
        paths.modelRoot,
        { semantic.status.value.status == ModelStatusUi.Ready },
        ::mayEmbed,
        appScope,
        modelCheck,
        config.embeddingRuntime,
    )
    val speech = SpeechSelection(settings, models, appScope, cohere)
    val parakeetRecommendation = ParakeetRecommendation(
        app,
        paths,
        models,
        settings,
        CompletableDeferred(false),
        dispatchers.io,
    )

    /** D-1461: the local LLM tier for this phone, probed off the main thread from the bundled zirmeto-ux catalog. */
    val localLlmTier = LocalLlmTierProbe(app, paths, dispatchers.io)
    internal val summaries = io.codemyriad.zirmeto.summary.MeetingSummaries(this)
    val installOwner = ModelInstallOwner(
        RepositoryModelInstallBackend(models, paths.modelRoot, network, dispatchers.io),
        appScope,
        dispatchers.io,
    )
    val modelAccess: ModelAccess = RepositoryModelAccess(models, paths.modelRoot, installOwner, network)

    private val parakeetStop = ParakeetStop(appScope)

    /** The native seams of every job, over the models installed in [AppPaths.modelRoot], each checked first. */
    val engines: JobEngines by lazy {
        InstalledEngines.of(app, paths.modelRoot, paths.cache, ::checkModel, parakeetStop)
    }

    private fun checkModel(model: ModelDescriptor) {
        try {
            modelCheck.require(model, paths.modelRoot)
        } catch (damaged: UserFacingException) {
            if (damaged.failure == Failure.VERIFY || damaged.failure == Failure.MODEL) {
                appScope.launch { models.refresh().also { cohere.refresh() } }
            }
            throw damaged
        }
    }
    private val baseJobEnvironment: JobEnvironment by lazy { InstalledEngines.environment(app) }
    val jobEnvironment: JobEnvironment
        get() = config.processing.environment?.invoke(baseJobEnvironment) ?: baseJobEnvironment

    suspend fun jobEngines(
        model: SpeechModel,
        segmentCacheFile: java.io.File? = null,
        precompute: Boolean = false,
        style: TranscriptStyle = TranscriptStyle.CLEAN,
    ): JobEngines {
        val raw = if (model == SpeechModel.PARAKEET) {
            engines
        } else if (model == SpeechModel.COHERE_NANO) {
            InstalledEngines.withCohere(
                context = app,
                style = style,
                engines = engines,
                modelRoot = paths.modelRoot,
                check = ::checkModel,
                scratchDir = segmentCacheFile?.parentFile?.takeIf { it.isDirectory || it.mkdirs() },
                // Stage 1 canonical PCM: decode from the origin through the desktop 48 kHz FIR, as Whistle does.
                audio = DecoderAudioSource(AudioDecoder(app.contentResolver, paths.cache, included = true)),
            )
        } else {
            throw UserFacingException(Failure.INCLUDED_UNAVAILABLE)
        }
        return config.processing.engines?.invoke(model, raw, precompute) ?: raw
    }

    suspend fun transcriptionConsented(noteId: String? = null): Boolean {
        val identity = noteId?.let { awaitCatalogue().jobs.job(it)?.speechIdentity }
        return speech.consented(models, identity)
    }

    suspend fun downloadPlan(model: SpeechModel? = null): ModelPlan {
        val activeSpeech = (model ?: speech.selected()).speechPart
        val plan = models.plan()
        val choices = settings.speakerChoices.first()
        val missing = plan.missing.filter {
            when (it.part) {
                ModelPart.SPEECH, ModelPart.COHERE -> it.part == activeSpeech
                ModelPart.SPEAKERS -> choices.tellApart
                ModelPart.VOICES -> choices.tellApart && choices.recognise
            }
        }
        return ModelPlan(missing)
    }

    /** Whether the UI may change the draft names of a note; the job closes it at step 6. */
    val namingGate = NamingGate()

    /**
     * The transcription queue (architecture 5.1-5.3), created on first use or when the app is first visible. It binds
     * itself as the canceller of a RUNNING job for the purge and follows the app's visibility (ON_START starts a
     * waiting queue).
     */
    val processing: ProcessingCoordinator by lazy { createProcessing() }

    /** Whether a screen of the app is visible; results notifications are posted only while it is not. */
    val visibility: AppVisibility by lazy {
        config.processing.visibility ?: ProcessVisibility().also(ProcessVisibility::attach)
    }

    /** The single thread of the recording controller (architecture 7). */
    private val recorderThread: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "zirmeto-recorder").apply { isDaemon = true }
    }
    private val thermalHolder = lazy<ThermalMonitor> { config.processing.thermal ?: AndroidThermalMonitor(app) }
    private val foregroundBusy = MutableStateFlow(false)
    private val headStartBlocked = MutableStateFlow(false)
    private val recordingPrecompute = AtomicReference<RecordingPrecomputeController?>(null)
    internal val recordingLiveBoard = RecordingLiveBoard()

    internal fun speakerLabel(number: Int): String = InstalledEngines.speakerLabel(app, number)
    private val recorderLivePrecompute = AtomicReference<RecorderLivePrecomputer?>(null)
    private val recordingHolder = lazy { createRecording() }

    /** The one recording of the process (architecture 5.8), created on first use. */
    val recording: RecordingController by recordingHolder

    /**
     * The banners' facts (architecture 5.1, `NoticeCenter`) and the imports they report, created on first use. The
     * Library's picker and ACTION_VIEW both import through [NoticeCenter.imports].
     */
    val notices: NoticeCenter by lazy {
        val source = ImportSource.of(app.contentResolver)
        val imports = ImportTracker(
            scope = appScope,
            describe = { uri -> withContext(dispatchers.io) { source.describe(uri.toUri()).displayName } },
            run = { uri, mimeType ->
                ready.await()
                // Open with and Share: only the decided types of the shared import-types contract (L-25).
                awaitCatalogue().imports.import(uri.toUri(), checkType = true, mimeType = mimeType)
            },
            rejected = { outcome ->
                when (outcome) {
                    is ImportOutcome.Rejected -> ImportFailure(outcome.failure, outcome.neededBytes)
                    is ImportOutcome.Created, is ImportOutcome.Existing -> null
                }
            },
            report = { message, error -> Log.w("ZirmetoImport", message, error) },
            clock = config.clock,
            fallbackName = { app.inAppLanguage().getString(R.string.import_fallback_title) },
        )
        NoticeCenter(this, app, imports)
    }

    private val recorderHolder = lazy {
        (config.recorder?.invoke(app, this) ?: RecorderFeature(app, this)).also(RecorderFeature::start)
    }

    /**
     * Serializes recorder activation/deactivation ([followRecorderSwitch]) with background wakeup admission
     * ([enabledRecorder], [wakeRecorderOnDevicePresent], [refreshRecorderPresence]) so a pending wakeup cannot
     * undo shutdown (D-1178).
     */
    private val recorderLifecycle = Mutex()

    /**
     * The recorder sync (docs/recorder-sync.md), created and started on first use; "Auto sync" starts with it. Read
     * it only while [recorderEnabled] is true (D-1178): the app's screens and wakeups go through [enabledRecorder] or
     * check the flag first, and the graph starts and stops it as "Voice recorder" changes while the app is visible.
     */
    val recorder: RecorderFeature by recorderHolder

    /**
     * The one-time upgrade of D-1178: an install whose `recorder/recorder.json` has a bound recorder gets
     * Experimental features and "Voice recorder" on, so the update does not cut off a paired recorder.
     */
    private val experimentalMigration: Deferred<Unit> by lazy {
        appScope.async<Unit>(dispatchers.io) {
            try {
                val seeded = settings.migrateExperimental {
                    val file = File(File(paths.root, "recorder"), "recorder.json")
                    file.isFile && RecorderStore(file, dispatchers.io).read().binding != null
                }
                if (seeded) Log.i(TAG, "A bound recorder turned Experimental features and Voice recorder on")
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                Log.w(TAG, "Cannot check for a bound recorder", error)
            }
        }
    }

    /**
     * Whether the recorder integration may run: Experimental features unlocked and "Voice recorder" on (D-1178),
     * after the bound-recorder upgrade. Off on a fresh install.
     */
    val recorderEnabled: Flow<Boolean> = flow {
        experimentalMigration.await()
        emitAll(settings.voiceRecorderEnabled)
    }

    /** Experimental features and "Voice recorder" (D-1178) for Settings, after the bound-recorder upgrade. */
    val experimentalChoices: Flow<ExperimentalChoices> = flow {
        experimentalMigration.await()
        emitAll(settings.experimentalChoices)
    }

    /** [recorder] when "Voice recorder" is on; null otherwise, without creating it. */
    suspend fun enabledRecorder(): RecorderFeature? = recorderLifecycle.withLock {
        if (recorderEnabled.first()) recorder.also(RecorderFeature::start) else null
    }

    /**
     * Admits a Bluetooth/companion device-presence wakeup ([reason]) under [recorderLifecycle]. Rejects stale wakeups
     * if "Voice recorder" turned off before admission completes, without creating or restarting [recorder].
     */
    internal suspend fun wakeRecorderOnDevicePresent(
        address: String?,
        reason: String,
        afterEnabledCheck: suspend () -> Unit = {},
    ): Boolean {
        if (!recorderEnabled.first()) return false
        afterEnabledCheck()
        val serviceReady = recorderLifecycle.withLock {
            if (!recorderEnabled.first()) {
                null
            } else {
                val feature = recorder
                feature.start()
                feature.preparePresentWakeup(address, reason)
            }
        }
        if (serviceReady != null) serviceReady.await()
        return serviceReady != null
    }

    /**
     * Refreshes companion presence observation after boot or package replace under [recorderLifecycle], rejecting
     * stale wakeups if "Voice recorder" turned off before admission completes.
     */
    internal suspend fun refreshRecorderPresence(
        reason: String,
        afterEnabledCheck: suspend () -> Unit = {},
    ): Boolean {
        if (!recorderEnabled.first()) return false
        afterEnabledCheck()
        val feature = recorderLifecycle.withLock {
            if (recorderEnabled.first()) recorder.also(RecorderFeature::start) else null
        }
        feature?.ensurePresenceObserved(reason)
        return feature != null
    }

    /** Starts [recorder] when "Voice recorder" turns on and stops it, if it exists, when it turns off. */
    private suspend fun followRecorderSwitch() {
        recorderEnabled.distinctUntilChanged().collect { enabled ->
            applyRecorderEnabled(enabled)
        }
    }

    private suspend fun applyRecorderEnabled(enabled: Boolean) = recorderLifecycle.withLock {
        when {
            enabled -> recorder.start()
            recorderHolder.isInitialized() -> recorder.stop()
        }
    }

    /** The last full word lists that the Note screen showed (FAST NOTE OPENING: later opens skip the word cache). */
    val recentWords = RecentWords()

    /** "Moved to trash" from the Note screen, for the Library's Undo snackbar. */
    val trashUndo = TrashUndo()

    /** ACTION_VIEW imports, through [NoticeCenter.imports]; the navigation opens each note when its import ends. */
    val viewedImports: ViewedImports by lazy {
        ViewedImports(appScope) { uri, mimeType -> notices.imports.start(uri, mimeType) }
    }

    /** The Note screen's player (architecture 5.9). Main thread only. */
    val playback: PlaybackController by lazy {
        val controller = PlaybackController(
            PlaybackController.Parts(
                scope = appScope,
                main = dispatchers.main,
                player = { config.audioPlayer(app) },
                platform = AndroidPlaybackPlatform(app),
                store = RepositoryPositionStore { awaitCatalogue().notes },
                speeds = SettingsSpeedStore(settings),
                clock = SystemClock::elapsedRealtime,
            ),
        )
        // The first play gets the MediaSession (lock screen, notification, headsets; D53). Not at note open: a note
        // that is only read needs no session, and opening a note stays light.
        appScope.launch(dispatchers.main) {
            controller.state.map { it.playing }.distinctUntilChanged().collect { playing ->
                if (playing) PlaybackService.start(app)
            }
        }
        controller
    }

    /** The player that the MediaSession of [PlaybackService] controls: [playback], seen from outside. Main thread. */
    val sessionPlayer: SessionPlayer by lazy {
        SessionPlayer(playback, CoroutineScope(appScope.coroutineContext + dispatchers.main)) { id ->
            awaitCatalogue().notes.note(id).first()?.note?.title
        }
    }

    private val runningJobCanceller = AtomicReference(RunningJobCanceller { })
    private val activeRecording = AtomicReference<() -> String?> { null }

    private val startup = CompletableDeferred<Catalogue>(appScope.coroutineContext.job)
    private val report = MutableStateFlow<StartupReport?>(null)

    @Volatile private var openedCatalogue: Catalogue? = null

    /** The repositories become available only after startup recovery finishes. */
    val catalogue: Deferred<Catalogue> get() = startup

    /** Completes after the startup work of architecture 4.8. */
    val ready: Deferred<Catalogue> get() = startup

    /** What the startup work did (the recovered recordings for their banner, the failures); null until it ends. */
    val startupReport: StateFlow<StartupReport?> = report.asStateFlow()

    init {
        bindActiveRecording { if (recordingHolder.isInitialized()) recording.activeNoteId.value else null }
        appScope.launch(dispatchers.io) { runStartup() }.invokeOnCompletion { error ->
            if (error != null) startup.completeExceptionally(error)
        }
        // ON_START (architecture 5.3): the first time the app is visible the coordinator exists, so a waiting queue
        // starts also when no screen reads `processing` first.
        appScope.launch {
            visibility.visible.first { it }
            processing
            followRecorderSwitch()
        }
        appScope.launch {
            thermalHolder.value.throttled.collect { hot -> if (hot) summaries.interrupt() }
        }
        if (config.passageIndexing) appScope.launch { indexPassages() }
    }

    /**
     * D119: keeps the passage index in step with the library while the process lives. Inference waits for
     * transcription, diarization, model downloads and recordings, memory pressure and serious heat.
     */
    internal fun mayEmbed(): Boolean = !summaries.busy && !foregroundBusy.value && resourcesAvailable()

    internal fun maySummarize(): Boolean = !processing.blocksSummaries.value && resourcesAvailable()

    private fun resourcesAvailable(): Boolean = summaryIdle() && !lowMemory()

    internal fun summaryIdle(): Boolean = !models.inUse.value && !thermalHolder.value.throttled.value &&
        !isPhoneRecording() && recorderLivePrecompute.get() == null

    internal suspend fun yieldEmbeddingSession() = withContext(dispatchers.io) { installedPassages.releaseSession() }

    internal suspend fun <T> withSpeechModels(run: suspend () -> T): T = models.withModels {
        summaries.yieldToSpeech()
        yieldEmbeddingSession()
        run()
    }

    internal val passageUpdates = MutableStateFlow(0L)

    private suspend fun indexPassages() {
        val catalogue = awaitCatalogue()
        val thermal = thermalHolder.value
        val guard = InferenceGuard(::mayEmbed)
        val pressure = flow {
            while (true) {
                emit(semantic.status.value.status == ModelStatusUi.Ready && !mayEmbed())
                delay(PRESSURE_POLL_MS)
            }
        }.distinctUntilChanged()
        val blocked = combine(foregroundBusy, thermal.throttled, models.inUse, pressure) { busy, hot, speech, limited ->
            (busy || hot || speech || limited).also { if (it) installedPassages.releaseSession() }
        }.distinctUntilChanged()
        val installed = semantic.status.map { it.status == ModelStatusUi.Ready }.distinctUntilChanged()
        val transcripts = catalogue.database.notes().passageVersionsFlow().distinctUntilChanged()
        val versions = combine(transcripts, installed, ::Pair)
        PassageIndexing({
            try {
                catalogue.passages.refresh(it)
            } finally {
                passageUpdates.value = catalogue.passages.generation
            }
        }, versions, blocked, guard).run()
    }

    private fun lowMemory(): Boolean {
        val manager = app.getSystemService(ActivityManager::class.java) ?: return false
        return ActivityManager.MemoryInfo().also(manager::getMemoryInfo).lowMemory
    }

    /**
     * Sets how a RUNNING job is stopped before a purge deletes its files (`JobRepository`, architecture 4.10 step 1).
     * `ProcessingCoordinator` binds its cancel-and-join; until then no job runs, and nothing needs stopping.
     */
    fun bindRunningJobCanceller(canceller: RunningJobCanceller) = runningJobCanceller.set(canceller)

    /**
     * Sets where the startup reads the note that is recording now (`RecordingController.activeNoteId`): recovery and
     * reconcile leave that note alone. Bind it before the first use of [ready]; until then there is none.
     */
    fun bindActiveRecording(noteId: () -> String?) = activeRecording.set(noteId)

    /** A [Clock] over [Config.clock] and [Config.zone], read at each call (the ViewModels' day labels). */
    fun clock(): Clock = ConfigClock(config.clock, config.zone)

    /** The catalogue, waiting until all startup recovery steps have finished. */
    suspend fun awaitCatalogue(): Catalogue = startup.await()

    /**
     * Stops the graph's work, waits until it has ended, then closes the database. For tests; the app's graph lives as
     * long as the process.
     *
     * The wait is necessary: a cancelled coroutine runs until its next suspension point, and DataStore releases the
     * settings file only when its scope (the job of [appScope]) has completed. A new graph over the same files while
     * the old one still held the file failed with "multiple DataStores active for the same file", in a coroutine of
     * the application scope, so the next `runTest` failed with UncaughtExceptionsBeforeTest.
     *
     * [whileWaiting] runs between short waits. A Robolectric test calls close on the main thread: it runs the main
     * looper there, so that work posted to the main thread can end. Throws when the work did not end in 10 s.
     */
    fun close(whileWaiting: () -> Unit = {}) {
        recordingPrecompute.getAndSet(null)?.close()
        recorderLivePrecompute.getAndSet(null)?.close()
        if (thermalHolder.isInitialized()) thermalHolder.value.close()
        val work = appScope.coroutineContext.job
        work.cancel()
        val ended = runBlocking {
            withTimeoutOrNull(CLOSE_WAIT_MS) {
                while (!work.isCompleted) {
                    whileWaiting()
                    withTimeoutOrNull(CLOSE_POLL_MS) { work.join() }
                }
            } != null
        }
        recorderThread.shutdownNow()
        installedPassages.retire()
        openedCatalogue?.passages?.close()
        openedCatalogue?.database?.close()
        check(ended) { "The work of the graph did not end in $CLOSE_WAIT_MS ms: ${work.children.toList()}" }
    }

    // Startup work (architecture 4.8). ---------------------------------------------------------------------------

    @Suppress("TooGenericExceptionCaught") // the database open: every failure fails ready and is shown
    private suspend fun runStartup() {
        var restoreRejection: String? = null
        val (catalogue, setAside) = try {
            config.onStartupStep(STEP_DATABASE)
            restoreRejection = LibraryBackup(app, paths, File(config.backupDirectory, "restores")).recoverRestore()
            val database = ZirmetoDatabaseOpener(app, paths, config.clock).open()
            Catalogue(app, this, database.database, ::currentCanceller) to database.setAside
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Cannot open the catalogue; the next start tries again", error)
            report.value = StartupReport(failed = mapOf(STEP_DATABASE to error.toString()))
            startup.completeExceptionally(error)
            return
        }
        openedCatalogue = catalogue
        val failed = LinkedHashMap<String, String>()
        restoreRejection?.let { failed[STEP_RESTORE] = it }
        val active = activeRecording.get()
        val rebuild = bestEffort(STEP_REBUILD, failed) { catalogue.rebuilder.rebuildIfNeeded(setAside) }
        bestEffort(STEP_METADATA, failed) { catalogue.documents.refreshInvalidatedMetadata() }
        bestEffort(STEP_MODELS, failed) {
            models.refresh()
            cohere.refresh()
            semantic.refresh()
        }
        val recovered = bestEffort(STEP_RECOVER, failed) { catalogue.recovery.recover(active()) }
        val reconcile = bestEffort(STEP_RECONCILE, failed) { catalogue.jobs.reconcileOnStart(active()) }
        val adopted = rebuild?.adopted.orEmpty() + reconcile?.adopted.orEmpty()
        bestEffort(STEP_SUMMARIES, failed) {
            // Startup already owns the catalogue. The visible coordinator resumes pending work after ready.
            summaries.recover(catalogue.database.summaries(), adopted)
        }
        val links = bestEffort(STEP_LINKS, failed) { catalogue.voices.syncLinks() }
        val purged = bestEffort(STEP_PURGE, failed) {
            val now = config.clock()
            catalogue.notes.purgeExpired(Instant.ofEpochMilli(now), config.zone()).also { settings.recordPurge(now) }
        }
        val sweep = bestEffort(STEP_SWEEP, failed) { catalogue.documents.sweep() }
        // The same pass writes a start (D112) or marked moments (D116) that an OK document does not carry yet.
        val retitled = bestEffort(STEP_RETITLE, failed) {
            (
                catalogue.documents.retitleDirty() +
                    catalogue.documents.writeDirtyStarts() +
                    catalogue.documents.writeDirtyMoments()
                ).distinct()
        }
        report.value = StartupReport(
            rebuild = rebuild,
            recovered = recovered.orEmpty(),
            reconcile = reconcile,
            links = links,
            purged = purged ?: 0,
            sweep = sweep,
            retitled = retitled.orEmpty(),
            failed = failed,
        )
        startup.complete(catalogue)
    }

    /** Runs one startup step; a failure is logged and recorded, and the next step still runs. */
    @Suppress("TooGenericExceptionCaught") // each step is best effort; the next start runs it again
    private suspend fun <T> bestEffort(name: String, failed: MutableMap<String, String>, block: suspend () -> T): T? {
        config.onStartupStep(name)
        return try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Startup step $name failed; the next start runs it again", error)
            failed[name] = error.toString()
            null
        }
    }

    private fun currentCanceller(): RunningJobCanceller = runningJobCanceller.get()

    private fun createProcessing(): ProcessingCoordinator {
        val hooks = config.processing
        val created = AtomicReference<ProcessingCoordinator?>(null)
        val starter = hooks.starter?.invoke(this)
            ?: ForegroundServiceStarter(app) { created.get()?.onServiceRefused() }
        val parts = ProcessingCoordinator.Parts(
            jobs = hooks.jobs?.invoke(this) ?: TranscriptionJobFactory(this),
            starter = starter,
            notices = hooks.notices ?: ProcessingNotifications(app),
            visibility = visibility,
            battery = hooks.battery ?: BatterySource { elapsedMs -> BatteryReader.read(app, elapsedMs) },
            placeholderLabel = { number -> InstalledEngines.speakerLabel(app, number) },
            sdkInt = hooks.sdkInt,
            onTranscribed = hooks.onTranscribed ?: summaries::enqueue,
            onPreemptPrecompute = ::preemptRecordingPrecompute,
        )
        val coordinator = ProcessingCoordinator(this, parts)
        created.set(coordinator)
        appScope.launch { coordinator.hasForegroundWork.collect { foregroundBusy.value = it } }
        appScope.launch {
            coordinator.blocksHeadStart.collect { blocked ->
                headStartBlocked.value = blocked
                // The recorder worker keeps the native budget while it waits for bytes, so it must be woken to stop.
                if (blocked) recorderLivePrecompute.get()?.preempt()
            }
        }
        bindRunningJobCanceller { noteId -> coordinator.cancelAndJoin(noteId) }
        return coordinator
    }

    private fun createRecording(): RecordingController {
        val hooks = config.recording
        val handoff = hooks.handoff?.invoke(this) ?: ProcessingHandoff(
            coordinator = { processing },
            settings = settings,
            starter = ForegroundServiceStarter(app) { processing.onServiceRefused() },
            main = dispatchers.main,
        )
        val parts = RecordingController.Parts(
            scope = appScope,
            dispatcher = recorderThread.asCoroutineDispatcher(),
            ready = {
                ready.await()
                summaries.interrupt()
                summaries.yieldToSpeech()
            },
            notes = {
                val catalogue = awaitCatalogue()
                hooks.notes?.invoke(catalogue) ?: RepositoryRecordingNotes(catalogue.notes, paths::note)
            },
            capture = hooks.capture ?: FactoryCaptureSource(app),
            platform = hooks.platform ?: AndroidRecordingPlatform(app),
            handoff = handoff,
            consent = hooks.consent ?: SettingsConsent(settings) { speech.consented(models) },
            defaultTitle = ::defaultTitle,
            clock = config.clock,
            timing = hooks.timing,
            transcribeRightAway = { settings.transcriptionMode.first().autoEnqueueOnStop },
            onPreemptPrecompute = ::preemptRecordingPrecompute,
            freezeStyle = settings::freezeRecordingStyle,
            onUserStop = parakeetStop::stopping,
            onStopping = { recordingPrecompute.get()?.stopAndJoin() },
        )
        val controller = RecordingController(parts)
        val resourceConstrained = RecordingResourceGuard.observe(
            context = app,
            scope = appScope,
            recordingState = controller.state,
            thermalThrottled = thermalHolder.value.throttled,
        )
        val precomputer = RecordingPrecomputeController(
            RecordingPrecomputeController.Parts(
                scope = appScope,
                recordingState = controller.state,
                transcriptionMode = settings.transcriptionModeResolution,
                visible = visibility.visible,
                throttled = thermalHolder.value.throttled,
                foregroundBusy = headStartBlocked,
                speechModel = speech.state.map { it.selected },
                deviceTotalRamBytes = ::deviceTotalRamBytes,
                resourceConstrained = resourceConstrained,
                memoryRecovered = ::recordingMemoryRecovered,
                onRecordingEnded = { recordingLiveBoard.clear() },
                runPrecompute = ::runRecordingPrecompute,
            ),
        )
        recordingPrecompute.set(precomputer)
        return controller
    }

    private fun deviceTotalRamBytes(): Long {
        val manager = app.getSystemService(ActivityManager::class.java) ?: return 0L
        return ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
    }

    /** Leaves heat out: it has its own signal. */
    private fun recordingMemoryRecovered(): Boolean =
        RecordingResourceGuard.hasRecovered(RecordingResourceGuard.sample(app, thermalThrottled = false))

    private fun preemptRecordingPrecompute() {
        recordingPrecompute.get()?.preempt()
        recorderLivePrecompute.get()?.preempt()
    }

    internal suspend fun openRecorderLivePrecompute(
        partFile: File,
        onWords: (doneMs: Long, words: List<Word>, labels: Map<String, String>) -> Unit = { _, _, _ -> },
    ): LivePrecomputeSession? {
        val eligible = canStartRecorderLivePrecompute()
        return if (!eligible) {
            null
        } else {
            createRecorderLivePrecompute(partFile, onWords)
        }
    }

    private suspend fun canStartRecorderLivePrecompute(): Boolean {
        if (config.processing.sdkInt < Build.VERSION_CODES.Q || !visibility.visible.value) return false
        ready.await()
        val parsedMode = settings.transcriptionModeResolution.first()
        val model = speech.selected()
        // Cohere recording-time recognition is limited to phone Opus capture.
        val ramOk = model != SpeechModel.COHERE_NANO && (
            model != SpeechModel.PARAKEET ||
                !parsedMode.fellBackToDefault ||
                deviceTotalRamBytes() >= ParakeetSuggestion.MIN_TOTAL_BYTES
            )
        val decision = TranscriptionMode.evaluate(
            rawMode = if (parsedMode.fellBackToDefault) null else parsedMode.mode.canonical,
            hasForegroundSavedJob = headStartBlocked.value,
            manualTranscribeRequested = false,
            platformSupportsPrecompute = ramOk,
        )
        return decision.spawnWorkerDuringRecording && transcriptionConsented() && isRecorderPrecomputeAllowed()
    }

    internal suspend fun installRecorderLivePrecompute(partFile: File, noteId: String) {
        val stagingDir = RecorderLivePrecomputeStore.stagingDirFor(partFile)
        if (!stagingDir.isDirectory) return
        val active = recorderLivePrecompute.get()
        if (active != null && active.stagingDir == stagingDir) {
            active.finishAndInstall(noteId)
            recorderLivePrecompute.compareAndSet(active, null)
            return
        }
        ready.await()
        val catalogue = awaitCatalogue()
        val model = speech.selected()
        val choices = settings.speakerChoices.first()
        RecorderLivePrecomputeStore.installIntoNote(
            noteId = noteId,
            partFile = partFile,
            stagingDir = stagingDir,
            speechModel = model,
            models = SelectedModelAccess(modelAccess, choices),
            storage = catalogue.jobStorage,
            voices = catalogue.jobVoices,
            env = jobEnvironment,
            canInstallBlocking = { id -> canInstallLivePrecomputeBlocking(catalogue, id) },
        )
    }

    internal fun discardRecorderLivePrecompute(partFile: File) {
        val stagingDir = RecorderLivePrecomputeStore.stagingDirFor(partFile)
        val active = recorderLivePrecompute.get()
        if (active != null && active.stagingDir == stagingDir) {
            // The slot keeps the worker until it stops, so a new session on this part waits for the deletion.
            active.discard()
            active.invokeOnStopped { recorderLivePrecompute.compareAndSet(active, null) }
        } else {
            stagingDir.deleteRecursively()
        }
    }

    private suspend fun createRecorderLivePrecompute(
        partFile: File,
        onWords: (doneMs: Long, words: List<Word>, labels: Map<String, String>) -> Unit,
    ): LivePrecomputeSession {
        recorderLivePrecompute.getAndSet(null)?.awaitStopped()
        // D117: the worker holds the models until it stops, so Settings cannot remove files it still reads.
        val modelUse = models.use()
        val precomputer = try {
            summaries.yieldToSpeech()
            yieldEmbeddingSession()
            newRecorderLivePrecomputer(partFile, onWords)
        } catch (@Suppress("TooGenericExceptionCaught") error: Throwable) {
            modelUse.close()
            throw error
        }
        precomputer.invokeOnStopped { modelUse.close() }
        recorderLivePrecompute.getAndSet(precomputer)?.preempt()
        return LivePrecomputeHandle(precomputer, recorderLivePrecompute)
    }

    private suspend fun newRecorderLivePrecomputer(
        partFile: File,
        onWords: (doneMs: Long, words: List<Word>, labels: Map<String, String>) -> Unit,
    ): RecorderLivePrecomputer {
        val catalogue = awaitCatalogue()
        val model = speech.selected()
        val stagingDir = RecorderLivePrecomputeStore.stagingDirFor(partFile)
        val workerEngines = jobEngines(
            model,
            File(stagingDir, RecorderLivePrecomputeStore.WORK_WHISTLE_SEGMENTS),
            precompute = true,
        )
        val choices = settings.speakerChoices.first()
        val inference = recordingInference()
        return RecorderLivePrecomputer(
            RecorderLivePrecomputer.Parts(
                scope = appScope,
                partFile = partFile,
                stagingDir = stagingDir,
                speechModel = model,
                models = SelectedModelAccess(modelAccess, choices),
                engines = workerEngines,
                env = jobEnvironment,
                storage = catalogue.jobStorage,
                voices = catalogue.jobVoices,
                shouldContinue = { isRecorderPrecomputeAllowed() && inference() != RecordingInference.OFF },
                inference = inference,
                autoName = choices.autoName,
                canInstallBlocking = { id -> canInstallLivePrecomputeBlocking(catalogue, id) },
                runWithPriority = ::runRecorderPrecomputePriority,
                onWords = onWords,
            ),
        )
    }

    private fun canInstallLivePrecomputeBlocking(catalogue: Catalogue, noteId: String): Boolean =
        catalogue.database.jobs().jobBlocking(noteId) == null &&
            catalogue.database.notes().noteBlocking(noteId)?.audioKind == AudioKind.PLAIN

    private fun runRecorderPrecomputePriority(block: () -> Unit) {
        val previous = try {
            Process.getThreadPriority(Process.myTid())
        } catch (_: RuntimeException) {
            null
        }
        val target = if (visibility.visible.value) {
            Process.THREAD_PRIORITY_DEFAULT + VISIBLE_PRECOMPUTE_NICE
        } else {
            Process.THREAD_PRIORITY_DEFAULT
        }
        try {
            if (previous != null) Process.setThreadPriority(target)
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

    private fun isPhoneRecording(): Boolean {
        if (!recordingHolder.isInitialized()) return false
        val state = recording.state.value
        return state is RecordingState.Starting || state is RecordingState.Active
    }

    /** One sampler per follower. Lifecycle gates are immediate and memory is sampled off the capture path. */
    private fun recordingInference(): () -> RecordingInference {
        var nextSample = 0L
        var level = RecordingInference.OFF
        return {
            if (!visibility.visible.value || thermalHolder.value.throttled.value) {
                RecordingInference.OFF
            } else {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now >= nextSample) {
                    level = RecordingResourceGuard.inference(
                        RecordingResourceGuard.sample(app, false), config.processing.sdkInt, visible = true, previous = level,
                    )
                    nextSample = now + RecordingResourceGuard.SAMPLE_INTERVAL_MS
                }
                level
            }
        }
    }

    private fun isRecorderPrecomputeAllowed(): Boolean =
        !headStartBlocked.value && !thermalHolder.value.throttled.value && !isPhoneRecording()

    private class LivePrecomputeHandle(
        private val precomputer: RecorderLivePrecomputer,
        private val slot: AtomicReference<RecorderLivePrecomputer?>,
    ) : LivePrecomputeSession {
        override val isActive: Boolean get() = precomputer.isActive

        override fun onBytesAvailable(bytes: Long) = precomputer.onBytesAvailable(bytes)

        override suspend fun awaitStopped() = precomputer.awaitStopped()

        override suspend fun finishAndInstall(noteId: String) {
            try {
                precomputer.finishAndInstall(noteId)
            } finally {
                slot.compareAndSet(precomputer, null)
            }
        }

        override fun close() {
            try {
                precomputer.close()
            } finally {
                // Free the slot only once the worker stopped: the next session over the same staging directory
                // joins it first instead of loading or clearing files that a cancelled save still writes.
                precomputer.invokeOnStopped { slot.compareAndSet(precomputer, null) }
            }
        }
    }

    private suspend fun runRecordingPrecompute(noteId: String, shouldContinue: () -> Boolean): PrecomputeStopReason {
        val reason = try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                PrecomputeStopReason.YIELDED
            } else {
                ready.await()
                val catalogue = awaitCatalogue()
                val audioFile = catalogue.jobStorage.audioFile(noteId)
                if (audioFile.extension != "opus") {
                    PrecomputeStopReason.YIELDED
                } else {
                    openAndRunPrecomputer(noteId, audioFile, catalogue, shouldContinue)
                }
            }
        } catch (cancelled: CancellationException) {
            val stopReason = if (!shouldContinue()) PrecomputeStopReason.YIELDED else PrecomputeStopReason.CANCELLED
            config.processing.onPrecomputeStopped?.invoke(noteId, stopReason)
            throw cancelled
        }
        config.processing.onPrecomputeStopped?.invoke(noteId, reason)
        return reason
    }

    private suspend fun openAndRunPrecomputer(
        noteId: String,
        audioFile: java.io.File,
        catalogue: Catalogue,
        shouldContinue: () -> Boolean,
    ): PrecomputeStopReason {
        // Do not fall back to another engine if the selected GGUF, VAD or runtime disappeared.
        val model = settings.speechModel.first()?.takeIf { it == SpeechModel.COHERE_NANO } ?: speech.selected()
        val engines = jobEngines(
            model,
            catalogue.jobStorage.whistleSegmentCache(noteId),
            precompute = true,
            style = settings.jobStyle(noteId),
        )
        val choices = settings.speakerChoices.first()
        val inference = recordingInference()
        // D117: Settings cannot remove a model while the precomputer's seams may still read its files.
        return withSpeechModels {
            RecordingPrecomputer(
                noteId = noteId,
                audioFile = audioFile,
                speechModel = model,
                cohereReady = cohere::readyBlocking,
                storage = catalogue.jobStorage,
                voices = catalogue.jobVoices,
                models = SelectedModelAccess(modelAccess, choices),
                engines = engines,
                env = jobEnvironment,
                shouldContinue = { shouldContinue() && inference() != RecordingInference.OFF },
                inference = inference,
                autoName = choices.autoName,
                waitForMoreBytes = {
                    delay(PRECOMPUTE_POLL_MS)
                    shouldContinue()
                },
                onCheckpointed = { doneMs -> config.processing.onPrecomputeCheckpointed?.invoke(noteId, doneMs) },
                onWords = { doneMs, words, labels -> recordingLiveBoard.publish(noteId, doneMs, words, labels) },
            ).run()
        }
    }

    /** "Voice note 8 Oct, 08:14" in the app language (features.md section 2). */
    private fun defaultTitle(createdAt: Long): String {
        val localized = app.inAppLanguage()
        val locale = localized.resources.configuration.locales[0] ?: Locale.getDefault()
        val time = Instant.ofEpochMilli(createdAt).atZone(config.zone())
        // The Library's short date and a 24-hour time, in the app language's date pattern (D50 point 5).
        val format = FormatSettings(locale, is24Hour = true, zone = config.zone())
        val date = Dates.shortDateTime(localized.resources, time.toLocalDate(), time.toLocalTime(), false, format)
        return localized.getString(R.string.rec_default_title, date.replace(".", ""))
    }

    companion object {
        private const val TAG = "AppGraph"

        /**
         * The User-Agent of every model request (coordination D54): the app, its version and the Android release,
         * e.g. `CassiniTalk/0.3.0 (Android 15; build 13)`. Nothing that tells a device or a person apart.
         */
        val MODEL_USER_AGENT: String =
            modelUserAgent(BuildConfig.VERSION_NAME, Build.VERSION.RELEASE, BuildConfig.VERSION_CODE)

        fun modelUserAgent(version: String, release: String, build: Int) =
            "CassiniTalk/$version (Android $release; build $build)"
        private const val CLOSE_WAIT_MS = 10_000L
        private const val CLOSE_POLL_MS = 10L
        private const val PRECOMPUTE_POLL_MS = 500L
        private const val VISIBLE_PRECOMPUTE_NICE = 2

        // The startup steps in their order (architecture 4.8), as Config.onStartupStep names them.
        const val STEP_DATABASE = "database"
        const val STEP_RESTORE = "restore"
        const val STEP_REBUILD = "rebuild"
        const val STEP_METADATA = "metadata"
        const val STEP_MODELS = "models"
        const val STEP_RECOVER = "recover"
        const val STEP_RECONCILE = "reconcile"
        const val STEP_SUMMARIES = "summaries"
        const val STEP_LINKS = "links"
        const val STEP_PURGE = "purge"
        const val STEP_SWEEP = "sweep"
        const val STEP_RETITLE = "retitle"
    }
}

/**
 * The repositories over the open Room catalogue, and the job's storage ports over them (architecture 2.3, 4 and 5.4).
 * [AppGraph.catalogue] gives the one instance.
 */
class Catalogue internal constructor(
    context: Context,
    graph: AppGraph,
    val database: ZirmetoDatabase,
    canceller: () -> RunningJobCanceller,
) {
    private val paths = graph.paths
    private val dispatchers = graph.dispatchers
    private val locks = graph.locks
    private val clock = graph.config.clock

    val documents = DocumentRepository(database, paths, dispatchers, locks, context.contentResolver, clock = clock)
    val checkpoints = CheckpointRepository(database, paths, dispatchers, locks)
    val voices = VoiceRepository(database, paths, dispatchers, checkpoints.names, clock)

    /** Finishes an interrupted adopt: the document, then the voices, then `work/` (architecture 4.1). */
    val adopter: SealedAdopter = SealedAdopter.of(documents, voices)
    val jobs = JobRepository(
        database,
        paths,
        dispatchers,
        locks,
        checkpoints,
        adopter,
        RunningJobCanceller { noteId -> canceller().cancelAndJoin(noteId) },
        speechChoice = { graph.speech.selected() },
        styleChoice = { graph.settings.transcriptStyle.first() },
        clock = clock,
    )
    val notes = NoteRepository(database, paths, dispatchers, locks, documents, graph.appScope, jobs, voices, clock)
    val imports = ImportRepository(
        database,
        paths,
        dispatchers,
        locks,
        documents,
        ImportSource.of(context.contentResolver),
        // Read at each import, in the app language of that moment (also below API 33).
        fallbackTitle = { context.inAppLanguage().getString(R.string.import_fallback_title) },
        clock = clock,
    )
    val recovery = RecoveryRepository(database, paths, dispatchers, locks, clock = clock)
    val rebuilder = CatalogueRepository(database, paths, dispatchers, locks, documents, voices, clock = clock)

    /** The storage ports of `TranscriptionJob` (architecture 5.4). */
    val jobStorage: JobStorage = RepositoryJobStorage(
        paths,
        locks,
        notes,
        documents,
        checkpoints,
        graph.settings,
        adopter,
        graph.namingGate,
        dispatchers.io,
    )
    val jobVoices: JobVoices = RepositoryJobVoices(voices, notes, documents)

    /** D119 local semantic passage search over the cached transcripts (`search_passages`). */
    val passages = PassageSearch(
        database.notes(),
        database.cache(),
        PassageIndex(paths.searchIndex),
        graph.config.passageEmbedders ?: graph.installedPassages,
        dispatchers.io,
    )
}

/** What the startup work of architecture 4.8 did. [failed] maps a step name to its error. */
data class StartupReport(
    val rebuild: RebuildReport? = null,
    /** The recordings that recovery repaired, for the "recording recovered" banner. */
    val recovered: List<String> = emptyList(),
    val reconcile: ReconcileReport? = null,
    val links: VoiceRepository.LinkSync? = null,
    val purged: Int = 0,
    val sweep: SweepReport? = null,
    val retitled: List<String> = emptyList(),
    val failed: Map<String, String> = emptyMap(),
)

/**
 * Where the app keeps its files (architecture 2.5 and 3.2): `filesDir` and `cacheDir`, or in a debug build a scratch
 * root named by `files/debug-root.txt` that survives process death (the kill-and-resume device check, section 9).
 * The models stay at `filesDir` either way, so a scratch root reuses the installed models.
 */
object AppRoots {
    const val DEBUG_ROOT_FILE = "debug-root.txt"

    /** The default and reserved names at the top of `filesDir`, which a scratch root must not be. */
    private val reserved: Set<String> =
        setOf("notes", "voices") + ModelPart.entries.flatMap { part -> part.models.map { it.directory.substringBefore('/') } }

    /**
     * The paths of this process. [debug] is `BuildConfig.DEBUG`: in a release build `debug-root.txt` is never read.
     * A missing, empty or unusable file gives the default paths.
     */
    fun resolve(filesDir: File, cacheDir: File, debug: Boolean): AppPaths {
        val scratch = if (debug) debugRoot(filesDir) else null
        return if (scratch == null) {
            AppPaths(root = filesDir, cache = cacheDir)
        } else {
            AppPaths(root = scratch, cache = File(cacheDir, scratch.name), modelRoot = filesDir)
        }
    }

    /**
     * The scratch root that `files/debug-root.txt` names: a path relative to `filesDir` (or absolute inside it), one
     * level or more below it, that is not one of the app's own directories. Null otherwise.
     */
    fun debugRoot(filesDir: File): File? {
        val file = File(filesDir, DEBUG_ROOT_FILE)
        val name = try {
            if (file.isFile) file.readText().trim() else ""
        } catch (_: IOException) {
            ""
        }
        if (name.isEmpty()) return null
        val base = filesDir.canonicalFile
        val target = (if (File(name).isAbsolute) File(name) else File(base, name)).canonicalFile
        val top = generateSequence(target) { it.parentFile }.firstOrNull { it.parentFile == base }
        return target.takeIf { top != null && top.name !in reserved && top.name != DEBUG_ROOT_FILE }
    }
}

/** A [Clock] that reads [millis] and [zone] at every call, so a zone change takes effect at once. */
private class ConfigClock(private val millis: () -> Long, private val zone: () -> ZoneId) : Clock() {
    override fun getZone(): ZoneId = zone()

    override fun withZone(zone: ZoneId): Clock = ConfigClock(millis) { zone }

    override fun instant(): Instant = Instant.ofEpochMilli(millis())

    override fun millis(): Long = millis.invoke()
}

private const val PRESSURE_POLL_MS = 5_000L
