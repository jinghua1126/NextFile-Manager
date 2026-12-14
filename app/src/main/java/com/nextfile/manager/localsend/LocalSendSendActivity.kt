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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.TransferNotifier
import kotlinx.coroutines.launch
import java.io.File

/** Sends the selected files to a LocalSend peer found on the local network. */
class LocalSendSendActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val paths = intent.getStringArrayExtra(EXTRA_PATHS)?.toList() ?: emptyList()
        val uris = intent.getParcelableArrayExtra(EXTRA_URIS)
            ?.filterIsInstance<android.net.Uri>()
            ?: emptyList()
        val files = ArrayList<LocalSendCore.SendFile>()
        // Folders used to be dropped here (`filter { File(it).isFile }`), which
        // is why picking a folder answered "没有可发送的文件". The protocol only
        // moves files, so a folder is expanded into the files it contains.
        val truncated = expand(paths, files)
        // Documents from the system picker: no path, but a name/size/mime pair
        // that the protocol needs, so resolve them once here.
        uris.forEach { uri -> describe(uri)?.let { files.add(it) } }
        if (files.isEmpty()) {
            Toast.makeText(this, R.string.ls_no_files, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (truncated) {
            Toast.makeText(
                this,
                getString(R.string.ls_too_many_files, LocalSendSendActivity.MAX_FILES),
                Toast.LENGTH_LONG,
            ).show()
        }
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
                    SendContent(files)
                }
            }
        }
    }

    /**
     * Flat file list for the protocol, folders included.
     *
     * Directories are walked here instead of being filtered out: the user picks
     * a folder, not its 300 files. Every file carries its path relative to the
     * picked folder's parent, so our receiver rebuilds the tree, while peers
     * that only read `fileName` still receive all of them (flat, with the usual
     * "(1)" suffixes on name clashes).
     *
     * @return true when the [MAX_FILES] guard cut the list short.
     */
    private fun expand(paths: List<String>, out: MutableList<LocalSendCore.SendFile>): Boolean {
        var truncated = false
        for (p in paths) {
            val f = File(p)
            if (f.isFile) {
                if (out.size >= MAX_FILES) {
                    truncated = true
                    break
                }
                out.add(LocalSendCore.SendFile(f.absolutePath, f.length(), name = f.name))
            } else if (f.isDirectory) {
                if (walk(f, f.parentFile?.absolutePath ?: f.absolutePath, out, 0)) truncated = true
            }
        }
        return truncated
    }

    /** @return true when the walk stopped at a guard instead of finishing. */
    private fun walk(
        dir: File,
        base: String,
        out: MutableList<LocalSendCore.SendFile>,
        depth: Int,
    ): Boolean {
        if (depth > MAX_DEPTH) return true
        val kids = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return false
        for (f in kids) {
            if (out.size >= MAX_FILES) return true
            if (f.isDirectory) {
                if (walk(f, base, out, depth + 1)) return true
            } else if (f.isFile) {
                // "/a/b/c.jpg" with base "/a" -> "b/c.jpg"
                val rel = f.absolutePath.removePrefix("$base/")
                out.add(
                    LocalSendCore.SendFile(
                        path = f.absolutePath,
                        size = f.length(),
                        name = f.name,
                        relPath = rel,
                    )
                )
            }
        }
        return false
    }

    /**
     * Reads the metadata the protocol needs from a SAF document. Returns null
     * when the provider gives us nothing usable, so one broken pick cannot stop
     * the rest of the batch.
     */
    private fun describe(uri: android.net.Uri): LocalSendCore.SendFile? {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.takeIf { it.isNotBlank() }?.let { name = it }
                    val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (_: Throwable) {
        }
        if (size <= 0) {
            size = try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Throwable) {
                -1L
            }
        }
        if (size < 0) size = 0
        val mime = try {
            contentResolver.getType(uri) ?: ""
        } catch (_: Throwable) {
            ""
        }
        return LocalSendCore.SendFile(
            path = "",
            size = size,
            name = name,
            mime = mime,
            uri = uri,
        )
    }

    companion object {
        private const val EXTRA_PATHS = "nf_paths"
        private const val EXTRA_URIS = "nf_uris"

        /** Guards against a 100k-file directory turning the send screen into a stall. */
        const val MAX_FILES = 20000
        private const val MAX_DEPTH = 32

        fun intent(context: Context, paths: Array<String>): Intent =
            Intent(context, LocalSendSendActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_PATHS, paths)
            }

        /** Same screen, but fed with SAF documents (system file picker). */
        fun intentForUris(context: Context, uris: List<android.net.Uri>): Intent =
            Intent(context, LocalSendSendActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_URIS, uris.toTypedArray())
            }

        /**
         * Launched for result by the pages that own a selection.
         *
         * Deliberately without FLAG_ACTIVITY_NEW_TASK: an intent started for
         * result has to stay in the caller's task, otherwise Android answers
         * RESULT_CANCELED straight away and the caller can never tell a
         * finished transfer from a cancelled one.
         */
        fun intentForResult(context: Context, paths: Array<String>): Intent =
            Intent(context, LocalSendSendActivity::class.java).apply {
                putExtra(EXTRA_PATHS, paths)
            }
    }
}

