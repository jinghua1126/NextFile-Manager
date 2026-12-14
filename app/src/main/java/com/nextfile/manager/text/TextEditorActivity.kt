package com.nextfile.manager.text

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.nextfile.manager.BaseActivity
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.ui.NextFileTheme
import com.nextfile.manager.ui.PanePalette
import com.nextfile.manager.ui.paneBar
import com.nextfile.manager.ui.paneHairline
import com.nextfile.manager.ui.paneSurface
import com.nextfile.manager.util.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * What kind of preview (if any) a text file supports.
 *
 * [CODE] is source: its preview is the highlighted, read-only render from
 * [CodePreview] rather than a document render.
 */
enum class DocKind { PLAIN, MARKDOWN, HTML, CODE }

/**
 * Built-in text / code viewer & editor.
 *
 * Reads UTF-8 (BOM aware) with GBK fallback and writes back the same way; files
 * larger than [READONLY_LIMIT] are view-only. Markdown and HTML additionally
 * ship a rendered preview: Markdown through the in-app renderer, HTML through a
 * real WebView (so CSS, JS, images and relative resources behave exactly like a
 * browser). Both toggle with the same button, and the editor's text size can be
 * pinched — in edit mode only, so preview scrolling is never hijacked.
 */
class TextEditorActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH)
        var file = path?.let { File(it) }
        var viewTemp = false
        if ((file == null || !file.isFile) && intent.action == Intent.ACTION_VIEW) {
            val resolved = resolveViewFile(intent)
            if (resolved != null) {
                file = resolved
                viewTemp = true
            }
        }
        if (file == null || !file.isFile) {
            finish()
            return
        }
        val opened = file
        val title = opened.name
        val readOnly = viewTemp || opened.length() > READONLY_LIMIT
        val kind = docKindOf(title)
        // Every text kind (txt / md / html) now opens straight into the editor.
        // Preview is one tap away (toolbar button, or the row menu's "preview"
        // item, which passes EXTRA_PREVIEW=true); opening a page rendered by
        // default made the toolbar's edit/preview state read as "I cannot edit
        // this file".
        val previewDefault = intent.getBooleanExtra(EXTRA_PREVIEW, false)
        val findTerm = intent.getStringExtra(EXTRA_FIND)
        val findLine = intent.getIntExtra(EXTRA_LINE, 0)

        setContent {
            NextFileTheme(
                accentId = Preferences.themeColor(this),
                modeKey = Preferences.themeMode(this),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(paneSurface(0))
                ) {
                    TextEditorContent(
                        file = opened,
                        title = title,
                        readOnly = readOnly,
                        kind = kind,
                        startPreview = previewDefault,
                        initialFind = findTerm,
                        initialLine = findLine,
                        onBack = { finish() },
                    )
                }
            }
        }
    }

    companion object {
        const val EXTRA_PATH = "nf_path"
        const val EXTRA_PREVIEW = "nf_preview"

        /** A term (or pattern source) to jump to after loading — used by the
         *  full-text search results, so a hit opens on its matching line. */
        const val EXTRA_FIND = "nf_find"

        /** 1-based line to place the caret on, for hits a literal term cannot
         *  reproduce (regular-expression results). */
        const val EXTRA_LINE = "nf_line"
        const val READONLY_LIMIT = 2 * 1024 * 1024L

        /** Pinch-to-zoom bounds for the editor text size, in sp. */
        const val MIN_FONT_SP = 9f
        const val MAX_FONT_SP = 30f

        private val MARKDOWN_EXTS = setOf("md", "markdown", "mdown", "mkd")
        private val HTML_EXTS = setOf("html", "htm", "xhtml")

        fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

        fun isMarkdownFile(name: String): Boolean = MARKDOWN_EXTS.contains(extOf(name))

        fun isHtmlFile(name: String): Boolean = HTML_EXTS.contains(extOf(name))

        /**
         * Source files that are neither Markdown nor HTML get the code preview.
         *
         * The extension list lives in [FileUtils.codeExt] so the editor and the
         * "代码" category can never drift apart: anything the category calls
         * code opens here with highlighting, anything else stays plain text.
         */
        fun isCodeFile(name: String): Boolean {
            val ext = extOf(name)
            // `ts` is listed here but not in FileUtils.codeExt: the category
            // list (and its type) must keep treating .ts as video, because the
            // overwhelming majority of them are MPEG streams. Opening one that
            // sniffed as text still deserves highlighting, which is this line.
            return ext !in MARKDOWN_EXTS && (ext in FileUtils.codeExt || ext == "ts")
        }

        fun docKindOf(name: String): DocKind = when {
            isMarkdownFile(name) -> DocKind.MARKDOWN
            isHtmlFile(name) -> DocKind.HTML
            isCodeFile(name) -> DocKind.CODE
            else -> DocKind.PLAIN
        }

        fun intent(
            context: Context,
            path: String,
            preview: Boolean? = null,
            find: String? = null,
            line: Int = 0,
        ): Intent =
            Intent(context, TextEditorActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_PATH, path)
                if (preview != null) putExtra(EXTRA_PREVIEW, preview)
                if (!find.isNullOrBlank()) putExtra(EXTRA_FIND, find)
                if (line > 0) putExtra(EXTRA_LINE, line)
            }
    }

    /**
     * Resolves an ACTION_VIEW uri to a local file: file:// is used directly,
     * content:// is copied into a temp cache file (read-only view).
     */
    private fun resolveViewFile(intent: Intent): File? {
        return try {
            val uri = intent.data ?: return null
            when (uri.scheme) {
                "file" -> {
                    val p = uri.path ?: return null
                    File(p).takeIf { it.isFile }
                }
                "content" -> {
                    val name = intent.getStringExtra(Intent.EXTRA_TITLE)
                        ?: uri.lastPathSegment?.substringAfterLast('/')
                        ?: "view.md"
                    val tmp = File(cacheDir, "view_${System.currentTimeMillis()}_$name")
                    contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out) }
                    }
                    tmp.takeIf { it.isFile && it.length() > 0 }
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * How much of a file is read into memory. 4 MB of text becomes an 8 MB String,
 * and highlighting is already off past 200k chars, so this is the point past
 * which more bytes buy nothing but an OOM risk.
 */
private const val MAX_READ_BYTES = 4L * 1024 * 1024

private class Loaded(
    val text: String,
    val charset: String,
    val withBom: Boolean,
    /** Only the head of an oversized file was read; the tail is not loaded. */
    val truncated: Boolean = false,
)

/**
 * Reads a file as text, deciding the encoding by actually validating it.
 *
 * The old code asked `try { body.toString(Charsets.UTF_8) } catch { … GBK … }`,
 * which can never fall through: `String(bytes, charset)` does not throw on
 * invalid input, it replaces every bad byte with U+FFFD. So the GBK branch was
 * dead and every Windows-authored (GBK/GB18030) file opened as mojibake. Here
 * the first candidate is decoded with a *reporting* decoder — that one does
 * fail — which is what makes the fallback real.
 *
 * The read is capped at [MAX_READ_BYTES]: `readBytes()` on a 300 MB log is an
 * OutOfMemoryError the caller could only report as "打开失败", with no hint
 * that the size was the problem.
 */
private fun loadFile(file: File): Loaded {
    val total = file.length()
    val truncated = total > MAX_READ_BYTES
    val bytes = if (truncated) readHead(file, MAX_READ_BYTES) else file.readBytes()
    // UTF-16 first: Notepad's "Unicode" option. Without this every other byte
    // is 0x00, the strict UTF-8 pass fails, and the GBK fallback then decodes
    // the whole file into mojibake — which used to be written back on save.
    if (bytes.size >= 2) {
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            val body16 = bytes.copyOfRange(2, bytes.size)
            return Loaded(
                strictDecode(body16, Charsets.UTF_16LE) ?: String(body16, Charsets.UTF_16LE),
                "UTF-16LE", true, truncated,
            )
        }
        if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            val body16 = bytes.copyOfRange(2, bytes.size)
            return Loaded(
                strictDecode(body16, Charsets.UTF_16BE) ?: String(body16, Charsets.UTF_16BE),
                "UTF-16BE", true, truncated,
            )
        }
    }
    val withBom = bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
    val body = if (withBom) bytes.copyOfRange(3, bytes.size) else bytes
    strictDecode(body, Charsets.UTF_8)?.let { return Loaded(it, "UTF-8", withBom, truncated) }
    if (truncated) {
        // The cut may have split a multi-byte character, which makes a valid
        // UTF-8 file fail validation. Only the very last glyph is affected, so
        // the lenient decode is the right answer here — the GBK guess is not.
        return Loaded(String(body, Charsets.UTF_8), "UTF-8", withBom, true)
    }
    // Windows-authored files: GBK (a superset of GB2312, covers GB18030 text
    // in practice for this purpose). Lenient on the tail for the same reason.
    val gbk = java.nio.charset.Charset.forName("GBK")
    return Loaded(strictDecode(body, gbk) ?: String(body, gbk), "GBK", withBom, false)
}

