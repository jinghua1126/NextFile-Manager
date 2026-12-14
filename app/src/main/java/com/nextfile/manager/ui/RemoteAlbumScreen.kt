package com.nextfile.manager.ui

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.request.ImageRequest
import com.nextfile.manager.R
import com.nextfile.manager.net.NetEntry
import com.nextfile.manager.net.NetFavorite
import com.nextfile.manager.net.NetImageLoader
import com.nextfile.manager.net.NetStream
import kotlinx.coroutines.delay

/**
 * The cloud albums pane of the Image category (one of the three header modes:
 * photos / albums / cloud albums).
 *
 * It replaces what used to be two separate pages with a back arrow. A folder
 * on a share is still *not* a folder on this device — it never mixes into the
 * local album grid — but it is now a peer of "photos" and "albums" in the same
 * switch, so the app has one place for pictures and no navigation stack
 * between local and remote ones.
 *
 * Folders inside an album are walked with a breadcrumb, exactly like the local
 * folder views: every level is one tap away, and going back to the album list
 * is the leftmost crumb rather than an arrow.
 */
@Composable
fun CloudAlbumPane(
    vm: MainViewModel,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val album = vm.photoAlbumOpen
    if (album == null) CloudAlbumList(vm, onOpenSettings, modifier)
    else CloudAlbumContent(vm, album, modifier)
}

/** Album grid: one cover card per configured album, albums mode by default. */
@Composable
private fun CloudAlbumList(
    vm: MainViewModel,
    onOpenSettings: () -> Unit,
    modifier: Modifier,
) {
    // Covers are resolved in the background, three albums at a time; a cover
    // that is already cached costs nothing. Missing ones are retried when the
    // album list changes (a freshly added album has no cover yet).
    LaunchedEffect(vm.photoAlbums) { vm.loadPhotoAlbumCovers() }
    if (!vm.photoAlbumEnabled) {
        // The mode chip is hidden while the switch is off, so this is only
        // reachable in the frame where it is being turned off.
        Column(
            modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                stringResource(R.string.photo_albums_off_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.photo_settings_title))
            }
        }
        return
    }
    if (vm.photoAlbums.isEmpty()) {
        Column(
            modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                stringResource(R.string.photo_album_none),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.photo_album_add))
            }
        }
        return
    }

    // One proxy URL per cover, held for as long as the grid is on screen.
    // Keyed by *which* file is the cover rather than by the map instance, so
    // covers arriving one by one do not re-mint every token already in use.
    val covers = vm.photoAlbumCovers
    val coverSignature = remember(vm.photoAlbums, covers) {
        vm.photoAlbums.joinToString("\u0001") { a -> a.key + "=" + (covers[a.key]?.path ?: "") }
    }
    val coverUrls = remember(coverSignature) {
        val out = HashMap<String, String>(covers.size)
        for (album in vm.photoAlbums) {
            val entry = covers[album.key] ?: continue
            out[album.key] = NetStream.playUrl(album.share, entry.path, entry.mime, entry.size)
        }
        out
    }
    DisposableEffect(coverUrls) {
        onDispose { coverUrls.values.forEach { NetStream.releasePlayUrl(it) } }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(vm.photoAlbums, key = { it.key }) { album ->
            val entry = covers[album.key]
            CloudAlbumCard(
                album = album,
                coverUrl = coverUrls[album.key],
                coverKey = entry?.let { RemoteAlbumThumbs.cacheKey(album, it) },
                imageCount = vm.photoAlbumCounts[album.key] ?: 0,
                onClick = { vm.openPhotoAlbum(album) },
            )
        }
    }
}

/**
 * Album card: cover thumbnail when the folder holds an image, folder icon when
 * it does not (an album of year/month folders has no image of its own).
 * The second line follows the local album card — a file count — instead of the
 * `host/path` it used to print, which said nothing about what is inside.
 */
@Composable
private fun CloudAlbumCard(
    album: NetFavorite,
    coverUrl: String?,
    coverKey: String?,
    imageCount: Int,
    onClick: () -> Unit,
) {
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
            contentAlignment = Alignment.Center,
        ) {
            if (coverUrl != null && coverKey != null) {
                RemoteThumb(
                    url = coverUrl,
                    cacheKey = coverKey,
                    onClick = null,
                    corner = 16.dp,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    Icons.Outlined.Folder, null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            album.name.ifEmpty { album.share.path },
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp),
        )
        Text(
            if (imageCount > 0) {
                stringResource(R.string.folder_file_count, imageCount)
            } else {
                album.share.host + album.share.path
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 10.dp),
        )
    }
}

