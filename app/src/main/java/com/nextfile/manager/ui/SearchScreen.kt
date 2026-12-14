package com.nextfile.manager.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Subject
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.data.TextHit
import com.nextfile.manager.data.TextIndexDb
import com.nextfile.manager.data.TextIndexer
import com.nextfile.manager.data.TextSearchMode
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.SortBy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Search tab, in two modes:
 *
 *  * 名称 — file/folder names, answered by the file index (milliseconds);
 *  * 全文 — file *contents*, answered by the text index (see
 *    [com.nextfile.manager.data.TextIndexDb]), with its own settings for
 *    rebuilding / refreshing that index.
 *
 * They are separate pages rather than one box with a hidden toggle because the
 * two searches have completely different cost, scope and maintenance needs.
 */
@Composable
fun SearchScreen(
    vm: MainViewModel,
    onOpenDir: (String) -> Unit,
    onOpenFtSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 0 = names, 1 = contents. Names first: that is the search people reach for
    // most, and it answers in milliseconds. Content search keeps its own last
    // match mode (exact by default, see [TextSearchMode]).
    var mode by rememberSaveable { mutableStateOf(0) }
    // Switching content search off while standing on its page has to land back
    // on the name page: otherwise the toggle disappears and the user is left on
    // a page they can no longer leave.
    LaunchedEffect(vm.ftEnabled) { if (!vm.ftEnabled) mode = 0 }
    Column(modifier.fillMaxSize()) {
        if (vm.ftEnabled) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ModeSwitch(
                    firstLabel = stringResource(R.string.search_mode_name),
                    secondLabel = stringResource(R.string.search_mode_content),
                    firstSelected = mode == 0,
                    onFirst = { mode = 0 },
                    onSecond = { mode = 1 },
                )
            }
            HorizontalDivider(color = paneDivider())
        }
        if (mode == 0) NameSearchPane(vm, onOpenDir) else ContentSearchPane(vm, onOpenFtSettings)
    }
}

/** Two-segment switch, same look as the image category's 图片/相册 toggle. */
@Composable
private fun ModeSwitch(
    firstLabel: String,
    secondLabel: String,
    firstSelected: Boolean,
    onFirst: () -> Unit,
    onSecond: () -> Unit,
) {
    androidx.compose.material3.Surface(color = paneChip(), shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.padding(2.dp)) {
            ModeChip(firstLabel, firstSelected, onFirst)
            ModeChip(secondLabel, !firstSelected, onSecond)
        }
    }
}

