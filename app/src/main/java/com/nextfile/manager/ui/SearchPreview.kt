package com.nextfile.manager.ui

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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.NavigateBefore
import androidx.compose.material.icons.outlined.NavigateNext
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nextfile.manager.R
import com.nextfile.manager.data.TextHit
import com.nextfile.manager.data.TextIndexDb
import com.nextfile.manager.data.TextSearchMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer

/**
 * A toolbar drawn by the app instead of the platform ActionMode. A floating
 * action mode has no activity decor to attach to inside a ModalBottomSheet's
 * window, so the default toolbar shows selection handles but no Copy menu.
 *
 * The callbacks belong to the selection manager: invoking copy writes the
 * selected text to the clipboard, we never read the selection ourselves.
 */
private class PreviewToolbar(
    private val onMenu: (PreviewMenu?) -> Unit,
) : TextToolbar {
    private var shown = false
    override val status: TextToolbarStatus
        get() = if (shown) TextToolbarStatus.Shown else TextToolbarStatus.Hidden

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) {
        shown = true
        onMenu(PreviewMenu(onCopyRequested, onSelectAllRequested, rect))
    }

    override fun hide() {
        shown = false
        onMenu(null)
    }
}

/**
 * Actions offered while text is selected in the preview, plus where the
 * selection sits so the bar can float next to it.
 *
 * Compared by position on purpose: dragging a handle calls showMenu again on
 * every frame, and an equal value leaves the preview subtree untouched instead
 * of recomposing the whole body mid-drag.
 */
private class PreviewMenu(
    val copy: (() -> Unit)?,
    val selectAll: (() -> Unit)?,
    val bound: Rect,
) {
    override fun equals(other: Any?): Boolean {
        if (other !is PreviewMenu) return false
        return bound == other.bound && (copy == null) == (other.copy == null)
    }

    override fun hashCode(): Int = bound.hashCode()
}

/**
 * Read-only body preview for one content hit.
 *
 * The lines come from the text index ([TextIndexDb.preview]), not from
 * the file: PDF/DOCX/EPUB have no line-addressable text on disk, so re-parsing
 * the document on every arrow press would cost hundreds of milliseconds and
 * behave differently per format. The index already holds the extracted text of
 * everything it matched, so one row read serves all four kinds.
 *
 * Consequence worth knowing: what is shown is the *normalised* text (Kangxi
 * radicals folded, compatibility forms unified), so a character can differ
 * from the raw file by a codepoint while reading identically.
 */
