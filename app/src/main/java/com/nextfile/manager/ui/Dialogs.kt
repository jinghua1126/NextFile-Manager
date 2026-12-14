package com.nextfile.manager.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.nextfile.manager.R
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileUtils
import com.nextfile.manager.util.Formats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Renders whichever dialog the ViewModel has requested. */
@Composable
fun DialogsHost(vm: MainViewModel) {
    vm.newFolderKey?.let { NewFolderDialog(vm, it) }
    vm.renameTarget?.let { RenameDialog(vm, it) }
    if (vm.deleteOpen) DeleteConfirmDialog(vm)
    vm.deleteAsk?.let { DeleteAskDialog(vm, it) }
    vm.transferConflict?.let { TransferConflictDialog(vm, it) }
    vm.propertiesTarget?.let { PropertiesDialog(vm, it) }
    vm.transfer?.let { TransferDialog(vm, it) }
    vm.compressRequest?.let { CompressConfirmDialog(vm, it) }
    if (vm.compressing) CompressProgressDialog(vm)
    vm.netDownloadAsk?.let { NetDownloadDialog(vm, it) }
    if (vm.netDeleteAsk.isNotEmpty()) NetDeleteDialog(vm, vm.netDeleteAsk)
    vm.netRenameTarget?.let { NetRenameDialog(vm, it) }
    if (vm.openWithOpen) OpenWithDialog(vm)
}

