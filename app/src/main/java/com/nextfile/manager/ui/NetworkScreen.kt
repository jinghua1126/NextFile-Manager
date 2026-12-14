package com.nextfile.manager.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.net.LanDevice
import com.nextfile.manager.net.NetShare
import com.nextfile.manager.net.ShareType
import com.nextfile.manager.util.Formats
import java.util.UUID

/** Network storage tab: configured servers + LAN discovery + add/edit server. */
@Composable
fun NetworkScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Column(modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = { vm.scanLan() },
                enabled = !vm.netScanning,
                modifier = Modifier.weight(1f),
            ) {
                if (vm.netScanning) {
                    CircularProgressIndicator(Modifier.size(18.dp))
                } else {
                    Icon(Icons.Outlined.Wifi, contentDescription = null)
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(
                        if (vm.netScanning) R.string.net_scanning else R.string.net_scan
                    )
                )
            }
            FilledTonalButton(onClick = { vm.netEditing = null; vm.netAddOpen = true }) {
                Icon(Icons.Outlined.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.net_add))
            }
        }

        LazyColumn(Modifier.weight(1f)) {
            if (vm.netScanning) {
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.net_scanning),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (vm.netDevices.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.net_devices)) }
                items(vm.netDevices, key = { it.host }) { device ->
                    LanDeviceRow(device, onAdd = {
                        vm.addDeviceAsShare(device, ShareType.SMB)
                    })
                }
            }

            item { SectionHeader(stringResource(R.string.net_shares)) }
            if (vm.netShares.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.net_no_shares),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                items(vm.netShares, key = { it.id }) { share ->
                    NetShareRow(
                        share = share,
                        onClick = { vm.openNetShare(share) },
                        onEdit = { vm.netEditing = share; vm.netAddOpen = true },
                        onDelete = { vm.netDeleteTarget = share },
                        onTest = { vm.testNetShare(share) },
                    )
                }
            }
        }
    }

    if (vm.netAddOpen) {
        NetShareDialog(vm)
    }
    vm.netDeleteTarget?.let { share ->
        AlertDialog(
            onDismissRequest = { vm.netDeleteTarget = null },
            title = { Text(stringResource(R.string.net_delete_confirm_title)) },
            text = { Text(stringResource(R.string.net_delete_confirm_message, share.name)) },
            confirmButton = {
                TextButton(onClick = { vm.removeNetShare(share.id) }) {
                    Text(
                        stringResource(R.string.btn_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.netDeleteTarget = null }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp),
    )
}

@Composable
private fun LanDeviceRow(device: LanDevice, onAdd: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onAdd)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.Dns,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(device.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            Row {
                device.services.forEach { (port, type) ->
                    Text(
                        typeLabel(type) + " :" + port,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(10.dp))
                }
            }
        }
        Text(
            stringResource(R.string.net_add_from_device),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    HorizontalDivider(Modifier.padding(start = 16.dp), color = paneHairline())
}

@Composable
private fun NetShareRow(
    share: NetShare,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            shareIcon(share.type),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(share.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            Text(
                "${typeLabel(share.type)} · ${share.host}" +
                    (if (share.port > 0) ":${share.port}" else "") +
                    (if (share.user.isNotEmpty()) " · ${share.user}" else ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Outlined.MoreVert, contentDescription = stringResource(R.string.action_menu))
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
                    onClick = { menuOpen = false; onDelete() },
                )
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 16.dp), color = paneHairline())
}

@Composable
private fun NetShareDialog(vm: MainViewModel) {
    ShareEditDialog(
        initial = vm.netEditing,
        onDismiss = { vm.netAddOpen = false },
        onSave = { vm.addNetShare(it) },
    )
}

/**
 * Add/edit dialog for one network location.
 *
 * Shared by the Network tab (a server) and by the Image category's network
 * albums (a folder on a server): the fields are identical, only the caller and
 * the two titles differ. Keeping one implementation is also what makes "how do
 * I set up a network album" answer itself — it looks exactly like setting up a
 * network share, because it *is* the same form.
 */
@Composable
internal fun ShareEditDialog(
    initial: NetShare?,
    onDismiss: () -> Unit,
    onSave: (NetShare) -> Unit,
    titleAdd: Int = R.string.net_add,
    titleEdit: Int = R.string.net_edit,
) {
    val editing = initial
    var type by remember(editing) { mutableStateOf(editing?.type ?: ShareType.SMB) }
    var name by remember(editing) { mutableStateOf(editing?.name ?: "") }
    var host by remember(editing) { mutableStateOf(editing?.host ?: "") }
    var port by remember(editing) {
        mutableStateOf(editing?.port?.takeIf { it > 0 }?.toString() ?: "")
    }
    var path by remember(editing) { mutableStateOf(editing?.path ?: "/") }
    var user by remember(editing) { mutableStateOf(editing?.user ?: "") }
    var pass by remember(editing) { mutableStateOf(editing?.pass ?: "") }
    var passVisible by remember { mutableStateOf(false) }
    var scheme by remember(editing) {
        mutableStateOf(editing?.scheme?.ifEmpty { "http" } ?: "http")
    }
    // FTP protocol: "ftp" (plain) or "ftps" (TLS). Legacy FTP entries stored
    // scheme="http"; treat anything but "ftps" as plain FTP.
    var ftpScheme by remember(editing) {
        mutableStateOf(
            if (editing?.type == ShareType.FTP && editing?.scheme == "ftps") "ftps" else "ftp"
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (editing == null) titleAdd else titleEdit
                )
            )
        },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ShareType.entries.forEach { t ->
                        SelectChip(
                            label = typeLabel(t),
                            selected = type == t,
                            onClick = { type = t },
                        )
                    }
                }
                if (type == ShareType.WEBDAV) {
                    Spacer(Modifier.height(4.dp))
                    // Protocol selection as checkboxes alongside the other fields.
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        listOf("http", "https").forEach { s ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.clickable { scheme = s },
                            ) {
                                Checkbox(
                                    checked = scheme == s,
                                    onCheckedChange = { scheme = s },
                                )
                                Text(s)
                            }
                        }
                    }
                }
                if (type == ShareType.FTP) {
                    Spacer(Modifier.height(4.dp))
                    // FTP vs FTPS (TLS), same checkbox style as WebDAV.
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        listOf("ftp", "ftps").forEach { s ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.clickable { ftpScheme = s },
                            ) {
                                Checkbox(
                                    checked = ftpScheme == s,
                                    onCheckedChange = { ftpScheme = s },
                                )
                                Text(if (s == "ftps") "FTPS" else "FTP")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.net_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.net_host)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter { c -> c.isDigit() }.take(5) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.net_port)) },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.net_path)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.net_username)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.net_password)) },
                    visualTransformation = if (passVisible) {
                        androidx.compose.ui.text.input.VisualTransformation.None
                    } else {
                        androidx.compose.ui.text.input.PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { passVisible = !passVisible }) {
                            Icon(
                                // Icon shows what the password IS (eye=visible, slash=hidden),
                                // matching the user's expected convention.
                                if (passVisible) Icons.Outlined.Visibility
                                else Icons.Outlined.VisibilityOff,
                                contentDescription = if (passVisible) "hide" else "show",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = host.isNotBlank(),
                onClick = {
                    val p = path.trim().ifEmpty { "/" }
                    onSave(
                        NetShare(
                            id = editing?.id ?: UUID.randomUUID().toString(),
                            type = type,
                            name = name.trim().ifEmpty { host.trim() },
                            host = host.trim(),
                            port = port.toIntOrNull() ?: 0,
                            path = if (p.startsWith("/")) p else "/$p",
                            user = user.trim(),
                            pass = pass,
                            scheme = when (type) {
                                ShareType.WEBDAV -> scheme
                                ShareType.FTP -> ftpScheme
                                else -> "http"
                            },
                        )
                    )
                },
            ) { Text(stringResource(R.string.net_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_cancel))
            }
        },
    )
}

private fun shareIcon(type: ShareType): ImageVector = when (type) {
    ShareType.SMB -> Icons.Outlined.Dns
    ShareType.WEBDAV -> Icons.Outlined.Cloud
    ShareType.FTP -> Icons.Outlined.Lan
}

private fun typeLabel(type: ShareType): String = when (type) {
    ShareType.SMB -> "SMB"
    ShareType.WEBDAV -> "WebDAV"
    ShareType.FTP -> "FTP"
}
