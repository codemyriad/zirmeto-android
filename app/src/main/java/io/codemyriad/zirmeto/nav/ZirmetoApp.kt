package io.codemyriad.zirmeto.nav

import android.content.Context
import android.util.Log
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.NavDisplay
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.library.GraphLibraryPorts
import io.codemyriad.zirmeto.library.LibraryRoute
import io.codemyriad.zirmeto.library.LibraryViewModel
import io.codemyriad.zirmeto.licenses.AssetLicensesPorts
import io.codemyriad.zirmeto.licenses.LicensesRoute
import io.codemyriad.zirmeto.licenses.LicensesViewModel
import io.codemyriad.zirmeto.models.GraphModelDownloadPorts
import io.codemyriad.zirmeto.models.GuideRoute
import io.codemyriad.zirmeto.models.ModelDownloadRoute
import io.codemyriad.zirmeto.models.ModelDownloadViewModel
import io.codemyriad.zirmeto.models.OptionalDownloadRoute
import io.codemyriad.zirmeto.note.GraphNotePorts
import io.codemyriad.zirmeto.note.NoteRoute
import io.codemyriad.zirmeto.note.NoteViewModel
import io.codemyriad.zirmeto.processing.StartOrigin
import io.codemyriad.zirmeto.recorder.GraphRecorderLivePorts
import io.codemyriad.zirmeto.recorder.GraphRecorderScreenPorts
import io.codemyriad.zirmeto.recorder.RecorderLiveRoute
import io.codemyriad.zirmeto.recorder.RecorderLiveViewModel
import io.codemyriad.zirmeto.recorder.RecorderRoute
import io.codemyriad.zirmeto.recorder.RecorderViewModel
import io.codemyriad.zirmeto.recording.GraphRecordingPorts
import io.codemyriad.zirmeto.recording.RecordingRoute
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.recording.RecordingViewModel
import io.codemyriad.zirmeto.settings.GraphSettingsPorts
import io.codemyriad.zirmeto.settings.SettingsRoute
import io.codemyriad.zirmeto.settings.SettingsViewModel
import io.codemyriad.zirmeto.transfer.TransferResultHost
import io.codemyriad.zirmeto.trash.GraphTrashPorts
import io.codemyriad.zirmeto.trash.TrashRoute
import io.codemyriad.zirmeto.trash.TrashViewModel
import io.codemyriad.zirmeto.ui.components.LocalNoteBounds
import io.codemyriad.zirmeto.ui.licenses.LicensesBackTo
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import io.codemyriad.zirmeto.ui.trash.TrashBackTo
import io.codemyriad.zirmeto.voices.GraphSavedVoicesPorts
import io.codemyriad.zirmeto.voices.SavedVoicesRoute
import io.codemyriad.zirmeto.voices.SavedVoicesViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * The app's navigation (docs/architecture.md section 6, docs/design/ui.md section 9): one [NavDisplay] over the
 * saved back stack, with the Library at the bottom. Each entry keeps its saveable state and its own ViewModels.
 * [links] are the deep links that [io.codemyriad.zirmeto.MainActivity] receives; each one changes the back stack as
 * [DeepLinks] says.
 */
@Composable
@Suppress("FunctionNaming") // Composables are nouns in PascalCase.
fun ZirmetoApp(graph: AppGraph, links: Flow<DeepLink>, modifier: Modifier = Modifier) {
    val backStack = rememberNavBackStack(LibraryKey)
    val noteBounds = rememberNoteBounds()
    val morph = remember { NoteMorph() }
    val context = LocalContext.current
    val window = LocalWindowInfo.current.containerSize
    val wide = with(LocalDensity.current) {
        ListDetailSceneStrategy.isWide(window.width.toDp().value.toInt(), window.height.toDp().value.toInt())
    }
    LaunchedEffect(links) { links.collect { link -> open(graph, backStack, link) } }
    // A viewed file's note opens when its import ends, also in an activity that was recreated meanwhile.
    LaunchedEffect(graph) {
        graph.viewedImports.ready.collect { ready ->
            for (noteId in ready) {
                backStack.replaceWith(DeepLinks.imported(backStack, noteId))
                graph.viewedImports.take(noteId)
            }
        }
    }
    // The screen on top sets the bar icons; during a back gesture they stay those of that screen until it pops.
    SystemBarsAppearance(darkIcons = darkBarIcons(backStack.lastOrNull(), isSystemInDarkTheme()))
    CompositionLocalProvider(LocalNoteBounds provides noteBounds) {
        NavDisplay(
            backStack = backStack,
            modifier = modifier.fillMaxSize().background(ZirmetoTheme.colors.bg),
            onBack = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) },
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator(),
            ),
            // A wide window shows the Library beside what it opens. Otherwise the Library stays composed under a note
            // it opened, so closing the note does not compose it again.
            sceneStrategies = listOf(
                remember(wide) { ListDetailSceneStrategy(wide) },
                remember { LibraryNoteSceneStrategy(morph) },
            ),
            transitionSpec = { appPush(morph) },
            popTransitionSpec = { appPop(morph) },
            predictivePopTransitionSpec = { _ -> appPop(morph) },
            entryProvider = entryProvider {
                entry<LibraryKey>(metadata = LibraryNoteScenes.library()) {
                    val viewModel = viewModel {
                        LibraryViewModel(createSavedStateHandle(), GraphLibraryPorts(graph, context), graph.clock())
                    }
                    LibraryRoute(viewModel, libraryNavigator(backStack) { activeNoteId(graph.recording.state.value) })
                }
                entry<NoteKey>(metadata = LibraryNoteScenes.note()) { key ->
                    NoteEntry(key, graph, backStack, noteBounds, morph)
                }
                entry<RecordingKey>(metadata = recordingTransitions) { key ->
                    val viewModel = viewModel {
                        val ports = GraphRecordingPorts(graph)
                        RecordingViewModel(
                            createSavedStateHandle(),
                            ports,
                            returnOnly = key.returnOnly,
                            handOffToNote = true,
                        )
                    }
                    RecordingRoute(viewModel, recordingNavigator(backStack))
                }
                screenEntries(graph, backStack, context)
            },
        )
        TransferResultHost(graph.transfers)
    }
}

