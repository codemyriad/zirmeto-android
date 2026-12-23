package io.codemyriad.zirmeto

import android.app.Application
import android.os.StrictMode
import android.system.Os
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.codemyriad.zirmeto.data.AppPaths
import io.codemyriad.zirmeto.processing.NotificationChannels
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Builds the process's [AppGraph]. The instrumentation runner installs one on a scratch root. */
fun interface GraphFactory {
    fun create(app: ZirmetoApplication, paths: AppPaths): AppGraph
}

class ZirmetoApplication : Application() {
    /** Resolved once at process start, before StrictMode, so `files/debug-root.txt` is read only then. */
    private lateinit var paths: AppPaths

    /**
     * The process's graph, created on first use: a service start, or the first ON_START of the process (see
     * [onCreate]). Creating it starts the startup work of architecture 4.8 on IO, so that work runs once per process,
     * also when only a service starts.
     */
    private val graphStarted = AtomicBoolean(false)
    private val graphDelegate = lazy {
        graphStarted.set(true)
        val factory = graphFactory ?: GraphFactory { app, paths ->
            AppGraph(app, AppGraph.Config(paths, backupDirectory = backupDirectory, passageIndexing = true))
        }
        factory.create(this, paths)
    }

    val graph: AppGraph get() = graphDelegate.value

    /** Backup must never open Room or start inference in the backup process. */
    fun hasStartedGraph(): Boolean = graphStarted.get()

    lateinit var backupDirectory: File
        private set

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (graphDelegate.isInitialized() && level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            graph.summaries.pressure()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Never start the graph, database, job queue or reporters in the disposable driver process.
        if (BuildConfig.GALAXY_APP && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            if (getProcessName() == "$packageName:opencl") return
        }
        // Set before graph/sherpa initialization can load ORT.
        Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
        backupDirectory = noBackupFilesDir
        if (BuildConfig.PIXEL_APP) {
            PixelEncoderPack.active(noBackupFilesDir, android.os.Build.MODEL, android.os.Build.FINGERPRINT)?.let { pack ->
                Os.setenv("ZIRMETO_PIXEL_DISPATCH", applicationInfo.nativeLibraryDir, true)
                Os.setenv("ZIRMETO_PIXEL_ENCODER", pack.absolutePath, true)
            }
        }
        paths = AppRoots.resolve(filesDir, cacheDir, BuildConfig.DEBUG)
        if (paths.root != filesDir) Log.i(TAG, "Debug root: ${paths.root}")
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build())
        }
        NotificationChannels.create(this)
        // The first ON_START creates the graph: its startup work runs, and its coordinator starts a waiting queue
        // (architecture 4.8 and 5.3). Not at once: a JVM test installs its graphFactory after onCreate.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    graph
                }

                override fun onStop(owner: LifecycleOwner) {
                    graph.appScope.launch { graph.yieldEmbeddingSession() }
                }
            },
        )
    }

    companion object {
        private const val TAG = "Zirmeto"

        /**
         * The test hook: set before `Application.onCreate` (by the instrumentation runner) to build the graph on a
         * scratch root. Null in the app.
         */
        @Volatile
        var graphFactory: GraphFactory? = null
    }
}
