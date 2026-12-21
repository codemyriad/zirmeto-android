@file:Suppress("FunctionNaming")

package io.codemyriad.zirmeto.models

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.codemyriad.zirmeto.AppGraph
import io.codemyriad.zirmeto.core.models.ArtifactFetcher
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.core.models.remainingBytes
import io.codemyriad.zirmeto.nav.LicenseDetailKey
import io.codemyriad.zirmeto.nav.ModelGuideKey
import io.codemyriad.zirmeto.nav.ScreenNavigator
import io.codemyriad.zirmeto.settings.SettingsViewModel
import io.codemyriad.zirmeto.settings.cohereRow
import io.codemyriad.zirmeto.summary.titleModel
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.licenses.LicenseEntry
import io.codemyriad.zirmeto.ui.models.GuideModel
import io.codemyriad.zirmeto.ui.models.GuideState
import io.codemyriad.zirmeto.ui.models.ModelDownloadEvent
import io.codemyriad.zirmeto.ui.models.ModelDownloadScreen
import io.codemyriad.zirmeto.ui.models.ModelDownloadUiState
import io.codemyriad.zirmeto.ui.models.ModelGuide
import io.codemyriad.zirmeto.ui.models.OptionalModel
import io.codemyriad.zirmeto.ui.settings.ModelStatusUi
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

internal val modelDetails = LicenseDetailKey(LicenseEntry.MODEL_SOURCES.name)

@Composable
internal fun GuideRoute(graph: AppGraph, pending: Boolean, navigator: ScreenNavigator) {
    val guide by remember(graph, pending) { graph.guide(pending) }.collectAsStateWithLifecycle(null)
    guide?.let { ModelGuide(it, navigator::close) { navigator.open(modelDetails) } }
}

internal fun AppGraph.guide(pending: Boolean) = combine(
    speech.state,
    models.status,
    settings.speakerChoices,
    cohere.status,
    semantic.status,
) { choice, parts, switches, nano, search ->
    val root = paths.modelRoot
    fun part(part: ModelPart, label: Int, selected: Boolean = false): GuideModel {
        val status = parts[part]?.let(SettingsViewModel::status) ?: ModelStatusUi.Checking
        val bytes = if (status == ModelStatusUi.Ready) 0L else part.models.missingBytes(root)
        return GuideModel(label, status, bytes, selected)
    }
    GuideState(
        whistle = if (choice.includedAvailable) {
            GuideModel(R.string.ui_model_whistle, ModelStatusUi.Ready, 0, choice.selected == SpeechModel.INCLUDED)
        } else {
            null
        },
        parakeet = part(ModelPart.SPEECH, R.string.ui_model_parakeet, choice.selected == SpeechModel.PARAKEET),
        nano = cohereRow(nano)?.let { fallback ->
            val status = parts[ModelPart.COHERE]?.let(SettingsViewModel::status) ?: fallback
            val selected = choice.selected == SpeechModel.COHERE_NANO
            GuideModel(R.string.ui_model_cohere_nano, status, nanoModels.missingBytes(root), selected)
        },
        speakers = part(ModelPart.SPEAKERS, R.string.ui_speakers_tell_apart),
        voices = part(ModelPart.VOICES, R.string.ui_speakers_recognise),
        tellApart = switches.tellApart,
        search = GuideModel(R.string.ui_semantic_name, search.status, searchModels.missingBytes(root)),
        title = null,
        pending = pending,
    )
}.combine(titleOffer()) { guide, title ->
    guide.copy(title = title)
}.flowOn(dispatchers.io)

private fun AppGraph.titleOffer() = summaries.models.state.combine(experimentalChoices) { files, choices ->
    if (config.summaryPreview) {
        null
    } else {
        titleGuide(files.operation, files.percent, offer = showTitleDownload(choices.unlocked, config.summaryPreview))
    }
}

internal fun showTitleDownload(unlocked: Boolean, summaryPreview: Boolean) = unlocked && !summaryPreview

private suspend fun AppGraph.titleGuide(operation: String?, percent: Int, offer: Boolean): GuideModel? {
    val tiers = summaries.models.tiers()
    val status = when {
        tiers.select() != null -> ModelStatusUi.Ready
        operation == titleModel.id -> ModelStatusUi.Downloading(percent)
        offer && (titleModel.id in tiers.eligible || titleModel.id in tiers.diskLimited) -> ModelStatusUi.NotDownloaded
        else -> return null
    }
    val bytes = if (status == ModelStatusUi.Ready) 0L else titleModel.remainingBytes(paths.modelRoot)
    return GuideModel(R.string.ui_title_label, status, bytes)
}

private val searchModels = listOf(ModelCatalog.SEMANTIC_SEARCH)
private val nanoModels = listOf(ModelCatalog.VAD, ModelCatalog.COHERE_NANO)

private fun List<ModelDescriptor>.missingBytes(root: File) =
    filterNot { it.ready(root) }.sumOf { it.remainingBytes(root) }

/** Match the separate preflights of CohereNanoInstall, SemanticModelDownload and SummaryModels. */
internal fun optionalOffer(model: OptionalModel, root: File): ModelDownloadUiState? {
    val missing = when (model) {
        OptionalModel.SEARCH -> searchModels
        OptionalModel.TITLE -> listOf(titleModel)
    }.filterNot { it.ready(root) }
    if (missing.isEmpty()) return null
    val transfer = missing.sumOf { it.remainingBytes(root) }
    val peak = if (model == OptionalModel.TITLE) titleModel.artifactBytes + transfer else missing.sumOf { it.installBytes }
    return ModelDownloadUiState(
        parts = persistentListOf(),
        requiredFreeBytes = peak + ArtifactFetcher.SLACK_BYTES,
        withNote = false,
        optional = model,
        optionalBytes = transfer,
    )
}

@Composable
internal fun OptionalDownloadRoute(graph: AppGraph, model: OptionalModel, navigator: ScreenNavigator) {
    if (model == OptionalModel.TITLE) {
        val choices by graph.experimentalChoices.collectAsStateWithLifecycle(null)
        if (!showTitleDownload(choices?.unlocked == true, graph.config.summaryPreview)) {
            if (choices != null) LaunchedEffect(Unit) { navigator.close() }
            return
        }
    }
    val offer by produceState<ModelDownloadUiState?>(null, graph, model) {
        value = withContext(graph.dispatchers.io) { optionalOffer(model, graph.paths.modelRoot) }
        if (value == null) navigator.close()
    }
    val state = offer ?: return
    ModelDownloadScreen(state, { event ->
        when (event) {
            ModelDownloadEvent.OpenGuide -> navigator.open(ModelGuideKey())
            ModelDownloadEvent.OpenSources -> navigator.open(modelDetails)
            ModelDownloadEvent.Download -> {
                when (model) {
                    OptionalModel.SEARCH -> graph.semantic.download()
                    OptionalModel.TITLE -> graph.summaries.models.install(titleModel)
                }
                navigator.close()
            }
            ModelDownloadEvent.Close, ModelDownloadEvent.NotNow -> navigator.close()
            is ModelDownloadEvent.BannerAction -> Unit
        }
    })
}
