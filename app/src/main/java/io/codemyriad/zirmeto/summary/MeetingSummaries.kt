package io.codemyriad.zirmeto.summary

import android.database.sqlite.SQLiteException
import android.util.Log
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.data.db.SummaryDao
import io.codemyriad.zirmeto.engine.llm.LlamaSession
import io.codemyriad.zirmeto.engine.llm.SummarySession
import io.codemyriad.zirmeto.ui.note.SummaryStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

internal data class SavedSummary(val body: String, val stale: Boolean)

@Suppress("TooManyFunctions") // Lifecycle, scheduling and cancellation share the same job registry.
internal class MeetingSummaries(private val graph: AppGraph) {
    val models = SummaryModels(graph)
    val status = MutableStateFlow<Map<String, SummaryStatus>>(emptyMap())
    val cooling = MutableStateFlow(false)
    private var cooldown: Job? = null
    private var interruptions = 0
    private val jobs = mutableMapOf<String, Job>()
    private val requested = mutableSetOf<String>()
    private val cancelling = mutableSetOf<String>()
    internal var runtime: SummaryRuntime = PhoneRuntime(graph)

    @Volatile
    private var active: Job? = null
    val busy: Boolean get() = active != null

    fun saved(id: String) = flow {
        val dao = graph.awaitCatalogue().database.summaries()
        emitAll(
            dao.changes(id).distinctUntilChanged().map { version ->
                version?.body?.let { SavedSummary(it, dao.input(id, graph::speakerLabel)?.digest != version.digest) }
            },
        )
    }.flowOn(graph.dispatchers.io)

    // Persist before the processing service can stop. A cached process may be frozen or killed.
    suspend fun enqueue(id: String) = withContext(graph.dispatchers.io) {
        if (!runtime.installed()) return@withContext
        graph.awaitCatalogue().database.summaries().enqueue(id)
    }

    fun recover(dao: SummaryDao, adopted: List<String>) {
        if (adopted.isNotEmpty() && runtime.installed()) adopted.forEach(dao::enqueue)
        val failures = dao.recoverFailures().associateWith { SummaryStatus.FAILED }
        if (failures.isNotEmpty()) status.update { it + failures }
    }

    suspend fun resumePending() = withContext(graph.dispatchers.io) {
        if (cooling.value || !graph.maySummarize()) return@withContext
        if (runtime.select() == null && runtime.hasSupportedModel()) return@withContext
        val dao = graph.awaitCatalogue().database.summaries()
        for (id in dao.pending()) {
            val previous = synchronized(this@MeetingSummaries) { jobs[id] }
            if (previous?.isCancelled == true) previous.join()
            start(id, automatic = true)
        }
    }

    @Synchronized
    fun cancel(id: String) {
        // An interrupt may already own the cancellation cause. Keep retries out until Room commits the withdrawal.
        if (!cancelling.add(id)) return
        val job = jobs[id]
        if (job == null) finishCancellation(id) else job.cancel()
    }

    private fun finishCancellation(id: String) {
        graph.appScope.launch(graph.dispatchers.io) {
            val failure = try {
                graph.awaitCatalogue().database.summaries().finish(id)
                false
            } catch (error: SQLiteException) {
                Log.e("MeetingSummaries", "Cannot cancel pending summary", error)
                true
            }
            synchronized(this@MeetingSummaries) {
                cancelling.remove(id)
                status.update { if (failure) it + (id to SummaryStatus.FAILED) else it - id }
            }
        }
    }

    @Synchronized
    fun pressure() {
        if (jobs.isEmpty() && !cooling.value) return
        // Keep the pressure budget independent of RUNNING, queue and Room emissions.
        cooling.value = true
        cooldown?.cancel()
        val interval = RETRY_DELAYS_MS.getOrNull(interruptions++)
        cooldown = graph.appScope.launch(graph.dispatchers.io) {
            if (interval != null) {
                graph.config.summaryDelay(interval)
            } else {
                graph.visibility.visible.first { !it }
                graph.visibility.visible.first { it }
            }
            val timer = currentCoroutineContext().job
            synchronized(this@MeetingSummaries) {
                if (cooldown == timer) {
                    if (interval == null) interruptions = 0
                    cooling.value = false
                }
            }
        }
        interrupt()
    }

    @Synchronized
    fun interrupt() {
        jobs.values.toList().forEach { it.cancel() }
    }

