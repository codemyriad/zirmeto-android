// Composables are nouns in PascalCase; the numbers are the board values of docs/design/ui.md sections 6 and 8.
@file:Suppress("FunctionNaming", "MagicNumber")

package io.codemyriad.zirmeto.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import io.codemyriad.zirmeto.ui.R
import io.codemyriad.zirmeto.ui.components.Banner
import io.codemyriad.zirmeto.ui.components.DayHeader
import io.codemyriad.zirmeto.ui.components.ImportRow
import io.codemyriad.zirmeto.ui.components.ImportRowUi
import io.codemyriad.zirmeto.ui.components.LibraryActionBarMetrics
import io.codemyriad.zirmeto.ui.components.LibraryBottomBar
import io.codemyriad.zirmeto.ui.components.NoteRow
import io.codemyriad.zirmeto.ui.components.NoteRowAction
import io.codemyriad.zirmeto.ui.components.NoteRowUi
import io.codemyriad.zirmeto.ui.components.NoteStatusUi
import io.codemyriad.zirmeto.ui.components.ProgressBannerCard
import io.codemyriad.zirmeto.ui.components.RecordingBannerCard
import io.codemyriad.zirmeto.ui.components.ZirmetoSnackbarHost
import io.codemyriad.zirmeto.ui.components.screenContentWidth
import io.codemyriad.zirmeto.ui.format.Counts
import io.codemyriad.zirmeto.ui.format.Dates
import io.codemyriad.zirmeto.ui.format.DayLabel
import io.codemyriad.zirmeto.ui.theme.ZirmetoTheme

/**
 * The bottom bar's height on the board (40 + 64 + 24 dp), the least bottom padding of the list before the bar is
 * measured. The bar grows when the Record label wraps (large font scales, a recording), and the list then uses the
 * measured height.
 */
private val BottomBarHeight = LibraryActionBarMetrics.minimumHeight

/** The bar's top padding: the snackbar sits 24 dp above the Record button, so the bar's height less this. */
private val BarTopPadding = LibraryActionBarMetrics.topPadding

/**
 * Phase 1 Library: a native pinned search bar with a hidden All meetings heading, then a scrolling list.
 * Entry focus stays on the screen until the user enters Search (Navigation3 otherwise focuses the field).
 * Search filters scroll with results; at rest the All / Starred row (L-34) takes their place. Snippets belong only
 * to search. Recording and import notices remain,
 * while transcription is represented by its own row. The process-owned transfer dialogs stay in LibraryRoute.
 * Import/Record and the snackbar float above the measured list bottom inset; Import/Record hide while searching (QA
 * 25 Nov). Empty search also handles Back.
 */
@Composable
fun LibraryScreen(
    state: LibraryUiState,
    onEvent: (LibraryEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var barPx by remember { mutableIntStateOf(0) }
    var noticePx by remember { mutableIntStateOf(0) }
    val showBackup = state.backupCard && state.snackbar == null
    // QA 25 Nov: Import audio and Record hide while searching; the results use the room.
    val searching = state.query.isNotEmpty() || state.results != null
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bar: Dp = if (searching) navigationBar else max(with(density) { barPx.toDp() }, navigationBar + BottomBarHeight)
    // The keyboard covers the bottom bar: the results end above whichever is taller (ui.md section 9).
    val noticeHeight = if (showBackup) with(density) { noticePx.toDp() } + 8.dp else 0.dp
    val listBottom = max(bar + noticeHeight, WindowInsets.ime.asPaddingValues().calculateBottomPadding())
    BoxWithConstraints(
        modifier.focusable()
            .fillMaxSize()
            .background(ZirmetoTheme.colors.bg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .screenContentWidth(),
    ) {
        LibraryList(state, onEvent, listBottom)
        if (!searching) LibraryActions(state, onEvent) { barPx = it }
        if (showBackup) {
            BackupCard(
                onEvent,
                Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = bar + 8.dp)
                    .heightIn(max = (maxHeight - bar - 80.dp).coerceAtLeast(48.dp))
                    .onSizeChanged { noticePx = it.height },
            )
        }
        ZirmetoSnackbarHost(
            spec = state.snackbar,
            onTimeout = { onEvent(LibraryEvent.SnackbarTimeout(it.id)) },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = if (searching) bar else bar - BarTopPadding),
            onUndo = { onEvent(LibraryEvent.Undo) },
        )
    }
    state.sheet?.let { LibrarySheetWindow(it, onEvent) }
    state.dialog?.let { LibraryDialogWindow(it, onEvent) }
}

