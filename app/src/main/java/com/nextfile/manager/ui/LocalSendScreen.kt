package com.nextfile.manager.ui

import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.data.TransferHistory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.nextfile.manager.localsend.LocalSendHistoryActivity
import com.nextfile.manager.localsend.LocalSendReceiveActivity
import com.nextfile.manager.localsend.LocalSendSendActivity

/**
 * LocalSend entry point.
 *
 * The transfer engines (HTTP + UDP multicast, TLS) already exist:
 * [com.nextfile.manager.localsend.LocalSendCore], …Multicast, and the two
 * activities. What was missing was a way to *reach* the receiving side, so this
 * page is a hub rather than a third implementation:
 *
 *  - receive → opens [LocalSendReceiveActivity], which owns the listening socket
 *    and the accept/decline dialog;
 *  - send → reuses the current pane's selection and hands it to the send
 *    activity, exactly like the "send" action in the selection bar.
 *
 * It deliberately does not start a background receiver: a foreground Activity
 * keeps the sockets' lifetime obvious (close the page = stop listening) instead
 * of leaving a port open that the user cannot see or stop.
 */
@Composable
fun LocalSendScreen(
    vm: MainViewModel,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val name = Preferences.lsName(context)
    val port = Preferences.lsPort(context)
    val dir = Preferences.lsDir(context)
    val auto = Preferences.lsAutoAccept(context)
    // Selection can span both panes, and send hands absolute paths to the
    // protocol, so the union is the right input (and folders are expanded
    // there, not filtered away).
    val selected = vm.selectedPaths()

    // Sending used to require pre-selecting files in the browser, which made the
    // "send" card look dead when the user tapped it first. It now opens the
    // system picker directly (documents are streamed through the provider, so a
    // large file is never copied into app storage).
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            try {
                context.startActivity(LocalSendSendActivity.intentForUris(context, uris))
            } catch (e: Exception) {
                Toast.makeText(context, R.string.ls_open_fail, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // The selection picked in the browser is released only once the send screen
    // reports a finished transfer; leaving it without sending keeps the ticks.
    val sendLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) vm.finishBatchAction()
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp),
    ) {
        Text(
            stringResource(R.string.nav_localsend),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
        )
        Text(
            stringResource(R.string.ls_hub_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp),
        )

        // ---- This device ----
        Column(
            Modifier
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(paneCard())
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            InfoLine(stringResource(R.string.ls_setting_name), name)
            InfoLine(stringResource(R.string.ls_setting_port), port.toString())
            InfoLine(stringResource(R.string.ls_setting_dir), dir)
            InfoLine(
                stringResource(R.string.ls_setting_auto),
                stringResource(if (auto) R.string.ls_auto_on else R.string.ls_auto_off),
            )
        }

        // ---- Receive ----
        ActionCard(
            icon = Icons.Outlined.Download,
            title = stringResource(R.string.ls_receive),
            desc = stringResource(R.string.ls_receive_desc),
        ) {
            try {
                context.startActivity(LocalSendReceiveActivity.intent(context))
            } catch (e: Exception) {
                Toast.makeText(context, R.string.ls_open_fail, Toast.LENGTH_SHORT).show()
            }
        }

        // ---- Send ----
        ActionCard(
            icon = Icons.Outlined.Upload,
            title = stringResource(R.string.ls_send),
            desc = if (selected.isEmpty()) stringResource(R.string.ls_send_desc)
            else stringResource(R.string.ls_send_selected, selected.size),
        ) {
            when {
                // Folders are expanded into their files by the send screen, so
                // "a folder plus a few files" is a valid selection now. Only an
                // empty selection falls back to the system picker.
                selected.isNotEmpty() ->
                    vm.localSendIntent(selected)?.let { sendLauncher.launch(it) }
                else -> picker.launch(arrayOf("*/*"))
            }
        }

        // ---- History ----
        ActionCard(
            icon = Icons.Outlined.History,
            title = stringResource(R.string.ls_history),
            desc = stringResource(R.string.ls_history_desc, TransferHistory.KEEP_DAYS),
        ) {
            try {
                context.startActivity(LocalSendHistoryActivity.intent(context))
            } catch (e: Exception) {
                Toast.makeText(context, R.string.ls_open_fail, Toast.LENGTH_SHORT).show()
            }
        }

        Text(
            stringResource(R.string.ls_receive_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpenSettings, modifier = Modifier.padding(start = 6.dp)) {
                Icon(
                    Icons.Outlined.Settings, null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.size(6.dp))
                Text(stringResource(R.string.ls_open_settings))
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            modifier = Modifier.weight(1.6f),
        )
    }
}

@Composable
private fun ActionCard(
    icon: ImageVector,
    title: String,
    desc: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(paneCard())
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(paneSurface(1)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
