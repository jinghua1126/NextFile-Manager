package com.nextfile.manager.zip

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.data.FileIndexDb
import com.nextfile.manager.util.FileUtils
import com.nextfile.manager.util.Formats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Built-in zip archive manager: browse entries (folders/files), extract a single
 * entry or the whole archive. Uses java.util.zip — no extra library, no size cost.
 */
class ZipViewerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val zipPath = intent.getStringExtra("zip_path")
        setContent {
            MaterialTheme {
                ZipViewerScreen(zipPath, onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ZipViewerScreen(zipPath: String?, onBack: () -> Unit) {
    val context = LocalContext.current
    if (zipPath == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("zip_path missing") }
        return
    }
    val zipFile = remember(zipPath) { runCatching { ZipFile(zipPath) }.getOrNull() }
    // ZipFile holds a file descriptor and a map of the central directory. It was
    // never closed, so every visit leaked one until the process ran out of fds.
    DisposableEffect(zipPath) {
        onDispose { runCatching { zipFile?.close() } }
    }
    if (zipFile == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(context.getString(R.string.zip_failed))
        }
        return
    }
    val entries = remember(zipPath) { runCatching { zipFile.entries().toList() }.getOrElse { emptyList() } }
    val baseName = File(zipPath).name
    val extractRoot = remember(zipPath) { File(File(zipPath).parentFile, baseName.substringBeforeLast('.')) }

    // Current virtual directory, e.g. "docs" ("" = root, no trailing slash).
    var prefix by remember { mutableStateOf("") }
    val currentItems = entries.map { it.name.trimStart('/') }
        .filter { it.isNotEmpty() && !it.contains("..") }
        .mapNotNull {
            val rel = if (prefix.isEmpty()) it else if (it.startsWith(prefix + "/")) it.substring(prefix.length + 1) else null
            if (rel.isNullOrEmpty()) null else rel.substringBefore('/')
        }
        .distinct()

    var showProgress by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var cancelFlag = remember { AtomicBoolean(false) }
    val scope = rememberCoroutineScope()

    fun startExtract(target: File, only: String? = null) {
        showProgress = true
        cancelFlag.set(false)
        progress = 0f
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val written = extractEntries(zipFile, entries, target, only, cancelFlag) { cur, total ->
                        progress = if (total == 0) 1f else cur.toFloat() / total
                    }
                    // Every extracted file needs an index row of its own. The
                    // index used to learn about them only from the 12-hourly
                    // full scan, so a just-extracted photo/PDF was missing from
                    // the categories and from search until then. One batch, one
                    // transaction: an archive can hold thousands of entries.
                    written?.let { FileIndexDb.putAll(context, it) }
                    written != null && !cancelFlag.get()
                } catch (e: Exception) {
                    false
                }
            }
            showProgress = false
            if (cancelFlag.get()) {
                Toast.makeText(context, context.getString(R.string.zip_cancelled), Toast.LENGTH_SHORT).show()
            } else if (ok) {
                Toast.makeText(context, context.getString(R.string.zip_done), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, context.getString(R.string.zip_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (prefix.isEmpty()) baseName else "$baseName / $prefix",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null) }
                },
                actions = {
                    TextButton(onClick = { startExtract(extractRoot) }) {
                        Text(context.getString(R.string.zip_extract_all))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (currentItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(context.getString(R.string.zip_empty))
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    if (prefix.isNotEmpty()) {
                        item {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val idx = prefix.lastIndexOf('/')
                                        prefix = if (idx < 0) "" else prefix.substring(0, idx)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(context.getString(R.string.action_up))
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))
                        }
                    }
                    items(currentItems) { name ->
                        val full = if (prefix.isEmpty()) name else "$prefix/$name"
                        val isDir = entries.any { it.name.trimStart('/').startsWith(full + "/") }
                        var menuOpen by remember(full) { mutableStateOf(false) }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (isDir) prefix = full
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (isDir) Icons.Outlined.Folder else Icons.Outlined.InsertDriveFile,
                                null,
                                tint = if (isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!isDir) {
                                    val size = entries.filter { it.name.trimStart('/') == full }.sumOf { it.size }
                                    Text(
                                        Formats.size(size),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (!isDir) {
                                Box {
                                    IconButton(onClick = { menuOpen = true }) {
                                        Icon(Icons.Outlined.MoreVert, null)
                                    }
                                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                        DropdownMenuItem(
                                            text = { Text(context.getString(R.string.zip_extract)) },
                                            onClick = {
                                                menuOpen = false
                                                startExtract(extractRoot, only = full)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))
                    }
                }
            }
        }
    }

    if (showProgress) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text(context.getString(R.string.zip_extracting)) },
            text = {
                Column {
                    Text(context.getString(R.string.zip_extract_all))
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(onClick = { cancelFlag.set(true) }) {
                    Text(context.getString(R.string.transfer_cancel))
                }
            },
        )
    }
}

/** Extracts entries (optionally only those under [only]) to [target]; cancels on
 *  flag; strips zip-slip paths. Returns the files actually written (null when
 *  cancelled), so the caller can put exactly those rows into the file index. */
private fun extractEntries(
    zip: ZipFile,
    entries: List<ZipEntry>,
    target: File,
    only: String?,
    cancelFlag: AtomicBoolean,
    onProgress: (cur: Int, total: Int) -> Unit,
): List<File>? {
    val work = entries.filter {
        only == null || it.name.trimStart('/').startsWith(only + "/") || it.name.trimStart('/') == only
    }
    target.mkdirs()
    val written = ArrayList<File>(work.size)
    // `..` was rejected by substring, which also dropped legitimate names such
    // as `a..b.txt`; what matters is whether the resolved path stays inside.
    val rootPath = try { target.canonicalPath } catch (e: Exception) { target.absolutePath }
    var done = 0
    for (e in work) {
        if (cancelFlag.get()) return null
        val name = e.name.trimStart('/')
        if (name.isEmpty()) continue
        val raw = File(target, name)
        val inside = try {
            raw.canonicalPath == rootPath || raw.canonicalPath.startsWith(rootPath + File.separator)
        } catch (ex: Exception) {
            false
        }
        if (!inside) continue
        if (e.isDirectory) {
            raw.mkdirs()
        } else {
            raw.parentFile?.mkdirs()
            // Never clobber a file that is already there: extracting the same
            // archive twice used to truncate whatever the destination held,
            // with no prompt and no way back.
            val parent = raw.parentFile
            val out = if (raw.exists() && parent != null) {
                File(parent, FileUtils.uniqueName(parent, raw.name))
            } else raw
            zip.getInputStream(e).use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            written.add(out)
        }
        done++
        onProgress(done, work.size)
    }
    return written
}
