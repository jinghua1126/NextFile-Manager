package com.nextfile.manager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.RecycleBin

/**
 * Recycle bin tab: restore (one, several, or all) / permanently delete / empty.
 *
 * Restoring is the only action here that puts files back into folders the user
 * can see, so all three ways into it go through one confirmation: a single tap
 * on a row, a multi-selection and "restore all" all end at the same dialog.
 * Deleting keeps its own confirmations, unchanged.
 *
 * The title, the count and every header action live in the app bar (see
 * RecycleTopBar in NextFileAppRoot): this screen only draws the rows, so it no
 * longer repeats the title a second time underneath it.
 */
@Composable
fun RecycleBinScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { vm.loadRecycleBin() }

    Column(modifier.fillMaxSize()) {
        when {
            vm.recycleLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            vm.recycleItems.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.recycle_empty_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(vm.recycleItems, key = { it.path }) { item ->
                    RecycleRow(
                        item = item,
                        selectMode = vm.recycleSelectMode,
                        checked = item.name in vm.recycleSelected,
                        onToggle = { vm.toggleRecycleSelect(item.name) },
                        onRestore = { vm.askRestoreRecycle(listOf(item.name)) },
                        onPurge = { vm.recycleConfirmPurge = item.name },
                    )
                    HorizontalDivider(
                        Modifier.padding(start = 12.dp),
                        color = paneHairline(),
                    )
                }
            }
        }
    }

    // One dialog for every restore: the list of names is what the user
    // confirmed, so a batch and a single row need no separate wording.
    vm.recycleConfirmRestore?.let { names ->
        AlertDialog(
            onDismissRequest = { vm.recycleConfirmRestore = null },
            title = { Text(stringResource(R.string.recycle_restore)) },
            text = { Text(stringResource(R.string.recycle_restore_confirm, names.size)) },
            confirmButton = {
                TextButton(onClick = { vm.restoreRecycleAll(names) }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.recycleConfirmRestore = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    if (vm.recycleConfirmEmpty) {
        AlertDialog(
            onDismissRequest = { vm.recycleConfirmEmpty = false },
            title = { Text(stringResource(R.string.recycle_empty_title)) },
            text = { Text(stringResource(R.string.recycle_empty_confirm)) },
            confirmButton = {
                TextButton(onClick = { vm.emptyRecycle() }) {
                    Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.recycleConfirmEmpty = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    vm.recycleConfirmPurge?.let { name ->
        AlertDialog(
            onDismissRequest = { vm.recycleConfirmPurge = null },
            title = { Text(stringResource(R.string.recycle_purge_title)) },
            text = { Text(stringResource(R.string.recycle_purge_confirm, name)) },
            confirmButton = {
                TextButton(onClick = { vm.purgeRecycle(name) }) {
                    Text(stringResource(R.string.btn_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.recycleConfirmPurge = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun RecycleRow(
    item: RecycleBin.Item,
    selectMode: Boolean,
    checked: Boolean,
    onToggle: () -> Unit,
    onRestore: () -> Unit,
    onPurge: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (selectMode) Modifier.clickable(onClick = onToggle) else Modifier)
            .background(if (checked) paneSelection() else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectMode) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() })
            Spacer(Modifier.width(4.dp))
        }
        Icon(
            // A plain file glyph on the left, a delete glyph on the right: the
            // row used to show DeleteForever twice, so "what this is" and
            // "delete it for good" read as the same button.
            if (item.isDir) Icons.Outlined.Folder else Icons.Outlined.InsertDriveFile,
            null,
            modifier = Modifier.size(34.dp),
            tint = if (item.isDir) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                (item.origPath.ifEmpty { "/" }) + " · " + Formats.size(item.size),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The per-row actions would sit next to a checkbox and read as a
        // second way to "select" the row, so multi-select hides them: the
        // toolbar above is the only action surface in that mode.
        if (!selectMode) {
            IconButton(onClick = onPurge) {
                Icon(
                    Icons.Outlined.DeleteForever,
                    contentDescription = stringResource(R.string.btn_delete),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = onRestore) {
                // Arrow only: the material "Restore" glyph is a clock with an
                // arrow, which reads as "recent", not "put it back".
                Icon(
                    Icons.AutoMirrored.Outlined.Undo,
                    contentDescription = stringResource(R.string.recycle_restore),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
