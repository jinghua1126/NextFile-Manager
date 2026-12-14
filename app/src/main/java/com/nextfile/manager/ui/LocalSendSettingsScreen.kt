package com.nextfile.manager.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences

/**
 * LocalSend transfer settings — a page of its own.
 *
 * These four values only matter to LocalSend, so keeping them inside the
 * general settings page made that page longer without helping anyone who was
 * not already on the LocalSend screen. The page is reached from the LocalSend
 * tab ("传输设置") and keeps its own back arrow.
 */
@Composable
fun LocalSendSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var name by remember { mutableStateOf(Preferences.lsName(context)) }
    var port by remember { mutableStateOf(Preferences.lsPort(context).toString()) }
    var dir by remember { mutableStateOf(Preferences.lsDir(context)) }
    var auto by remember { mutableStateOf(Preferences.lsAutoAccept(context)) }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = 8.dp, bottom = 24.dp),
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = {
                name = it
                Preferences.setLsName(context, it)
            },
            singleLine = true,
            label = { Text(stringResource(R.string.ls_setting_name)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = port,
            onValueChange = { new ->
                val digits = new.filter { it.isDigit() }
                port = digits
                digits.toIntOrNull()?.let { Preferences.setLsPort(context, it) }
            },
            singleLine = true,
            label = { Text(stringResource(R.string.ls_setting_port)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = dir,
            onValueChange = {
                dir = it
                Preferences.setLsDir(context, it)
            },
            singleLine = true,
            label = { Text(stringResource(R.string.ls_setting_dir)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.bodySmall,
        )
        Row(
            Modifier
                .fillMaxWidth()
                .clickable {
                    auto = !auto
                    Preferences.setLsAutoAccept(context, auto)
                }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.ls_setting_auto), modifier = Modifier.weight(1f))
            Switch(
                checked = auto,
                onCheckedChange = {
                    auto = it
                    Preferences.setLsAutoAccept(context, it)
                },
            )
        }
        Text(
            stringResource(R.string.ls_setting_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
        )
    }
}
