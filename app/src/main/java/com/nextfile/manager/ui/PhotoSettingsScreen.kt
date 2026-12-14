package com.nextfile.manager.ui

import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.net.AlbumIdentity
import com.nextfile.manager.net.NetFavorite
import com.nextfile.manager.net.ShareType

/**
 * Settings for the Image category (tab 11), opened from the gear icon in the
 * Image category header.
 *
 * Three independent things live here, and they are kept visually separate
 * because they do very different amounts of damage:
 *
 *  * **hidden folders** only affect this category — filtering, undoable at once;
 *  * **excluded folders** leave the file index entirely, so their files vanish
 *    from search and from every category. Rows are deleted when the folder is
 *    excluded, which is why getting one back needs a rescan;
 *  * **network albums** are just shortcuts to folders on a share, shown as
 *    album cards.
 */
@Composable
fun PhotoSettingsScreen(vm: MainViewModel) {
    val startDir = remember {
        Environment.getExternalStorageDirectory()?.absolutePath ?: "/"
    }
    var pickFor by remember { mutableStateOf(0) } // 0 none, 1 hidden, 2 excluded
    var excludeTarget by remember { mutableStateOf<String?>(null) }
    var addAlbumOpen by remember { mutableStateOf(false) }
    var editAlbum by remember { mutableStateOf<NetFavorite?>(null) }
    var deleteAlbum by remember { mutableStateOf<NetFavorite?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        // ---- Hidden folders ----
        PhotoSectionTitle(stringResource(R.string.photo_hidden_title))
        PhotoHint(stringResource(R.string.photo_hidden_desc))
        if (vm.photoHiddenDirs.isEmpty()) {
            PhotoHint(stringResource(R.string.photo_dir_none))
        } else {
            vm.photoHiddenDirs.forEach { path ->
                PhotoDirRow(path, onRemove = { vm.removePhotoHiddenDir(path) })
            }
        }
        PhotoAddRow(stringResource(R.string.photo_dir_add)) { pickFor = 1 }

        HorizontalDivider(Modifier.padding(top = 8.dp), color = paneHairline())

        // ---- Excluded folders ----
        PhotoSectionTitle(stringResource(R.string.photo_excluded_title))
        PhotoHint(stringResource(R.string.photo_excluded_desc), error = true)
        if (vm.photoExcludedDirs.isEmpty()) {
            PhotoHint(stringResource(R.string.photo_dir_none))
        } else {
            vm.photoExcludedDirs.forEach { path ->
                PhotoDirRow(path, onRemove = { vm.removePhotoExcludedDir(path) })
            }
        }
        PhotoAddRow(stringResource(R.string.photo_dir_add)) { pickFor = 2 }
        // Rows were deleted with the exclusion, so a rescan is the only way
        // back for a folder the user un-excluded.
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Start,
        ) {
            TextButton(
                onClick = { vm.rebuildFileIndex() },
                enabled = !vm.indexRebuilding,
            ) {
                Text(stringResource(R.string.photo_rescan))
            }
        }
        PhotoHint(
            if (vm.indexRebuilding) stringResource(R.string.photo_rescan_running)
            else stringResource(R.string.photo_rescan_desc)
        )

        HorizontalDivider(Modifier.padding(top = 8.dp), color = paneHairline())

        // ---- Network albums ----
        PhotoSectionTitle(stringResource(R.string.photo_settings_albums))
        if (!vm.photoAlbumEnabled) {
            PhotoHint(stringResource(R.string.photo_albums_off_hint))
        } else {
            PhotoHint(stringResource(R.string.photo_albums_desc))
            if (vm.photoAlbums.isEmpty()) {
                PhotoHint(stringResource(R.string.photo_album_none))
            } else {
                vm.photoAlbums.forEach { album ->
                    PhotoAlbumRow(
                        album = album,
                        onEdit = { editAlbum = album },
                        onTest = {
                            // Same call the album page makes: list the album's
                            // own folder. Passing the folder through "path"
                            // again would double the base on WebDAV/FTP
                            // (/dav -> /dav/dav, HTTP 404).
                            vm.testNetShare(album.share)
                        },
                        onRemove = { deleteAlbum = album },
                    )
                }
            }
            PhotoAddRow(stringResource(R.string.photo_album_add)) { addAlbumOpen = true }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (pickFor != 0) {
        DirPickerDialog(
            startDir = startDir,
            onDismiss = { pickFor = 0 },
            onPick = { path ->
                val forHidden = pickFor == 1
                pickFor = 0
                if (forHidden) vm.addPhotoHiddenDir(path) else excludeTarget = path
            },
        )
    }

    // Excluding changes what search can answer, so it asks first.
    excludeTarget?.let { path ->
        AlertDialog(
            onDismissRequest = { excludeTarget = null },
            title = { Text(stringResource(R.string.photo_excluded_confirm)) },
            text = {
                Column {
                    Text(path, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.photo_excluded_confirm_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val p = path
                    excludeTarget = null
                    vm.addPhotoExcludedDir(p)
                }) {
                    Text(
                        stringResource(R.string.photo_dir_remove_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { excludeTarget = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    if (addAlbumOpen) {
        ShareEditDialog(
            initial = null,
            onDismiss = { addAlbumOpen = false },
            onSave = { share ->
                addAlbumOpen = false
                vm.addPhotoAlbum(share, share.name)
            },
            titleAdd = R.string.photo_album_add,
            titleEdit = R.string.photo_album_add,
        )
    }

    editAlbum?.let { album ->
        // The form edits the connection *and* the folder: "path" is everything
        // from the host root down (e.g. "dav/2026"), which the clients fold
        // into their own base. remotePath therefore stays at browseRoot().
        ShareEditDialog(
            initial = album.share,
            onDismiss = { editAlbum = null },
            onSave = { share ->
                editAlbum = null
                vm.updatePhotoAlbum(
                    album,
                    NetFavorite(
                        share = share.copy(id = AlbumIdentity.of(share)),
                        remotePath = share.browseRoot(),
                        name = share.name,
                        isDir = true,
                    ),
                )
            },
            titleAdd = R.string.photo_album_edit,
            titleEdit = R.string.photo_album_edit,
        )
    }

    deleteAlbum?.let { album ->
        AlertDialog(
            onDismissRequest = { deleteAlbum = null },
            title = { Text(stringResource(R.string.photo_album_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.photo_album_delete_message,
                        album.name.ifEmpty { album.share.path },
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteAlbum = null
                    vm.removePhotoAlbum(album)
                }) {
                    Text(
                        stringResource(R.string.btn_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteAlbum = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun PhotoAlbumRow(
    album: NetFavorite,
    onEdit: () -> Unit,
    onTest: () -> Unit,
    onRemove: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            albumIcon(album.share.type), null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.size(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                album.name.ifEmpty { album.share.path },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                // The folder lives in share.path (folded into the request base
                // by WebDAV/FTP), so this is the address the user configured.
                album.share.host + album.share.path,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // Same three actions as a network share (edit / test / delete); a
        // network album is a share plus a folder, so it needs nothing else.
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(
                    Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.action_menu),
                    modifier = Modifier.size(18.dp),
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.net_edit)) },
                    leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                    onClick = { menuOpen = false; onEdit() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.net_test)) },
                    leadingIcon = { Icon(Icons.Outlined.NetworkCheck, null) },
                    onClick = { menuOpen = false; onTest() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.net_delete)) },
                    leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                    onClick = { menuOpen = false; onRemove() },
                )
            }
        }
    }
}

internal fun albumIcon(type: ShareType): ImageVector = when (type) {
    ShareType.SMB -> Icons.Outlined.Dns
    ShareType.WEBDAV -> Icons.Outlined.Cloud
    ShareType.FTP -> Icons.Outlined.Lan
}
