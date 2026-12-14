package com.nextfile.manager.localsend

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.os.Looper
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.nextfile.manager.util.TransferNotifier
import java.io.File

/** Receives files from LocalSend peers: HTTP server + confirmation dialogs. */
class LocalSendReceiveActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            com.nextfile.manager.ui.NextFileTheme(
                accentId = com.nextfile.manager.data.Preferences.themeColor(this),
                modeKey = com.nextfile.manager.data.Preferences.themeMode(this),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    ReceiveContent()
                }
            }
        }
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, LocalSendReceiveActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}

/** Transfer lifecycle shown by the receiving page. */
private enum class RecvPhase { IDLE, WAITING, RECEIVING, DONE }

private class ReceiveState {
    var receiver by mutableStateOf<LocalSendCore.Receiver?>(null)
    var peer: LocalSendMulticast.Peer? = null
    var running by mutableStateOf(false)
    var pending by mutableStateOf<LocalSendCore.PendingSession?>(null)
    val saved = mutableStateOf<List<String>>(emptyList())
    val log = mutableStateOf<List<String>>(emptyList())
    val handler = Handler(Looper.getMainLooper())

    // ---- Live transfer ----
    var phase by mutableStateOf(RecvPhase.IDLE)
    var sender by mutableStateOf("")
    var fileName by mutableStateOf("")
    var fileSent by mutableLongStateOf(0L)
    var fileTotal by mutableLongStateOf(0L)
    var doneBytes by mutableLongStateOf(0L)
    var allBytes by mutableLongStateOf(0L)
    var speedBps by mutableLongStateOf(0L)
    /** Files announced by the current request, used to detect completion. */
    var expectedFiles by mutableIntStateOf(0)
    /** [saved] size when the current request arrived, so a second transfer does
     *  not count the files of the first one and finish immediately. */
    var savedAtStart by mutableIntStateOf(0)
    private val meter = longArrayOf(0L, 0L)

    /** Applies a progress tick, throttled and smoothed like the sending side. */
    fun onProgress(name: String, sent: Long, total: Long, done: Long, all: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        val dt = now - meter[0]
        if (meter[0] != 0L && dt < 120) return
        val delta = done - meter[1]
        if (dt > 0 && delta >= 0) {
            val inst = delta * 1000 / dt
            speedBps = if (speedBps <= 0) inst else (speedBps * 2 + inst) / 3
        }
        meter[0] = now
        meter[1] = done
        phase = RecvPhase.RECEIVING
        fileName = name
        fileSent = sent
        fileTotal = total
        doneBytes = done
        allBytes = all
    }

    fun resetTransfer() {
        phase = RecvPhase.IDLE
        fileName = ""
        fileSent = 0L
        fileTotal = 0L
        doneBytes = 0L
        allBytes = 0L
        speedBps = 0L
        meter[0] = 0L
        meter[1] = 0L
    }
}