@Composable
@Suppress("FunctionNaming")
private fun NoteEntry(
    key: NoteKey,
    graph: AppGraph,
    backStack: NavBackStack<NavKey>,
    noteBounds: io.codemyriad.zirmeto.ui.components.NoteBounds,
    morph: NoteMorph,
) {
    val context = LocalContext.current
    val viewModel = viewModel {
        NoteViewModel(
            createSavedStateHandle(),
            key,
            GraphNotePorts(graph, context),
            graph.clock(),
            recentWords = graph.recentWords,
        )
    }
    val top = backStack.lastOrNull()
    val withLibrary = top is LibraryKey || (top == key && backStack.below(key) is LibraryKey)
    val transitionRunning = isNoteTransitionRunning(withLibrary)
    NoteRoute(
        viewModel = viewModel,
        navigator = noteNavigator(backStack, noteBounds, key.noteId),
        isCurrent = top == key,
        modifier = Modifier.noteContainerTransition(key.noteId, morph),
        transitionRunning = transitionRunning,
    )
}

/** Model download, Settings, Recorder, Saved voices, Trash and Licenses, each with its ViewModel over [graph]. */
private fun EntryProviderScope<NavKey>.screenEntries(
    graph: AppGraph,
    backStack: NavBackStack<NavKey>,
    context: Context,
) {
    entry<ModelGuideKey> { key -> GuideRoute(graph, key.pending, screenNavigator(backStack, key)) }
    entry<OptionalDownloadKey> { key -> OptionalDownloadRoute(graph, key.model, screenNavigator(backStack, key)) }
    entry<ModelDownloadKey> { key ->
        val viewModel = viewModel {
            ModelDownloadViewModel(
                key.noteId,
                GraphModelDownloadPorts(graph, context, key.noteId, key.parakeetOnly, key.part),
                createSavedStateHandle(),
            )
        }
        ModelDownloadRoute(viewModel, screenNavigator(backStack, key))
    }
    entry<SettingsKey> {
        val viewModel = viewModel { SettingsViewModel(GraphSettingsPorts(graph)) }
        SettingsRoute(
            viewModel,
            screenNavigator(backStack, SettingsKey),
            openedFromNote = backStack.below(SettingsKey) is NoteKey,
        )
    }
    entry<RecorderKey> {
        val viewModel = viewModel { RecorderViewModel(GraphRecorderScreenPorts(context, graph.recorder)) }
        RecorderRoute(viewModel, screenNavigator(backStack, RecorderKey))
    }
    entry<RecorderLiveKey> {
        val viewModel = viewModel { RecorderLiveViewModel(GraphRecorderLivePorts(context, graph.recorder)) }
        RecorderLiveRoute(viewModel, screenNavigator(backStack, RecorderLiveKey))
    }
    entry<SavedVoicesKey> {
        val viewModel = viewModel { SavedVoicesViewModel(createSavedStateHandle(), GraphSavedVoicesPorts(graph)) }
        SavedVoicesRoute(viewModel, screenNavigator(backStack, SavedVoicesKey))
    }
    entry<TrashKey> {
        val backTo = if (backStack.below(TrashKey) is SettingsKey) TrashBackTo.SETTINGS else TrashBackTo.LIBRARY
        val viewModel = viewModel {
            TrashViewModel(createSavedStateHandle(), GraphTrashPorts(graph), backTo, graph.clock())
        }
        TrashRoute(viewModel, screenNavigator(backStack, TrashKey))
    }
    entry<LicenseDetailKey> { key ->
        val viewModel = viewModel {
            LicensesViewModel(
                createSavedStateHandle(),
                AssetLicensesPorts(context),
                LicensesBackTo.SETTINGS,
                io.codemyriad.zirmeto.ui.licenses.LicenseEntry.valueOf(key.entry),
            )
        }
        LicensesRoute(viewModel, screenNavigator(backStack, key))
    }
    entry<LicensesKey> {
        val below = backStack.below(LicensesKey)
        val backTo = if (below is ModelDownloadKey) LicensesBackTo.MODEL_DOWNLOAD else LicensesBackTo.SETTINGS
        val viewModel = viewModel { LicensesViewModel(createSavedStateHandle(), AssetLicensesPorts(context), backTo) }
        LicensesRoute(viewModel, screenNavigator(backStack, LicensesKey))
    }
}

