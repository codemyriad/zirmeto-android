package io.codemyriad.zirmeto.summary

import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.llm.LocalLlmTiers
import io.codemyriad.zirmeto.core.llm.PhoneTierPolicy
import io.codemyriad.zirmeto.core.llm.TierSelection
import io.codemyriad.zirmeto.core.llm.TitleRefinement
import io.codemyriad.zirmeto.core.models.Artifact
import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.models.PhoneMemory
import io.codemyriad.zirmeto.ui.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.MessageDigest

/** Decoded pins from the reference harness GGUFs. Add Artifact.download only with a published dist pin. */
@Suppress("MagicNumber") // Exact upstream byte lengths.
internal val phoneModels = listOf(
    gguf(
        "gemma-4-e2b-it-iq4_xs-q8_0",
        "gemma-4-E2B-it-IQ4_XS.gguf",
        2_983_944_288L,
        "c149620926221669c4941ae6dac259953cc729c48e4a4edb69e9807b782fd1e3",
    ),
    gguf(
        "gemma-4-e4b-it-q4_k_m-q8_0",
        "gemma-4-E4B-it-Q4_K_M.gguf",
        4_977_171_584L,
        "85a896a047553e842f25297ee5b031d64ff30147d9c4af17b1e4b394cd1fab87",
    ),
)

/** D-1535: names meetings in normal builds. Never summarizes. */
internal val titleModel = ModelCatalog.TITLE_REFINEMENT

internal val localModels = phoneModels + titleModel

private val summaryIds = phoneModels.map { it.id }.toSet()

private fun gguf(id: String, name: String, bytes: Long, hash: String) =
    ModelDescriptor(id, hash, listOf(Artifact(name, bytes, hash)))

/** The downloaded bytes of an interrupted installation, which a resume does not fetch again. */
private fun keptBytes(model: ModelDescriptor, root: File): Long = model.artifacts.mapNotNull { it.download }
    .sumOf { it.size - ArtifactFetcher.bytesToFetch(it, model.directory(root)) }

internal data class ModelFiles(
    val installed: Set<String> = emptySet(),
    val partial: Set<String> = emptySet(),
    val operation: String? = null,
    val percent: Int = 0,
    val error: Int? = null,
    val eligible: Set<String>? = null,
    val diskLimited: Set<String> = emptySet(),
)

internal class PhoneTiers(
    catalog: LocalLlmTiers,
    memory: PhoneMemory,
    val installed: Set<String>,
    titlesOnly: Boolean = false,
    kept: Map<String, Long> = emptyMap(),
) {
    private val cap = PhoneTierPolicy.maxRank(catalog, memory.totalRamGib)
    private val summaryTiers = catalog.tiers.filter { it.rank <= cap && it.model.id in summaryIds }

    // Titles prefer the small model, but reuse an installed summary model rather than ask for a second download.
    private val supported = if (titlesOnly) listOf(TitleRefinement.TIER) + summaryTiers else summaryTiers
    val hasSupportedModel = supported.any { it.model.id in installed }

    // The disk floor reserves space for installation only, less the bytes [kept] of an interrupted download.
    // Available RAM matters on every run.
    private val fitsRam = supported.filter { memory.availRamGib != null && memory.availRamGib >= it.minFreeRamGib }
    val diskLimited = fitsRam.filter {
        it.model.id !in installed && memory.freeDiskGib < it.minDiskGib - (kept[it.model.id] ?: 0L) / BYTES_PER_GIB
    }.map { it.model.id }.toSet()
    val eligible = fitsRam.map { it.model.id }.toSet() - diskLimited

    // The title model first, then the catalog in descending rank order. Phones use the base KV setting even on tablets.
    fun select() = fitsRam.firstOrNull { it.model.id in installed }?.let {
        TierSelection.Local(it, it.model.id, it.model.kvCache, gpuBacked = false)
    }

    private companion object {
        const val BYTES_PER_GIB = 1024.0 * 1024.0 * 1024.0
    }
}

internal class SummaryModels(private val graph: AppGraph) {
    private val root = graph.paths.modelRoot
    private val catalog by lazy { LocalLlmTiers.bundled() }
    internal var probe: suspend () -> PhoneMemory = graph.localLlmTier::probe
    private val titlesOnly = !graph.config.summaryPreview

    /** What this build can run: a summary never uses the title model. */
    val usable = if (titlesOnly) localModels else phoneModels

    /** What this build installs. The row of any other model only removes its files. */
    val installable = if (titlesOnly) listOf(titleModel) else phoneModels

    /** Settings rows: offers the title model when [offer] is true, and keeps existing or active files removable. */
    fun offered(files: ModelFiles, offer: Boolean = true) = if (titlesOnly) {
        val title = if (offer || titleModel.id in files.partial || files.operation == titleModel.id) {
            installable
        } else {
            emptyList()
        }
        title + phoneModels.filter { it.id in files.partial || files.operation == it.id }
    } else {
        installable
    }