@Composable
fun HitPreviewPane(
    vm: MainViewModel,
    hit: TextHit?,
    modifier: Modifier = Modifier,
    onNavigate: (TextHit) -> Unit = {},
    onClose: (() -> Unit)? = null,
) {
    if (hit == null) {
        Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                stringResource(R.string.ft_preview_pick),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }

    val ctx = LocalContext.current
    val menuState = remember { mutableStateOf<PreviewMenu?>(null) }
    val toolbar = remember { PreviewToolbar { menuState.value = it } }
    // Keyed on the position as well as the line: two hits can share a line
    // (a match spanning a line break, or one file reported at two places), and
    // a window kept from the previous one would open on the wrong characters.
    var window by remember(hit.path, hit.pos, hit.line) { mutableStateOf<TextIndexDb.Preview?>(null) }
    LaunchedEffect(hit.path, hit.pos, hit.line) {
        window = null
        window = withContext(Dispatchers.IO) { TextIndexDb.preview(ctx, hit.path, hit) }
    }
    val terms = remember(vm.ftQuery, vm.ftMode) { highlightTerms(vm.ftQuery, vm.ftMode) }
    val mark = paneMark(strong = true)
    val markText = paneMarkContent()
    // 选区底色单独取：列表行的选中色只有 18%/30% 主色，压在正文下面浅得
    // 看不见（浅色差 0.24 亮度、深色只差 0.04）。paneTextSelection 明显加深，
    // 同时把正文对比度守住 4.5:1。CodePreview 用同一个色。
    val selectionColors = TextSelectionColors(
        handleColor = MaterialTheme.colorScheme.primary,
        backgroundColor = paneTextSelection(),
    )
    // Structural equality, so two hits on the same line of the same file still
    // resolve to the one actually being previewed (their positions differ).
    // By path, not by identity: the list holds one row per file, and a match
    // line opened from an unfolded file is not one of those objects. Identity
    // would make index -1 and silently disable the file-to-file arrows there.
    // 1.39.12: the prev/next arrows have to walk the order the result list is
    // actually painted in. Reading vm.ftResults directly here would make
    // "next" jump to a file the user cannot see next after changing the sort.
    val results = remember(vm.ftResults, vm.ftSortBy, vm.ftSortAsc) {
        vm.sortedFtResults()
    }
    val index = remember(hit, results) {
        results.indexOfFirst { it.path == hit.path }
    }
    val total = results.size

    Column(modifier.fillMaxSize()) {
        // The name is allowed to wrap instead of being ellipsised: a preview
        // whose title cannot be read is not much of a preview.
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    hit.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    hit.path.substringBeforeLast('/', ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onClose != null) {
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.action_back),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        HorizontalDivider(color = paneHairline())

        // Where the text area sits, so the selection bar can be placed next to
        // the selection: showMenu reports it in root coordinates.
        var areaOrigin by remember { mutableStateOf(Offset.Zero) }
        var areaSize by remember { mutableStateOf(IntSize.Zero) }
        var barSize by remember { mutableStateOf(IntSize.Zero) }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .onGloballyPositioned {
                    areaOrigin = it.localToRoot(Offset.Zero)
                    areaSize = it.size
                },
        ) {
            val shown = window
            when {
                shown == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp))
                }
                shown.rows.isEmpty() -> Box(
                    Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.ft_preview_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                else -> {
                    val rows = shown.rows
                    // The row the index says holds the match, not the row whose
                    // number happens to equal `hit.line`: the mark follows the
                    // characters, so it cannot land a paragraph away from what
                    // was searched for.
                    val anchor = shown.anchor.coerceIn(0, rows.lastIndex)
                    // Only the hit and what follows it. A text field has no
                    // external scroll state, and the pane used to open on the
                    // hit anyway, so trimming here takes the place of
                    // scrollToItem.
                    val shownRows = remember(rows, anchor) { rows.subList(anchor, rows.size) }
                    val starts = remember(shownRows) {
                        val a = IntArray(shownRows.size)
                        var q = 0
                        for (k in shownRows.indices) {
                            a[k] = q
                            q += shownRows[k].second.length + 1
                        }
                        a
                    }
                    // 本段的边界，供「本段全选」用。索引里**一行就是一段**（EPUB
                    // 抽出来的正文按段落换行，段与段之间没有空行），所以只取命中
                    // 那一行 —— 千万别顺着往下扫「直到空行」，那等于选到分块末尾。
                    // 这一行可能是屏幕上的六七行：那是折行，不是别的段落。
                    val paragraphAt: (Int) -> IntRange = remember(shownRows, starts) {
                        { at ->
                            var k = 0
                            for (i in shownRows.indices) if (starts[i] <= at) k = i
                            starts[k]..(starts[k] + shownRows[k].second.length)
                        }
                    }
                    val styled = remember(shownRows, terms, mark, markText) {
                        buildAnnotatedString {
                            shownRows.forEachIndexed { k, row ->
                                val base = length
                                append(row.second)
                                for (term in terms) {
                                    var from = 0
                                    while (true) {
                                        // Case-sensitive, like EXACT itself.
                                        val at = row.second.indexOf(term, from)
                                        if (at < 0) break
                                        addStyle(
                                            SpanStyle(
                                                background = mark,
                                                color = markText,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            base + at,
                                            base + at + term.length,
                                        )
                                        from = at + term.length
                                    }
                                }
                                if (k != shownRows.lastIndex) append('\n')
                            }
                        }
                    }
                    // A read-only text field, not a SelectionContainer: only
                    // TextFieldSelectionManager hands the toolbar a select-all
                    // callback, and that is the whole difference between a
                    // toolbar that has a 全选 button and one that has none.
                    // The action itself is ours (one paragraph), see
                    // [paragraphAt] — the manager's own select-all takes the
                    // whole body, which is thousands of characters here.
                    var field by remember(shownRows, terms, mark, markText) {
                        mutableStateOf(TextFieldValue(styled))
                    }
                    var layout by remember(hit.path, hit.pos, hit.line) {
                        mutableStateOf<TextLayoutResult?>(null)
                    }
                    val density = LocalDensity.current
                    val gutter = 44.dp
                    val measurer = rememberTextMeasurer()
                    val numberStyle = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // 颜色必须显式给。BasicTextField 的 textStyle 里带的是
                    // Color.Unspecified，一路落到 TextPaint 上就是纯黑 —— 深色主题下
                    // 黑字压在近黑底上，整页看不见（浅色主题看着正常，所以之前没发现）。
                    val bodyStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    CompositionLocalProvider(
                        LocalTextToolbar provides toolbar,
                        LocalTextSelectionColors provides selectionColors,
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            BasicTextField(
                                value = field,
                                onValueChange = { field = it },
                                readOnly = true,
                                textStyle = bodyStyle,
                                cursorBrush = SolidColor(Color.Transparent),
                                onTextLayout = { layout = it },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = gutter + 10.dp, top = 6.dp, bottom = 6.dp),
                            )
                            // Gutter numbers are drawn, not composed: they stay
                            // out of the selection, so a copied passage never
                            // starts with "42".
                            val lr = layout
                            if (lr != null) {
                                Canvas(Modifier.fillMaxSize()) {
                                    val gutterPx = with(density) { gutter.toPx() }
                                    val topPx = with(density) { 6.dp.toPx() }
                                    val gapPx = with(density) { 6.dp.toPx() }
                                    shownRows.forEachIndexed { k, row ->
                                        val line = lr.getLineForOffset(starts[k])
                                        val top = lr.getLineTop(line)
                                        val height = lr.getLineBottom(line) - top
                                        val m = measurer.measure(
                                            AnnotatedString(row.first.toString()),
                                            numberStyle,
                                        )
                                        // Centred inside the paragraph's first
                                        // visual row: this version has no
                                        // baseline accessor on the layout.
                                        drawText(
                                            m,
                                            topLeft = Offset(
                                                gutterPx - gapPx - m.size.width,
                                                topPx + top + (height - m.size.height) / 2f,
                                            ),
                                        )
                                    }
                                }
                            }
                            // Floating inside the text area, not as a window
                            // overlay: a Popup in the bottom sheet's dialog
                            // window is one more thing that can fail to appear,
                            // and a bar pinned to the pane's own bottom row
                            // landed under the system navigation bar, out of
                            // reach.
                            val menu = menuState.value
                            if (menu != null) {
                                val gap = with(density) { 8.dp.toPx() }
                                val barW = if (barSize.width > 0) barSize.width.toFloat()
                                else with(density) { 128.dp.toPx() }
                                val barH = if (barSize.height > 0) barSize.height.toFloat()
                                else with(density) { 44.dp.toPx() }
                                // Above the selection, below it when there is
                                // no room up there, and in either case kept
                                // inside the text area.
                                var y = menu.bound.top - areaOrigin.y - barH - gap
                                if (y < gap) y = menu.bound.bottom - areaOrigin.y + gap
                                y = y.coerceIn(gap, max(gap, areaSize.height - barH - gap))
                                val centered =
                                    (menu.bound.left + menu.bound.right) / 2f - areaOrigin.x - barW / 2f
                                val x = centered.coerceIn(gap, max(gap, areaSize.width - barW - gap))
                                SelectionBar(
                                    menu = menu,
                                    onSelectAll = {
                                        // 只替换选区，不接管剪贴板：复制仍然走
                                        // 文本框自己的 manager，那样写进剪贴板的
                                        // 才是用户眼前这段（含行号之外的一切）。
                                        val at = minOf(field.selection.start, field.selection.end)
                                        val r = paragraphAt(at)
                                        field = field.copy(selection = TextRange(r.first, r.last))
                                    },
                                    modifier = Modifier
                                        .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
                                        .onSizeChanged { barSize = it },
                                )
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = paneHairline())
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (index >= 0) stringResource(R.string.ft_hit_position, index + 1, total) else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = { if (index > 0) onNavigate(results[index - 1]) },
                enabled = index > 0,
            ) {
                Icon(
                    Icons.Outlined.NavigateBefore,
                    contentDescription = stringResource(R.string.ft_preview_prev),
                )
            }
            IconButton(
                onClick = { if (index >= 0 && index < total - 1) onNavigate(results[index + 1]) },
                enabled = index >= 0 && index < total - 1,
            ) {
                Icon(
                    Icons.Outlined.NavigateNext,
                    contentDescription = stringResource(R.string.ft_preview_next),
                )
            }
        }
    }
}