/** Asks whether to download a tapped remote file (confirm or cancel). */
@Composable
private fun NetDownloadDialog(vm: MainViewModel, entry: com.nextfile.manager.net.NetEntry) {
    AlertDialog(
        onDismissRequest = { vm.cancelNetDownload() },
        title = { Text(stringResource(R.string.net_download_ask_title)) },
        text = { Text(stringResource(R.string.net_download_ask_message, entry.name, Formats.size(entry.size))) },
        confirmButton = {
            TextButton(onClick = { vm.confirmNetDownload() }) {
                Text(stringResource(R.string.net_download))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelNetDownload() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

/** Asks whether to delete selected remote items. */
@Composable
private fun NetDeleteDialog(vm: MainViewModel, paths: List<String>) {
    AlertDialog(
        onDismissRequest = { vm.cancelNetDelete() },
        title = { Text(stringResource(R.string.net_delete_files_title)) },
        text = { Text(stringResource(R.string.net_delete_files_message, paths.size)) },
        confirmButton = {
            TextButton(onClick = { vm.confirmNetDelete() }) {
                Text(
                    stringResource(R.string.btn_delete),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelNetDelete() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

/** Renames a remote file or folder. */
@Composable
private fun NetRenameDialog(vm: MainViewModel, entry: com.nextfile.manager.net.NetEntry) {
    var name by remember(entry.path) { mutableStateOf(entry.name) }
    AlertDialog(
        onDismissRequest = { vm.cancelNetRename() },
        title = { Text(stringResource(R.string.net_rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text(stringResource(R.string.rename_hint)) },
            )
        },
        confirmButton = {
            TextButton(onClick = { vm.confirmNetRename(name) }) {
                Text(stringResource(R.string.btn_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelNetRename() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

/** Asks whether deleted items go to the recycle bin or are deleted permanently. */
@Composable
private fun DeleteAskDialog(vm: MainViewModel, ask: MainViewModel.DeleteAsk) {
    AlertDialog(
        onDismissRequest = { vm.dismissDeleteAsk() },
        title = { Text(stringResource(R.string.recycle_ask_title)) },
        text = { Text(stringResource(R.string.recycle_ask_message, ask.paths.size)) },
        confirmButton = {
            TextButton(onClick = { vm.permanentDelete(ask.paths, ask.key) }) {
                Text(
                    stringResource(R.string.delete_permanent),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.recycleDelete(ask.paths, ask.key) }) {
                Text(stringResource(R.string.recycle_move))
            }
        },
    )
}

/** Offers overwrite or skip when a transfer target name already exists. */
@Composable
private fun TransferConflictDialog(vm: MainViewModel, conflict: MainViewModel.TransferConflict) {
    AlertDialog(
        onDismissRequest = { vm.cancelTransferConflict() },
        title = { Text(stringResource(R.string.transfer_conflict_title)) },
        text = { Text(stringResource(R.string.transfer_conflict_message)) },
        confirmButton = {
            TextButton(onClick = { vm.proceedTransferOverwrite() }) {
                Text(stringResource(R.string.transfer_overwrite))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.cancelTransferConflict() }) {
                Text(stringResource(R.string.transfer_skip))
            }
        },
    )
}

@Composable
private fun NewFolderDialog(vm: MainViewModel, key: PaneKey) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { vm.newFolderKey = null },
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
                vm.createFolder(key, name)
                vm.newFolderKey = null
            }) { Text(stringResource(R.string.btn_create)) }
        },
        dismissButton = {
            TextButton(onClick = { vm.newFolderKey = null }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

@Composable
private fun RenameDialog(vm: MainViewModel, item: FileItem) {
    var name by remember(item.path) { mutableStateOf(item.name) }
    AlertDialog(
        onDismissRequest = { vm.renameTarget = null },
        title = { Text(stringResource(R.string.rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text(stringResource(R.string.rename_hint)) },
            )
        },
        confirmButton = {
            TextButton(onClick = {
                vm.rename(item, name)
                vm.renameTarget = null
            }) { Text(stringResource(R.string.btn_save)) }
        },
        dismissButton = {
            TextButton(onClick = { vm.renameTarget = null }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

@Composable
private fun DeleteConfirmDialog(vm: MainViewModel) {
    // An explicit target (the row menu of one file) wins over whatever happens
    // to be selected in the active pane — the favorites and search pages have
    // no selection of their own, so the pane's leftover selection used to be
    // what got deleted instead of the row that was tapped.
    val paths = vm.deleteTarget?.let { listOf(it.path) }
        ?: vm.selectedPaths()
    if (paths.isEmpty()) return
    val recycleOn = com.nextfile.manager.util.RecycleBin.enabled(vm.getApplication())
    AlertDialog(
        onDismissRequest = { vm.deleteOpen = false },
        title = { Text(stringResource(R.string.delete_confirm_title)) },
        text = { Text(stringResource(R.string.delete_confirm_message, paths.size)) },
        confirmButton = {
            TextButton(onClick = {
                vm.deleteOpen = false
                vm.permanentDelete(paths, vm.activePane)
            }) {
                Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            if (recycleOn) {
                TextButton(onClick = {
                    vm.deleteOpen = false
                    vm.recycleDelete(paths, vm.activePane)
                }) {
                    Text(stringResource(R.string.recycle_move))
                }
            } else {
                TextButton(onClick = { vm.deleteOpen = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            }
        },
    )
}

@Composable
private fun PropertiesDialog(vm: MainViewModel, item: FileItem) {
    val context = LocalContext.current
    val count by produceState<Long?>(null, item.path) {
        value = withContext(Dispatchers.IO) {
            if (item.isDir) FileUtils.countFiles(File(item.path)) else null
        }
    }
    AlertDialog(
        onDismissRequest = { vm.propertiesTarget = null },
        title = { Text(stringResource(R.string.properties_title)) },
        text = {
            Column {
                PropRow(stringResource(R.string.prop_name), item.name)
                PropRow(stringResource(R.string.prop_path), item.path)
                if (!item.isDir) {
                    PropRow(stringResource(R.string.prop_size), Formats.size(item.size))
                }
                PropRow(stringResource(R.string.prop_type), context.getString(item.typeLabelRes))
                PropRow(stringResource(R.string.prop_date), Formats.date(item.lastModified))
                if (item.isDir) {
                    PropRow(
                        stringResource(R.string.prop_count),
                        count?.let { context.getString(R.string.prop_items, it) }
                            ?: context.getString(R.string.prop_calculating),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.propertiesTarget = null }) {
                Text(stringResource(R.string.btn_ok))
            }
        },
    )
}

@Composable
private fun PropRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            label,
            modifier = Modifier.width(76.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun TransferDialog(vm: MainViewModel, state: TransferState) {
    val total = state.total.coerceAtLeast(0)
    val pct = if (total > 0) {
        (state.done.toFloat() / total.toFloat() * 100).toInt().coerceIn(0, 100)
    } else {
        0
    }
    AlertDialog(
        onDismissRequest = { },
        title = { Text(state.title) },
        text = {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Big percentage number
                Text(
                    "$pct%",
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
                // File being copied / moved
                Text(
                    state.current.ifEmpty { " " },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(10.dp))
                // Dynamic progress bar driven by the percentage
                LinearProgressIndicator(
                    progress = { pct / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (total > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${com.nextfile.manager.util.Formats.size(state.done)} / " +
                            com.nextfile.manager.util.Formats.size(total),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.cancelTransfer() }) {
                Text(stringResource(R.string.transfer_cancel))
            }
        },
    )
}

@Composable
private fun CompressConfirmDialog(vm: MainViewModel, req: MainViewModel.CompressRequest) {
    AlertDialog(
        onDismissRequest = { vm.dismissCompressRequest() },
        title = { Text(req.title) },
        text = {
            Column {
                Text(
                    stringResource(R.string.compress_to) + "\n" + req.targetZip.absolutePath,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (req.exists) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.compress_exists),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.confirmCompress() }) {
                Text(stringResource(R.string.action_compress))
            }
        },
        dismissButton = {
            TextButton(onClick = { vm.dismissCompressRequest() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

@Composable
private fun CompressProgressDialog(vm: MainViewModel) {
    val total = vm.compressTotal.coerceAtLeast(0)
    val pct = vm.compressPct.coerceIn(0, 100)
    AlertDialog(
        onDismissRequest = { },
        title = { Text(stringResource(R.string.action_compress)) },
        text = {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "$pct%",
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    vm.compressCurrent.ifEmpty { " " },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { pct / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (total > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${Formats.size(vm.compressDone)} / ${Formats.size(total)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.cancelCompress() }) {
                Text(stringResource(R.string.transfer_cancel))
            }
        },
    )
}

/**
 * Self-drawn "Open as" chooser. Uses a LazyColumn instead of the system
 * chooser so scrolling a long app list never clips/hides app icons.
 */
@Composable
private fun OpenWithDialog(vm: MainViewModel) {
    val apps = vm.openWithApps
    AlertDialog(
        onDismissRequest = { vm.dismissOpenWith() },
        title = { Text(stringResource(R.string.action_open_with)) },
        text = {
            if (apps.isEmpty()) {
                Text(
                    stringResource(R.string.msg_no_app),
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                ) {
                items(apps, key = { it.packageName + "/" + it.activityName }) { app ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { vm.openWithLaunch(app) }
                            .padding(vertical = 10.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val bmp = app.icon?.toBitmap(128, 128)?.asImageBitmap()
                        if (bmp != null) {
                            androidx.compose.material3.Icon(
                                bitmap = bmp,
                                contentDescription = null,
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(6.dp)),
                                tint = Color.Unspecified,
                            )
                        } else {
                            androidx.compose.material3.Icon(
                                Icons.Outlined.Apps, null,
                                modifier = Modifier.size(28.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            app.label,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.dismissOpenWith() }) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}
