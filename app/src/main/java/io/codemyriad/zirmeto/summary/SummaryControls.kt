@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.summary

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.codemyriad.zirmeto.ZirmetoApplication
import io.codemyriad.zirmeto.core.models.ModelDescriptor
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.TextButton
import io.codemyriad.zirmeto.ui.note.SummaryDialog
import io.codemyriad.zirmeto.ui.note.SummaryEntry
import io.codemyriad.zirmeto.ui.note.SummaryStatus
import io.codemyriad.zirmeto.ui.settings.SummaryModelOptions
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme
import java.io.IOException

@Composable
internal fun SummarySection(id: String, settings: () -> Unit) {
    val context = LocalContext.current
    val graph = (context.applicationContext as ZirmetoApplication).graph
    if (!graph.config.summaryPreview) return
    val summaries = graph.summaries
    val statuses by summaries.status.collectAsStateWithLifecycle()
    var open by rememberSaveable(id) { mutableStateOf(false) }
    val title = stringResource(R.string.ui_summary_heading)
    SummaryEntry(statuses[id], { open = true }, { summaries.cancel(id) })
    if (open) {
        val saved by remember(id) { summaries.saved(id) }.collectAsStateWithLifecycle(null)
        val files by summaries.models.state.collectAsStateWithLifecycle()
        LaunchedEffect(id) { summaries.models.refresh() }
        SummaryDialog(
            saved?.body,
            statuses[id]?.takeUnless { it == SummaryStatus.MISSING } ?: files.problem(),
            { summaries.start(id) },
            { summaries.cancel(id) },
            {
                val clip = ClipData.newPlainText(title, saved?.body)
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            },
            {
                open = false
                settings()
            },
            { open = false },
            stale = saved?.stale == true,
        )
    }
}

internal fun ModelFiles.problem(): SummaryStatus? = when {
    eligible == null -> null
    installed.any { it in eligible } -> null
    installed.isNotEmpty() -> SummaryStatus.LIMITED
    eligible.isNotEmpty() -> SummaryStatus.MISSING
    diskLimited.isNotEmpty() -> SummaryStatus.DISK
    else -> SummaryStatus.LIMITED
}

@Composable
internal fun SummarySettings(
    models: SummaryModels,
    preview: Boolean,
    offer: Boolean = !preview,
    download: () -> Unit,
) {
    val files by models.state.collectAsStateWithLifecycle()
    LaunchedEffect(models) { models.refresh() }
    val rows = models.offered(files, offer)
    if (rows.isEmpty()) return
    Column(Modifier.padding(20.dp)) {
        Text(stringResource(if (preview) R.string.ui_summary_heading else R.string.ui_title_label))
        Text(stringResource(if (preview) R.string.ui_summary_automatic else R.string.ui_title_refinement))
        files.error?.let { Text(stringResource(it)) }
        rows.forEach { model -> ModelRow(model, files, models, preview, offer, download) }
    }
}

@Composable
@Suppress("LongParameterList") // Model descriptor, file state, controller, mode flags, and download callback.
private fun ModelRow(
    model: ModelDescriptor,
    files: ModelFiles,
    models: SummaryModels,
    preview: Boolean,
    offer: Boolean,
    download: () -> Unit,
) {
    val context = LocalContext.current
    val artifact = model.artifacts.single()
    val name = if (model == titleModel) TITLE_MODEL_NAME else artifact.name
    val installedSize = Formatter.formatFileSize(context, artifact.size)
    val size = artifact.download?.let {
        stringResource(R.string.ui_title_model_size, Formatter.formatFileSize(context, it.size), installedSize)
    } ?: installedSize
    Row(Modifier.padding(top = 16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(name)
            Text(size)
            if (model.id in files.installed) Text(stringResource(R.string.ui_settings_model_ready))
        }
        if (files.operation == null && model.id in files.partial) {
            SummaryModelOptions(name, installedSize) { models.remove(model) }
        }
    }
    val eligible = files.eligible
    if (files.operation == model.id) {
        LinearProgressIndicator(
            progress = { files.percent / 100f },
            color = ZirmetoTheme.colors.progress,
            trackColor = ZirmetoTheme.colors.line,
        )
        TextButton(stringResource(R.string.ui_action_cancel), { models.cancel() })
    } else if (eligible != null && canOfferInstall(model, files, models, offer)) {
        if (model.id !in eligible) {
            Text(stringResource(limit(model, files, preview)))
        } else if (model.id !in files.installed) {
            InstallAction(model, models, download)
        }
    }
}

private fun canOfferInstall(
    model: ModelDescriptor,
    files: ModelFiles,
    models: SummaryModels,
    offer: Boolean,
): Boolean = files.operation == null &&
    model in models.installable &&
    (model != titleModel || offer)

private fun limit(model: ModelDescriptor, files: ModelFiles, preview: Boolean): Int {
    val disk = model.id in files.diskLimited
    return when {
        model != titleModel -> modelLimitMessage(preview, disk)
        disk -> R.string.ui_title_model_disk
        else -> R.string.ui_title_model_limited
    }
}

/** Download a published model, or import the exact file of one that has no published download. */
@Composable
private fun InstallAction(model: ModelDescriptor, models: SummaryModels, download: () -> Unit) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val resolver = context.applicationContext.contentResolver
            models.install(model) { resolver.openInputStream(uri) ?: throw IOException("open") }
        }
    }
    if (model.artifacts.single().download != null) {
        TextButton(stringResource(R.string.ui_action_download), download)
    } else {
        Text(stringResource(R.string.ui_summary_import))
        TextButton(stringResource(R.string.ui_action_import), { picker.launch(arrayOf("*/*")) })
    }
}

/** A product name, the same in every language. */
private const val TITLE_MODEL_NAME = "Qwen3.5 0.8B"

internal fun modelLimitMessage(preview: Boolean, disk: Boolean): Int = when {
    preview && disk -> R.string.ui_summary_disk
    preview -> R.string.ui_summary_limited
    disk -> R.string.ui_banner_import_no_space_title
    else -> R.string.ui_banner_tx_memory_title
}