/**
 * The selection toolbar, drawn by the app.
 *
 * Text buttons, not icons.
 *
 * Copy comes from the text field's own selection manager, so what lands in the
 * clipboard is exactly what is selected.
 *
 * Select-all is ours: the manager offers one, but it takes the whole body —
 * the pane holds everything from the hit to the end of its 60 000-character
 * chunk, so one tap would grab pages of text. [onSelectAll] narrows it to the
 * paragraph the selection starts in, and the button says so ("本段全选") so
 * the label is not promising more than it does.
 */
@Composable
private fun SelectionBar(
    menu: PreviewMenu,
    onSelectAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 6.dp,
    ) {
        // 文字按钮默认取 primary：浅色主题里主色是被压暗的强调色，压在浅色
        // 浮动条上发灰。改用 onSurface，两个主题都有足够对比度。
        val labelColor = MaterialTheme.colorScheme.onSurface
        Row(Modifier.padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            if (menu.selectAll != null) {
                TextButton(
                    onClick = onSelectAll,
                    colors = ButtonDefaults.textButtonColors(contentColor = labelColor),
                ) {
                    Text(stringResource(R.string.action_select_para))
                }
            }
            if (menu.copy != null) {
                TextButton(
                    onClick = { menu.copy.invoke() },
                    colors = ButtonDefaults.textButtonColors(contentColor = labelColor),
                ) {
                    Text(stringResource(R.string.action_copy))
                }
            }
        }
    }
}