/**
 * Reads at most [limit] bytes from the head of [file].
 *
 * Failures propagate on purpose: an unreadable file must end up in the
 * "could not open" state, not look like an empty one. Catching here would turn
 * a permission error into a blank editor, with no hint about what happened.
 */
private fun readHead(file: File, limit: Long): ByteArray {
    java.io.FileInputStream(file).use { input ->
        val buf = ByteArray(limit.toInt())
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n <= 0) break
            off += n
        }
        return if (off == buf.size) buf else buf.copyOf(off)
    }
}

/** Decodes strictly: returns null when [bytes] are not valid in [charset]. */
private fun strictDecode(bytes: ByteArray, charset: java.nio.charset.Charset): String? = try {
    charset.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes))
        .toString()
} catch (e: Exception) {
    null
}

/**
 * Writes [text] back in the encoding the file was read with.
 *
 * This used to always encode UTF-8, so editing one character of a GBK file (a
 * Windows-authored .txt, a .bat, a Chinese .srt) turned the whole file into
 * something every other program on the machine read as mojibake. The BOM is
 * reproduced for the same reason.
 *
 * The write goes through a sibling temp file: `writeBytes` truncates the target
 * first, so a failure half-way through (disk full) left neither the old nor the
 * new content.
 */
private fun saveFile(file: File, text: String, loaded: Loaded): Boolean {
    val parent = file.parentFile ?: return false
    return try {
        val charset = when (loaded.charset) {
            "GBK" -> java.nio.charset.Charset.forName("GBK")
            "UTF-16LE" -> Charsets.UTF_16LE
            "UTF-16BE" -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        val body = text.toByteArray(charset)
        val out = if (!loaded.withBom) body else when (loaded.charset) {
            "UTF-16LE" -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + body
            "UTF-16BE" -> byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + body
            else -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + body
        }
        val tmp = File(parent, file.name + ".nftmp")
        try {
            tmp.writeBytes(out)
            if (tmp.renameTo(file)) {
                true
            } else {
                tmp.delete()
                false
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    } catch (e: Exception) {
        false
    }
}

@Composable
private fun TextEditorContent(
    file: File,
    title: String,
    readOnly: Boolean,
    kind: DocKind,
    startPreview: Boolean,
    initialFind: String? = null,
    initialLine: Int = 0,
    onBack: () -> Unit,
) {
    // TextFieldValue (not String) so a search hit can move the selection, which
    // is also what scrolls the field to the match.
    var field by remember { mutableStateOf(TextFieldValue("")) }
    val text = field.text
    var loaded by remember { mutableStateOf<Loaded?>(null) }
    var loadError by remember { mutableStateOf(false) }
    var dirty by remember { mutableStateOf(false) }
    val canPreview = kind != DocKind.PLAIN
    var preview by remember { mutableStateOf(startPreview && canPreview) }
    val context = LocalContext.current
    var fontSize by remember { mutableStateOf(Preferences.editorFontSize(context)) }
    var zoomTick by remember { mutableStateOf(0) }
    var showZoom by remember { mutableStateOf(false) }
    // ---- In-file search ----
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var matchIndex by remember { mutableStateOf(0) }
    val matches = remember(text, query) { findAll(text, query) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(file) {
        val r = withContext(Dispatchers.IO) {
            try {
                loadFile(file)
            } catch (e: Exception) {
                null
            }
        }
        if (r != null) {
            field = TextFieldValue(r.text)
            loaded = r
        } else {
            loadError = true
        }
    }

    // Opening the bar focuses it; typing jumps to the first hit right away.
    LaunchedEffect(searchOpen) {
        if (searchOpen) focusRequester.requestFocus()
    }
    LaunchedEffect(query, searchOpen) {
        if (!searchOpen || query.isEmpty()) return@LaunchedEffect
        val first = matches.firstOrNull() ?: return@LaunchedEffect
        matchIndex = 0
        field = field.copy(selection = TextRange(first.first, first.last + 1))
    }

    // Coming from a full-text search hit: select the first match once the file
    // is loaded. The find bar stays closed on purpose — the user came here to
    // read the line, not to search again, and a keyboard would cover it. The
    // term is still in the field, so the counter is right there when they open
    // the bar.
    var pendingFind by remember(file) { mutableStateOf(initialFind?.takeIf { it.isNotBlank() }) }
    LaunchedEffect(pendingFind, text) {
        val q = pendingFind ?: return@LaunchedEffect
        if (text.isEmpty()) return@LaunchedEffect
        pendingFind = null
        query = q
        val first = findAll(text, q).firstOrNull()
        if (first != null) {
            matchIndex = 0
            field = field.copy(selection = TextRange(first.first, first.last + 1))
        } else if (initialLine > 1) {
            // The term came from a hit that this literal search cannot repeat
            // (a regex, or a match the snippet flattened), so it does not match
            // literally here: fall back to the line number.
            field = field.copy(selection = TextRange(caretForLine(text, initialLine)))
        }
    }

    // Regular-expression hits cannot be re-found by a literal term, so those
    // results carry a line number instead: put the caret at that line's start.
    var pendingLine by remember(file) {
        mutableStateOf(if (initialFind.isNullOrBlank() && initialLine > 1) initialLine else 0)
    }
    LaunchedEffect(pendingLine, text) {
        val ln = pendingLine
        if (ln <= 0 || text.isEmpty()) return@LaunchedEffect
        pendingLine = 0
        field = field.copy(selection = TextRange(caretForLine(text, ln)))
    }

    /** Moves to the next/previous hit; wraps around at both ends. */
    fun jump(step: Int) {
        if (matches.isEmpty()) return
        val next = ((matchIndex + step) % matches.size + matches.size) % matches.size
        matchIndex = next
        val r = matches[next]
        field = field.copy(selection = TextRange(r.first, r.last + 1))
    }

    // The size chip fades out by itself shortly after the last pinch update.
    LaunchedEffect(zoomTick) {
        if (zoomTick > 0) {
            showZoom = true
            delay(900)
            showZoom = false
        }
    }

    // Unsaved-changes guard. `dirty` used to control nothing but the save
    // button: pressing back after an edit finished the activity and threw the
    // buffer away without a word.
    var confirmExit by remember { mutableStateOf(false) }

    /** Saves the buffer; [after] runs with the outcome once the write is done. */
    fun saveNow(after: ((Boolean) -> Unit)? = null) {
        val l = loaded ?: return
        val body = text
        scope.launch {
            val ok = withContext(Dispatchers.IO) { saveFile(file, body, l) }
            // The file keeps its path but changes size and mtime; without an
            // index row update a save was invisible to the categories and the
            // name search until the next full scan.
            if (ok) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        com.nextfile.manager.data.FileIndexDb.putTree(context, file)
                    }
                }
            }
            // A failed write leaves the buffer dirty on purpose: clearing it
            // greys out the save button, so the only way to retry would be to
            // type another character.
            dirty = !ok
            Toast.makeText(
                context,
                context.getString(if (ok) R.string.msg_saved else R.string.msg_save_failed),
                Toast.LENGTH_SHORT,
            ).show()
            after?.invoke(ok)
        }
    }

    fun requestExit() {
        if (dirty) confirmExit = true else onBack()
    }

    BackHandler { requestExit() }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(paneBar(0))
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { requestExit() }) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.action_up),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                )
                val l = loaded
                val meta = buildString {
                    append(if (l != null) l.charset else "")
                    if (l?.withBom == true) append(" (BOM)")
                    if (isNotEmpty()) append(" · ")
                    append(
                        if (readOnly) stringResource(R.string.editor_readonly)
                        else stringResource(R.string.editor_editable)
                    )
                    // Why the file is read-only matters here: without this the
                    // user sees "只读" on a file they never marked read-only.
                    if (l?.truncated == true) {
                        append(" · ")
                        append(stringResource(R.string.editor_truncated))
                    }
                    if (canPreview) {
                        append(" · ")
                        append(
                            stringResource(
                                if (preview) R.string.editor_preview else R.string.editor_code
                            )
                        )
                    }
                }
                Text(
                    meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (!preview) {
                // Search works on the source only: preview is a WebView/markdown
                // render, where "find in text" has no meaningful target.
                IconButton(onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) query = ""
                }) {
                    Icon(
                        Icons.Outlined.Search,
                        contentDescription = stringResource(R.string.editor_search_hint),
                        tint = if (searchOpen) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (canPreview) {
                IconButton(onClick = { preview = !preview }) {
                    Icon(
                        if (preview) Icons.Outlined.Code else Icons.Outlined.Visibility,
                        contentDescription = stringResource(
                            if (preview) R.string.editor_code else R.string.editor_preview
                        ),
                        tint = if (preview) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!readOnly) {
                IconButton(
                    onClick = { saveNow() },
                    enabled = dirty,
                ) {
                    Icon(
                        Icons.Outlined.Save,
                        contentDescription = stringResource(R.string.btn_save),
                        tint = if (dirty) MaterialTheme.colorScheme.primary
                        else paneHairline(0),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = paneHairline(0))

        // Find bar (source mode only), compact enough to leave the text visible.
        if (searchOpen && !preview) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(paneBar(0))
                    .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it; matchIndex = 0 },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { jump(1) }),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                        decorationBox = { inner ->
                            if (query.isEmpty()) {
                                Text(
                                    stringResource(R.string.editor_search_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            inner()
                        },
                    )
                }
                Text(
                    when {
                        query.isEmpty() -> ""
                        matches.isEmpty() -> stringResource(R.string.editor_search_none)
                        else -> stringResource(
                            R.string.editor_search_result,
                            matchIndex.coerceIn(0, matches.size - 1) + 1,
                            matches.size,
                        )
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
                IconButton(onClick = { jump(-1) }, enabled = matches.isNotEmpty()) {
                    Icon(
                        Icons.Outlined.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.editor_search_prev),
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(onClick = { jump(1) }, enabled = matches.isNotEmpty()) {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.editor_search_next),
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(onClick = {
                    searchOpen = false
                    query = ""
                    keyboard?.hide()
                }) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.editor_search_close),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            HorizontalDivider(thickness = 1.dp, color = paneHairline(0))
        }
        Box(Modifier.fillMaxSize()) {
            when {
                loadError -> Text(
                    stringResource(R.string.msg_open_failed),
                    modifier = Modifier.padding(24.dp),
                )
                canPreview && preview -> when (kind) {
                    DocKind.HTML -> HtmlPreview(
                        html = text,
                        baseDir = file.parentFile?.absolutePath,
                        modifier = Modifier.fillMaxSize(),
                    )
                    DocKind.MARKDOWN -> MarkdownPreview(text, modifier = Modifier.fillMaxSize())
                    else -> CodePreview(
                        text = text,
                        ext = file.extension.lowercase(),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                else -> BasicTextField(
                    value = field,
                    onValueChange = { field = it; dirty = true },
                    readOnly = readOnly,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = fontSize.sp,
                        lineHeight = (fontSize * 1.55f).sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        // Pinch to resize, edit mode only. Single-finger events
                        // are never consumed here, so tapping, selecting and
                        // scrolling inside the field keep working untouched.
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(
                                    requireUnconsumed = false,
                                    pass = PointerEventPass.Initial,
                                )
                                var active = true
                                while (active) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.changes.size >= 2) {
                                        val zoom = event.calculateZoom()
                                        if (zoom.isFinite() && zoom != 1f) {
                                            val next = (fontSize * zoom).coerceIn(
                                                TextEditorActivity.MIN_FONT_SP,
                                                TextEditorActivity.MAX_FONT_SP,
                                            )
                                            if (next != fontSize) {
                                                fontSize = next
                                                zoomTick++
                                            }
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                    active = event.changes.any { it.pressed }
                                }
                                Preferences.setEditorFontSize(context, fontSize)
                            }
                        },
                )
            }

            if (showZoom && !preview) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 24.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shape = RoundedCornerShape(20.dp),
                    tonalElevation = 0.dp,
                ) {
                    Text(
                        stringResource(R.string.editor_font_hint, fontSize.roundToInt()),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }

            if (!loadError && loaded == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            }
        }
    }

    if (confirmExit) {
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text(stringResource(R.string.editor_unsaved_title)) },
            text = { Text(stringResource(R.string.editor_unsaved_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmExit = false
                    // Closing is only safe once the write actually succeeded.
                    saveNow { ok -> if (ok) onBack() }
                }) { Text(stringResource(R.string.btn_save)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmExit = false
                    onBack()
                }) { Text(stringResource(R.string.editor_discard)) }
            },
        )
    }
}

/**
 * Renders an HTML document in a WebView.
 *
 * `loadDataWithBaseURL` is given the file's own directory, so relative images,
 * stylesheets and scripts resolve exactly as they would in a browser; the
 * viewport meta tag is injected when the document has none, which is what makes
 * a desktop-authored page readable on a phone instead of a zoomed-out thumbnail.
 */
@Composable
private fun HtmlPreview(
    html: String,
    baseDir: String?,
    modifier: Modifier = Modifier,
) {
    val dark = PanePalette.isDark(MaterialTheme.colorScheme)
    val holder = remember { arrayOfNulls<WebView>(1) }
    val page = remember(html) { withViewport(html) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                settings.allowContentAccess = true
                settings.setSupportZoom(true)
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                setBackgroundColor(
                    if (dark) android.graphics.Color.rgb(16, 16, 19)
                    else android.graphics.Color.WHITE
                )
                if (Build.VERSION.SDK_INT >= 33) {
                    // Only paints pages that do not declare their own colours.
                    @Suppress("DEPRECATION")
                    settings.isAlgorithmicDarkeningAllowed = dark
                }
                webViewClient = WebViewClient()
                holder[0] = this
            }
        },
        update = { wv ->
            val tag = "${baseDir.orEmpty()}#${page.hashCode()}"
            if (wv.tag != tag) {
                wv.tag = tag
                val base = if (baseDir != null) "file://$baseDir/" else null
                wv.loadDataWithBaseURL(base, page, "text/html", "UTF-8", null)
            }
        },
    )

    DisposableEffect(Unit) {
        onDispose {
            holder[0]?.apply {
                loadUrl("about:blank")
                destroy()
            }
            holder[0] = null
        }
    }
}

