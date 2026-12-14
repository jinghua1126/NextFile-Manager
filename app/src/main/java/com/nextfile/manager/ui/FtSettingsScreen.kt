package com.nextfile.manager.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.nextfile.manager.R
import com.nextfile.manager.data.TextIndexDb
import com.nextfile.manager.util.Formats

/**
 * Standalone settings page for the content index.
 *
 * The search page itself only keeps the query, the match mode and the results;
 * everything that *maintains* the index (auto-refresh, incremental update,
 * rebuild, scope) lives here, so a user who only wants to search is never
 * presented with maintenance controls, and the ones who do need them get room
 * for an explanation.
 */
@Composable
fun FullTextSettingsScreen(vm: MainViewModel) {
    LaunchedEffect(Unit) { vm.refreshFullTextStatus() }
    var rebuildConfirm by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        // ---- Status ----
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                stringResource(R.string.ft_status_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(6.dp))
            // While a build runs the stored counters describe the *previous*
            // index — and a rebuild clears them before writing anything, so
            // showing them next to a 0 % bar was simply wrong information.
            if (vm.ftIndexing) {
                IndexProgressBar(vm)
            } else {
                if (vm.ftIndexCount > 0) {
                    Text(
                        stringResource(
                            R.string.ft_index_status,
                            vm.ftIndexCount,
                            Formats.size(vm.ftIndexBytes),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        if (vm.ftIndexedAt > 0) {
                            stringResource(R.string.ft_index_updated, Formats.date(vm.ftIndexedAt))
                        } else {
                            stringResource(R.string.ft_status_never)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        stringResource(R.string.ft_status_never),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // A pass that died in the middle of a file leaves no other
                // trace: the process was gone, so the counters below describe a
                // build that never finished. Naming the file and the exception
                // is what makes the next report diagnosable.
                if (vm.ftCrashFile.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.ft_last_crash, vm.ftCrashFile, vm.ftCrashType),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (vm.ftCapacityHit && vm.ftCapacitySkipped > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.ft_capacity_reached, vm.ftCapacitySkipped),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // Files the build gave up on. They are skipped (and remembered,
                // so the next pass does not retry them) rather than ending the
                // whole build; saying how many keeps the count discrepancy from
                // looking like a bug.
                if (vm.ftErrorSkipped > 0 || vm.ftBadCount > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(
                            R.string.ft_index_skipped,
                            maxOf(vm.ftErrorSkipped, vm.ftBadCount),
                            vm.ftErrorName.ifEmpty { "—" },
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    // The "do not retry" list survived everything but a full
                    // rebuild, so a document that only timed out once stayed
                    // unsearchable for good. A retry is cheap now that the
                    // deadline for rich documents is wider.
                    TextButton(
                        onClick = { vm.retrySkippedFiles() },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(
                            stringResource(R.string.ft_retry_skipped),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                // Parsed, but nothing to index: scanned page images have no
                // text layer, so no search can ever match inside them.
                if (vm.ftNoText > 0) {
                    Text(
                        stringResource(R.string.ft_no_text_skipped, vm.ftNoText),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                // Documents the heap refused. Saying it out loud is the
                // difference between "this file cannot be searched" and "this
                // file was too big for the memory left while the page was
                // open" — only the second one is worth retrying.
                if (vm.ftMemorySkipped > 0) {
                    Text(
                        stringResource(R.string.ft_memory_skipped, vm.ftMemorySkipped),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                // The ceiling is computed from the device's free space, so it
                // is worth showing: otherwise "is 4 000 files the limit or the
                // whole library?" cannot be answered from inside the app.
                // Only the limit is printed — the usage was already shown one
                // line above ("已索引 N 个文件 · 1.2 GB"), so repeating the size
                // here said the same thing twice.
                if (vm.ftIndexCount > 0 && vm.ftBudgetBytes > 0) {
                    Text(
                        stringResource(
                            R.string.ft_index_usage,
                            Formats.size(vm.ftBudgetBytes),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
        HorizontalDivider(color = paneDivider())

        // ---- Auto update ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.ft_auto_update),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    stringResource(R.string.ft_auto_update_desc),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = vm.ftAutoUpdate,
                onCheckedChange = { vm.updateFtAutoUpdate(it) },
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        HorizontalDivider(color = paneDivider())

        // ---- Manual update / rebuild ----
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = { vm.buildFullTextIndex(rebuild = false) },
                enabled = !vm.ftIndexing,
            ) {
                Text(stringResource(R.string.ft_update))
            }
            TextButton(
                onClick = { rebuildConfirm = true },
                enabled = !vm.ftIndexing,
            ) {
                Text(
                    stringResource(R.string.ft_rebuild),
                    color = if (vm.ftIndexing) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(
                stringResource(R.string.ft_update_desc),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.ft_rebuild_desc),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = paneDivider())

        // ---- What gets indexed ----
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                stringResource(R.string.ft_scope_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.ft_scope_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider(color = paneDivider())

        // ---- Durable completeness (1.39.6) ----
        // "Indexed" means no row is PENDING. The list below is the verifiable
        // answer to "what is still missing", with a reason for every row, and
        // it is the same on every device.
        val stateCtx = LocalContext.current
        val stateClipboard = LocalClipboardManager.current
        val stateInfo by produceState(
            initialValue = TextIndexDb.StateSummary(),
            key1 = vm.ftIndexing,
            key2 = vm.ftIndexCount,
        ) {
            value = withContext(Dispatchers.IO) { TextIndexDb.stateSummary(stateCtx) }
        }
        // Shown while a build runs too: "why is the index still going" is
        // answered by the numbers and reasons, not by a bare spinner.
        //
        // PENDING and terminal failures are different debts: the first is
        // still owed a read, the second was judged unindexable and needs a
        // retry. Adding them into one "N files not in the index" headline is
        // what made the page contradict its own status line above.
        val waiting = stateInfo.pending
        val excluded = (stateInfo.terminal - stateInfo.ok).coerceAtLeast(0)
        if (waiting > 0 || excluded > 0) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    stringResource(R.string.ft_pending_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(6.dp))
                if (waiting > 0) {
                    Text(
                        stringResource(R.string.ft_pending_wait, waiting),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (excluded > 0) {
                    Text(
                        stringResource(R.string.ft_pending_excluded, excluded),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                for (i in stateInfo.issues.take(8)) {
                    Text(
                        i.path.substringAfterLast('/') + " · " + i.state + "/" + i.reason,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { vm.retrySkippedFiles() },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(
                            stringResource(R.string.ft_retry_skipped),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    TextButton(
                        onClick = {
                            val text = buildString {
                                append("pending=").append(stateInfo.pending).append('\n')
                                for (i in stateInfo.issues) {
                                    append(i.path).append('|').append(i.state)
                                        .append('|').append(i.reason)
                                        .append('|').append(i.attempts).append('\n')
                                }
                            }
                            stateClipboard.setText(AnnotatedString(text))
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(
                            stringResource(R.string.action_copy),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            HorizontalDivider(color = paneDivider())
        }

    }

    if (rebuildConfirm) {
        AlertDialog(
            onDismissRequest = { rebuildConfirm = false },
            title = { Text(stringResource(R.string.ft_rebuild_confirm_title)) },
            text = { Text(stringResource(R.string.ft_rebuild_confirm_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    rebuildConfirm = false
                    vm.buildFullTextIndex(rebuild = true)
                }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { rebuildConfirm = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}