/**
 * Words to paint inside the preview. A regular expression is skipped on
 * purpose: its source text is not what appears in the file, so highlighting it
 * would mark nothing (or the wrong thing). An exact query is one literal term,
 * matched the way EXACT matches it — case-sensitive.
 */
private fun highlightTerms(query: String, mode: TextSearchMode): List<String> {
    if (mode == TextSearchMode.REGEX) return emptyList()
    return query.trim()
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() && it.length <= 60 }
        .distinct()
}

/** Bottom action bar for a search selection, mirroring the file page's. */
@Composable
fun SearchSelectionBar(
    vm: MainViewModel,
    count: Int,
    paths: List<String>,
    onSelectAll: () -> Unit,
    onSelectInverse: () -> Unit,
    onClear: () -> Unit,
) {
    var more by remember { mutableStateOf(false) }
    // 局域网发送 result: only a finished transfer releases the selection.
    val sendLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) vm.finishBatchAction()
    }
    // Shared container, identical to the file/category/network bars.
    SelectionBarSurface(count = count, modifier = Modifier.fillMaxWidth()) {
            SelectionBarRow {
                val tint = MaterialTheme.colorScheme.primary
                SelectionAction(
                    Icons.Outlined.SelectAll, R.string.action_select_all, tint,
                    modifier = Modifier.weight(1f),
                ) { onSelectAll() }
                SelectionAction(
                    Icons.Outlined.ContentCopy, R.string.action_copy, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.selectClipboard(paths, false) }
                SelectionAction(
                    Icons.Outlined.ContentCut, R.string.action_cut, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.selectClipboard(paths, true) }
                SelectionAction(
                    Icons.Outlined.Delete, R.string.btn_delete, tint,
                    modifier = Modifier.weight(1f),
                ) { vm.selectDelete(paths) }
                Box(Modifier.weight(1f)) {
                    SelectionAction(
                        Icons.Outlined.MoreVert, R.string.more_actions, tint,
                        modifier = Modifier.fillMaxWidth(),
                    ) { more = true }
                    DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_select_inverse)) },
                            onClick = {
                                more = false
                                onSelectInverse()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_clear_selection)) },
                            onClick = {
                                more = false
                                onClear()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_share)) },
                            onClick = {
                                more = false
                                vm.selectShare(paths)
                            },
                        )
                        DropdownMenuItem(
                            // Same rule as the files tab: label reflects the
                            // state, and "already all favorites" removes them.
                            text = {
                                Text(
                                    stringResource(
                                        if (vm.allFavorite(paths)) R.string.action_remove_favorite
                                        else R.string.action_add_favorite
                                    )
                                )
                            },
                            onClick = {
                                more = false
                                vm.selectFavorite(paths)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_localsend_send)) },
                            onClick = {
                                more = false
                                vm.localSendIntent(paths)?.let { sendLauncher.launch(it) }
                            },
                        )
                    }
                }
            }
    }
}