    val lock = Mutex()
    private val inspection = Mutex()
    private val files = MutableStateFlow(ModelFiles())
    val state = files.asStateFlow()
    private var task: Job? = null

    suspend fun refresh() = kotlinx.coroutines.withContext(graph.dispatchers.io) {
        inspection.withLock {
            if (files.value.operation == null) inspect()
        }
    }

    suspend fun tiers(): PhoneTiers {
        val installed = localModels.filter { it.ready(root) }.map { it.id }.toSet()
        val kept = localModels.associate { it.id to keptBytes(it, root) }
        return PhoneTiers(catalog, probe(), installed, titlesOnly, kept)
    }

    private suspend fun inspect(error: Int? = null) {
        val tiers = tiers()
        files.value = ModelFiles(
            installed = tiers.installed,
            partial = localModels.filter { it.directory(root).exists() }.map { it.id }.toSet(),
            eligible = tiers.eligible,
            diskLimited = tiers.diskLimited,
            error = error,
        )
    }

    fun cancel() = task?.cancel()

    fun remove(model: ModelDescriptor) = change(model) {
        val dir = model.directory(root)
        Files.deleteIfExists(File(dir, model.markerFile).toPath())
        if (!dir.deleteRecursively()) throw IOException("remove")
    }

    fun install(model: ModelDescriptor, source: (() -> InputStream)? = null) = change(model) {
        if (!model.ready(root)) {
            val artifact = model.artifacts.single()
            val download = artifact.download
            val remaining = download?.let { ArtifactFetcher.bytesToFetch(it, model.directory(root)) } ?: 0L
            val required = if (source == null) artifact.size + remaining else artifact.size
            if (root.usableSpace < required + ArtifactFetcher.SLACK_BYTES) throw UserFacingException(Failure.SPACE)
            if (source != null) {
                source().use { importVerified(model, root, it) { bytes -> progress(bytes, artifact.size) } }
            } else {
                checkNotNull(download)
                graph.models.installSession {
                    graph.models.installModelBlocking(model) { bytes, _ -> progress(bytes, download.size) }
                }
            }
        }
    }

    private fun progress(bytes: Long, total: Long) {
        files.value = files.value.copy(percent = (bytes.coerceIn(0, total) * PERCENT / total).toInt())
    }

    @Synchronized
    private fun change(model: ModelDescriptor, action: () -> Unit) {
        if (task?.isCompleted == false) return
        task = graph.appScope.launch(graph.dispatchers.io) {
            inspection.withLock {
                files.value = files.value.copy(operation = model.id, percent = 0, error = null)
            }
            var error: Int? = null
            try {
                // Show the operation and Cancel while inference still owns the model.
                lock.withLock { runInterruptible { action() } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                error = message(failure)
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    inspection.withLock { inspect(error) }
                }
            }
        }
    }

    private fun message(error: Exception): Int? {
        val cause = (error as? UserFacingException)?.failure ?: (error as? IOException)?.let(ArtifactFetcher::localFailure)
        return when {
            cause == Failure.CANCELLED -> null
            cause == Failure.SPACE -> R.string.ui_banner_dl_no_space_title
            cause == Failure.VERIFY -> R.string.ui_banner_dl_file_check_title
            cause == Failure.MODEL_UNAVAILABLE -> R.string.ui_banner_dl_model_unavailable_body
            generateSequence<Throwable>(error) { it.cause }.any { it is SocketTimeoutException } ->
                R.string.ui_summary_timeout
            cause == Failure.DOWNLOAD && !graph.network.validated() -> R.string.ui_banner_dl_no_connection_title
            else -> R.string.ui_banner_dl_install_failed_title
        }
    }

    private companion object {
        const val PERCENT = 100
    }
}

@Suppress("ThrowsCount", "NestedBlockDepth") // Abort the copy immediately on cancellation, short input or a bad digest.
internal fun importVerified(model: ModelDescriptor, root: File, source: InputStream, progress: (Long) -> Unit) {
    val directory = model.directory(root)
    Files.createDirectories(directory.toPath())
    val file = model.artifacts.single()
    val temporary = File(directory, "import.part")
    val digest = MessageDigest.getInstance("SHA-256")
    try {
        temporary.outputStream().use { out ->
            val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
            var copied = 0L
            while (copied < file.size) {
                if (Thread.currentThread().isInterrupted) throw UserFacingException(Failure.CANCELLED)
                val count = source.read(bytes, 0, minOf(bytes.size.toLong(), file.size - copied).toInt())
                if (count <= 0) throw UserFacingException(Failure.VERIFY)
                out.write(bytes, 0, count)
                digest.update(bytes, 0, count)
                copied += count
                progress(copied)
            }
            out.fd.sync()
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (hash != file.sha256) throw UserFacingException(Failure.VERIFY)
        if (!temporary.renameTo(File(directory, file.name))) throw IOException("install")
        temporary.outputStream().use {
            it.write(model.markerValue.toByteArray())
            it.fd.sync()
        }
        if (!temporary.renameTo(File(directory, model.markerFile))) throw IOException("marker")
    } finally {
        temporary.delete()
    }
}