/** Inside an album: breadcrumb + thumbnail grid (folders first). */
@Composable
private fun CloudAlbumContent(vm: MainViewModel, album: NetFavorite, modifier: Modifier) {
    // One proxy URL per image, reused across recompositions. A new token per
    // frame would register a new stream job on every scroll. Keyed by the file
    // paths rather than by the list instance, so a background refresh that
    // replaces the list does not re-mint tokens for unchanged files (the ones
    // already in flight would then be released mid-request).
    val paths = remember(vm.photoAlbumEntries) {
        vm.photoAlbumEntries.joinToString("\u0000") { it.path }
    }
    val minted = remember(album.key, paths) { mutableSetOf<String>() }
    val urls = remember(album.key, paths) {
        vm.photoAlbumEntries.associate { e ->
            val u = NetStream.playUrl(album.share, e.path, e.mime, e.size)
            minted.add(u)
            e.path to u
        }
    }
    // Tokens are only needed while these files are on screen; walking into a
    // sub-folder disposes the previous batch, and leaving the album disposes
    // the last one, so a browse does not park hundreds of stream jobs.
    DisposableEffect(album.key, paths) {
        onDispose { minted.forEach { NetStream.releasePlayUrl(it) } }
    }

    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CloudBreadcrumb(
                crumbs = vm.photoAlbumCrumbs,
                onOpen = { vm.photoAlbumGoTo(it) },
                modifier = Modifier.weight(1f),
            )
            if (vm.photoAlbumRefreshing) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                IconButton(onClick = { vm.retryPhotoAlbum() }) {
                    Icon(
                        Icons.Outlined.Refresh,
                        contentDescription = stringResource(R.string.photo_album_retry),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        // Cached list on screen but the refresh failed: say so, without hiding
        // the pictures that are still perfectly readable.
        if (vm.photoAlbumStaleError) {
            Text(
                stringResource(R.string.photo_album_stale),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
            )
        }

        when {
            vm.photoAlbumLoading -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(Modifier.size(28.dp))
            }

            vm.photoAlbumError -> Column(
                Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    stringResource(R.string.photo_album_error),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = { vm.retryPhotoAlbum() }) {
                    Text(stringResource(R.string.photo_album_retry))
                }
            }

            // A photo root usually holds year/month folders rather than loose
            // images; without folder tiles such an album looks empty.
            vm.photoAlbumEntries.isEmpty() && vm.photoAlbumDirs.isEmpty() -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.photo_album_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Same shape as a local album folder: sub-folders are ordinary
            // cells of the grid, so descending never looks like a page change.
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(vm.photoAlbumDirs, key = { "dir:" + it.path }) { dir ->
                    CloudDirTile(dir) { vm.openPhotoAlbumDir(dir) }
                }
                items(vm.photoAlbumEntries, key = { it.path }) { entry ->
                    RemoteThumb(
                        url = urls[entry.path].orEmpty(),
                        cacheKey = RemoteAlbumThumbs.cacheKey(album, entry),
                        onClick = { vm.viewPhotoAlbumImage(entry) },
                        // Without this the cell has no height of its own: the
                        // grid lets children be as tall as their content, so a
                        // picture cell collapsed to the 22 dp placeholder icon
                        // and the album looked like a row of thin bars. Folder
                        // tiles already carried aspectRatio(1f).
                        modifier = Modifier.aspectRatio(1f),
                    )
                }
            }
        }
    }
}

/**
 * Folder cell inside an album — the same 1×1 slot a sub-folder takes in a
 * local album grid, so the two grids read identically.
 */
@Composable
private fun CloudDirTile(dir: NetEntry, onClick: () -> Unit) {
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(paneCard())
            .clickable(onClick = onClick),
    ) {
        Icon(
            Icons.Outlined.Folder, null,
            modifier = Modifier
                .align(Alignment.Center)
                .size(42.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            dir.name,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 6.dp, vertical = 4.dp),
        )
    }
}

/**
 * Trail of the folders walked into: cloud albums › album › year › month.
 * The last entry is the current folder; the first one leaves the album.
 */
