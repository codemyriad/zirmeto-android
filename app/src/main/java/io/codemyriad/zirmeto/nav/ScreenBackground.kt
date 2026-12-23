package io.codemyriad.zirmeto.nav

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.recording.GraphRecordingPorts
import io.codemyriad.zirmeto.recording.RecordingRoute
import io.codemyriad.zirmeto.recording.RecordingViewModel
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/** The screen background alone, while a route waits for its first state. */
@Composable
@Suppress("FunctionNaming") // Composables are nouns in PascalCase.
fun ScreenBackground(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(ZirmetoTheme.colors.bg))
}

/** Recording entry registered on the app's [NavDisplay], handing off to [NoteKey] once active (D130). */
internal fun EntryProviderScope<NavKey>.recordingEntry(
    graph: AppGraph,
    backStack: NavBackStack<NavKey>,
    metadata: Map<String, Any>,
) {
    entry<RecordingKey>(metadata = metadata) { key ->
        val viewModel = viewModel {
            RecordingViewModel(
                createSavedStateHandle(),
                GraphRecordingPorts(graph),
                returnOnly = key.returnOnly,
                handOffToNote = true,
            )
        }
        RecordingRoute(viewModel, recordingNavigator(backStack))
    }
}

/** Starts [intent] (a system screen or the browser); a device without an activity for it only logs. */
fun Context.startSystemScreen(intent: Intent) {
    try {
        startActivity(intent)
    } catch (missing: ActivityNotFoundException) {
        Log.w("ZirmetoNav", "No activity for ${intent.action}", missing)
    }
}
