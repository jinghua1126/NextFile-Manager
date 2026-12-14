package com.nextfile.manager.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material.icons.outlined.ViewModule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import coil.imageLoader
import coil.request.ImageRequest
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.SortBy
import com.nextfile.manager.util.ViewMode
import java.io.File
import kotlinx.coroutines.delay

/**
 * One independent browser pane (single-pane mode shows only the active pane).
 *
 * [level] selects the pane's lightness step (0 = first pane, 1 = second pane);
 * every solid fill inside the pane is resolved from it via [LocalPaneLevel], so
 * the two panes are always two clearly different — but internally consistent —
 * shades.
 */
@Composable
fun FileBrowserPane(
    key: PaneKey,
    vm: MainViewModel,
    modifier: Modifier = Modifier,
    level: Int = 0,
) {
    val state = vm.stateOf(key)
    val context = LocalContext.current
    // Explicit scroll states so the list/grid keeps its position across tab
    // switches (rememberSaveable states are preserved by the tab-level
    // SaveableStateHolder in NextFileAppRoot).
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    // A new folder must always start at its top. These states are saved by the
    // tab-level SaveableStateHolder and restored from the saved instance state
    // on a cold start, so a deep position from a big directory could survive
    // into a short one (or into the remembered last folder after a relaunch):
    // the list then looked frozen and only clearing app data helped. Reset on
    // path change, the same way CategoriesScreen does. Only the attached state
    // is touched — scrolling the detached one can suspend indefinitely.
    LaunchedEffect(key, state.path) {
        if (vm.viewMode == ViewMode.LIST) listState.scrollToItem(0)
        else gridState.scrollToItem(0)
    }
    // Auto-refresh: silently resync the listing every 4 s so files changed
    // outside the app (downloads, other apps, USB) show up without a manual
    // refresh. Only reloads when the on-disk listing actually differs.
    LaunchedEffect(key, state.path) {
        while (true) {
            delay(4000)
            vm.autoRefresh(key)
        }
    }
    // The pane paints its own background: a vertical wash of the theme's two
    // end-points mixed over *this pane's* depth step, so a gradient theme still
    // reads as a gradient while the two panes stay visibly one step apart.
    Column(
        modifier
            .fillMaxSize()
            .background(paneBrush(level))
    ) {
        CompositionLocalProvider(LocalPaneLevel provides level) {
            PaneToolbar(key, vm, level)
            BreadcrumbBar(
                path = state.path,
                isActive = vm.activePane == key,
                level = level,
                onNavigate = { vm.navigate(key, it) },
                onUp = { vm.goUp(key) },
            )
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                state.items.isEmpty() -> if (
                    state.unreadable ||
                    !com.nextfile.manager.StoragePermission.hasFullAccess(context)
                ) {
                    // An unreadable folder used to render exactly like an empty
                    // one, so a phone where the OS confines the app to a storage
                    // sandbox (Android 10 / HarmonyOS) looked like it simply had
                    // no files — no error, no hint, nothing to act on.
                    BlockedState(vm, key, Modifier.fillMaxSize())
                } else {
                    EmptyState(vm, key, Modifier.fillMaxSize())
                }
                vm.viewMode == ViewMode.LIST -> LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures { vm.clearAllSelections() } },
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(state.items, key = { it.path }) { item ->
                        FileRow(key, item, state.selected.contains(item.path), vm)
                    }
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(92.dp),
                    state = gridState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) { detectTapGestures { vm.clearAllSelections() } },
                    contentPadding = PaddingValues(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.items, key = { it.path }) { item ->
                        GridItem(key, item, state.selected.contains(item.path), vm)
                    }
                }
            }
        }
    }
}

/**
 * Per-pane action bar (sort / grid toggle / paste / more). Every pane gets its
 * own toolbar so a dual-pane layout behaves like two independent file managers.
 */
