package com.nextfile.manager.localsend

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.BaseActivity
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.data.TransferHistory
import com.nextfile.manager.data.TransferRecord
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.OpenAny
import java.io.File

/**
 * LocalSend transfer history.
 *
 * Two questions this answers without opening a file manager: what did I just
 * receive (and where is it), and what did I send to that laptop yesterday.
 * Entries older than [TransferHistory.KEEP_DAYS] are pruned automatically; the
 * button in the header clears everything at once.
 */
class LocalSendHistoryActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            com.nextfile.manager.ui.NextFileTheme(
                accentId = Preferences.themeColor(this),
                modeKey = Preferences.themeMode(this),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    HistoryContent()
                }
            }
        }
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, LocalSendHistoryActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}

@Composable
private fun HistoryContent() {
    val context = LocalContext.current
    // read() prunes anything past the retention window, so opening the page is
    // what makes "auto clear after ten days" true even if the app was idle.
    // Loading is guarded: a corrupt log must show an empty page, never close it.
    var records by remember {
        mutableStateOf(
            runCatching { TransferHistory.list(context) }.getOrElse {
                android.util.Log.e("NextFileOpen", "history load failed", it)
                emptyList()
            }
        )
    }
    var confirmClear by remember { mutableStateOf(false) }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.ls_history_clear)) },
            text = { Text(stringResource(R.string.ls_history_clear_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    TransferHistory.clear(context)
                    records = emptyList()
                    confirmClear = false
                }) { Text(stringResource(R.string.btn_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { (context as? android.app.Activity)?.finish() }) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.action_up),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.ls_history),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    stringResource(R.string.ls_history_keep, TransferHistory.KEEP_DAYS),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (records.isNotEmpty()) {
                IconButton(onClick = { confirmClear = true }) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = stringResource(R.string.ls_history_clear),
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // if/else, never `return@Column`: an early return out of an inline
        // composable lambda skips the endReplaceableGroup() the compiler emits
        // at the end of that lambda, and the composer then aborts the first
        // composition with "Start/end imbalance". The empty branch was the only
        // path that returned early, which is exactly why this page crashed on
        // devices whose history happened to be empty.
        if (records.isEmpty()) {
            // weight, not fillMaxSize: inside a Column the latter asks for the
            // full parent height on top of the header row and pushes the column
            // past the screen.
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.ls_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(32.dp),
                )
            }
        } else {
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                itemsIndexed(records) { i, r ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                // Everything a tap can reach is guarded: this
                                // page used to close the app when opening a
                                // record, and a list row is not a place where a
                                // failure should end the process. The log line
                                // keeps the real cause findable.
                                try {
                                    val path = r.path.orEmpty()
                                    if (path.isEmpty() || !File(path).isFile) {
                                        Toast.makeText(
                                            context,
                                            R.string.ls_history_missing,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else if (!OpenAny.open(context, path)) {
                                        Toast.makeText(
                                            context,
                                            R.string.msg_no_app,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                } catch (e: Throwable) {
                                    android.util.Log.e(
                                        "NextFileOpen",
                                        "history tap failed name=${r.name} path=${r.path}",
                                        e,
                                    )
                                    Toast.makeText(
                                        context,
                                        R.string.msg_no_app,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (r.sent) Icons.Outlined.Upload else Icons.Outlined.Download,
                            contentDescription = stringResource(
                                if (r.sent) R.string.ls_history_sent else R.string.ls_history_recv
                            ),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                r.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                buildString {
                                    append(
                                        context.getString(
                                            if (r.sent) R.string.ls_history_sent
                                            else R.string.ls_history_recv
                                        )
                                    )
                                    if (r.peer.isNotEmpty()) {
                                        append(" · ")
                                        append(r.peer)
                                    }
                                    append(" · ")
                                    append(Formats.date(r.t))
                                    append(" · ")
                                    append(Formats.size(r.size))
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (i < records.lastIndex) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(start = 44.dp),
                        )
                    }
                }
            }
        }
    }
}
