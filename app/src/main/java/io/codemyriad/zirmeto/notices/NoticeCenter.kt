package io.codemyriad.zirmeto.notices

import android.content.Context
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.data.db.LibraryRow
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.notes.ImportOutcome
import io.codemyriad.zirmeto.data.voices.VoiceProblem
import io.codemyriad.zirmeto.engine.job.DownloadError
import io.codemyriad.zirmeto.engine.job.InstallOutcome
import io.codemyriad.zirmeto.processing.ProcessingState
import io.codemyriad.zirmeto.recording.CaptureFormat
import io.codemyriad.zirmeto.ui.banner.BannerKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Merges the coordinator, the recorder, the startup report (recovered recordings), the models, the settings, the
 * imports and the notification permission into one [NoticeFacts] (architecture 5.1). The screens turn it into their
 * banner lists with [Notices]. One instance per process (`AppGraph.notices`).
 *
 * The notices the user closes are remembered where features.md says: RECOVERED in `notices.recoveredAck`, NO_ENCODER
 * in `notices.opusNativeAck`, an import error and a download failure until the next import or download.
 */
class NoticeCenter(private val graph: AppGraph, context: Context, val imports: ImportTracker<ImportOutcome>) {
    private val app = context.applicationContext
    private val settings = graph.settings
    private val notificationsOff = MutableStateFlow(!notificationsEnabled())
    private val downloadFailure = MutableStateFlow<DownloadFailure?>(null)

    /** Whether `libzirmeto_opus` loads (sealing needs it); probed once per process. */
    private val encoderLoads: Boolean by lazy { OpusLibrary.loads() }

    private val library: Flow<List<LibraryRow>> = flow {
        emitAll(graph.awaitCatalogue().notes.library())
    }.catch { error ->
        // The other facts must still flow: the Library shows LIB_UNAVAILABLE itself.
        Log.w(TAG, "The library cannot be read for the notices", error)
        emit(emptyList())
    }

    private val voicesProblem: Flow<VoiceProblem?> = flow {
        emitAll(graph.awaitCatalogue().voices.people().map { it.problem })
    }.catch { error ->
        Log.w(TAG, "The saved voices cannot be read for the notices", error)
        emit(null)
    }

    private val recovered: Flow<RecoveredNotice?> =
        combine(graph.startupReport, library, settings.recoveredAck) { report, rows, ack ->
            val ids = report?.recovered.orEmpty().toSet()
            val fresh = rows.filter { it.id in ids && it.createdAt > ack }
            val latest = fresh.maxByOrNull { it.createdAt } ?: return@combine null
            RecoveredNotice(fresh.size, latest.id, latest.durationMs, latest.createdAt)
        }

    private val consented: Flow<Boolean> =
        combine(
            settings.speechConsentAt,
            settings.cohereConsentAt,
            graph.models.status,
            graph.speech.state,
        ) { parakeet, cohere, status, speech ->
            val part = speech.selected.speechPart
            val approved = if (part == ModelPart.COHERE) cohere else parakeet
            part == null || approved != null || status[part] == ModelStatus.Ready
        }

    private val encoder: Flow<Pair<Boolean, Boolean>> =
        combine(settings.opusNativeAck, settings.lastRecordingFormat) { acknowledged, format ->
            (!acknowledged && !encoderLoads) to (format == CaptureFormat.M4A.extension)
        }

    private val processing: Flow<ProcessingState> = flow { emitAll(graph.processing.state) }