/** The empty Library before the first meeting, with the first-run hero and no search. */
private val LibraryUiState.firstRun: Boolean
    get() = hero != null && query.isEmpty()

private val LibraryUiState.heroAtBottom: Boolean
    get() = hero != null && !loading && results == null && sections.isEmpty() &&
        banners.isEmpty() && imports.isEmpty() && recording == null && progress == null && recorder == null

@Composable
private fun LibraryList(
    state: LibraryUiState,
    onEvent: (LibraryEvent) -> Unit,
    listBottom: Dp,
) {
    Column(Modifier.fillMaxSize()) {
        LibraryPinnedHeader(state, onEvent)
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("library-list"),
            state = rememberLazyListState(),
            contentPadding = PaddingValues(bottom = listBottom),
            verticalArrangement = if (state.heroAtBottom) Arrangement.Bottom else Arrangement.Top,
        ) {
            if (state.query.isNotBlank()) {
                item(key = "filters", contentType = "filters") {
                    Column(Modifier.padding(horizontal = 16.dp)) { SearchFiltersBar(state.searchFilters, onEvent) }
                }
            } else if (state.libraryFilters) {
                item(key = "library-filters", contentType = "filters") {
                    LibraryFilterRow(state.libraryFilter, onEvent, Modifier.padding(horizontal = 16.dp))
                }
            }
            activity(state, onEvent)
            imports(state.imports, onEvent)
            state.hero?.takeIf { !state.loading }?.let {
                item(key = "first-run-hero", contentType = "hero") { FirstRunHero() }
            }
            if (!state.loading) {
                val results = state.results
                if (results != null) results(results, onEvent) else sections(state.sections, onEvent)
                if (state.starredEmpty && results == null) {
                    item(key = "starred-empty", contentType = "starred-empty") { StarredEmpty() }
                }
            }
        }
    }
}

/**
 * Existing recording feedback and import/problem banners; no separate
 * transcription progress card.
 * The first item sits 14dp below the search/filter region, the next ones 8dp below the one before.
 */
private fun LazyListScope.activity(state: LibraryUiState, onEvent: (LibraryEvent) -> Unit) {
    var first = true
    fun top(): Modifier {
        val gap = if (first) 14.dp else 8.dp
        first = false
        return Modifier.padding(start = 16.dp, end = 16.dp, top = gap)
    }
    state.recording?.let { recording ->
        val modifier = top()
        item(key = "recording", contentType = "recording") {
            RecordingBannerCard(
                title = recording.title,
                elapsedMs = recording.elapsedMs,
                paused = recording.paused,
                onClick = { onEvent(LibraryEvent.ReturnToRecording) },
                modifier = modifier,
            )
        }
    }
    state.progress?.takeIf { it.line is ProgressLine.Downloading || it.line is ProgressLine.Checking }?.let { progress ->
        val modifier = top()
        item(key = "download-progress", contentType = "progress") { LibraryDownloadCard(progress, onEvent, modifier) }
    }
    state.recorder?.let { recorder ->
        val modifier = top()
        item(key = "recorder-sync", contentType = "progress") {
            ProgressBannerCard(
                title = recorder.title,
                percent = recorder.percent,
                progress = recorder.progress,
                line = recorder.line,
                onClick = { onEvent(LibraryEvent.OpenRecorder) },
                modifier = modifier,
                onClickLabel = recorder.clickLabel,
            )
        }
    }
    state.banners.forEachIndexed { index, spec ->
        val modifier = top()
        // Ids are unique in a list (BannerSpec); the index only keeps a duplicate from crashing the list.
        item(key = "banner-$index-${spec.id}", contentType = "banner") {
            Banner(
                spec = spec,
                onAction = { onEvent(LibraryEvent.BannerAction(spec.id, it)) },
                modifier = modifier,
                onDismiss = { onEvent(LibraryEvent.DismissBanner(spec.id)) },
            )
        }
    }
}

/**
 * The import cards (L-25, W4.5 and W4.6): placeholders of the notes the imports are adding, above the list, 14 dp
 * below the activity area and 12 dp apart like the rows.
 */