/**
 * Changes [backStack] for [link]. An import only starts here ([AppGraph.viewedImports]); its note opens when it ends,
 * and a failed one leaves the stack as it is.
 */
private fun open(graph: AppGraph, backStack: NavBackStack<NavKey>, link: DeepLink) {
    val target = when (link) {
        DeepLink.Recording -> {
            // Entering Recording while idle starts the microphone. A link can only return to a recording.
            when (val state = graph.recording.state.value) {
                is RecordingState.Active -> DeepLinks.note(backStack, state.noteId)
                is RecordingState.Finishing -> DeepLinks.note(backStack, state.noteId)
                is RecordingState.Starting -> DeepLinks.recording(backStack)
                is RecordingState.Ended -> state.noteId?.let { DeepLinks.note(backStack, it) } ?: listOf(LibraryKey)
                RecordingState.Idle -> listOf(LibraryKey)
            }
        }
        is DeepLink.Note -> {
            // "Resume" of the paused-by-Android notification: the app is visible now, so the note can start again.
            if (link.resume) graph.appScope.launch { resume(graph, link.noteId) }
            DeepLinks.note(backStack, link.noteId)
        }
        is DeepLink.Import -> {
            // Through the import tracker, so the Library shows "Importing <name>…" and a failure's banner.
            graph.viewedImports.start(link.uri, link.mimeType)
            return
        }
    }
    backStack.replaceWith(target)
}

/**
 * Puts a paused note in the queue again with its job's kind, from a visible screen (it clears a SYSTEM hold). A note
 * that is no longer paused (resumed already, or the intent is old) is left as it is.
 */
@Suppress("TooGenericExceptionCaught") // a failed resume is logged; the note screen still offers Resume
private suspend fun resume(graph: AppGraph, noteId: String) {
    try {
        val job = graph.awaitCatalogue().jobs.job(noteId)?.takeIf { it.state == JobState.PAUSED } ?: return
        graph.processing.transcribe(noteId, job.kind, StartOrigin.SCREEN)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "Cannot resume $noteId from the notification", error)
    }
}

/** The key under the last [key] in this stack, or null. */
internal fun List<NavKey>.below(key: NavKey): NavKey? = getOrNull(lastIndexOf(key) - 1)

/** Makes [this] equal to [target], keeping the entries the two share at the bottom. */
internal fun MutableList<NavKey>.replaceWith(target: List<NavKey>) {
    val shared = zip(target).takeWhile { (a, b) -> a == b }.size
    while (size > shared) removeAt(lastIndex)
    addAll(target.drop(shared))
}

private const val TAG = "ZirmetoNav"
private const val PUSH_MS = 350
internal const val SLIDE_FRACTION = 0.25f

/** Material 3 "emphasized decelerate": a fast start that settles softly. */
@Suppress("MagicNumber") // The control points of the Material 3 curve.
private val Emphasized = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

private fun <T> pushSpec() = tween<T>(PUSH_MS, easing = Emphasized)

/**
 * The push of every destination but Recording: the new screen slides in over the full width on top, and the old one
 * moves 25 % of the width to the left under it. Neither fades: an alpha below 1 renders a whole screen through an
 * offscreen buffer on every frame, and two half-transparent screens over each other look muddy. Every screen paints
 * its own bg, so the slide needs no fade.
 */
internal fun <S : Scene<*>> AnimatedContentTransitionScope<S>.push(): ContentTransform {
    val enter = slideInHorizontally(pushSpec()) { width -> width }
    val exit = slideOutHorizontally(pushSpec()) { width -> -(width * SLIDE_FRACTION).toInt() }
    return (enter togetherWith exit).apply { targetContentZIndex = 1f }
}

/** The pop of [push], reversed: the top screen slides out to the right over the one it uncovers. */
internal fun <S : Scene<*>> AnimatedContentTransitionScope<S>.pop(): ContentTransform {
    val enter = slideInHorizontally(pushSpec()) { width -> -(width * SLIDE_FRACTION).toInt() }
    val exit = slideOutHorizontally(pushSpec()) { width -> width }
    return (enter togetherWith exit).apply { targetContentZIndex = -1f }
}

/** Recording opens in the detail pane on wide screens (D130) and slides up on phones. */
private val recordingTransitions: Map<String, Any> =
    NavDisplay.transitionSpec { slideInVertically { it } togetherWith fadeOut() } +
        NavDisplay.popTransitionSpec { fadeIn() togetherWith slideOutVertically { it } } +
        NavDisplay.predictivePopTransitionSpec { _ -> fadeIn() togetherWith slideOutVertically { it } }

private fun activeNoteId(state: RecordingState): String? = when (state) {
    is RecordingState.Active -> state.noteId
    is RecordingState.Finishing -> state.noteId
    else -> null
}