@Composable
private fun SendContent(files: List<LocalSendCore.SendFile>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val name = remember { Preferences.lsName(context) }
    val port = remember { Preferences.lsPort(context) }

    var devices by remember { mutableStateOf(listOf<LocalSendCore.DeviceInfo>()) }
    var scanning by remember { mutableStateOf(false) }
    var sendingTo by remember { mutableStateOf<String?>(null) }
    var doneCount by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    // Set once a batch has been accepted and uploaded. The file list used to
    // keep saying "N file(s) to send" forever, which after a successful transfer
    // reads like the files are still queued.
    var sentOk by remember { mutableStateOf(false) }
    // Byte-level progress. The old bar advanced once per finished file, which
    // looks frozen while a single 2 GB video is uploading.
    var sentBytes by remember { mutableLongStateOf(0L) }
    var allBytes by remember { mutableLongStateOf(0L) }
    var currentName by remember { mutableStateOf("") }
    var currentNo by remember { mutableIntStateOf(0) }
    var speedBps by remember { mutableLongStateOf(0L) }
    // [lastTickMs, lastBytes] for the speed estimate; mutated from the main thread.
    val meter = remember { longArrayOf(0L, 0L) }

    // Discovery callbacks arrive on the multicast listener / HTTP threads, so
    // every UI mutation is marshalled onto the main looper.
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun addDevice(d: LocalSendCore.DeviceInfo) {
        main.post {
            // `scanning` is deliberately *not* cleared here. It used to be, so
            // the spinner stopped at the first answer while the scan still had
            // ten seconds of probing left — and because the scan itself was
            // guarded by a Mutex taken at the top, the button had become
            // clickable again and every tap was silently dropped. That is the
            // "a device shows up, then Scan does nothing" report.
            // Identity, not address: the same phone keeps its fingerprint when
            // DHCP moves it, and the same IP can belong to a different phone
            // tomorrow. Peers that never send a fingerprint (plain-HTTP ones)
            // still fall back to the IP, so neither case piles up duplicates.
            devices = (devices.filter { old ->
                old.ip != d.ip &&
                    !(d.fingerprint.isNotEmpty() && old.fingerprint == d.fingerprint)
            } + d).sortedBy { it.name.lowercase() }
        }
    }

    // Official LocalSend discovery: UDP multicast (224.0.0.167:53317) + HTTP
    // register handshake. Sockets are bound on Dispatchers.IO — creating them
    // on the main thread throws NetworkOnMainThreadException on Android.
    val peer = remember {
        LocalSendMulticast.Peer(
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
            onDevice = { d -> addDevice(d) },
            serveRegister = true,
        )
    }

    // Three discovery channels, in order of cost:
    //   1) multicast announce (official fast path)
    //   2) unicast/broadcast sweep of the /24 with the same announce payload
    //      (works when the AP filters multicast)
    //   3) HTTP POST /register probe of the /24 (works when UDP is filtered)
    //
    // Scanning is guarded by a *generation* rather than a lock. The lock made a
    // second tap a silent no-op while a scan was in flight, and a scan stays in
    // flight for as long as the slowest channel takes; a generation lets a new
    // tap cancel the previous run at its next checkpoint and start over.
    val scanGen = remember { intArrayOf(0) }

    suspend fun discover() {
        val gen = ++scanGen[0]
        scanning = true
        try {
            // Keep the earlier socket/bind lines: they are the most useful part.
            LocalSendMulticast.note("---- scan ----")
            // Network state first: no Wi-Fi transport means no LAN at all.
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as android.net.ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                LocalSendMulticast.note(
                    "net: wifi=${caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)} " +
                        "cell=${caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)} " +
                        "vpn=${caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)}"
                )
            } catch (e: Exception) {
                LocalSendMulticast.note("net: unknown")
            }
            peer.selfTest()
            // Fast channels first: one datagram out, one sweep of the /24. A
            // peer that is already listening answers in a few tens of ms, so
            // this is the part the spinner should be timing.
            peer.sendAnnounceOnce()
            val swept = peer.sweep()
            LocalSendMulticast.note("sweep sent $swept")
            if (devices.isEmpty()) {
                // Sockets may have been bound before the interface had an
                // address. Rebinding costs nothing and rescues that case
                // without waiting for a network callback that never comes.
                LocalSendMulticast.rebuildNow()
            }
            kotlinx.coroutines.delay(500)
            if (gen != scanGen[0]) return
            // A rebind can fail (the port is taken, or the interface still has
            // no address). Every send is a no-op from then on, so say why
            // instead of silently finding nothing for the rest of the scan.
            if (!LocalSendMulticast.isReady() && LocalSendMulticast.lastError.isNotEmpty()) {
                Toast.makeText(
                    context,
                    context.getString(R.string.ls_multicast_fail) + "\n" +
                        LocalSendMulticast.lastError,
                    Toast.LENGTH_LONG,
                ).show()
                return
            }
            // Everything from here is the slow channel (three announce rounds,
            // then 254 HTTP probes). The spinner stops now so the button is
            // usable again; results keep arriving and are appended as they
            // land, and a new tap cancels this run through `scanGen`.
            scanning = false
            scope.launch { peer.announce() }
            LocalSendMulticast.scanSubnet(stop = { gen != scanGen[0] }) { d -> addDevice(d) }
            if (gen != scanGen[0]) return
            kotlinx.coroutines.delay(400)
            if (gen != scanGen[0]) return
            LocalSendMulticast.note("found ${devices.size} device(s)")
            if (devices.isEmpty()) {
                Toast.makeText(context, R.string.ls_no_devices, Toast.LENGTH_SHORT).show()
            }
        } finally {
            // Only the run that is still current may clear the spinner: a stale
            // scan finishing late must not cancel the one that replaced it.
            if (gen == scanGen[0]) scanning = false
        }
    }

    LaunchedEffect(Unit) {
        if (!peer.start(context)) {
            // Surface the actual socket error so failures are diagnosable
            // without a logcat session.
            val detail = LocalSendMulticast.lastError
            val msg = buildString {
                append(context.getString(R.string.ls_multicast_fail))
                if (detail.isNotEmpty()) append("\n").append(detail)
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        // Show LAN devices without requiring a tap on "Scan".
        discover()
        // Official apps re-announce every ~5 s; keep doing the same so peers
        // keep us in their list and newly started peers show up on their own.
        while (true) {
            kotlinx.coroutines.delay(5000)
            peer.announce()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            // Closing sockets also goes through the network stack: keep it off
            // the UI thread so leaving the screen cannot trip StrictMode.
            Thread { peer.stop() }.start()
        }
    }

    fun scan() {
        scope.launch { discover() }
    }

    /** Updates the bar at most ~8 times/s and smooths the speed reading. */
    fun pushBytes(abs: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        val dt = now - meter[0]
        if (meter[0] != 0L && dt < 120) return
        val delta = abs - meter[1]
        if (dt > 0 && delta >= 0) {
            val inst = delta * 1000 / dt
            speedBps = if (speedBps <= 0) inst else (speedBps * 2 + inst) / 3
        }
        meter[0] = now
        meter[1] = abs
        sentBytes = abs
        // Same numbers in the notification shade, so leaving the screen (or
        // taking a call) does not hide a long upload's progress.
        TransferNotifier.progress(
            context,
            context.getString(R.string.transfer_sending),
            currentName,
            abs,
            allBytes,
        )
    }

    fun send(device: LocalSendCore.DeviceInfo) {
        scope.launch {
            sendingTo = device.name
            doneCount = 0
            failed = false
            sentOk = false
            sentBytes = 0L
            speedBps = 0L
            currentName = ""
            currentNo = 0
            meter[0] = 0L
            meter[1] = 0L
            allBytes = files.sumOf { if (it.size > 0) it.size else 0L }
            // No card yet: preparing is a handshake, nothing is being sent,
            // and a peer that never accepts left "正在发送" in the shade with no
            // bytes moving. The card starts with the upload below.
            var baseBytes = 0L
            var stage = "prepare"
            // Sent files are deliberately *not* recorded. The history page
            // mirrors the official app, which only lists what this device
            // received: a file that was sent still exists on the phone, so a
            // row for it would be an entry that opens nothing new, while the
            // one thing worth finding again — something a peer handed over —
            // stays in one place.
            try {
                val sendFiles = files
                var target = device
                val session = try {
                    LocalSendCore.prepare(target, port, name, sendFiles)
                } catch (e: Exception) {
                    // A peer can announce https while rejecting our TLS
                    // handshake. Retry once in clear text before failing, and
                    // record which stage broke so the panel shows it.
                    if (target.protocol == "https" && e is java.io.IOException) {
                        LocalSendMulticast.note(
                            "https prepare failed: ${e.javaClass.simpleName}: ${e.message}"
                        )
                        target = target.copy(protocol = "http")
                        stage = "prepare(http)"
                        LocalSendCore.prepare(target, port, name, sendFiles)
                    } else {
                        throw e
                    }
                }
                LocalSendMulticast.note(
                    "prepare ok (${target.protocol}) session=${session.sessionId} files=${sendFiles.size}"
                )
                stage = "upload"
                // Accepted by the peer and about to push bytes: this is the
                // moment "正在发送" becomes true.
                TransferNotifier.start(
                    context,
                    context.getString(R.string.transfer_sending),
                    sendFiles.firstOrNull()?.name ?: device.name,
                    allBytes,
                )
                sendFiles.forEachIndexed { i, f ->
                    val fileId = i.toString()
                    val tk = session.fileTokens[fileId] ?: session.token
                    currentName = f.name
                    currentNo = i + 1
                    val start = baseBytes
                    LocalSendCore.uploadFile(
                        target, session.sessionId, fileId, tk, f, context.contentResolver,
                    ) { sent, _ ->
                        // Called on the OkHttp writing thread: hop to the UI.
                        val abs = start + sent
                        main.post { pushBytes(abs) }
                    }
                    baseBytes += if (f.size > 0) f.size else 0L
                    doneCount++
                }
                sentBytes = allBytes
                // The list below is what was sent, not what is queued: it is
                // shown for the rest of the session, so its heading has to say
                // so or the screen keeps claiming there is something to send.
                sentOk = true
                // Tell the caller the batch really went out. The pages that
                // launched this screen for result only drop their selection
                // when this is set, so backing out without sending keeps it.
                (context as? android.app.Activity)?.setResult(android.app.Activity.RESULT_OK)
                Toast.makeText(
                    context,
                    context.getString(R.string.ls_send_done, doneCount),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (e: Exception) {
                failed = true
                LocalSendMulticast.note(
                    "send failed at $stage: ${e.javaClass.simpleName}: ${e.message}"
                )
                Toast.makeText(context, describeError(context, e), Toast.LENGTH_LONG).show()
            }
            TransferNotifier.finish(context)
            sendingTo = null
        }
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
                Text(stringResource(R.string.ls_send_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    "$name · ${LocalSendCore.ownIp()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = { scan() }, enabled = !scanning && sendingTo == null) {
                if (scanning) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(R.string.ls_scan))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

        // Live transfer panel: who, which file, how many bytes, how fast. Shown
        // while a transfer is running (or has just failed), so the screen is not
        // just a static list that gives no feedback until the toast at the end.
        val target = sendingTo
        if (target != null) {
            val frac = when {
                allBytes > 0L -> (sentBytes.toFloat() / allBytes).coerceIn(0f, 1f)
                files.isNotEmpty() -> (doneCount.toFloat() / files.size).coerceIn(0f, 1f)
                else -> 0f
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (failed) stringResource(R.string.ls_failed)
                        else stringResource(R.string.ls_sending_to, target),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (failed) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (allBytes > 0L) {
                        Text(
                            stringResource(
                                R.string.ls_bytes_progress,
                                Formats.size(sentBytes),
                                Formats.size(allBytes),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (currentName.isNotEmpty()) {
                    Text(
                        stringResource(R.string.ls_progress, currentNo, files.size) +
                            " · " + currentName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                )
                if (!failed && speedBps > 0L) {
                    Text(
                        stringResource(R.string.ls_transfer_speed, Formats.size(speedBps)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
        }

        // Files being sent
        Text(
            if (sentOk) stringResource(R.string.ls_files_sent, files.size)
            else stringResource(R.string.ls_files_to_send, files.size),
            style = MaterialTheme.typography.labelMedium,
            color = if (sentOk) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        LazyColumn(Modifier.weight(1f)) {
            items(files) { f ->
                // Inside an expanded folder the relative path is what tells two
                // "IMG_0001.jpg" apart, so prefer it over the bare file name.
                Text(
                    f.relPath.ifEmpty { f.name },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    maxLines = 1,
                    color = if (sentOk) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

        if (devices.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.ls_no_devices_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(devices, key = { it.ip + ":" + it.port }) { device ->
                    DeviceCard(
                        device = device,
                        target = sendingTo == device.name,
                        failed = failed,
                        doneCount = doneCount,
                        total = files.size,
                        allBytes = allBytes,
                        sentBytes = sentBytes,
                        enabled = sendingTo == null,
                        onClick = { send(device) },
                    )
                }
            }
        }
    }
}

/** One device row: name, address, and the live progress of a transfer to it. */
@Composable
private fun DeviceCard(
    device: LocalSendCore.DeviceInfo,
    target: Boolean,
    failed: Boolean,
    doneCount: Int,
    total: Int,
    allBytes: Long,
    sentBytes: Long,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .padding(horizontal = 12.dp, vertical = 3.dp)
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Outlined.PhoneAndroid,
                null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    device.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${device.ip}:${device.port}" +
                        if (device.protocol == "https") " · HTTPS" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (target) {
                Column(horizontalAlignment = Alignment.End) {
                    if (failed) {
                        Text(
                            stringResource(R.string.ls_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    } else {
                        Text(
                            stringResource(R.string.ls_progress, doneCount, total),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    LinearProgressIndicator(
                        progress = {
                            if (allBytes > 0L) {
                                (sentBytes.toFloat() / allBytes).coerceIn(0f, 1f)
                            } else if (total > 0) {
                                doneCount.toFloat() / total
                            } else {
                                0f
                            }
                        },
                        Modifier.width(90.dp).height(4.dp),
                    )
                }
            }
        }
    }
}

/** Maps transport / protocol failures to something the user can act on. */
private fun describeError(context: Context, e: Throwable): String = when (e) {
    is LocalSendCore.LocalSendHttpException -> when (e.code) {
        401 -> context.getString(R.string.ls_err_pin)
        403 -> context.getString(R.string.ls_err_rejected)
        409, 429 -> context.getString(R.string.ls_err_busy)
        422 -> context.getString(R.string.ls_err_checksum)
        else -> context.getString(R.string.ls_send_failed, "HTTP ${e.code} (${e.stage})")
    }
    else -> context.getString(R.string.ls_send_failed, e.message ?: e.javaClass.simpleName)
}