@Composable
private fun ModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            color = if (selected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// ---------------------------------------------------------------- name search

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NameSearchPane(
    vm: MainViewModel,
    onOpenDir: (String) -> Unit,
) {
    var showHistory by remember { mutableStateOf(false) }
    var clearConfirm by remember { mutableStateOf(false) }
    var filterMenuOpen by remember { mutableStateOf(false) }
    val selected = vm.searchSelected
    // The results already carry the filter: it travels with the query, so the
    // list is never a re-filtered page of a larger answer.
    val typeFilter = vm.searchFilter
    val visible = vm.searchResults
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = vm.searchQuery,
                onValueChange = { vm.updateSearchQuery(it) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.search_hint)) },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = {
                    if (vm.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { vm.clearSearchQuery() }) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.action_clear_input),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { vm.searchFiles() }),
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { showHistory = true }) {
                Icon(
                    Icons.Outlined.History,
                    contentDescription = stringResource(R.string.search_history),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { vm.searchFiles() }) {
                Icon(
                    Icons.Outlined.Search,
                    contentDescription = stringResource(R.string.search_go),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        HorizontalDivider(color = paneDivider())

        // ---- Type filter button (right side, below the search box) ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 4.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                TextButton(onClick = { filterMenuOpen = true }) {
                    Icon(
                        Icons.Outlined.FilterList, null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(SearchFilter.labelRes(typeFilter)),
                        color = if (typeFilter == 0) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.primary,
                    )
                }
                DropdownMenu(
                    expanded = filterMenuOpen,
                    onDismissRequest = { filterMenuOpen = false },
                ) {
                    (0..10).forEach { i ->
                        DropdownMenuItem(
                            text = { Text(stringResource(SearchFilter.labelRes(i))) },
                            onClick = {
                                filterMenuOpen = false
                                // Re-queries the index with the type appended.
                                // The old flow filtered the already-cut page and
                                // then pruned the selection against it, which
                                // both hid real hits past the cut and left the
                                // bar acting on rows the list no longer showed.
                                vm.applySearchFilter(i)
                            },
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = paneDivider())

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (showHistory) {
                SearchHistoryPanel(
                    history = vm.searchHistory,
                    onBack = { showHistory = false },
                    onPick = { q ->
                        showHistory = false
                        vm.updateSearchQuery(q)
                        vm.searchFiles()
                    },
                    onClear = { clearConfirm = true },
                )
            } else when {
                vm.searchLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                vm.searchDone && vm.searchResults.isEmpty() -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.search_no_result),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                vm.searchResults.isNotEmpty() -> {
                    if (visible.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                stringResource(R.string.search_no_result),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxSize()) {
                            item {
                                Text(
                                    stringResource(R.string.search_result_count, visible.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                            items(visible, key = { it.path }) { item ->
                                SearchRow(
                                    vm = vm,
                                    item = item,
                                    selected = item.path in selected,
                                    onClick = {
                                        // While anything is selected a tap
                                        // extends the selection, exactly like
                                        // the file page does.
                                        when {
                                            selected.isNotEmpty() -> vm.toggleSearchSelect(item.path)
                                            item.isDir -> onOpenDir(item.path)
                                            else -> vm.openFile(item, vm.searchResults)
                                        }
                                    },
                                    onLongClick = { vm.toggleSearchSelect(item.path) },
                                )
                            }
                        }
                    }
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.search_placeholder),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (selected.isNotEmpty()) {
            SearchSelectionBar(
                vm = vm,
                count = selected.size,
                paths = selected.toList(),
                onSelectAll = { vm.selectAllSearch(visible.map { it.path }) },
                onSelectInverse = { vm.selectInverseSearch(visible.map { it.path }) },
                onClear = { vm.clearSearchSelection() },
            )
        }
    }

    if (clearConfirm) {
        AlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text(stringResource(R.string.search_clear_confirm_title)) },
            text = { Text(stringResource(R.string.search_clear_confirm_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearSearchHistory()
                    clearConfirm = false
                }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirm = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

// ------------------------------------------------------------- content search

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ContentSearchPane(vm: MainViewModel, onOpenSettings: () -> Unit) {
    // Refreshes the counters and, when 自动更新 is on, brings the index up to
    // date in the background. Runs once per entry, not per recomposition.
    LaunchedEffect(Unit) { vm.autoUpdateFullTextIndex() }

    // Android 13+ keeps a foreground service's notification out of the shade
    // until POST_NOTIFICATIONS is granted, so a build started before this was
    // asked ran with no card and no progress bar at all — the page was the only
    // place the build was visible. Asked once, here, because this page is where
    // the build is triggered from; a "deny" only hides the card, it does not
    // stop the index, and the page then shows an inline hint with a link to the
    // system settings instead of pretending everything is fine.
    val permCtx = LocalContext.current
    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@LaunchedEffect
        if (ContextCompat.checkSelfPermission(permCtx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return@LaunchedEffect
        }
        if (Preferences.notifAsked(permCtx)) return@LaunchedEffect
        Preferences.setNotifAsked(permCtx, true)
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // From 600 dp up the list and the preview share the page; below that a tap
    // opens the preview as a sheet, because two columns on a phone would leave
    // roughly 180 dp each.
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    var preview by remember { mutableStateOf<TextHit?>(null) }
    var sheetHit by remember { mutableStateOf<TextHit?>(null) }
    // Same history panel as the name search: the terms are shared, so there is
    // one entry point per pane rather than a second, separate list.
    var showHistory by remember { mutableStateOf(false) }
    var clearConfirm by remember { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    // 1.39.12: sorting is a view-only copy. Reordering must not replace
    // vm.ftResults, which the effect below watches to close the preview.
    val results = remember(vm.ftResults, vm.ftSortBy, vm.ftSortAsc) {
        vm.sortedFtResults()
    }
    val selected = vm.ftSelected
    // A new result set invalidates whatever was being previewed. Sorting does
    // not replace ftResults, so changing the order leaves the preview alone.
    LaunchedEffect(vm.ftResults) {
        preview = null
        sheetHit = null
        sortMenuOpen = false
    }
    // Rotating into a wide layout leaves the sheet up with an empty pane behind
    // it, so hand the hit over to the side pane instead.
    LaunchedEffect(wide) {
        if (wide && sheetHit != null) {
            preview = sheetHit
            sheetHit = null
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = vm.ftQuery,
                onValueChange = { vm.updateFtQuery(it) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.ft_hint)) },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = {
                    if (vm.ftQuery.isNotEmpty()) {
                        IconButton(onClick = { vm.clearFtQuery() }) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.action_clear_input),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { vm.searchFullText() }),
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { showHistory = true }) {
                Icon(
                    Icons.Outlined.History,
                    contentDescription = stringResource(R.string.search_history),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { vm.searchFullText() }) {
                Icon(
                    Icons.Outlined.Search,
                    contentDescription = stringResource(R.string.search_go),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(
                    Icons.Outlined.Tune,
                    contentDescription = stringResource(R.string.ft_settings_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ---- Match mode: exactly one of the two ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectChip(
                label = stringResource(R.string.ft_mode_exact),
                selected = vm.ftMode == TextSearchMode.EXACT,
                onClick = { vm.updateFtMode(TextSearchMode.EXACT) },
            )
            SelectChip(
                label = stringResource(R.string.ft_mode_regex),
                selected = vm.ftMode == TextSearchMode.REGEX,
                onClick = { vm.updateFtMode(TextSearchMode.REGEX) },
            )
        }

        // ---- Index state: one compact line, details live in the settings page ----
        // Hidden while a build runs: the counters then describe the previous
        // index — or nothing at all, right after a rebuild emptied the table —
        // and the progress panel below already says what is going on.
        if (!vm.ftIndexing) {
            Text(
                if (vm.ftIndexCount > 0) {
                    stringResource(
                        R.string.ft_index_status, vm.ftIndexCount, Formats.size(vm.ftIndexBytes),
                    )
                } else {
                    stringResource(R.string.ft_index_empty)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 2.dp),
            )
            // Fingerprints for an index built by a version that had none are
            // built silently: it is an internal one-off pass, and the page
            // already has four lines of index bookkeeping to read.
            if (vm.ftCapacityHit && vm.ftCapacitySkipped > 0) {
                Text(
                    stringResource(R.string.ft_capacity_reached, vm.ftCapacitySkipped),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 2.dp),
                )
            }
            // Said after the build too, not only while it runs: this is the
            // reason the indexed count can be lower than the number of files
            // the user has, and the reason an earlier build stopped early.
            if (vm.ftErrorSkipped > 0 || vm.ftBadCount > 0) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(
                            R.string.ft_index_skipped,
                            maxOf(vm.ftErrorSkipped, vm.ftBadCount),
                            vm.ftErrorName.ifEmpty { "—" },
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    // A file skipped once stayed off the index until the whole
                    // thing was rebuilt; the reason may well have been a
                    // deadline that is now longer, so offer the retry.
                    if (!vm.ftIndexing) {
                        TextButton(
                            onClick = { vm.retrySkippedFiles() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(
                                stringResource(R.string.ft_retry_skipped),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
            // Documents that parsed but hold no text: the honest explanation
            // for "the build finished and this book is still not searchable".
            if (vm.ftNoText > 0) {
                Text(
                    stringResource(R.string.ft_no_text_skipped, vm.ftNoText),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 2.dp),
                )
            }
            // Two ways a build can end without producing a searchable index.
            // Both used to be invisible: the pass reported success, the page
            // said the index was complete, and every search came back empty.
            if (vm.ftNotReady) {
                Text(
                    stringResource(R.string.ft_index_not_ready),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 2.dp),
                )
            }
            if (vm.ftWriteFailed) {
                Text(
                    stringResource(R.string.ft_index_write_failed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 2.dp),
                )
            }
            // Documents listed, no text stored: every search would come back
            // empty while this page claims the index is ready.
            if (vm.ftIndexCount > 0 && vm.ftBodyRows == 0) {
                Text(
                    stringResource(R.string.ft_index_nobody),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 2.dp),
                )
            }
        }

        if (vm.ftIndexing) IndexProgressBar(vm)
        else if (vm.ftIndexCount == 0 || vm.ftBodyRows == 0) {
            // Nothing to search yet: offer the build right here instead of
            // sending the user to the settings page for one obvious action.
            // The build only starts on this tap — the page never indexes the
            // whole device on its own the first time it is opened.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (vm.ftIndexCount == 0) {
                    Text(
                        stringResource(R.string.ft_index_empty_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    // Rows exist but hold no text: the reason is already shown
                    // in red above, so only the action is repeated here.
                    Spacer(Modifier.weight(1f))
                }
                TextButton(onClick = { vm.buildFullTextIndex(rebuild = true) }) {
                    Text(stringResource(R.string.ft_build_now))
                }
            }
        }
        HorizontalDivider(color = paneDivider())

        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (showHistory) {
                    SearchHistoryPanel(
                        history = vm.ftHistory,
                        onBack = { showHistory = false },
                        onPick = { q ->
                            showHistory = false
                            vm.updateFtQuery(q)
                            vm.searchFullText()
                        },
                        onClear = { clearConfirm = true },
                    )
                } else when {
                    vm.ftRegexError -> Message(stringResource(R.string.ft_regex_invalid))
                    vm.ftSearchError -> Message(stringResource(R.string.ft_search_failed))
                    vm.ftSearching -> Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator()
                        // A content query reads the whole body table. On a
                        // library of twenty thousand files that is long enough
                        // that a bare spinner reads as "nothing happened and
                        // there are no results", which is what it was reported
                        // as. Show the scan making progress instead.
                        if (vm.ftScanTotal > 0) {
                            Spacer(Modifier.heightIn(min = 14.dp))
                            Text(
                                // Percent, not chunk counts: the unit of work
                                // is an internal detail, the fraction is not.
                                stringResource(
                                    R.string.ft_scanning,
                                    vm.ftScanDone * 100 / vm.ftScanTotal,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    vm.ftSearched && vm.ftResults.isEmpty() ->
                        // Just "no results": when the index really has no body
                        // text the red line above the list already says so, and
                        // repeating it here made the page look broken twice.
                        Message(stringResource(R.string.ft_no_result))
                    vm.ftResults.isNotEmpty() -> {
                        // One row per file, plus the matching lines of a file the
                        // user opened. Flattened here rather than nested inside
                        // one item so an unfolded file keeps its position while
                        // the match list is still being read.
                        val rows = remember(results, vm.ftExpanded, vm.ftHitsIn) {
                            val out = ArrayList<FtRow>(results.size + 8)
                            for (h in results) {
                                val open = h.path in vm.ftExpanded
                                val lines = vm.ftHitsIn[h.path]
                                out.add(
                                    FtRow.File(
                                        hit = h,
                                        expanded = open,
                                        // Known even while collapsed: the
                                        // chevron is hidden once the file is
                                        // known to hold a single match, and a
                                        // null here would bring it back as a
                                        // control that cannot do anything.
                                        count = lines?.size,
                                        // A cut list must say so: "500 matches"
                                        // when the file has three thousand is a
                                        // wrong number, not a rounded one.
                                        more = lines != null &&
                                            lines.size >= TextIndexDb.MAX_MATCHES_PER_FILE,
                                    )
                                )
                                // Every match is listed, the search's own hit
                                // included: the row header only names the file
                                // and its total, so a match shown in the header
                                // would be nowhere. The list is in file order,
                                // which is also what the header's count counts.
                                if (open && lines != null) {
                                    for (line in lines) {
                                        out.add(FtRow.Line(h, line))
                                    }
                                }
                            }
                            out
                        }
                        LazyColumn(Modifier.fillMaxSize()) {
                            item {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // 1.39.19 (2.4): if the scan matched more
                                    // files than were kept, say so — never
                                    // present the top-N slice as the true total.
                                    Text(
                                        if (vm.ftHitTotal > vm.ftResults.size) {
                                            stringResource(
                                                R.string.ft_result_partial,
                                                vm.ftResults.size,
                                                vm.ftHitTotal,
                                            )
                                        } else {
                                            stringResource(
                                                R.string.ft_result_count,
                                                vm.ftResults.size,
                                            )
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    // 1.39.12: the sort control sits beside the
                                    // result count, not in the top bar, which is
                                    // already full on a narrow phone. Only the
                                    // three existing sort_* labels are used.
                                    Box {
                                        Text(
                                            stringResource(vm.ftSortBy.labelRes) +
                                                (if (vm.ftSortAsc) " \u2191" else " \u2193"),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable { sortMenuOpen = true }
                                                .padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                        DropdownMenu(
                                            expanded = sortMenuOpen,
                                            onDismissRequest = { sortMenuOpen = false },
                                        ) {
                                            for (by in vm.ftSortKeys) {
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            stringResource(by.labelRes) +
                                                                (if (vm.ftSortBy == by) {
                                                                    if (vm.ftSortAsc) " \u2191" else " \u2193"
                                                                } else {
                                                                    ""
                                                                })
                                                        )
                                                    },
                                                    onClick = {
                                                        sortMenuOpen = false
                                                        vm.setFtSort(by)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            items(rows, key = { it.key }) { row ->
                                when (row) {
                                    is FtRow.File -> ContentHitRow(
                                        vm = vm,
                                        hit = row.hit,
                                        selected = row.hit.path in selected,
                                        expanded = row.expanded,
                                        matchCount = row.count,
                                        matchCountCapped = row.more,
                                        onToggleExpand = { vm.toggleFtExpand(row.hit.path) },
                                        onClick = {
                                            when {
                                                selected.isNotEmpty() ->
                                                    vm.toggleFtSelect(row.hit.path)
                                                !vm.ftHitAvailable(row.hit.path) -> {}
                                                wide -> preview = row.hit
                                                else -> sheetHit = row.hit
                                            }
                                        },
                                        onLongClick = { vm.toggleFtSelect(row.hit.path) },
                                    )
                                    is FtRow.Line -> ContentHitLineRow(
                                        hit = row.hit,
                                        onClick = {
                                            // While a selection is up a tap keeps
                                            // acting on the file: the batch bar
                                            // counts files, so a match line that
                                            // selected itself would make it lie.
                                            if (selected.isNotEmpty()) {
                                                vm.toggleFtSelect(row.hit.path)
                                            } else if (vm.ftHitAvailable(row.hit.path)) {
                                                if (wide) preview = row.hit else sheetHit = row.hit
                                            }
                                        },
                                        onLongClick = { vm.toggleFtSelect(row.hit.path) },
                                    )
                                }
                            }
                        }
                    }
                    else -> Message(stringResource(R.string.ft_placeholder))
                }
            }
            // The history page takes the whole width: showing a preview of a
            // hit that is no longer listed would be confusing.
            if (wide && !showHistory) {
                VerticalDivider(color = paneDivider(1))
                HitPreviewPane(
                    vm = vm,
                    hit = preview,
                    modifier = Modifier.weight(1.55f).fillMaxHeight(),
                    onNavigate = { preview = it },
                )
            }
        }

        if (selected.isNotEmpty() && !showHistory) {
            SearchSelectionBar(
                vm = vm,
                count = selected.size,
                paths = selected.toList(),
                onSelectAll = { vm.selectAllFt(vm.ftResults.map { it.path }) },
                onSelectInverse = { vm.selectInverseFt(vm.ftResults.map { it.path }) },
                onClear = { vm.clearFtSelection() },
            )
        }
    }

    // Narrow screens: the preview rises from the bottom, the list stays whole.
    if (!wide && sheetHit != null) {
        ModalBottomSheet(onDismissRequest = { sheetHit = null }) {
            HitPreviewPane(
                vm = vm,
                hit = sheetHit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 300.dp, max = 560.dp),
                onNavigate = { sheetHit = it },
                onClose = { sheetHit = null },
            )
        }
    }

    if (clearConfirm) {
        AlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text(stringResource(R.string.search_clear_confirm_title)) },
            text = { Text(stringResource(R.string.search_clear_confirm_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearFtHistory()
                    clearConfirm = false
                }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirm = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

/** Shared by the search page and the settings page: counts, percentage, cancel. */
@Composable
fun IndexProgressBar(vm: MainViewModel) {
    val total = vm.ftProgressTotal
    val done = vm.ftProgressDone
    val cancelling = vm.ftPhase == TextIndexer.Phase.CANCELLING
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                buildString {
                    if (cancelling) {
                        // The worker only notices the request at its next
                        // checkpoint (a scan, a write or the next file), so say
                        // that it is winding down instead of leaving the normal
                        // "1234/5678" frozen on screen.
                        append(stringResource(R.string.ft_phase_cancelling))
                    } else if (total > 0) {
                        // One progress sentence only. It used to be
                        // "正在更新索引" + "正在更新索引 3188 / 12000", i.e. the same
                        // words twice on one line.
                        append(stringResource(R.string.ft_index_building, done, total))
                        append("  ")
                        append(stringResource(R.string.ft_progress_percent, done * 100 / total))
                    } else {
                        // Before the work list exists there is no count to
                        // show; name the phase instead of a bare "preparing",
                        // which used to look like a frozen 0 %.
                        append(
                            stringResource(
                                when (vm.ftPhase) {
                                    TextIndexer.Phase.CLEANING -> R.string.ft_phase_cleaning
                                    TextIndexer.Phase.COMPARING -> R.string.ft_phase_comparing
                                    else -> R.string.ft_index_preparing
                                }
                            )
                        )
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            // Stays enabled while cancelling: a second tap stops the build at
            // once instead of waiting for the worker's next checkpoint.
            TextButton(
                onClick = {
                    if (cancelling) vm.forceStopFullTextIndex() else vm.cancelFullTextIndex()
                },
            ) {
                Text(stringResource(R.string.btn_cancel))
            }
        }
        // What the worker is chewing on right now. Parsing one large PDF can
        // take seconds on its own, and without this the whole panel looks
        // frozen between two counter steps.
        if (!cancelling && vm.ftCurrent.isNotEmpty()) {
            Text(
                stringResource(R.string.ft_now_reading, vm.ftCurrent),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // Before the work list exists there is no percentage to draw; an
        // indeterminate bar at least shows that something is moving.
        if (total > 0 && !cancelling) {
            LinearProgressIndicator(
                progress = { done.toFloat() / total },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        // Says out loud what the numbers cannot: a first build over a phone
        // full of documents is minutes, not seconds, and without this the bar
        // looks stuck even while it is moving.
        if (!cancelling) {
            Text(
                stringResource(R.string.ft_index_slow_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // A file that cannot be parsed no longer ends the pass, so it has to be
        // said out loud: otherwise the file counts simply never reach the total
        // and the build looks stuck (which is what "卡在 3188 个" was).
        if (vm.ftErrorSkipped > 0) {
            Text(
                stringResource(
                    R.string.ft_index_skipped,
                    vm.ftErrorSkipped,
                    vm.ftErrorName.ifEmpty { "—" },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
            )
        }
        // Without the notification permission the service still builds, but its
        // card never reaches the shade — from the outside that is
        // indistinguishable from "索引进度条不见了". Re-checked whenever the
        // phase changes, which is also when the user comes back from settings.
        val ctx = LocalContext.current
        val notificationsOn = remember(vm.ftPhase) {
            androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        }
        if (!notificationsOn) {
            Text(
                stringResource(R.string.ft_notif_off),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { openNotificationSettings(ctx) }
                    .padding(top = 2.dp),
            )
        }
    }
}

/**
 * Opens this app's notification settings.
 *
 * The per-app notification screen only exists from Android 8; older versions
 * fall back to the app details page, which is where the same switch lives.
 */
private fun openNotificationSettings(ctx: android.content.Context) {
    val candidates = mutableListOf<android.content.Intent>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        candidates.add(
            android.content.Intent("android.settings.APP_NOTIFICATION_SETTINGS")
                .putExtra("android.provider.extra.APP_PACKAGE", ctx.packageName)
        )
    }
    candidates.add(
        android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(android.net.Uri.parse("package:${ctx.packageName}"))
    )
    for (i in candidates) {
        try {
            ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
        }
    }
}

@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One painted line of the content results: a matched file, or one more match
 * inside a file the user unfolded.
 *
 * The result list itself stays one entry per file. Selection, the "N files
 * matched" count and every batch action are file-level, so a match line exists
 * only in this row model and never in [MainViewModel.ftResults].
 *
 * Keys are prefixed per kind: the lazy list needs them unique, and a child key
 * that collided with its parent's would crash the list rather than merely look
 * wrong.
 */
private sealed class FtRow {
    abstract val key: String

    class File(
        val hit: TextHit,
        val expanded: Boolean,
        val count: Int?,
        /** The list stopped at the per-file cap, so [count] is a lower bound. */
        val more: Boolean = false,
    ) : FtRow() {
        override val key: String get() = "f:" + hit.path
    }

    /**
     * One match inside an unfolded file — the search's own hit included. Keyed
     * by position, not by order: the position is unique inside a file and
     * stays the same while the list is rebuilt.
     */
    class Line(val parent: TextHit, val hit: TextHit) : FtRow() {
        override val key: String get() = "l:" + parent.path + "#" + hit.pos
    }
}

/**
 * One match inside an unfolded file: its line number and that line. Every
 * match of the file is listed this way, the header row names only the file
 * and its total.
 *
 * Not selectable — a checked match row would make the batch bar's "3 selected"
 * mean three places in one file. While a selection is active a tap toggles the
 * *file* instead, so the row is never a dead target.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContentHitLineRow(
    hit: TextHit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val highlight = paneMark(strong = false)
    val highlightText = paneMarkContent()
    val snippet = remember(hit, highlight, highlightText) {
        buildAnnotatedString {
            append(hit.snippet)
            val end = hit.hitStart + hit.hitLength
            if (hit.hitLength > 0 && hit.hitStart >= 0 && end <= hit.snippet.length) {
                addStyle(
                    SpanStyle(
                        background = highlight,
                        color = highlightText,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    hit.hitStart,
                    end,
                )
            }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            // Aligned under the file name: 16 dp row padding + 22 dp icon +
            // 12 dp gap.
            .padding(start = 50.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            stringResource(R.string.ft_line, hit.line),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.width(54.dp),
        )
        Text(
            snippet,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContentHitRow(
    vm: MainViewModel,
    hit: TextHit,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** The file's other matches are shown beneath this row. */
    expanded: Boolean = false,
    /** How many matches the file has; null while unknown or not read yet. */
    matchCount: Int? = null,
    /** [matchCount] hit the per-file cap, so it is "at least". */
    matchCountCapped: Boolean = false,
    onToggleExpand: (() -> Unit)? = null,
) {
    val highlight = paneMark(strong = false)
    val highlightText = paneMarkContent()
    val snippet = remember(hit, highlight, highlightText) {
        buildAnnotatedString {
            append(hit.snippet)
            val end = hit.hitStart + hit.hitLength
            if (hit.hitLength > 0 && hit.hitStart >= 0 && end <= hit.snippet.length) {
                addStyle(
                    SpanStyle(
                        background = highlight,
                        color = highlightText,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    hit.hitStart,
                    end,
                )
            }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(if (selected) paneSelection() else Color.Transparent)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            Icons.Outlined.Subject, null,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(22.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    hit.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    // Collapsed the row shows where the search stopped; once
                    // unfolded the matches themselves carry line numbers, so
                    // the header only states the total. The total only appears
                    // once it is known: counting it during the search would
                    // mean reading every chunk of every matched file instead
                    // of stopping at the first hit.
                    if (expanded && matchCount != null) {
                        stringResource(
                            if (matchCountCapped) R.string.ft_count_of_more
                            else R.string.ft_count_of,
                            matchCount,
                        )
                    } else {
                        stringResource(R.string.ft_line, hit.line)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                hit.path.substringBeforeLast('/', ""),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Unfolded, the snippet would repeat the first match line below:
            // it is only wanted as the collapsed preview.
            if (!expanded) {
                Spacer(Modifier.width(2.dp))
                Text(
                    snippet,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        // Unfold the other matches. Hidden once the list is known to hold a
        // single entry: there is nothing underneath, and a chevron that opens
        // onto nothing reads as a broken control.
        if (onToggleExpand != null && (matchCount == null || matchCount > 1)) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onToggleExpand),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.KeyboardArrowDown,
                    contentDescription = stringResource(
                        if (expanded) R.string.ft_collapse else R.string.ft_expand
                    ),
                    modifier = Modifier
                        .size(18.dp)
                        .rotate(if (expanded) 180f else 0f),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(2.dp))
        }
        if (selected) {
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Outlined.CheckCircle, null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        // A content hit is a file row like any other, so it carries the same
        // per-item menu: without it, acting on one of these meant leaving the
        // search, finding the file in the pane, and using the menu there.
        // Copy / cut go through the search clipboard, so a selection made in
        // the file pane is never touched from here.
        // Built from the index row, not from the file.
        //
        // This used to run isFile + length + lastModified for every visible row
        // on the UI thread: four syscalls per row, ~800 for a full page, on
        // storage that may be an SD card. The hit already carries name, size and
        // mtime; a file deleted since indexing is reported when it is opened,
        // like every other stale row in the app.
        val item = remember(hit.path, hit.name, hit.size, hit.mtime) {
            val ext = hit.name.substringAfterLast('.', "").lowercase()
            FileItem(
                name = hit.name,
                path = hit.path,
                isDir = false,
                size = hit.size,
                lastModified = hit.mtime,
                mime = com.nextfile.manager.util.MimeUtils.guess(ext),
                ext = ext,
            )
        }
        ItemMenu(
            key = vm.activePane,
            item = item,
            vm = vm,
            compact = true,
            onClip = { f, cut -> vm.setSearchClipboard(f, cut) },
            // No second pane here: 复制到另一栏 would drop the file into a
            // folder this screen cannot show.
            allowCrossPane = false,
        )
    }
    HorizontalDivider(Modifier.padding(start = 16.dp), color = paneHairline())
}

// ------------------------------------------------------------- shared pieces

/** How long a search term stays in the history (the user asked for five days). */
private const val HISTORY_DAYS = 5L

/** Search history panel: a standalone page with a back button (the history
 *  icon only enters it; returning is done via the back arrow). Newest first,
 *  instant (Preferences-backed), last 10 days. */
@Composable
private fun SearchHistoryPanel(
    history: List<Pair<String, Long>>,
    onBack: () -> Unit,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
) {
    val now = System.currentTimeMillis()
    val cutoff = now - HISTORY_DAYS * 24 * 3600 * 1000
    // `cutoff` is part of the key on purpose: with only `history` remembered,
    // the list was filtered once and an entry that aged out kept showing until
    // the history itself changed.
    val recent = remember(history, cutoff) {
        history.filter { it.second >= cutoff }.distinctBy { it.first }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                )
            }
            Text(
                stringResource(R.string.search_history),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (recent.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Text(
                        stringResource(R.string.search_clear_history),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        if (recent.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.search_no_history),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(recent, key = { it.first }) { (q, _) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPick(q) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.History,
                            null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            q,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    HorizontalDivider(
                        Modifier.padding(start = 12.dp),
                        color = paneHairline(),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchRow(
    vm: MainViewModel,
    item: FileItem,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    // Folder summary (file count + recursive total size) is computed off the
    // UI thread so the list stays smooth even for large directories.
    var folderInfo by remember(item.path) { mutableStateOf<Pair<Int, Long>?>(null) }
    LaunchedEffect(item.path) {
        if (!item.isDir) return@LaunchedEffect
        folderInfo = withContext(Dispatchers.IO) {
            var count = 0
            var size = 0L
            val stack = ArrayDeque<File>()
            stack.add(File(item.path))
            while (stack.isNotEmpty()) {
                val d = stack.removeLast()
                val children = try { d.listFiles() ?: emptyArray() } catch (_: Exception) { emptyArray() }
                for (f in children) {
                    if (f.isDirectory) stack.add(f) else { count++; size += f.length() }
                }
            }
            count to size
        }
    }
    val context = LocalContext.current
    val isFav = item.path in vm.favorites
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(if (selected) paneSelection() else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(item, 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            // Subtitle: folders show "N files · total size", files show
            // "FORMAT · size" (same convention as the category page).
            Text(
                when {
                    item.isDir -> {
                        val info = folderInfo
                        if (info == null) item.path
                        else stringResource(
                            R.string.category_folder_summary,
                            info.first,
                            Formats.size(info.second),
                        )
                    }
                    else -> {
                        val fmt = item.ext.uppercase().ifEmpty { stringResource(item.typeLabelRes) }
                        "$fmt · ${Formats.size(item.size)}"
                    }
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (selected) {
            Icon(
                Icons.Outlined.CheckCircle, null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(4.dp))
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(
                    Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.action_menu),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (!item.isDir) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_open_with)) },
                        onClick = { vm.openWith(item); menuOpen = false },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_share)) },
                        onClick = { vm.share(listOf(item.path)); menuOpen = false },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy)) },
                    onClick = { vm.setSearchClipboard(item, false); menuOpen = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_cut)) },
                    onClick = { vm.setSearchClipboard(item, true); menuOpen = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.btn_delete)) },
                    onClick = {
                        vm.deleteTarget = item
                        vm.deleteOpen = true
                        menuOpen = false
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_rename)) },
                    onClick = { vm.renameTarget = item; menuOpen = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(if (isFav) R.string.action_remove_favorite else R.string.action_add_favorite)) },
                    onClick = { vm.toggleFavorite(item.path); menuOpen = false },
                )
                if (item.type == FileType.TEXT || item.type == FileType.CODE) {
                    // Source editor only, same as the file page: the row tap
                    // already opens the file and its toolbar renders markdown /
                    // HTML, so a second 预览 entry had nothing extra to offer.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit)) },
                        onClick = { vm.openText(item, preview = false); menuOpen = false },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_properties)) },
                    onClick = { vm.propertiesTarget = item; menuOpen = false },
                )
            }
        }
    }
    HorizontalDivider(
        Modifier.padding(start = 12.dp),
        color = paneHairline(),
    )
}