@Composable
private fun PaneToolbar(key: PaneKey, vm: MainViewModel, level: Int) {
    var sortOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    val active = vm.activePane == key
    Surface(
        color = paneHeader(active, level),
        contentColor = paneHeaderContent(active),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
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
            IconButton(onClick = {
                vm.viewMode = if (vm.viewMode == ViewMode.LIST) ViewMode.GRID else ViewMode.LIST
            }, modifier = Modifier.size(36.dp)) {
                Icon(
                    if (vm.viewMode == ViewMode.LIST) Icons.Outlined.ViewModule else Icons.Outlined.ViewList,
                    contentDescription = stringResource(
                        if (vm.viewMode == ViewMode.LIST) R.string.view_grid else R.string.view_list
                    ),
                )
            }
            if (vm.clipboard != null) {
                IconButton(onClick = { vm.paste(key) }, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Outlined.ContentPaste,
                        contentDescription = stringResource(R.string.action_paste),
                    )
                }
            }
            Box {
                IconButton(onClick = { moreOpen = true }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = stringResource(R.string.action_menu))
                }
                DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_new_folder)) },
                        onClick = { vm.newFolderKey = key; moreOpen = false },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (vm.showHidden) R.string.action_hide_hidden
                                    else R.string.action_show_hidden
                                )
                            )
                        },
                        onClick = { vm.showHidden = !vm.showHidden; moreOpen = false },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_refresh)) },
                        onClick = { vm.refresh(key); moreOpen = false },
                    )
                }
            }
        }
    }
    HorizontalDivider(color = paneDivider())
}

/**
 * Shown when a folder could not be read, or when the OS keeps the app inside a
 * storage sandbox. Two systems produce that state and they need different
 * wording: Android 11+ has an "all files access" switch the user can flip, while
 * Android 10 — the API level HarmonyOS 2/3 sit on — has no such switch at all,
 * so the permission reads as granted while every directory stays walled off.
 */
@Composable
private fun BlockedState(vm: MainViewModel, key: PaneKey, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val needsAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    // Ask for what is actually missing. On API 30+ that is all-files access.
    // On API 29 the runtime dialog is the only thing the user can still switch;
    // the legacy mode that unblocks the rest comes from the manifest.
    val canGrant = if (needsAllFiles) {
        !com.nextfile.manager.StoragePermission.hasFullAccess(context)
    } else {
        !com.nextfile.manager.StoragePermission.isGranted(context)
    }
    // Once the permission is in place an unreadable folder says nothing about
    // permissions: it is the *location*. Telling the user to switch on
    // "all files access" at that point sent them to a screen where the switch
    // was already on, and the only button repeated the same failed read. Above
    // the storage root (/storage/emulated, /storage, /) and inside another
    // app's Android/data the system refuses the listing whatever we hold, so
    // the way out is to move the pane, not to ask for a permission again.
    val canUp = vm.canGoUp(key)
    val titleRes = if (canGrant) R.string.storage_blocked_title else R.string.storage_blocked_dir_title
    val bodyRes = when {
        canGrant -> if (needsAllFiles) R.string.storage_blocked_allfiles else R.string.storage_blocked_legacy
        else -> R.string.storage_blocked_dir
    }
    val actionLabel = when {
        canGrant -> R.string.btn_grant
        canUp -> R.string.action_up
        else -> R.string.btn_back_to_root
    }
    Column(
        modifier = modifier.clickable { vm.clearAllSelections() },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.Lock, null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.outlineVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(titleRes),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(bodyRes),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        Spacer(Modifier.height(12.dp))
        androidx.compose.material3.Button(
            onClick = {
                if (canGrant) {
                    com.nextfile.manager.StoragePermission.request(context)
                } else {
                    // Nothing left to grant: step out of the unreadable
                    // folder (up a level, or back to the default root). This
                    // also covers the case where the permission was switched
                    // on while this screen was showing — the read happens
                    // again on the way out.
                    vm.recoverBlocked(key)
                }
            }
        ) {
            Text(stringResource(actionLabel))
        }
    }
}

@Composable
private fun EmptyState(vm: MainViewModel, key: PaneKey, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val granted = com.nextfile.manager.StoragePermission.isGranted(context)
    Column(
        modifier = modifier.clickable { vm.clearAllSelections() },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.FolderOpen, null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.outlineVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.empty_folder),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!granted) {
            // Some OEMs (Huawei EMUI/HarmonyOS) return an empty listing for
            // /storage/emulated/0 while the all-files permission is missing.
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.storage_permission_message),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(12.dp))
            androidx.compose.material3.Button(
                onClick = { com.nextfile.manager.StoragePermission.request(context) }
            ) {
                Text(stringResource(R.string.btn_grant))
            }
        }
    }
}