private fun LazyListScope.imports(imports: List<ImportRowUi>, onEvent: (LibraryEvent) -> Unit) {
    itemsIndexed(imports, key = { _, row -> "import-${row.id}" }, contentType = { _, _ -> "import" }) { index, row ->
        ImportRow(
            row = row,
            onDismiss = { onEvent(LibraryEvent.DismissImport(row.id)) },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = if (index == 0) 14.dp else 12.dp),
        )
    }
}

/** The day sections: an overline header per day (top 14 for the first, else 16) and rows 2 dp apart. */
private fun LazyListScope.sections(sections: List<DaySection>, onEvent: (LibraryEvent) -> Unit) {
    item(key = "list-top", contentType = "list-top") { Spacer(Modifier.height(6.dp)) }
    sections.forEachIndexed { index, section ->
        item(key = "day-${section.label}", contentType = "day") {
            DayHeader(Dates.dayLabel(section.label), first = index == 0)
        }
        rows(section.rows, section.label, onEvent)
    }
}

/** The flat search results, newest first, each with its own day in the meta line. */
private fun LazyListScope.results(results: List<NoteRowUi>, onEvent: (LibraryEvent) -> Unit) {
    item(key = "results-count", contentType = "results-count") {
        Text(
            Counts.plural(R.plurals.ui_search_meetings, results.size),
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() },
            style = ZirmetoTheme.type.caption,
            color = ZirmetoTheme.colors.text2,
        )
    }
    rows(results, day = null, onEvent)
}

private fun LazyListScope.rows(rows: List<NoteRowUi>, day: DayLabel?, onEvent: (LibraryEvent) -> Unit) {
    itemsIndexed(rows, key = { _, row -> "row-${row.id}" }, contentType = { _, _ -> "note" }) { index, row ->
        NoteRow(
            row = row,
            day = row.day ?: day ?: DayLabel.Today,
            onAction = { onEvent(row.event(it)) },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = if (index == 0) 0.dp else 12.dp),
        )
    }
}

private fun NoteRowUi.event(action: NoteRowAction): LibraryEvent = when (action) {
    NoteRowAction.OPEN ->
        if (status == NoteStatusUi.Recording) LibraryEvent.ReturnToRecording else LibraryEvent.OpenNote(id)
    NoteRowAction.LONG_PRESS -> LibraryEvent.LongPress(id)
    NoteRowAction.RESUME -> LibraryEvent.Resume(id)
    NoteRowAction.TRY_AGAIN -> LibraryEvent.TryAgain(id)
    NoteRowAction.RENAME -> LibraryEvent.Rename(id)
    NoteRowAction.TRASH -> LibraryEvent.Trash(id)
    NoteRowAction.STAR -> LibraryEvent.SetStarred(id, starred = true)
    NoteRowAction.UNSTAR -> LibraryEvent.SetStarred(id, starred = false)
}

@Composable
private fun LibraryPinnedHeader(
    state: LibraryUiState,
    onEvent: (LibraryEvent) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val heading = stringResource(R.string.ui_all_meetings)
    if (state.firstRun) {
        // Before the first meeting there is nothing to search (QA 25 Nov): only Settings, at the top right.
        FirstRunTopBar(
            onSettings = { onEvent(LibraryEvent.OpenSettings) },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        return
    }
    Column(
        Modifier.fillMaxWidth()
            .background(ZirmetoTheme.colors.bg)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics {
                heading()
                contentDescription = heading
            },
    ) {
        LibrarySearchBar(
            query = state.query,
            hasResults = state.results != null,
            onQuery = { onEvent(LibraryEvent.Query(it)) },
            onClear = { onEvent(LibraryEvent.ClearQuery) },
            onClose = { onEvent(LibraryEvent.ClearQuery) },
            onSearch = { keyboard?.hide() },
            onSettings = { onEvent(LibraryEvent.OpenSettings) },
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.LibraryActions(
    state: LibraryUiState,
    onEvent: (LibraryEvent) -> Unit,
    onHeight: (Int) -> Unit,
) {
    LibraryBottomBar(
        onImport = { onEvent(LibraryEvent.Import) },
        onRecord = {
            onEvent(if (state.recording != null) LibraryEvent.ReturnToRecording else LibraryEvent.Record)
        },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .onSizeChanged { onHeight(it.height) },
        recordingElapsedMs = state.recording?.elapsedMs,
    )
}
