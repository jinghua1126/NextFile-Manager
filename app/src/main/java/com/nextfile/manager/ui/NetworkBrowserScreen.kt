package com.nextfile.manager.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.nextfile.manager.R
import com.nextfile.manager.net.NetEntry
import com.nextfile.manager.net.NetImageLoader
import com.nextfile.manager.net.NetShare
import com.nextfile.manager.net.NetStream
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.SortBy

/** Full-screen remote folder browser for SMB / WebDAV / FTP shares. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun NetworkBrowserScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val session = vm.netSession ?: return
    var sortOpen by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.closeNet() }) {
                Icon(Icons.Outlined.ArrowBack, contentDescription = stringResource(R.string.action_up))
            }
            IconButton(onClick = { vm.netUp() }) {
                Icon(
                    Icons.Outlined.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.action_up),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    session.share.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                NetCrumbs(session.path) { vm.navigateNet(it) }
            }
            if (vm.clipboard != null) {
                IconButton(onClick = { vm.pasteNet() }) {
                    Icon(
                        Icons.Outlined.ContentPaste,
                        contentDescription = stringResource(R.string.action_paste),
                    )
                }
            }
            // New folder (same capability as the local pane).
            IconButton(onClick = { vm.newNetFolderOpen = true }, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Outlined.CreateNewFolder,
                    contentDescription = stringResource(R.string.action_new_folder),
                )
            }
            // Sort (shares the local sort preference: name/size/date/type + asc/desc)
            Box {
                IconButton(onClick = { sortOpen = true }, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Outlined.Sort,
                        contentDescription = stringResource(R.string.action_sort),
                    )
                }
                DropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                    SortBy.entries.forEach { s ->
                        DropdownMenuItem(
                            text = { Text(stringResource(s.labelRes)) },
                            onClick = { vm.setSort(s); sortOpen = false },
                            trailingIcon = {
                                if (vm.sortBy == s) Icon(Icons.Outlined.Check, null)
                            },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sort_asc)) },
                        onClick = { vm.sortAsc = true; sortOpen = false },
                        trailingIcon = {
                            if (vm.sortAsc) Icon(Icons.Outlined.Check, null)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sort_desc)) },
                        onClick = { vm.sortAsc = false; sortOpen = false },
                        trailingIcon = {
                            if (!vm.sortAsc) Icon(Icons.Outlined.Check, null)
                        },
                    )
                }
            }
            IconButton(onClick = { vm.refreshNet() }) {
                Icon(Icons.Outlined.Refresh, contentDescription = stringResource(R.string.action_refresh))
            }
        }
        HorizontalDivider(color = paneDivider())

        if (vm.netSelected.isNotEmpty()) {
            NetSelectionBar(vm, Modifier.fillMaxWidth())
        }

        when {
            vm.netLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            vm.netError != null -> Column(
                Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    vm.netError ?: "",
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = { vm.refreshNet() }) {
                    Text(stringResource(R.string.action_refresh))
                }
            }
            vm.netEntries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.empty_folder),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                items(vm.netEntries, key = { it.path }) { entry ->
                    NetEntryRow(vm, entry)
                }
            }
        }
    }

    // ---- New remote folder dialog (mirrors the local pane) ----
    if (vm.newNetFolderOpen) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { vm.newNetFolderOpen = false },
            title = { Text(stringResource(R.string.new_folder_title)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.new_folder_hint)) },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.createNetFolder(name)
                    vm.newNetFolderOpen = false
                }) { Text(stringResource(R.string.btn_create)) }
            },
            dismissButton = {
                TextButton(onClick = { vm.newNetFolderOpen = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

/** Bottom action bar shown while remote items are selected. */
@Composable
private fun NetSelectionBar(vm: MainViewModel, modifier: Modifier = Modifier) {
    var more by remember { mutableStateOf(false) }
    // Shared container. This bar used to be a tonal Surface with elevation, so
    // its colour composited against the list behind it and it came out a
    // different shade from the other three bars.
    SelectionBarSurface(count = vm.netSelected.size, modifier = modifier) {
            SelectionBarRow {
                val tint = MaterialTheme.colorScheme.primary
                SelectionAction(
                    Icons.Outlined.SelectAll, R.string.action_select_all, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.selectAllNet() }
                SelectionAction(
                    Icons.Outlined.ContentCopy, R.string.action_copy, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.setNetClipboard(vm.netSelected.toList(), false) }
                SelectionAction(
                    Icons.Outlined.ContentCut, R.string.action_cut, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.setNetClipboard(vm.netSelected.toList(), true) }
                SelectionAction(
                    Icons.Outlined.Delete, R.string.btn_delete, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.requestDeleteNet(vm.netSelected.toList()) }
                Box(Modifier.weight(1f)) {
                    SelectionAction(
                        Icons.Outlined.MoreVert, R.string.more_actions, tint,
                        modifier = Modifier.fillMaxWidth(),
                    ) { more = true }
                    DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_select_inverse)) },
                            onClick = {
                                more = false
                                vm.selectInverseNet()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_clear_selection)) },
                            onClick = {
                                more = false
                                vm.clearNetSelect()
                            },
                        )
                    }
                }
            }
    }
}