@Composable
private fun BreadcrumbBar(
    path: String,
    isActive: Boolean,
    level: Int,
    onNavigate: (String) -> Unit,
    onUp: () -> Unit,
) {
    Surface(
        color = paneHeader(isActive, level),
        contentColor = paneHeaderContent(isActive),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onUp, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Outlined.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.action_up),
                )
            }
            val segments = remember(path) { splitPath(path) }
            Row(
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                segments.forEachIndexed { i, seg ->
                    Text(
                        seg.first,
                        style = MaterialTheme.typography.labelLarge,
                        color = paneHeaderContent(isActive),
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onNavigate(seg.second) }
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                    )
                    if (i < segments.lastIndex) {
                        Icon(
                            Icons.Outlined.ChevronRight, null,
                            modifier = Modifier.size(16.dp),
                            tint = paneHeaderMuted(isActive, level),
                        )
                    }
                }
            }
        }
    }
    HorizontalDivider(color = paneDivider())
}

private fun splitPath(path: String): List<Pair<String, String>> {
    val parts = path.split('/').filter { it.isNotEmpty() }
    var acc = if (path.startsWith('/')) "/" else ""
    return parts.map { p ->
        acc = if (acc == "/") "/$p" else "$acc/$p"
        p to acc
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(
    key: PaneKey,
    item: FileItem,
    selected: Boolean,
    vm: MainViewModel,
) {
    val context = LocalContext.current
    // Derived from the VM's favourites state, not a remembered one-shot read:/n    // the old `remember(item.path) { isFavorite(...) }` never recomputed after
    // the menu toggled it, so the entry kept saying 加入收藏 and looked dead.
    val isFav = item.path in vm.favorites
    val sub = if (item.isDir) {
        context.getString(item.typeLabelRes) + " · " + Formats.date(item.lastModified)
    } else {
        Formats.size(item.size) + " · " + Formats.date(item.lastModified)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {
                    // Selection is shared by both panes: tapping a row while
                    // anything is selected extends it instead of opening the file.
                    if (vm.isSelecting()) vm.toggleSelect(key, item.path)
                    else vm.open(key, item)
                },
                onLongClick = { vm.toggleSelect(key, item.path) },
            )
            .background(
                if (selected) paneSelection()
                else Color.Transparent
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(item, 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = FontWeight.Medium,
                ),
            )
            Text(
                sub,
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
            Spacer(Modifier.width(8.dp))
        } else if (isFav) {
            Icon(
                Icons.Outlined.Star, null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(4.dp))
        }
        ItemMenu(key, item, vm)
    }
    HorizontalDivider(color = paneHairline())
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridItem(
    key: PaneKey,
    item: FileItem,
    selected: Boolean,
    vm: MainViewModel,
) {
    Column(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(
                onClick = {
                    // Selection is shared by both panes: tapping a row while
                    // anything is selected extends it instead of opening the file.
                    if (vm.isSelecting()) vm.toggleSelect(key, item.path)
                    else vm.open(key, item)
                },
                onLongClick = { vm.toggleSelect(key, item.path) },
            )
            .background(
                if (selected) paneSelection()
                else Color.Transparent
            )
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            FileIcon(item, 52.dp)
            if (selected) {
                Icon(
                    Icons.Outlined.CheckCircle, null,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.name,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(2.dp))
        Box(Modifier.align(Alignment.CenterHorizontally)) {
            ItemMenu(key, item, vm, compact = true)
        }
    }
}

@Composable
fun FileIcon(item: FileItem, size: Dp) {
    if (item.type == FileType.IMAGE) {
        // Manual async decode via produceState. AsyncImage / SubcomposeAsyncImage
        // both rely on an internal subcomposition whose painter state update can
        // race with LazyColumn item disposal when a whole list is replaced at once
        // (tag switching), corrupting the composition stack (crash in
        // Composer.exitGroup / Stack.pop). produceState + plain Image() has no
        // subcomposition at all, so it is immune to that race.
        val context = LocalContext.current
        val bitmap by produceState<ImageBitmap?>(initialValue = null, item.path) {
            value = runCatching {
                val drawable = context.imageLoader.execute(
                    ImageRequest.Builder(context)
                        .data(File(item.path))
                        .size(256)
                        .crossfade(false)
                        .build()
                ).drawable
                (drawable as? BitmapDrawable)?.bitmap?.asImageBitmap()
            }.getOrNull()
        }
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = null,
                modifier = Modifier.size(size).clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Fit,
            )
        } else {
            Icon(
                Icons.Outlined.Image, null,
                modifier = Modifier.size(size),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    } else {
        Icon(
            iconFor(item.type), null,
            modifier = Modifier.size(size),
            tint = tintFor(item.type),
        )
    }
}

internal fun iconFor(type: FileType) = when (type) {
    FileType.FOLDER -> Icons.Outlined.Folder
    FileType.IMAGE -> Icons.Outlined.Image
    FileType.VIDEO -> Icons.Outlined.Movie
    FileType.AUDIO -> Icons.Outlined.MusicNote
    FileType.ARCHIVE -> Icons.Outlined.Archive
    FileType.DOCUMENT -> Icons.Outlined.Description
    FileType.CODE -> Icons.Outlined.Code
    FileType.TEXT -> Icons.Outlined.Article
    FileType.APK -> Icons.Outlined.Android
    FileType.OTHER -> Icons.Outlined.InsertDriveFile
}

internal fun tintFor(type: FileType): Color = when (type) {
    FileType.FOLDER -> Color(0xFFFFB300)
    FileType.IMAGE -> Color(0xFF43A047)
    FileType.VIDEO -> Color(0xFFE53935)
    FileType.AUDIO -> Color(0xFF8E24AA)
    FileType.ARCHIVE -> Color(0xFFF9A825)
    FileType.DOCUMENT -> Color(0xFF1E88E5)
    FileType.CODE -> Color(0xFF00897B)
    FileType.TEXT -> Color(0xFF546E7A)
    FileType.APK -> Color(0xFF00C853)
    FileType.OTHER -> Color(0xFF757575)
}

/** The per-item menu. Shared with the favorites list, which is a file list
 *  without a pane of its own (it passes the active pane as [key]).
 *
 *  [allowCrossPane] is false for lists that have no second pane (the
 *  full-text results): leaving the two entries in offered a "copy to the other
 *  pane" that moved the file into a folder the user could not see. */
@Composable
internal fun ItemMenu(
    key: PaneKey,
    item: FileItem,
    vm: MainViewModel,
    compact: Boolean = false,
    onClip: ((FileItem, Boolean) -> Unit)? = null,
    allowCrossPane: Boolean = true,
) {
    val context = LocalContext.current
    // Derived from the VM's favourites state, not a remembered one-shot read:
    // the old `remember(item.path) { isFavorite(...) }` never recomputed after
    // the menu toggled it, so the entry kept saying 加入收藏 and looked dead.
    val isFav = item.path in vm.favorites
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { open = true },
            modifier = if (compact) Modifier.size(32.dp) else Modifier,
        ) {
            Icon(
                Icons.Outlined.MoreVert,
                contentDescription = stringResource(R.string.action_menu),
                modifier = if (compact) Modifier.size(18.dp) else Modifier,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (!item.isDir) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_open_with)) },
                    onClick = { vm.openWith(item); open = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_share)) },
                    onClick = { vm.share(listOf(item.path)); open = false },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_copy)) },
                onClick = {
                    // A list without a pane of its own (favorites) supplies its
                    // own clipboard call, so it never clears a pane selection
                    // the user cannot see.
                    if (onClip != null) onClip(item, false)
                    else vm.setClipboardFromItem(key, item, false)
                    open = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_cut)) },
                onClick = {
                    if (onClip != null) onClip(item, true)
                    else vm.setClipboardFromItem(key, item, true)
                    open = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.btn_delete)) },
                onClick = {
                    vm.deleteTarget = item
                    vm.deleteOpen = true
                    open = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_rename)) },
                onClick = { vm.renameTarget = item; open = false },
            )
            if (vm.dualPane && allowCrossPane) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy_to_other)) },
                    onClick = { vm.copyItemToOtherPane(key, item); open = false },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_move_to_other)) },
                    onClick = { vm.moveItemToOtherPane(key, item); open = false },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(if (isFav) R.string.action_remove_favorite else R.string.action_add_favorite)) },
                onClick = { vm.toggleFavorite(item.path); open = false },
            )
            if (item.type == FileType.TEXT || item.type == FileType.CODE) {
                // No 预览 entry: tapping the row already opens the file, and the
                // rendered view is one tap away on the editor's own toolbar.
                // Two entries that both opened the same screen only raised the
                // question of which one to use.
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_edit)) },
                    onClick = { vm.openText(item, preview = false); open = false },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_properties)) },
                onClick = { vm.propertiesTarget = item; open = false },
            )
        }
    }
}