private fun withViewport(html: String): String {
    if (Regex("(?i)<meta[^>]+name\\s*=\\s*[\"']viewport").containsMatchIn(html)) return html
    val meta = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
    val head = Regex("(?i)<head[^>]*>").find(html)
    if (head != null) {
        val at = head.range.last + 1
        return html.substring(0, at) + "\n" + meta + html.substring(at)
    }
    return meta + html
}

/**
 * Case-insensitive occurrences of [needle] in [haystack].
 *
 * The result is capped: a file that mentions a common word 50 000 times does
 * not need 50 000 ranges in memory, and nobody pages through that many hits.
 * Overlapping matches are skipped (search moves past each hit) so "aa" in
 * "aaaa" counts twice, like every text editor does.
 */
private fun findAll(haystack: String, needle: String): List<IntRange> {
    if (needle.isEmpty() || haystack.isEmpty()) return emptyList()
    val out = ArrayList<IntRange>()
    var i = haystack.indexOf(needle, 0, ignoreCase = true)
    while (i >= 0) {
        out.add(i until i + needle.length)
        if (out.size >= MAX_SEARCH_HITS) break
        i = haystack.indexOf(needle, i + needle.length, ignoreCase = true)
    }
    return out
}

private const val MAX_SEARCH_HITS = 2000

/** Character offset where 1-based [line] starts; 0 when the line is past the end. */
private fun caretForLine(text: String, line: Int): Int {
    var pos = 0
    var cur = 1
    while (cur < line) {
        val nl = text.indexOf('\n', pos)
        if (nl < 0) break
        pos = nl + 1
        cur++
    }
    return pos
}