@Composable
private fun CloudBreadcrumb(
    crumbs: List<Pair<String, String>>,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (crumbs.isEmpty()) return
    val listState = rememberLazyListState()
    // A deep trail has to show its tail, not its head: the folder you are in
    // is the one you need to recognise.
    LaunchedEffect(crumbs.size) {
        if (crumbs.size > 1) listState.scrollToItem(crumbs.lastIndex)
    }
    val rootLabel = stringResource(R.string.photo_settings_albums)
    LazyRow(modifier, state = listState, verticalAlignment = Alignment.CenterVertically) {
        itemsIndexed(crumbs) { i, crumb ->
            val label = if (i == 0) rootLabel else crumb.first
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onOpen(crumb.second) }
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

/** What one thumbnail cell is showing right now. */
private sealed interface ThumbState {
    /** Request in flight: a plain surface, not an error icon. */
    data object Loading : ThumbState
    data class Ready(val bitmap: ImageBitmap) : ThumbState
    data object Failed : ThumbState
}

/**
 * Thumbnail cell with manual async decode (no subcomposition; see
 * CategoryThumb). [onClick] null keeps the cell inert — the album cover card
 * handles its own tap. [corner] matches the container it sits in, so a cover
 * fills its card corner to corner instead of showing a rounded gap.
 *
 * "Loading" and "failed" used to share one broken-image icon, which made a
 * slow NAS read look exactly like a share that refuses every request. They are
 * separate now, and a failed fetch retries once — the first connection of a
 * session is the one SMB/WebDAV most often drops.
 */
@Composable
private fun RemoteThumb(
    url: String,
    cacheKey: String,
    onClick: (() -> Unit)?,
    corner: Dp = 10.dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by produceState<ThumbState>(ThumbState.Loading, url, cacheKey) {
        if (url.isEmpty()) {
            value = ThumbState.Failed
            return@produceState
        }
        val loader = RemoteAlbumThumbs.loader(context)
        repeat(2) { attempt ->
            val bmp = runCatching {
                val drawable = loader.execute(
                    ImageRequest.Builder(context)
                        .data(url)
                        .size(256)
                        // Explicit keys: the URL changes on every visit (random
                        // play token), the file does not.
                        .memoryCacheKey(cacheKey)
                        .diskCacheKey(cacheKey)
                        // Hardware bitmaps cannot be drawn into every Compose
                        // layer this cell ends up in (grid inside a clipped Box).
                        .allowHardware(false)
                        .crossfade(false)
                        .build()
                ).drawable
                (drawable as? BitmapDrawable)?.bitmap?.asImageBitmap()
            }.getOrNull()
            if (bmp != null) {
                value = ThumbState.Ready(bmp)
                return@produceState
            }
            if (attempt == 0) delay(350)
        }
        android.util.Log.w("NextFileAlbum", "thumb failed: $cacheKey")
        value = ThumbState.Failed
    }

    val base = modifier
        .clip(RoundedCornerShape(corner))
        .background(paneCard())
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    Box(base, contentAlignment = Alignment.Center) {
        when (val s = state) {
            is ThumbState.Ready -> Image(
                bitmap = s.bitmap,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )

            ThumbState.Failed -> Icon(
                Icons.Outlined.BrokenImage, null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // A slow first read shows an empty surface: the picture appears in
            // place instead of flashing an error that then turns into an image.
            ThumbState.Loading -> Unit
        }
    }
}

/**
 * Thumbnail cache for cloud albums.
 *
 * A dedicated [ImageLoader] with its own disk cache, because Coil's default
 * one is sized from a percentage of free space and is shared with every local
 * thumbnail — network previews would be evicted by ordinary album browsing.
 */
internal object RemoteAlbumThumbs {

    /** The shared thumbnail loader (see [NetImageLoader] for the NO_PROXY
     *  reason and the disk budget). */
    fun loader(context: Context): ImageLoader = NetImageLoader.thumbnails(context)

    /**
     * Cache identity of one image: album + file, never the play URL (a fresh
     * random token is minted per visit, so a URL key never hits twice — the
     * same trap that made the "remembered" video parser useless).
     */
    fun cacheKey(album: NetFavorite, entry: NetEntry): String =
        "na|${album.key}|${entry.path}|${entry.size}|${entry.lastModified}"
}