@Composable
private fun ReceiveContent() {
    val context = LocalContext.current
    val state = remember { ReceiveState() }
    val scope = rememberCoroutineScope()
    val name = remember { Preferences.lsName(context) }
    val port = remember { Preferences.lsPort(context) }
    val dir = remember { Preferences.lsDir(context) }
    val auto = remember { Preferences.lsAutoAccept(context) }

    val listener = remember {
        object : LocalSendCore.ReceiveListener {
            override fun onRequest(session: LocalSendCore.PendingSession) {
                state.handler.post {
                    state.resetTransfer()
                    state.savedAtStart = state.saved.value.size
                    state.sender = session.sender
                    state.expectedFiles = session.files.size
                    state.allBytes = session.totalBytes
                    state.phase = RecvPhase.WAITING
                    // Manual mode: the receiver is holding the prepare-upload
                    // response, so not a single byte has been sent yet. A
                    // "receiving" card here would be a lie — and was exactly
                    // what made the switch look broken in 1.37.7.
                    if (auto) {
                        // accepted by policy: nothing to confirm
                        state.log.value = state.log.value + "${session.sender} → ${session.files.values.joinToString(", ") { it.name }}"
                        TransferNotifier.start(
                            context,
                            context.getString(R.string.transfer_receiving),
                            session.files.values.firstOrNull()?.name ?: session.sender,
                            session.totalBytes,
                        )
                    } else {
                        state.pending = session
                    }
                }
            }

            override fun onFileSaved(sessionId: String, filePath: String) {
                state.handler.post {
                    state.saved.value = state.saved.value + filePath
                    state.log.value = state.log.value + File(filePath).name
                    if (state.pending?.sessionId == sessionId) state.pending = null
                    recordReceived(context, filePath, state.sender)
                    // Last announced file landed: the bar jumps to 100 % and the
                    // page switches to the summary instead of staying "receiving".
                    if (state.expectedFiles > 0 &&
                        state.saved.value.size - state.savedAtStart >= state.expectedFiles
                    ) {
                        state.doneBytes = state.allBytes
                        state.speedBps = 0L
                        state.phase = RecvPhase.DONE
                        TransferNotifier.finish(context)
                    }
                }
            }

            override fun onCancelled(sessionId: String) {
                state.handler.post {
                    if (state.pending?.sessionId == sessionId) state.pending = null
                    // A sender that gives up must not leave "receiving" in the
                    // shade forever.
                    TransferNotifier.finish(context)
                }
            }

            override fun onProgress(
                sessionId: String,
                fileName: String,
                sent: Long,
                total: Long,
                doneBytes: Long,
                allBytes: Long,
            ) {
                state.handler.post {
                    // While the confirmation is up, showing a byte counter and
                    // a "receiving" notification makes it look as though the
                    // file were already being accepted. With the prepare gate
                    // held there should be no bytes at all; this guard also
                    // covers a peer that somehow started anyway.
                    if (state.pending == null) {
                        state.onProgress(fileName, sent, total, doneBytes, allBytes)
                        TransferNotifier.progress(
                            context,
                            context.getString(R.string.transfer_receiving),
                            fileName,
                            doneBytes,
                            allBytes,
                        )
                    }
                }
            }

            override fun onError(message: String) {
                state.handler.post {
                    state.speedBps = 0L
                    // A failed transfer must not leave the bar frozen at 40 %.
                    if (state.phase == RecvPhase.RECEIVING) state.phase = RecvPhase.IDLE
                    // …nor leave a "receiving" card in the shade.
                    TransferNotifier.finish(context)
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun start() {
        if (state.running) return
        scope.launch {
            // The same switch that decides whether this page draws the
            // confirmation is passed to the receiver: with auto-accept off the
            // receiver withholds the upload tokens until accept() is called.
            val r = LocalSendCore.Receiver(port, name, File(dir), auto, listener)
            // Binds the listening socket on Dispatchers.IO (not the UI thread).
            if (!r.start()) {
                Toast.makeText(
                    context,
                    r.lastError ?: context.getString(R.string.ls_port_busy),
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            state.receiver = r
            // Announce over the official LocalSend UDP multicast so senders find us.
            // serveRegister=false: LocalSendCore.Receiver already answers /register.
            val p = LocalSendMulticast.Peer(
                identity = {
                    LocalSendMulticast.Identity(
                        alias = name,
                        deviceModel = android.os.Build.MODEL,
                        deviceType = "mobile",
                        port = port,
                        protocol = "http",
                        download = false,
                    )
                },
                onDevice = {},
                serveRegister = false,
            )
            val ok = p.start(context)
            state.peer = p
            state.running = true
            if (!ok) {
                val detail = LocalSendMulticast.lastError
                val msg = buildString {
                    append(context.getString(R.string.ls_multicast_fail))
                    if (detail.isNotEmpty()) append("\n").append(detail)
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
            Toast.makeText(context, R.string.ls_listening, Toast.LENGTH_SHORT).show()
            // Advertise ourselves so senders' device lists show us right away,
            // then keep the same 5 s heartbeat the official app uses.
            while (state.running) {
                p.announce()
                kotlinx.coroutines.delay(5000)
            }
        }
    }

    fun stop() {
        val p = state.peer
        val r = state.receiver
        state.peer = null
        state.receiver = null
        state.running = false
        // Socket teardown also touches the network stack: keep it off the UI thread.
        Thread {
            try {
                p?.stop()
            } catch (e: Exception) {
            }
            try {
                r?.stop()
            } catch (e: Exception) {
            }
        }.start()
    }

    DisposableEffect(Unit) {
        start()
        onDispose { stop() }
    }

    val pending = state.pending
    if (pending != null) {
        val fileText = pending.files.values.joinToString("\n") { "${it.name}  (${formatSize(it.size)})" }
        AlertDialog(
            onDismissRequest = { },
            title = { Text(stringResource(R.string.ls_receive_title)) },
            text = { Text("${pending.sender}\n\n$fileText") },
            confirmButton = {
                TextButton(onClick = {
                    state.receiver?.accept(pending.sessionId)
                    state.pending = null
                    // Accepted: now bytes really start flowing, so the card is
                    // truthful from this moment on.
                    TransferNotifier.start(
                        context,
                        context.getString(R.string.transfer_receiving),
                        pending.files.values.firstOrNull()?.name ?: pending.sender,
                        pending.totalBytes,
                    )
                }) {
                    Text(stringResource(R.string.ls_accept))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    state.receiver?.reject(pending.sessionId)
                    state.pending = null
                }) {
                    Text(stringResource(R.string.ls_decline))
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
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.action_up))
            }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ls_receive_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    "$name · ${LocalSendCore.ownIp()}:$port",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = { if (state.running) stop() else start() },
            ) {
                Icon(
                    if (state.running) Icons.Outlined.Download else Icons.Outlined.Download,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (state.running) R.string.ls_stop else R.string.ls_start))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

        Text(
            stringResource(R.string.ls_save_to, dir),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        Text(
            stringResource(if (state.running) R.string.ls_listening_on else R.string.ls_not_listening),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Text(
            stringResource(R.string.ls_receive_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )

        // Live transfer panel: who is sending, which file, how far along.
        val phase = state.phase
        if (phase != RecvPhase.IDLE) {
            val frac = when {
                state.allBytes > 0L ->
                    (state.doneBytes.toFloat() / state.allBytes).coerceIn(0f, 1f)
                state.expectedFiles > 0 ->
                    (state.saved.value.size.toFloat() / state.expectedFiles).coerceIn(0f, 1f)
                else -> 0f
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (phase) {
                            RecvPhase.DONE -> stringResource(
                                R.string.ls_receive_done,
                                (state.saved.value.size - state.savedAtStart)
                                    .coerceAtLeast(state.expectedFiles),
                            )
                            else -> stringResource(R.string.ls_receiving_from, state.sender)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (phase == RecvPhase.DONE) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (phase != RecvPhase.DONE && state.allBytes > 0L) {
                        Text(
                            stringResource(
                                R.string.ls_bytes_progress,
                                Formats.size(state.doneBytes),
                                Formats.size(state.allBytes),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (phase == RecvPhase.WAITING) {
                    Text(
                        stringResource(R.string.ls_waiting),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (phase == RecvPhase.RECEIVING && state.fileName.isNotEmpty()) {
                    Text(
                        if (state.fileTotal > 0L) {
                            state.fileName + "  (" +
                                Formats.size(state.fileSent) + " / " +
                                Formats.size(state.fileTotal) + ")"
                        } else {
                            state.fileName
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (phase != RecvPhase.DONE) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp),
                    )
                    if (state.speedBps > 0L) {
                        Text(
                            stringResource(R.string.ls_transfer_speed, Formats.size(state.speedBps)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
        }

        if (state.saved.value.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.ls_waiting),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(32.dp),
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.saved.value) { path ->
                    val f = remember(path) { File(path) }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            // Was an empty lambda: the row looked tappable and
                            // did nothing. A received file should open the way
                            // the same file would open from the browser —
                            // built-in viewer/player/editor first, the system
                            // chooser for everything else.
                            .clickable {
                                // A moved or deleted file and "no app for this
                                // type" are different problems; say which one.
                                // Guarded like the history page: a row tap must
                                // not be able to close the app.
                                try {
                                    if (!f.isFile) {
                                        Toast.makeText(
                                            context, R.string.ls_history_missing, Toast.LENGTH_SHORT,
                                        ).show()
                                    } else if (!OpenAny.open(context, path)) {
                                        Toast.makeText(
                                            context, R.string.msg_no_app, Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                } catch (e: Throwable) {
                                    android.util.Log.e("NextFileOpen", "receive tap failed path=$path", e)
                                    Toast.makeText(
                                        context, R.string.msg_no_app, Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.Download, null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                f.name,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (f.exists()) Formats.size(f.length()) else f.absolutePath,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            Icons.Outlined.OpenInNew, null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Appends one received file to the LocalSend history.
 *
 * Written per file rather than per session: a five-file transfer that fails on
 * the fourth still leaves the three that did arrive in the list, which is what
 * the user is actually looking for afterwards.
 */
private fun recordReceived(context: Context, path: String, peer: String) {
    try {
        val f = File(path)
        TransferHistory.add(
            context.applicationContext,
            listOf(
                TransferRecord(
                    t = System.currentTimeMillis(),
                    sent = false,
                    name = f.name,
                    size = f.length(),
                    peer = peer,
                    path = path,
                )
            ),
        )
    } catch (e: Exception) {
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024))
}