/**
 * One picture inside the remote listing.
 *
 * The bytes come through the same localhost proxy the image viewer uses, so
 * the share's credentials are handled in one place ([NetImageLoader]). The
 * generic file icon sits underneath: while the picture loads — and whenever
 * the proxy cannot serve it — the row still looks like a row instead of an
 * empty tile.
 *
 * The proxy URL is minted per row and released when the row leaves the
 * composition: tokens kept by rows the user scrolled past held a reader open
 * for every photo in the folder.
 */
@Composable
private fun NetThumb(entry: NetEntry, share: NetShare) {
    // Minting the proxy URL can start the proxy and probe it (a connect()) —
    // network work that has no place in composition, once per row that scrolls
    // into view. Minted on a worker thread instead, and released as soon as the
    // row leaves or the URL is replaced.
    val url by produceState<String?>(
        initialValue = null,
        entry.path,
        entry.size,
        share.id,
    ) {
        val minted = withContext(Dispatchers.IO) {
            NetStream.playUrl(share, entry.path, entry.mime, entry.size)
        }
        // The row can scroll away while the URL is being minted. Returning here
        // would leave that job in the proxy's table with no URL pointing at it
        // and therefore nothing able to release it.
        if (!isActive) {
            NetStream.releasePlayUrl(minted)
            return@produceState
        }
        value = minted
    }
    DisposableEffect(url) {
        val u = url
        onDispose { if (u != null) NetStream.releasePlayUrl(u) }
    }
    val context = LocalContext.current
    val loader = remember(context) { NetImageLoader.full(context) }
    Box(
        Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(paneChip()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Outlined.InsertDriveFile,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (url != null) {
            AsyncImage(
                model = url,
                imageLoader = loader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NetEntryRow(vm: MainViewModel, entry: NetEntry) {
    val selected = entry.path in vm.netSelected
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {
                    if (vm.netSelected.isNotEmpty()) vm.toggleNetSelect(entry.path)
                    else vm.openNetEntry(entry)
                },
                onLongClick = { vm.toggleNetSelect(entry.path) },
            )
            .background(
                if (selected) paneSelection()
                else Color.Transparent
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val share = vm.netSession?.share
        // Pictures show themselves: a folder of photos used to look exactly
        // like a folder of documents, and "preview" meant opening each row.
        if (!entry.isDir && entry.mime.startsWith("image") && share != null) {
            NetThumb(entry, share)
        } else {
            Icon(
                if (entry.isDir) Icons.Outlined.Folder else Icons.Outlined.InsertDriveFile,
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = if (entry.isDir) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (!entry.isDir) {
                Text(
                    Formats.size(entry.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (vm.isNetFav(entry)) {
            Icon(
                Icons.Outlined.Star,
                contentDescription = stringResource(R.string.action_add_favorite),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(4.dp))
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(
                    Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.action_menu),
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (!entry.isDir) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.net_download)) },
                        onClick = {
                            vm.netMenuTarget = entry
                            vm.askNetDownload(entry)
                            menuOpen = false
                        },
                    )
                    // Files only: a share needs a local file, and a folder row
                    // downloads nothing here (its own action is "enter").
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_share)) },
                        onClick = {
                            vm.shareNet(entry)
                            menuOpen = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_open_with)) },
                        onClick = {
                            vm.netMenuTarget = entry
                            vm.openWithNet(entry)
                            menuOpen = false
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy)) },
                    onClick = {
                        vm.setNetClipboard(listOf(entry.path), false)
                        menuOpen = false
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_cut)) },
                    onClick = {
                        vm.setNetClipboard(listOf(entry.path), true)
                        menuOpen = false
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.btn_delete)) },
                    onClick = {
                        vm.requestDeleteNet(listOf(entry.path))
                        menuOpen = false
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_rename)) },
                    onClick = {
                        vm.requestNetRename(entry)
                        menuOpen = false
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (vm.isNetFav(entry)) R.string.action_remove_favorite
                                else R.string.action_add_favorite
                            )
                        )
                    },
                    onClick = {
                        vm.toggleNetFavorite(entry)
                        menuOpen = false
                    },
                )
            }
        }
    }
    HorizontalDivider(
        Modifier.padding(start = 12.dp),
        color = paneHairline(),
    )
}

/** Clickable breadcrumb of the current remote path (share root → current dir). */
@Composable
private fun NetCrumbs(path: String, onNavigate: (String) -> Unit) {
    val crumbs = remember(path) {
        val t = path.trimEnd('/')
        val list = ArrayList<Pair<String, String>>()
        var base = ""
        var body = t
        val schemeEnd = t.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: 0
        if (schemeEnd > 0) {
            base = t.substring(0, schemeEnd)
            body = t.substring(schemeEnd)
        }
        val parts = body.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) {
            list.add((if (base.isNotEmpty()) base else " / ") to t)
        } else {
            // acc must keep a leading slash so navigating back to any parent
            // sends a server-relative path ("/dav" not "dav"); a slash-less path
            // joined with the share base produced /davdav style URLs -> 404/405.
            var acc = if (body.startsWith("/")) "/" else ""
            parts.forEach { p ->
                acc = if (acc == "/" || acc.isEmpty()) "/$p" else "$acc/$p"
                list.add(p to acc)
            }
        }
        list
    }
    LazyRow(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        itemsIndexed(crumbs) { i, crumb ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onNavigate(crumb.second) }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                if (i > 0) {
                    Icon(
                        Icons.Outlined.ChevronRight, null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    crumb.first,
                    maxLines = 1,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (i == crumbs.lastIndex) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}
