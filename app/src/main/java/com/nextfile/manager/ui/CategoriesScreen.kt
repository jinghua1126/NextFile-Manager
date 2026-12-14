package com.nextfile.manager.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.graphics.drawable.BitmapDrawable
import coil.imageLoader
import coil.request.ImageRequest
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.util.CodeLang
import com.nextfile.manager.util.FileCategory
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType
import com.nextfile.manager.util.Formats
import java.io.File

/** Category tab: recent / images / audio / video / documents. */
@Composable
fun CategoriesScreen(
    vm: MainViewModel,
    onOpenDir: (String) -> Unit,
    onOpenPhotoSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // The tab is re-composed from scratch on every visit, but everything it
    // reads lives in the ViewModel — so without this, going away and coming
    // back showed the library as it was when the category was first opened
    // (a photo taken in between was missing). Cheap: it re-queries the index,
    // and the index itself is topped up from MediaStore on the way.
    LaunchedEffect(Unit) { vm.refreshCurrentCategory() }
    val cat = vm.currentCategory
    if (cat == null) {
        CategoryGrid(vm, modifier)
    } else {
        CategoryList(vm, cat, onOpenDir, onOpenPhotoSettings, modifier)
    }
}

@Composable
private fun CategoryGrid(vm: MainViewModel, modifier: Modifier = Modifier) {
    // Byte totals are computed once per app run from the file index; the call
    // is idempotent, so re-entering the grid costs nothing.
    LaunchedEffect(Unit) { vm.loadCategoryUsage() }
    LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(FileCategory.entries) { cat ->
            val icon = when (cat) {
                FileCategory.RECENT -> Icons.Outlined.History
                FileCategory.IMAGE -> Icons.Outlined.Image
                FileCategory.AUDIO -> Icons.Outlined.MusicNote
                FileCategory.VIDEO -> Icons.Outlined.Movie
                FileCategory.DOCUMENT -> Icons.Outlined.Description
                FileCategory.CODE -> Icons.Outlined.Code
                FileCategory.EBOOK -> Icons.Outlined.MenuBook
                FileCategory.ARCHIVE -> Icons.Outlined.Archive
                FileCategory.APK -> Icons.Outlined.Android
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { vm.openCategory(cat) }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        icon, null,
                        modifier = Modifier.size(28.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            stringResource(cat.labelRes),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        // Byte totals answer "which category eats my storage",
                        // so they only make sense for a category that *is* a
                        // storage slice. "Recent" is a cross-category view of
                        // whatever was touched last — its total duplicated the
                        // other rows and read like a disk slice, so it has none.
                        val bytes =
                            if (cat == FileCategory.RECENT) null else vm.categoryUsage[cat]
                        if (bytes != null) {
                            Spacer(Modifier.width(8.dp))
                            // Disk footprint sits right after the name, so the
                            // "which category eats my storage" question is
                            // answered without opening anything.
                            Text(
                                Formats.size(bytes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                    Text(
                        stringResource(cat.subtitleRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    Icons.Outlined.KeyboardArrowRight, null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CategoryList(
    vm: MainViewModel,
    cat: FileCategory,
    onOpenDir: (String) -> Unit,
    onOpenPhotoSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selecting = vm.categorySelected.isNotEmpty()
    // Media categories browse by folder first: the first level lists the
    // folders the files live in, tapping one shows that folder's files.
    // The Image category renders those folders as albums (cover grid) and
    // the album contents as a thumbnail grid instead of plain rows.
    //
    // Ebooks and code are the exception: they group by format (EPUB / PDF /
    // MOBI ... — KT / JAVA / PY ...) instead of by folder, because a library or
    // a source tree usually lives in one flat tree and "which formats do I
    // have" is the useful first question.
    val grouped = cat == FileCategory.IMAGE || cat == FileCategory.AUDIO ||
        cat == FileCategory.VIDEO
    val formatCat = vm.groupsByFormat(cat)
    val formatMode = formatCat && vm.categoryFormat == null
    // The image category can be browsed three ways: a flat timeline of every
    // photo split by calendar day, the classic folder album grid, or the
    // cloud albums (folders on a share). They are peers in one header switch,
    // never separate pages, so local and remote pictures are one tap apart.
    val imageCat = cat == FileCategory.IMAGE
    val photoMode = imageCat && vm.imageMode == MainViewModel.ImageMode.PHOTOS
    val cloudMode = imageCat && vm.imageMode == MainViewModel.ImageMode.CLOUD
    val albumMode = imageCat && !photoMode && !cloudMode
    val folderMode = grouped && vm.categoryFolder == null && !photoMode && !cloudMode
    // The folder drill-down belongs to the local folders/albums views only. The
    // photos timeline is flat and the cloud pane carries its own breadcrumb, so
    // both ignore a folder left behind by an earlier visit. That folder is
    // parked rather than dropped — switching back to Albums returns to it.
    val albumDrill = vm.categoryFolder != null && !photoMode && !cloudMode
    // In a folder view (breadcrumb navigation), show that folder's
    // sub-folders AND media files together, so jumping to any ancestor via
    // the breadcrumb never shows an empty list. Folders come first; each
    // folder row carries its file count (for the summary line) and the total
    // byte size of the files inside it (real capacity, not 0B).
    //
    // This used to run inline on every recomposition, allocating a File() per
    // entry and re-filtering the whole result list once per sub-folder (O(n²)
    // for up to 600 files × dozens of folders). One memo on the actual inputs
    // keeps it to a single pass per data change.
    val paneModel = remember(
        vm.categoryResults,
        vm.folderFiles,
        vm.categoryFolders,
        vm.categoryFolder,
        albumMode,
        photoMode,
        cloudMode,
        vm.categoryAlbumSortField,
        vm.categoryAlbumSortDesc,
    ) {
        // Filtering by folder only applies to the views that have one: in the
        // photos timeline a parked folder would hide every picture outside it.
        val folder = if (photoMode || cloudMode) null else vm.categoryFolder
        if (folder == null) {
            CategoryPaneModel(emptyMap(), vm.categoryResults)
        } else {
            // Inside a folder the files come from their own query, not from a
            // filter over `categoryResults`: that list is capped at the
            // category-wide limit, so one large album could only ever show the
            // part of itself that happened to fall inside the cap (an 881-photo
            // camera roll ended a few hundred pictures in, with nothing on
            // screen saying so).
            val subFolders = vm.categoryFolders.filter { parentOfPath(it.path) == folder }
            // Counts are the aggregate's, i.e. the whole folder — a count of
            // the loaded sample is exactly the wrong number to show.
            val counts = HashMap<String, Int>(subFolders.size)
            subFolders.forEach { counts[it.path] = it.count }
            var dirFiles: List<FileItem> = vm.folderFiles
            // Inside an album folder apply the album file sort (name/date/size,
            // either direction). Default DATE ascending = previous "oldest first".
            if (albumMode) {
                dirFiles = dirFiles.sortedWith(
                    when (vm.categoryAlbumSortField) {
                        MainViewModel.CategoryFileSortField.NAME -> compareBy({ it.name.lowercase() })
                        MainViewModel.CategoryFileSortField.DATE -> compareBy({ it.lastModified })
                        MainViewModel.CategoryFileSortField.SIZE -> compareBy({ it.size })
                    }
                )
                if (vm.categoryAlbumSortDesc) dirFiles = dirFiles.asReversed()
            }
            val subItems = subFolders.map { info ->
                FileItem(
                    name = info.path.substringAfterLast('/'),
                    path = info.path,
                    isDir = true,
                    size = info.totalSize,
                    lastModified = info.lastModified,
                    mime = "",
                    ext = "",
                )
            }
            val merged = if (albumMode) {
                // Album grid: sub-folders pinned first, files keep the user's
                // chosen sort — the final name re-sort below would overwrite it.
                subItems + dirFiles
            } else {
                (dirFiles + subItems)
                    .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
            }
            CategoryPaneModel(counts, merged)
        }
    }
    val folderCounts = paneModel.counts
    val paneFiles = paneModel.files
    // Format drill-down (ebooks, code): only the chosen extension is listed.
    val formatFilter = vm.categoryFormat
    val files = remember(paneFiles, formatFilter) {
        if (formatFilter == null) paneFiles
        else paneFiles.filter { !it.isDir && it.ext == formatFilter }
    }
    // One read of the (cached) folder list, so the lazy items below do not
    // re-read state per row.
    val folderInfos = vm.categoryFolders
    // Byte size per folder, summed in a single pass. The old helper filtered
    // the whole result list for every row, i.e. O(n²) on album grids.
    val folderSizes = remember(vm.categoryResults, folderInfos) {
        // The aggregate already carries SUM(size) per folder; summing the capped
        // result list instead would under-report every folder whose files did
        // not all make it into the list.
        if (folderInfos.any { it.totalSize > 0L }) {
            folderInfos.associate { it.path to it.totalSize }
        } else {
            val sizes = HashMap<String, Long>()
            for (item in vm.categoryResults) {
                if (item.isDir) continue
                val p = parentOfPath(item.path)
                sizes[p] = (sizes[p] ?: 0L) + item.size
            }
            sizes
        }
    }
    var sortMenu by remember { mutableStateOf(false) }
    // Root cause of "list jumps to the bottom after sorting": keyed items
    // (LazyColumn/LazyGrid) keep the first visible item pinned across a
    // re-sort, so if it moved down the list the view scrolled after it.
    // Sorting always resets the folder/album list to the top instead.
    val folderListState = rememberLazyListState()
    val albumGridState = rememberLazyGridState()
    LaunchedEffect(vm.categorySortField, vm.categorySortDesc, vm.categoryAlbumSortField, vm.categoryAlbumSortDesc) {
        folderListState.scrollToItem(0)
        albumGridState.scrollToItem(0)
    }
    Column(modifier.fillMaxSize()) {
        // Says so instead of silently ending the list: past the row cap the tail
        // of a large category (or a very large single album) simply was not
        // there, with nothing on screen to explain why a file the user knows
        // about never appeared. Inside a folder the folder's own cap applies.
        val truncatedNow = if (albumDrill) vm.folderTruncated else vm.categoryTruncated
        if (truncatedNow && !selecting) {
            Text(
                stringResource(
                    R.string.category_truncated,
                    if (albumDrill) vm.folderFiles.size else files.size,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {
                when {
                    selecting -> vm.clearCategorySelection()
                    // Inside a format: back to the format list first.
                    vm.categoryFormat != null -> vm.closeCategoryFormat()
                    !folderMode && albumDrill -> vm.closeCategoryFolder()
                    // The arrow leaves the whole category, cloud albums
                    // included: walking back up a remote folder is what the
                    // breadcrumb inside the pane is for, so this must not
                    // take a detour through the album list.
                    else -> vm.closeCategory()
                }
            }) {
                Icon(
                    if (selecting) {
                        Icons.Outlined.Close
                    } else {
                        Icons.Outlined.KeyboardArrowRight
                    },
                    contentDescription = if (selecting) null else stringResource(R.string.action_up),
                    modifier = if (selecting) Modifier.size(24.dp)
                    else Modifier.rotate(180f).size(24.dp),
                )
            }
            val crumbMode = !folderMode && albumDrill && !albumMode
            if (crumbMode) {
                CategoryBreadcrumb(
                    vm.categoryFolder.orEmpty(),
                    onOpen = { p ->
                        if (p.isEmpty() || p == "/") vm.closeCategoryFolder()
                        else vm.openCategoryFolder(p)
                    },
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    when {
                        selecting -> "${vm.categorySelected.size} / ${files.size}"
                        // Inside a format the breadcrumb is the format itself.
                        vm.categoryFormat != null -> CodeLang.displayName(vm.categoryFormat!!)
                        folderMode -> stringResource(cat.labelRes)
                        // Photos is a flat timeline: a folder parked by the
                        // albums view must not become the header's title.
                        photoMode -> stringResource(cat.labelRes)
                        // Cloud albums carry their own trail inside the pane.
                        cloudMode -> stringResource(cat.labelRes)
                        else -> vm.categoryFolder?.substringAfterLast('/')?.ifEmpty { vm.categoryFolder }
                            ?: stringResource(cat.labelRes)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            if (imageCat && !selecting) {
                ImageModeToggle(vm)
                Spacer(Modifier.width(2.dp))
                // Photo settings (hidden / excluded folders, cloud albums).
                // Only the Image category has them, so the entry lives here
                // instead of in the general settings page.
                IconButton(onClick = onOpenPhotoSettings) {
                    Icon(
                        Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.photo_settings_title),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            if (!selecting && (folderMode || (albumMode && vm.categoryFolder != null))) {
                // Folder/album list sorting (name / file count / newest file)
                // and, inside an album folder, file sorting (name / date / size).
                Box {
                    IconButton(onClick = { sortMenu = true }) {
                        Icon(
                            Icons.Outlined.Sort,
                            contentDescription = stringResource(R.string.category_sort_title),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        if (folderMode) {
                            @Composable
                            fun SortItem(
                                field: MainViewModel.CategorySortField,
                                desc: Boolean,
                                label: String,
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            label,
                                            color = if (
                                                vm.categorySortField == field &&
                                                vm.categorySortDesc == desc
                                            ) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface,
                                        )
                                    },
                                    onClick = {
                                        vm.categorySortField = field
                                        vm.categorySortDesc = desc
                                        sortMenu = false
                                    },
                                )
                            }
                            SortItem(
                                MainViewModel.CategorySortField.NAME, false,
                                stringResource(R.string.category_sort_name) + " ↑",
                            )
                            SortItem(
                                MainViewModel.CategorySortField.NAME, true,
                                stringResource(R.string.category_sort_name) + " ↓",
                            )
                            SortItem(
                                MainViewModel.CategorySortField.COUNT, false,
                                stringResource(R.string.category_sort_count) + " ↑",
                            )
                            SortItem(
                                MainViewModel.CategorySortField.COUNT, true,
                                stringResource(R.string.category_sort_count) + " ↓",
                            )
                            SortItem(
                                MainViewModel.CategorySortField.DATE, false,
                                stringResource(R.string.category_sort_date) + " ↑",
                            )
                            SortItem(
                                MainViewModel.CategorySortField.DATE, true,
                                stringResource(R.string.category_sort_date) + " ↓",
                            )
                        } else {
                            @Composable
                            fun AlbumSortItem(
                                field: MainViewModel.CategoryFileSortField,
                                desc: Boolean,
                                label: String,
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            label,
                                            color = if (
                                                vm.categoryAlbumSortField == field &&
                                                vm.categoryAlbumSortDesc == desc
                                            ) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface,
                                        )
                                    },
                                    onClick = {
                                        vm.categoryAlbumSortField = field
                                        vm.categoryAlbumSortDesc = desc
                                        sortMenu = false
                                    },
                                )
                            }
                            AlbumSortItem(
                                MainViewModel.CategoryFileSortField.NAME, false,
                                stringResource(R.string.category_sort_name) + " ↑",
                            )
                            AlbumSortItem(
                                MainViewModel.CategoryFileSortField.NAME, true,
                                stringResource(R.string.category_sort_name) + " ↓",
                            )
                            AlbumSortItem(
                                MainViewModel.CategoryFileSortField.DATE, false,
                                stringResource(R.string.category_sort_date) + " ↑",
                            )
                            AlbumSortItem(
                                MainViewModel.CategoryFileSortField.DATE, true,
                                stringResource(R.string.category_sort_date) + " ↓",
                            )
                            AlbumSortItem(
                                MainViewModel.CategoryFileSortField.SIZE, false,
                                stringResource(R.string.category_sort_size) + " ↑",
                            )
                            AlbumSortItem(
                                MainViewModel.CategoryFileSortField.SIZE, true,
                                stringResource(R.string.category_sort_size) + " ↓",
                            )
                        }
                    }
                }
            }
            if (vm.categoryLoading && !selecting) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
            }
        }
        HorizontalDivider(color = paneDivider())

        when {
            // Cloud albums are network content: the local file index has no
            // say in whether they can be shown, so this branch comes first.
            cloudMode -> CloudAlbumPane(vm, onOpenPhotoSettings, Modifier.weight(1f))
            vm.categoryLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            // The timeline loads on its own (day by day), so an empty list
            // while it is still fetching is "loading", not "empty folder".
            photoMode && vm.photoGroups.isEmpty() && vm.photoLoadingMore ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            photoMode && vm.photoGroups.isEmpty() -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.empty_folder),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            photoMode -> PhotoDateGrid(vm, Modifier.weight(1f))
            // Ebooks / code: the first level is the format list (EPUB / KT ...).
            formatMode && vm.categoryFormats.isEmpty() ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.empty_folder),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            formatMode -> LazyColumn(
                state = folderListState,
                modifier = Modifier.weight(1f),
            ) {
                val isCode = cat == FileCategory.CODE
                items(vm.categoryFormats, key = { it.ext }) { info ->
                    FormatRow(info, isCode) { vm.openCategoryFormat(info.ext) }
                }
            }
            // A folder's contents are a separate query now, so opening one
            // briefly has nothing to show; that is loading, not an empty album.
            albumDrill && vm.folderLoading && vm.folderFiles.isEmpty() ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            files.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.empty_folder),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            folderMode && albumMode -> LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.weight(1f),
                state = albumGridState,
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(count = folderInfos.size) { index ->
                    val info = folderInfos[index]
                    CategoryAlbumCard(
                        vm, info,
                        cover = vm.albumCover(info.path),
                        onClick = { vm.openCategoryFolder(info.path) },
                    )
                }
            }
            folderMode -> LazyColumn(
                state = folderListState,
                modifier = Modifier.weight(1f),
            ) {
                items(folderInfos, key = { it.path }) { info ->
                    CategoryFolderRow(info.path, info.count, folderSizes[info.path] ?: 0L) {
                        vm.openCategoryFolder(info.path)
                    }
                }
            }
            albumMode && vm.categoryFolder != null -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(count = files.size) { index ->
                    val item = files[index]
                    val checked = item.path in vm.categorySelected
                    CategoryImageCell(
                        vm, item, checked,
                        onClick = {
                            if (selecting) vm.toggleCategorySelect(item.path)
                            else if (item.isDir) vm.openCategoryFolder(item.path)
                            else vm.openImage(item, files)
                        },
                        onLongClick = { vm.toggleCategorySelect(item.path) },
                    )
                }
            }
            else -> LazyColumn(Modifier.weight(1f)) {
                items(files, key = { it.path }) { item ->
                    val checked = item.path in vm.categorySelected
                    CategoryRow(
                        item,
                        selected = checked,
                        folderCount = folderCounts[item.path] ?: 0,
                        onClick = {
                            if (selecting) vm.toggleCategorySelect(item.path)
                            else {
                                if (item.isDir) {
                                    // Sub-folder inside a breadcrumb view:
                                    // stay inside the category and descend.
                                    vm.openCategoryFolder(item.path)
                                } else {
                                    // In the Image category every entry is an image
                                    // file, so the built-in viewer opens
                                    // unconditionally (no type check). In mixed
                                    // lists (Recent) image-typed files also open
                                    // here, with the current folder's files for
                                    // swiping. Never the generic "open with" path.
                                    if (vm.currentCategory == FileCategory.IMAGE || item.type == FileType.IMAGE) {
                                        vm.openImage(item, files)
                                    } else {
                                        vm.openFile(item, files)
                                    }
                                }
                            }
                        },
                        onLongClick = { vm.toggleCategorySelect(item.path) },
                        menu = { CategoryItemMenu(vm, item) },
                    )
                }
            }
        }

        if (selecting) {
            // Pass the rows that are actually on screen. CategorySelectionBar
            // used to select every path in categoryResults, which is a different
            // set: inside one album, or in the day-paged photo timeline, "select
            // all" silently reached files the user could not see.
            val visiblePaths = if (photoMode) vm.photoFiles.map { it.path }
            else files.map { it.path }
            CategorySelectionBar(vm, visiblePaths, Modifier.fillMaxWidth())
        }
    }

    if (vm.categoryDeleteConfirm && vm.categorySelected.isNotEmpty()) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { vm.categoryDeleteConfirm = false },
            title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = { Text(stringResource(R.string.delete_confirm_message, vm.categorySelected.size)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.categoryDeleteConfirm = false
                    vm.deleteSelectedCategory()
                }) {
                    Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.categoryDeleteConfirm = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

/** One row of the format list: KOTLIN · 12 files · 3.4 MB, or EPUB · 12 books. */
@Composable
private fun FormatRow(
    info: MainViewModel.CategoryFormatInfo,
    isCode: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (isCode) Icons.Outlined.Code else Icons.Outlined.MenuBook, null,
                modifier = Modifier.size(24.dp),
                tint = if (isCode) Color(0xFF00897B) else MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                // Code formats read better as language names (KOTLIN → Kotlin,
                // KT → Kotlin); ebooks stay uppercase (EPUB / PDF).
                CodeLang.displayName(info.ext),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(
                    if (isCode) R.string.code_format_files else R.string.ebook_format_files,
                    info.count,
                ) + " · " + Formats.size(info.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Icon(
            Icons.Outlined.KeyboardArrowRight, null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Folder row in the media-category drill-down (images/audio/video). *  Shown as a folder icon + the folder's own name (like local folders),
 *  with the file count, total size and full path as the secondary line. */
@Composable
private fun CategoryFolderRow(path: String, count: Int, size: Long, onClick: () -> Unit) {
    val name = File(path).name.ifEmpty { path }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Outlined.Folder, null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.folder_file_count, count) +
                    " · " + Formats.size(size) + " · " + path,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.Outlined.KeyboardArrowRight, null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Thumbnail with manual async decode (produceState + plain Image, no
 *  subcomposition). AsyncImage keeps an internal subcomposition whose painter
 *  update can race with LazyColumn/LazyVerticalGrid item disposal when the
 *  whole list is replaced at once, corrupting the composition stack
 *  (Composer.exitGroup / Stack.pop crash). This helper is immune to that race.
 *  Falls back to an image icon when the file cannot be decoded. */
@Composable
private fun CategoryThumb(path: String?, modifier: Modifier) {
    if (path == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Icon(
                Icons.Outlined.Image, null,
                modifier = Modifier.size(28.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(initialValue = null, path) {
        value = runCatching {
            val drawable = context.imageLoader.execute(
                ImageRequest.Builder(context)
                    .data(File(path))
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
            modifier = modifier,
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            Icon(
                Icons.Outlined.Image, null,
                modifier = Modifier.size(28.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Album card in the Image category: cover thumbnail + folder name + count. */
@Composable
private fun CategoryAlbumCard(
    vm: MainViewModel,
    info: MainViewModel.CategoryFolderInfo,
    cover: String?,
    onClick: () -> Unit,
) {
    val name = File(info.path).name.ifEmpty { info.path }
    Column(
        Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(paneCard())
            .clickable(onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .background(paneCard())
                .clip(RoundedCornerShape(16.dp)),
        ) {
            if (cover != null) {
                CategoryThumb(cover, Modifier.fillMaxSize())
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Outlined.Image, null,
                        modifier = Modifier.size(40.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Text(
            name,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp),
        )
        Text(
            stringResource(R.string.folder_file_count, info.count),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 10.dp),
        )
    }
}

/** Thumbnail cell inside an image album (grid). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CategoryImageCell(
    vm: MainViewModel,
    item: FileItem,
    checked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(paneCard())
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .then(
                if (checked) Modifier.border(
                    3.dp,
                    MaterialTheme.colorScheme.primary,
                    RoundedCornerShape(10.dp),
                )
                else Modifier
            ),
    ) {
        if (item.isDir) {
            // Sub-folder inside an album folder: show a folder placeholder
            // instead of trying to decode a directory as an image.
            Box(
                Modifier
                    .fillMaxSize()
                    .background(paneCard()),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Folder,
                    null,
                    modifier = Modifier.size(42.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            // Fit (not Crop) so the whole picture is visible, never cut off;
            // the box background fills any letterbox area.
            CategoryThumb(item.path, Modifier.fillMaxSize())
        }
        if (checked) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                contentAlignment = Alignment.TopEnd,
            ) {
                Icon(
                    Icons.Outlined.CheckCircle, null,
                    modifier = Modifier
                        .padding(6.dp)
                        .size(22.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Box(Modifier.align(Alignment.TopEnd)) {
            CategoryItemMenu(vm, item)
        }
    }
}

/** Per-row "..." menu matching the local file menu (no cross-pane actions). */
@Composable
private fun CategoryItemMenu(vm: MainViewModel, item: FileItem) {
    val context = LocalContext.current
    // Same as the file row: read through the VM so a toggle re-renders it.
    val isFav = item.path in vm.favorites
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(36.dp)) {
            Icon(
                Icons.Outlined.MoreVert,
                contentDescription = stringResource(R.string.action_menu),
                modifier = Modifier.size(20.dp),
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
                onClick = { vm.setClipboardFromItem(vm.activePane, item, false); open = false },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_cut)) },
                onClick = { vm.setClipboardFromItem(vm.activePane, item, true); open = false },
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
            DropdownMenuItem(
                text = { Text(stringResource(if (isFav) R.string.action_remove_favorite else R.string.action_add_favorite)) },
                onClick = { vm.toggleFavorite(item.path); open = false },
            )
            // Same editor entry as the file page — and, like there, no separate
            // 预览 item: the row tap opens the file, the editor's toolbar flips
            // to the rendered view.
            if (item.type == FileType.TEXT || item.type == FileType.CODE) {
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

/** Bottom action bar shown while category items are selected. */
@Composable
private fun CategorySelectionBar(
    vm: MainViewModel,
    visiblePaths: List<String>,
    modifier: Modifier = Modifier,
) {
    var more by remember { mutableStateOf(false) }
    // 局域网发送 result: only a finished transfer releases the selection.
    val sendLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) vm.finishBatchAction()
    }
    // Shared container, same as the files/network/search bars. This one used to
    // have no "N selected" header at all, so it sat ~20 dp higher than the
    // others; the label colour was a different palette entry too.
    SelectionBarSurface(count = vm.categorySelected.size, modifier = modifier) {
        SelectionBarRow {
            val tint = MaterialTheme.colorScheme.primary
            SelectionAction(
                Icons.Outlined.SelectAll, R.string.action_select_all, tint,
                modifier = Modifier.weight(1f),
            ) { vm.selectAllCategory(visiblePaths) }
            SelectionAction(
                Icons.Outlined.ContentCopy, R.string.action_copy, tint,
                modifier = Modifier.weight(1f),
            ) { vm.setCategoryClipboard(false) }
            SelectionAction(
                Icons.Outlined.ContentCut, R.string.action_cut, tint,
                modifier = Modifier.weight(1f),
            ) { vm.setCategoryClipboard(true) }
            SelectionAction(
                Icons.Outlined.Delete, R.string.btn_delete, tint,
                modifier = Modifier.weight(1f),
            ) { vm.askCategoryDelete() }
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
                            vm.selectInverseCategory(visiblePaths)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_clear_selection)) },
                        onClick = {
                            more = false
                            vm.clearCategorySelection()
                        },
                    )
                    // Same entries as the files tab minus the two pane-bound
                    // ones (this list has no pane) and minus 压缩 — the archive
                    // would land in the file pane's folder, not next to the
                    // source, and these rows come from anywhere on the device.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_share)) },
                        onClick = {
                            more = false
                            vm.selectShare(vm.categorySelected.toList())
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (vm.allFavorite(vm.categorySelected)) R.string.action_remove_favorite
                                    else R.string.action_add_favorite
                                )
                            )
                        },
                        onClick = {
                            more = false
                            vm.selectFavorite(vm.categorySelected.toList())
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_localsend_send)) },
                        onClick = {
                            more = false
                            vm.localSendIntent(vm.categorySelected)?.let { sendLauncher.launch(it) }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CategoryRow(
    item: FileItem,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    menu: @Composable () -> Unit,
    folderCount: Int = 0,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .background(
                if (selected) paneSelection()
                else Color.Transparent
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(paneCard()),
            contentAlignment = Alignment.Center,
        ) {
            if (item.type == FileType.IMAGE && !item.isDir && File(item.path).exists()) {
                // Decode a small thumbnail instead of the full image: the
                // category list can hold 600 images, and full-size decoding
                // of all of them stalls first paint and scroll.
                CategoryThumb(item.path, Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
            } else {
                Icon(
                    iconForCategory(item),
                    null,
                    modifier = Modifier.size(26.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            // Subtitle: folders show "N files · total size" (real capacity,
            // not 0B); files show "FORMAT · size" (e.g. "JPG · 2.3 MB").
            Text(
                when {
                    item.isDir -> stringResource(
                        R.string.category_folder_summary,
                        folderCount,
                        Formats.size(item.size),
                    )
                    else -> {
                        val fmt = item.ext.uppercase().ifEmpty { stringResource(item.typeLabelRes) }
                        "$fmt · ${Formats.size(item.size)}"
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Icon(
                Icons.Outlined.CheckCircle,
                null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(4.dp))
        }
        menu()
    }
    HorizontalDivider(
        Modifier.padding(start = 12.dp),
        color = paneHairline(),
    )
}

private fun iconForCategory(item: FileItem) = when {
    item.isDir -> Icons.Outlined.Folder
    else -> Icons.Outlined.InsertDriveFile
}

/** Clickable breadcrumb of the current category-folder path. Tapping any
 *  ancestor jumps straight back to it; the root ("/") returns to the
 *  category folder list. */
@Composable
private fun CategoryBreadcrumb(
    path: String,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val parts = path.split('/').filter { it.isNotEmpty() }
    val crumbs = remember(path) {
        val list = ArrayList<Pair<String, String>>()
        if (path.startsWith("/")) list.add("/" to "/")
        var acc = ""
        parts.forEach { p ->
            acc += "/$p"
            list.add(p to acc)
        }
        list
    }
    LazyRow(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(crumbs) { i, (label, p) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onOpen(p) }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            ) {
                if (i > 0) {
                    Icon(
                        Icons.Outlined.ChevronRight,
                        null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    label,
                    maxLines = 1,
                    style = MaterialTheme.typography.bodyMedium,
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

/** Derived, memoised view of a category's folder drill-down. */
private data class CategoryPaneModel(
    val counts: Map<String, Int>,
    val files: List<FileItem>,
)

/**
 * "Photos | Albums | Cloud albums" segmented switch in the image category
 * header. The third segment exists only while cloud albums are enabled in the
 * category settings, so the header stays two-wide for people who never use a
 * share.
 */
@Composable
private fun ImageModeToggle(vm: MainViewModel) {
    val mode = vm.imageMode
    Surface(color = paneChip(), shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.padding(2.dp)) {
            ModeChip(
                label = stringResource(R.string.image_mode_photos),
                selected = mode == MainViewModel.ImageMode.PHOTOS,
            ) { vm.updateImageMode(MainViewModel.ImageMode.PHOTOS) }
            ModeChip(
                label = stringResource(R.string.image_mode_albums),
                selected = mode == MainViewModel.ImageMode.ALBUMS,
            ) { vm.updateImageMode(MainViewModel.ImageMode.ALBUMS) }
            if (vm.photoAlbumEnabled) {
                ModeChip(
                    label = stringResource(R.string.image_mode_cloud),
                    selected = mode == MainViewModel.ImageMode.CLOUD,
                ) { vm.updateImageMode(MainViewModel.ImageMode.CLOUD) }
            }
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
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            color = if (selected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Flat photo timeline: every image of the category in one grid, split by the
 * calendar day it was last modified. Day headers span the full row width; the
 * photos themselves reuse the album cell so selection and the row menu behave
 * exactly like in album mode.
 */
@Composable
private fun PhotoDateGrid(vm: MainViewModel, modifier: Modifier = Modifier) {
    val groups = vm.photoGroups
    val photos = vm.photoFiles
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = modifier,
        contentPadding = PaddingValues(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        groups.forEach { group ->
            item(key = "day-${group.dayStart}", span = { GridItemSpan(maxLineSpan) }) {
                PhotoDateHeader(group.dayStart, group.files.size)
            }
            items(count = group.files.size, key = { i -> group.files[i].path }) { i ->
                val item = group.files[i]
                val checked = item.path in vm.categorySelected
                CategoryImageCell(
                    vm = vm,
                    item = item,
                    checked = checked,
                    onClick = {
                        if (vm.categorySelected.isNotEmpty()) vm.toggleCategorySelect(item.path)
                        else vm.openImage(item, photos)
                    },
                    onLongClick = { vm.toggleCategorySelect(item.path) },
                )
            }
        }
        // Paging footer: composing it means the user reached the end of the
        // loaded days, so pull in the next batch (whole days, see
        // MainViewModel.loadMorePhotos). Days are never split across pages,
        // which is what keeps every "N 张" count exact.
        if (vm.photoHasMore || vm.photoLoadingMore) {
            item(key = "photo-more", span = { GridItemSpan(maxLineSpan) }) {
                LaunchedEffect(vm.photoItems.size, vm.photoHasMore) {
                    vm.loadMorePhotos()
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}

@Composable
private fun PhotoDateHeader(dayStart: Long, count: Int) {
    val now = remember { System.currentTimeMillis() }
    val dateText = remember(dayStart) {
        java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
            .format(java.util.Date(dayStart))
    }
    // Weekday for a concrete date ("2026年10月31日 · 周六"). "EEE" is localised
    // by the app language — LocaleManager calls Locale.setDefault, so this
    // yields 周六 / 週六 / Sat / Sa. / sam. / 土 without adding a string key per
    // language. Today and yesterday keep their plain label: the word already
    // says which day it is, and a second tag only crowds the header.
    val weekdayText = remember(dayStart) {
        java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault())
            .format(java.util.Date(dayStart))
    }
    val label = when (dayStart) {
        startOfLocalDay(now) -> stringResource(R.string.photos_today)
        startOfLocalDay(now - 86_400_000L) -> stringResource(R.string.photos_yesterday)
        else -> "$dateText · $weekdayText"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, top = 12.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.photos_day_count, count),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun startOfLocalDay(ms: Long): Long {
    val cal = java.util.Calendar.getInstance()
    cal.timeInMillis = ms
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}