    suspend fun yieldToSpeech() {
        active?.let {
            it.cancel()
            it.join()
        }
    }

    @OptIn(DelicateCoroutinesApi::class) // Persist manual requests even when immediately interrupted.
    @Synchronized
    fun start(id: String, automatic: Boolean = false) {
        val coolingDown = automatic && cooling.value
        val manualDisabled = !automatic && !graph.config.summaryPreview
        if (manualDisabled || coolingDown || id in cancelling) return
        // A tap can also join an automatic job still waiting for the model lock or checksum.
        if (!automatic) {
            requested.add(id)
            status.update { if (it[id] == SummaryStatus.RUNNING) it else it + (id to SummaryStatus.PREPARING) }
        }
        if (id in jobs) return
        var result: Result? = null
        val job = graph.appScope.launch(graph.dispatchers.io, start = CoroutineStart.ATOMIC) {
            try {
                // ATOMIC also covers an interruption before the worker gets its first turn.
                if (!automatic) withContext(NonCancellable) { graph.awaitCatalogue().database.summaries().enqueue(id) }
                result = awaitTurn(id, automatic)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                fail(id)
            } catch (_: LinkageError) {
                fail(id)
            }
        }
        jobs[id] = job
        job.invokeOnCompletion { cause -> completed(id, cause, result) }
    }

    @Synchronized
    private fun completed(id: String, cause: Throwable?, result: Result?) {
        jobs.remove(id)
        val manual = requested.remove(id)
        if (id in cancelling) return finishCancellation(id)
        status.update { states ->
            when {
                manual && cause is CancellationException ->
                    states + (id to SummaryStatus.INTERRUPTED)
                manual && result == Result.DEFERRED && states[id] == SummaryStatus.PREPARING ->
                    states + (id to SummaryStatus.INTERRUPTED)
                states[id] == SummaryStatus.RUNNING || states[id] == SummaryStatus.PREPARING -> states - id
                else -> states
            }
        }
    }

    private suspend fun awaitTurn(id: String, automatic: Boolean): Result {
        currentCoroutineContext().ensureActive()
        if (automatic) checkPending(id)?.let { return it }
        while (true) {
            graph.processing.blocksSummaries.first { !it }
            cooling.first { !it }
            if (automatic || graph.summaryIdle()) break
            graph.config.summaryDelay(RETRY_DELAYS_MS.first())
        }
        return runWhenIdle(id, automatic)
    }

    private suspend fun checkPending(id: String): Result? {
        val dao = graph.awaitCatalogue().database.summaries()
        return when {
            dao.saved(id)?.pending != true -> Result.COMPLETE
            !graph.visibility.visible.value -> Result.DEFERRED
            !runtime.installed() -> {
                status.update { it + (id to SummaryStatus.MISSING) }
                dao.finish(id)
                Result.UNAVAILABLE
            }
            else -> null
        }
    }

    private suspend fun runWhenIdle(id: String, automatic: Boolean): Result {
        val dao = graph.awaitCatalogue().database.summaries()
        return models.lock.withLock {
            val context = currentCoroutineContext()
            active = context.job
            try {
                context.ensureActive()
                if (automatic && (!graph.visibility.visible.value || !graph.maySummarize())) return@withLock Result.DEFERRED
                val result = generate(id, automatic)
                context.ensureActive()
                if (result != Result.DEFERRED) dao.finish(id)
                if (result == Result.COMPLETE) {
                    synchronized(this@MeetingSummaries) { if (!cooling.value) interruptions = 0 }
                }
                result
            } finally {
                active = null
                // Native calls can throw on stop. Preserve the cancellation cause for cleanup.
                context.ensureActive()
            }
        }
    }

    private suspend fun fail(id: String) {
        currentCoroutineContext().ensureActive()
        try {
            graph.awaitCatalogue().database.summaries().finish(id)
        } catch (error: SQLiteException) {
            Log.e("MeetingSummaries", "Cannot clear pending summary", error)
        }
        status.update { it + (id to SummaryStatus.FAILED) }
    }

    private enum class Result { COMPLETE, NO_INPUT, DEFERRED, UNAVAILABLE }

