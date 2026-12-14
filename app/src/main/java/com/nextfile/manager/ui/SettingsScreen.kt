package com.nextfile.manager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.security.findFragmentActivity
import com.nextfile.manager.util.Accent
import com.nextfile.manager.util.AppVersion
import com.nextfile.manager.util.LocaleManager
import com.nextfile.manager.util.ThemeManager
import com.nextfile.manager.util.ThemeMode
import kotlinx.coroutines.launch

/** Settings tab: theme mode, theme color, language, dual pane, recycle bin, about. */
@Composable
fun SettingsScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        // ---- Appearance ----
        SectionHeader(stringResource(R.string.section_appearance))

        // 1) Theme mode (system / light / dark)
        Text(
            stringResource(R.string.settings_theme_mode),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
        )
        listOf(
            ThemeMode.SYSTEM to R.string.theme_mode_system,
            ThemeMode.LIGHT to R.string.theme_mode_light,
            ThemeMode.DARK to R.string.theme_mode_dark,
        ).forEach { (mode, res) ->
            RadioRow(
                label = stringResource(res),
                selected = vm.themeMode == mode,
                onClick = { vm.themeMode = mode },
            )
        }

        // 2) Theme color
        Text(
            stringResource(R.string.settings_theme_color),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        // Plain Row + horizontal scroll instead of FlowRow (FlowRow is built
        // on SubcomposeLayout and can corrupt the composition stack; a regular
        // Row has no subcomposition at all).
        Text(
            stringResource(R.string.theme_group_pure),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
        )
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ThemeManager.accents.filter { !it.isGradient }.forEach { accent ->
                AccentSwatch(vm, accent)
            }
        }
        Text(
            stringResource(R.string.theme_group_gradient),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
        )
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ThemeManager.accents.filter { it.isGradient }.forEach { accent ->
                AccentSwatch(vm, accent)
            }
        }

        // 3) Language (dropdown)
        Text(
            stringResource(R.string.section_language),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        )
        LanguagePicker(context)

        // ---- Preferences ----
        SectionHeader(stringResource(R.string.section_preferences))

        // Dual pane
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { vm.toggleDualPaneAllowed() }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_dual_pane), modifier = Modifier.weight(1f))
            Switch(checked = vm.dualPaneAllowed, onCheckedChange = { vm.toggleDualPaneAllowed() })
        }

        // Content search: off hides the 名称/全文 toggle and stops indexing
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { vm.updateFtEnabled(!vm.ftEnabled) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_ft_enabled), modifier = Modifier.weight(1f))
            Switch(checked = vm.ftEnabled, onCheckedChange = { vm.updateFtEnabled(it) })
        }
        Text(
            stringResource(R.string.settings_ft_enabled_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )

        // Network albums: the switch lives here, the albums themselves are
        // configured in the Image category (its gear icon), so that the picture
        // page owns everything picture-related.
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { vm.updatePhotoAlbumEnabled(!vm.photoAlbumEnabled) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_photo_albums), modifier = Modifier.weight(1f))
            Switch(
                checked = vm.photoAlbumEnabled,
                onCheckedChange = { vm.updatePhotoAlbumEnabled(it) },
            )
        }
        Text(
            stringResource(R.string.settings_photo_albums_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )

        // Which pane is shown in single-pane mode
        Text(
            stringResource(R.string.settings_single_pane),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
        )
        listOf("left" to R.string.pane_left, "right" to R.string.pane_right).forEach { (side, res) ->
            RadioRow(
                label = stringResource(res),
                selected = vm.singlePaneSide == side,
                onClick = { vm.updateSinglePaneSide(side) },
            )
        }

        // Pane used when opening folders from favorites/search in dual mode
        Text(
            stringResource(R.string.settings_open_dir),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
        )
        listOf("left" to R.string.pane_left, "right" to R.string.pane_right).forEach { (side, res) ->
            RadioRow(
                label = stringResource(res),
                selected = vm.openDirSide == side,
                onClick = { vm.updateOpenDirSide(side) },
            )
        }

        // ---- Remember last opened folder ----
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { vm.rememberLastPath = !vm.rememberLastPath }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_remember_last_path), modifier = Modifier.weight(1f))
            Switch(
                checked = vm.rememberLastPath,
                onCheckedChange = { vm.rememberLastPath = it },
            )
        }

        // ---- Security (fingerprint lock, sits right before LocalSend) ----
        SectionHeader(stringResource(R.string.section_security))
        SecuritySettings(vm)

        // ---- Backup & restore (before the recycle-bin switch) ----
        SectionHeader(stringResource(R.string.section_backup))
        BackupSettings(vm)

        // ---- Recycle bin ----
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { vm.updateRecycleBinEnabled(!vm.recycleBinEnabled) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_recycle_bin), modifier = Modifier.weight(1f))
            Switch(
                checked = vm.recycleBinEnabled,
                onCheckedChange = { vm.updateRecycleBinEnabled(it) },
            )
        }
        Text(
            stringResource(R.string.recycle_auto_clear),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )

        // ---- Clear cache ----
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { vm.cacheConfirm = true }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.settings_clear_cache), modifier = Modifier.weight(1f))
            if (vm.cacheClearing) {
                androidx.compose.material3.CircularProgressIndicator(Modifier.size(20.dp))
            }
        }

        // ---- About ----
        SectionHeader(stringResource(R.string.section_about))
        Text(
            stringResource(R.string.about_name),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Text(
            stringResource(R.string.about_version, AppVersion.name(context)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        Text(
            stringResource(R.string.about_description),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        Spacer(Modifier.height(32.dp))
    }

    if (vm.cacheConfirm) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { vm.cacheConfirm = false },
            title = { Text(stringResource(R.string.cache_confirm_title)) },
            text = { Text(stringResource(R.string.cache_confirm_message)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { vm.clearCache() }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { vm.cacheConfirm = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun LanguagePicker(context: android.content.Context) {
    val languages = listOf(
        "system" to R.string.language_system,
        "zh" to R.string.language_zh,
        "zh-TW" to R.string.language_zhTW,
        "en" to R.string.language_en,
        "ja" to R.string.language_ja,
        "fr" to R.string.language_fr,
        "de" to R.string.language_de,
        "es" to R.string.language_es,
    )
    var open by remember { mutableStateOf(false) }
    val current = Preferences.language(context)
    val currentLabel = languages.firstOrNull { it.first == current }?.let { stringResource(it.second) }
        ?: stringResource(R.string.language_system)
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(currentLabel, modifier = Modifier.weight(1f))
            Icon(Icons.Outlined.ArrowDropDown, null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            languages.forEach { (lang, res) ->
                DropdownMenuItem(
                    text = { Text(stringResource(res)) },
                    onClick = {
                        LocaleManager.applyAppLocale(context, lang)
                        open = false
                    },
                )
            }
        }
    }
}

/**
 * Fingerprint lock switch.
 *
 * Both directions are gated by the system prompt: enabling without proof would
 * let anyone arm a lock the owner cannot pass, and disabling without proof would
 * let anyone walking past the unlocked phone turn the lock off. The switch only
 * flips after `onAuthenticationSucceeded`, so a cancelled prompt leaves the
 * stored preference untouched.
 */
@Composable
private fun SecuritySettings(vm: MainViewModel) {
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }
    val scope = rememberCoroutineScope()
    var askEnable by remember { mutableStateOf(false) }
    var askDisable by remember { mutableStateOf(false) }
    var noEnroll by remember { mutableStateOf(false) }

    fun offerEnable() {
        if (activity == null || !com.nextfile.manager.security.BiometricGate.available(context)) {
            noEnroll = true
            return
        }
        askEnable = true
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clickable { if (vm.fingerprintLock) askDisable = true else offerEnable() }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_fingerprint))
            Text(
                stringResource(R.string.fp_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = vm.fingerprintLock,
            onCheckedChange = { on ->
                if (on) offerEnable() else askDisable = true
            },
        )
    }

    if (askEnable) {
        val host = activity
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askEnable = false },
            title = { Text(stringResource(R.string.fp_enable_title)) },
            text = { Text(stringResource(R.string.fp_enable_msg)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    askEnable = false
                    if (host != null) {
                        scope.launch {
                            val answer = com.nextfile.manager.security.BiometricGate.prompt(
                                host,
                                title = context.getString(R.string.fp_enable_title),
                                negativeText = context.getString(R.string.btn_cancel),
                            )
                            if (answer is com.nextfile.manager.security.Unlock.Granted) {
                                vm.updateFingerprintLock(true)
                            }
                        }
                    }
                }) { Text(stringResource(R.string.btn_ok)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { askEnable = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    if (askDisable) {
        val host = activity
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askDisable = false },
            title = { Text(stringResource(R.string.fp_disable_title)) },
            text = { Text(stringResource(R.string.fp_disable_msg)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    askDisable = false
                    if (host != null) {
                        scope.launch {
                            val answer = com.nextfile.manager.security.BiometricGate.prompt(
                                host,
                                title = context.getString(R.string.fp_disable_title),
                                negativeText = context.getString(R.string.btn_cancel),
                            )
                            if (answer is com.nextfile.manager.security.Unlock.Granted) {
                                vm.updateFingerprintLock(false)
                            }
                        }
                    }
                }) { Text(stringResource(R.string.btn_ok)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { askDisable = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    if (noEnroll) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { noEnroll = false },
            title = { Text(stringResource(R.string.fp_no_enroll_title)) },
            text = { Text(stringResource(R.string.fp_no_enroll)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    noEnroll = false
                    openBiometricSettings(context)
                }) { Text(stringResource(R.string.fp_go_settings)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { noEnroll = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

/** Opens the system fingerprint/PIN enrolment page, with a safe fallback. */
private fun openBiometricSettings(context: android.content.Context) {
    val intents = ArrayList<android.content.Intent>()
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        intents.add(
            android.content.Intent(android.provider.Settings.ACTION_BIOMETRIC_ENROLL).apply {
                putExtra(
                    android.provider.Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED,
                    androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG,
                )
            }
        )
    }
    intents.add(android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
    for (intent in intents) {
        try {
            context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Throwable) {
        }
    }
}

@Composable
private fun AccentSwatch(vm: MainViewModel, accent: Accent) {    val selected = vm.themeColor == accent.id
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .then(
                    if (accent.isGradient) {
                        Modifier.background(
                            Brush.horizontalGradient(listOf(accent.gradFrom!!, accent.gradTo!!))
                        )
                    } else {
                        Modifier.background(accent.light)
                    }
                )
                .border(
                    width = if (selected) 3.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.onSurface
                    else paneDivider(),
                    shape = CircleShape,
                )
                .clickable { vm.themeColor = accent.id },
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    Icons.Outlined.Check, null,
                    modifier = Modifier.size(22.dp),
                    tint = Color.White,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(ThemeManager.accentLabelRes(accent.id)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionHeader(text: String) {    Text(        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp),
    )
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Wrap the radio in a fixed 48dp box and center it, so the icon is
        // vertically aligned with the text regardless of the script height
        // (CJK vs Latin) — fixes the uneven icon alignment across languages.
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            RadioButton(selected = selected, onClick = onClick, modifier = Modifier.size(24.dp))
        }
        Text(label)
    }
}

/**
 * Backup & restore block.
 *
 * Export and import go through the system file picker (SAF) so the backup can
 * live in Downloads, a cloud folder or an SD card without any storage
 * permission. A passphrase seals the network passwords (see SecretBox); leaving
 * it empty exports them in the clear, which the dialog spells out before the
 * file is written.
 */
@Composable
private fun BackupSettings(vm: MainViewModel) {
    var exportPassOpen by remember { mutableStateOf(false) }
    var exportPass by remember { mutableStateOf("") }
    var importPass by remember { mutableStateOf("") }

    val creator = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument(
            com.nextfile.manager.data.ConfigBackup.MIME
        )
    ) { uri ->
        if (uri != null) vm.exportConfig(uri, exportPass)
        exportPass = ""
    }
    val opener = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.beginImport(uri)
    }

    BackupRow(
        icon = Icons.Outlined.FileUpload,
        title = stringResource(R.string.backup_export),
        desc = stringResource(R.string.backup_export_desc),
        busy = vm.configBusy,
    ) { exportPassOpen = true }

    BackupRow(
        icon = Icons.Outlined.FileDownload,
        title = stringResource(R.string.backup_import),
        desc = stringResource(R.string.backup_import_desc),
        busy = vm.configBusy,
    ) {
        opener.launch(arrayOf("*/*"))
    }

    Text(
        stringResource(R.string.backup_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )

    if (exportPassOpen) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { exportPassOpen = false },
            title = { Text(stringResource(R.string.backup_export)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.backup_pass_export_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = exportPass,
                        onValueChange = { exportPass = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.backup_pass_label)) },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (exportPass.isEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            stringResource(R.string.backup_plain_warn),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    exportPassOpen = false
                    val name = "nextfile-settings-" +
                        java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                            .format(java.util.Date()) + ".json"
                    creator.launch(name)
                }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { exportPassOpen = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    if (vm.importPassOpen) {
        val peek = vm.pendingImportPeek
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { vm.dismissImportPass() },
            title = { Text(stringResource(R.string.backup_import)) },
            text = {
                Column {
                    Text(
                        stringResource(
                            R.string.backup_pass_import_note,
                            peek?.sealedPasswords ?: 0,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = importPass,
                        onValueChange = { importPass = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.backup_pass_label_import)) },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    // The dialog only appears when the backup really carries
                    // sealed passwords, so an empty field can never succeed.
                    enabled = importPass.isNotEmpty(),
                    onClick = {
                        val p = importPass
                        importPass = ""
                        vm.confirmImport(p)
                    },
                ) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = {
                    importPass = ""
                    vm.dismissImportPass()
                }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun BackupRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    desc: String,
    busy: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !busy, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon, null,
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (busy) {
            androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp))
        }
    }
}
