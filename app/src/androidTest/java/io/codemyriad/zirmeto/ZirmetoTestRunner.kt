package io.codemyriad.zirmeto

import android.app.Application
import android.os.Bundle
import android.util.Log
import androidx.test.runner.AndroidJUnitRunner
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.data.models.ModelFetcher
import io.codemyriad.zirmeto.qualification.HandsetQualificationAudit
import java.io.File

/**
 * The instrumentation runner (docs/architecture.md section 9). Before `Application.onCreate` it installs a graph
 * factory that builds the process's [AppGraph] on a scratch root, `filesDir/androidTest-<run>` with the cache in
 * `cacheDir/androidTest-<run>`, so a test never touches the user's notes, voices or settings. The models stay at
 * `filesDir`, so the tests use the installed models; with the argument `-e emptyModelRoot true` the model root is an
 * empty directory inside the scratch root instead (the download screen tests). The scratch root is deleted when the
 * run ends, and roots that an earlier run left behind (a crash) are deleted when a run starts. So is the database
 * lock file that androidx.sqlite keeps at `cacheDir/<absolute database path>.lck`.
 *
 * The graph gets the seams of [TestHooks]: they behave as the app does until a test sets them. On an empty model root
 * the model fetcher is [ScriptedModels], so such a run never downloads a model.
 *
 * With `-e keepRoot NAME` the run uses `filesDir/androidTest-kept-NAME` instead and keeps it when it ends, so a
 * later run with the same argument opens the same notes in a new process (scripts/note-opening-timing.sh). Other
 * runs leave kept roots alone; the script that made one removes it.
 */
class ZirmetoTestRunner : AndroidJUnitRunner() {
    private var root: File? = null
    private var cache: File? = null
    private var locks: File? = null
    private var kept: String? = null

    @Volatile private var graph: AppGraph? = null

    override fun onCreate(arguments: Bundle?) {
        emptyModelRoot = arguments?.getString(ARG_EMPTY_MODEL_ROOT) == "true"
        kept = arguments?.getString(ARG_KEEP_ROOT)?.takeIf { it.matches(KEPT_NAME) }
        super.onCreate(arguments)
    }

    override fun callApplicationOnCreate(app: Application) {
        val run = kept?.let { "$KEPT_PREFIX$it" } ?: "$PREFIX${System.currentTimeMillis()}-${android.os.Process.myPid()}"
        removeLeftovers(app.filesDir)
        removeLeftovers(app.cacheDir)
        removeLeftovers(File(app.cacheDir, app.filesDir.path))
        HandsetQualificationAudit.ReportStore.initialize(app.filesDir)
        val scratch = File(app.filesDir, run).also { root = it }
        val scratchCache = File(app.cacheDir, run).also { cache = it }
        locks = File(app.cacheDir, scratch.path)
        val models = if (emptyModelRoot) File(scratch, "models") else app.filesDir
        ZirmetoApplication.graphFactory = GraphFactory { application, _ ->
            val config = AppGraph.Config(
                AppPaths(root = scratch, cache = scratchCache, modelRoot = models),
                // An empty model root never downloads: its fetcher follows the script of the test.
                fetcher = if (emptyModelRoot) {
                    ScriptedModels.fetcher
                } else {
                    ModelFetcher.network(AppGraph.MODEL_USER_AGENT)
                },
                network = TestHooks.network(application),
                recording = AppGraph.RecordingHooks(
                    capture = TestHooks.capture(application),
                    platform = TestHooks.recordingPlatform(application),
                ),
                processing = AppGraph.ProcessingHooks(
                    jobs = TestHooks::jobs,
                    thermal = TestHooks.thermal(application),
                    environment = TestHooks::environment,
                    engines = TestHooks::engines,
                    onPrecomputeCheckpointed = { id, doneMs -> TestHooks.onPrecomputeCheckpointed?.invoke(id, doneMs) },
                    onPrecomputeStopped = { id, reason -> TestHooks.onPrecomputeStopped?.invoke(id, reason) },
                ),
            )
            AppGraph(application, config).also {
                graph = it
                // The voices question (D103) would sit over every meeting the flows open; NoteViewModelTest covers it.
                kotlinx.coroutines.runBlocking { it.settings.answerVoicesQuestion(null) }
            }
        }
        Log.i(TAG, "Scratch root $scratch, models in $models")
        super.callApplicationOnCreate(app)
    }

    override fun finish(resultCode: Int, results: Bundle?) {
        // The run ends either way: a graph whose work does not end in time is only logged.
        graph?.runCatching { close() }?.onFailure { Log.w(TAG, "The graph did not close cleanly", it) }
        if (kept == null) {
            root?.deleteRecursively()
            cache?.deleteRecursively()
            locks?.deleteRecursively()
        }
        super.finish(resultCode, results)
    }

    private fun removeLeftovers(directory: File) {
        directory.listFiles { file ->
            file.isDirectory && file.name.startsWith(PREFIX) && !file.name.startsWith(KEPT_PREFIX)
        }.orEmpty()
            .forEach { it.deleteRecursively() }
    }

    companion object {
        private const val TAG = "ZirmetoTestRunner"
        private const val PREFIX = "androidTest-"
        private const val KEPT_PREFIX = "androidTest-kept-"
        private val KEPT_NAME = Regex("[a-z0-9-]{1,32}")

        /** The instrumentation argument that names a kept scratch root (see the class comment). */
        const val ARG_KEEP_ROOT = "keepRoot"

        /** The instrumentation argument that gives the run an empty model root. */
        const val ARG_EMPTY_MODEL_ROOT = "emptyModelRoot"

        /** True when this run has an empty model root ([ARG_EMPTY_MODEL_ROOT]); a test that needs it checks it. */
        @Volatile
        var emptyModelRoot: Boolean = false
            private set
    }
}