    private suspend fun generate(id: String, automatic: Boolean): Result {
        val catalogue = graph.awaitCatalogue()
        val context = currentCoroutineContext()
        val pipeline = SummaryPipeline(catalogue.database.summaries(), graph::speakerLabel, graph.config.clock) {
            context.ensureActive()
        }
        val tier = runtime.verifiedTier()
        return if (tier == null) {
            val installed = runtime.installed()
            val defer = installed && runtime.hasSupportedModel()
            if (!automatic || !defer || synchronized(this) { id in requested }) {
                val reason = when {
                    !installed -> SummaryStatus.MISSING
                    !graph.summaryIdle() || graph.processing.blocksSummaries.value -> SummaryStatus.INTERRUPTED
                    else -> SummaryStatus.LIMITED
                }
                status.update { it + (id to reason) }
            }
            if (defer) Result.DEFERRED else Result.UNAVAILABLE
        } else {
            val titleOnly = !graph.config.summaryPreview
            val input = pipeline.prepare(id, titleOnly) ?: return Result.NO_INPUT
            context.ensureActive()
            graph.yieldEmbeddingSession()
            status.update { it + (id to SummaryStatus.RUNNING) }
            val model = localModels.single { it.id == tier.tier.model.id }
            val root = graph.paths.modelRoot
            context.ensureActive()
            val dao = catalogue.database.summaries()
            check(dao.beginAttempt(id) == 1)
            try {
                suspendCancellableCoroutine { continuation ->
                    runtime.session(tier.modelId).use { session ->
                        continuation.invokeOnCancellation { session.stop() }
                        session.load(model.path(root, model.artifacts.single().name), tier.launch())
                        context.ensureActive()
                        if (titleOnly) {
                            pipeline.refineDraft(id, input, tier, session)
                        } else {
                            pipeline.run(id, input, tier, model.sourceSha256, session)
                        }
                    }
                    continuation.resume(Unit)
                }
            } finally {
                // A cooperative stop is a clean exit, even if the native call threw.
                dao.resetAttempts(id)
            }
            context.ensureActive()
            catalogue.documents.retitle(id)
            Result.COMPLETE
        }
    }
}

/** Retry on foreground and queue recovery. Bound probes for memory changes that have no event. */
internal suspend fun AppGraph.retryPendingSummaries() = withContext(dispatchers.io) {
    val pending = awaitCatalogue().database.summaries().pendingIds()
    combine(
        pending,
        visibility.visible,
        processing.blocksSummaries,
        summaries.status,
    ) { requested, visible, blocked, states ->
        requested.takeIf { visible && !blocked && SummaryStatus.RUNNING !in states.values }
    }.distinctUntilChanged().collectLatest { waiting ->
        if (!waiting.isNullOrEmpty()) probePendingSummaries()
    }
}

// A stopped job can clear RUNNING before combine has seen the pressure signal.
// Read the current cooldown on each new wait so a stale snapshot cannot spend
// the immediate retry while resumePending still has to decline it.
private suspend fun AppGraph.probePendingSummaries() {
    summaries.cooling.collectLatest { cooling ->
        if (cooling) return@collectLatest
        summaries.resumePending()
        for (interval in RETRY_DELAYS_MS) {
            config.summaryDelay(interval)
            summaries.resumePending()
        }
    }
}

@Suppress("MagicNumber") // Bounded retry schedule after the immediate probe.
private val RETRY_DELAYS_MS = listOf(5_000L, 15_000L, 60_000L)

internal interface SummaryRuntime {
    fun installed(): Boolean
    suspend fun hasSupportedModel(): Boolean
    suspend fun select(): TierSelection.Local?
    suspend fun verifiedTier(): TierSelection.Local?
    fun session(model: String): SummarySession
}

internal class PhoneRuntime(private val graph: AppGraph) : SummaryRuntime {

    override fun installed() = graph.summaries.models.usable.any { it.ready(graph.paths.modelRoot) }

    override fun session(model: String) = LlamaSession(model)

    override suspend fun verifiedTier(): TierSelection.Local? {
        val tier = select()?.takeIf { graph.maySummarize() } ?: return null
        val model = localModels.single { it.id == tier.tier.model.id }
        try {
            runInterruptible { graph.modelCheck.require(model, graph.paths.modelRoot) }
        } catch (error: UserFacingException) {
            // The check deleted the damaged weights: Settings must offer the download again.
            if (error.failure == Failure.VERIFY) graph.summaries.models.refresh()
            throw error
        }
        return tier.takeIf { graph.maySummarize() && select()?.tier == tier.tier }
    }

    override suspend fun hasSupportedModel() = graph.summaries.models.tiers().hasSupportedModel

    override suspend fun select() = graph.summaries.models.tiers().select()
}