    /** Every fact the banners need; shared while a screen shows banners. */
    val facts: StateFlow<NoticeFacts> = combine(
        combine(processing, recovered, consented, encoder) { state, recovered, consented, encoder ->
            NoticeFacts(
                hold = state.hold != null,
                queued = state.queue.size,
                jobRunning = state.running != null || state.downloading,
                recovered = recovered,
                consented = consented,
                encoderMissing = encoder.first,
                m4a = encoder.second,
            )
        },
        notificationsOff,
        imports.state,
        downloadFailure,
        voicesProblem.distinctUntilChanged(),
    ) { facts, off, imports, download, voices ->
        facts.copy(notificationsOff = off, imports = imports, downloadFailure = download, voicesProblem = voices)
    }.combine(graph.parakeetRecommendation.state) { facts, parakeet ->
        facts.copy(parakeet = parakeet)
    }.combine(settings.parakeetDefaultNotice) { facts, announcement ->
        facts.copy(parakeetNowDefault = announcement)
    }.combine(graph.models.status) { facts, status ->
        facts.copy(speakerModel = status[ModelPart.SPEAKERS])
    }.stateIn(graph.appScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), NoticeFacts())

    init {
        graph.appScope.launch { followDownloads() }
    }

    /** Reads the notification permission again (a screen calls it at ON_RESUME, after the system settings). */
    fun refreshNotifications() {
        notificationsOff.value = !notificationsEnabled()
        graph.parakeetRecommendation.refresh()
    }

    /** The user closed the banner of [kind], or acted on it in a way that ends it. */
    fun dismiss(kind: BannerKind) {
        when (kind) {
            BannerKind.PARAKEET_NOW_DEFAULT -> graph.appScope.launch {
                guarded("dismiss the Parakeet default announcement") { settings.dismissParakeetDefaultNotice() }
            }
            BannerKind.PARAKEET_RECOMMENDED -> graph.appScope.launch {
                guarded("dismiss the Parakeet suggestion") { settings.dismissParakeetSuggestion() }
            }
            BannerKind.RECOVERED -> graph.appScope.launch {
                guarded("acknowledge the recovered recordings") {
                    facts.value.recovered?.let { settings.acknowledgeRecovered(it.latestAt) }
                }
            }
            BannerKind.NO_ENCODER -> graph.appScope.launch {
                guarded("acknowledge the missing encoder") { settings.acknowledgeOpusNative() }
            }
            BannerKind.IMPORT_TOO_LARGE, BannerKind.IMPORT_NO_SPACE, BannerKind.IMPORT_WAV, BannerKind.IMPORT_OPEN ->
                imports.dismissFailure()
            BannerKind.DL_NO_CONNECTION, BannerKind.DL_STOPPED, BannerKind.DL_NO_SPACE, BannerKind.DL_FILE_CHECK,
            BannerKind.DL_INSTALL_FAILED, BannerKind.DL_MODEL_UNAVAILABLE,
            -> downloadFailure.value = null
            else -> Unit
        }
    }

    /** Standalone outcomes retain unrelated failed roles while another model downloads. */
    private suspend fun followDownloads() {
        graph.installOwner.lastOutcome.collect { outcome ->
            downloadFailure.value = outcome?.let {
                standaloneFailure(it, graph.config.clock(), graph.network.validated())
            }
        }
    }

    private fun notificationsEnabled(): Boolean = NotificationManagerCompat.from(app).areNotificationsEnabled()

    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            Log.w(TAG, "Cannot $what", error)
        }
    }

    private companion object {
        const val TAG = "ZirmetoNotices"
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** Explicit standalone optional downloads report their failures too; a job can still treat those as best effort. */
internal fun standaloneFailure(outcome: InstallOutcome, at: Long, online: Boolean): DownloadFailure? = when (outcome) {
    is InstallOutcome.Failed -> DownloadFailure(outcome.error, outcome.requiredFreeBytes, at)
    is InstallOutcome.Installed -> {
        val failed = outcome.failed.entries.firstOrNull()
        val part = failed?.key ?: outcome.skipped.firstOrNull()
        if (part == null) {
            null
        } else {
            val error = failed?.value ?: if (online) DownloadError.INSTALL else DownloadError.NO_CONNECTION
            val free = if (error == DownloadError.NOT_ENOUGH_STORAGE) {
                ModelPlan(listOf(ModelPlan.Item(part, part.models))).requiredFreeBytes
            } else {
                0L
            }
            DownloadFailure(error, free, at)
        }
    }
    is InstallOutcome.NeedsConsent -> null
}

/** Whether `libzirmeto_opus` can be loaded: the Zirmeto document writer needs it (features.md 13.5 NO_ENCODER). */
internal object OpusLibrary {
    fun loads(): Boolean = try {
        System.loadLibrary("zirmeto_opus")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }
}
