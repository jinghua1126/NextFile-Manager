package com.nextfile.manager.text

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nextfile.manager.ui.paneCard
import com.nextfile.manager.ui.paneChip
import com.nextfile.manager.ui.paneDivider

/**
 * Lightweight in-app Markdown renderer for the text editor's preview mode.
 * Supports: headings, paragraphs with **bold** / *italic* / `inline code` /
 * [links](url), bullet lists, block quotes, fenced code blocks, dividers and
 * simple pipe tables. No third-party library is used to keep the APK small.
 */

internal sealed class MdBlock
internal class MdHeader(val level: Int, val text: String) : MdBlock()
internal class MdParagraph(val spans: List<MdSpan>) : MdBlock()
internal class MdBullet(val indent: Int, val spans: List<MdSpan>) : MdBlock()
internal class MdQuote(val spans: List<MdSpan>) : MdBlock()
internal class MdCode(val lines: List<String>) : MdBlock()
internal class MdDivider : MdBlock()
internal class MdTable(val header: List<String>, val rows: List<List<String>>) : MdBlock()
internal class MdImage(val url: String, val alt: String) : MdBlock()

internal sealed class MdSpan
internal class MdText(val text: String) : MdSpan()
internal class MdBold(val text: String) : MdSpan()
internal class MdItalic(val text: String) : MdSpan()
internal class MdInlineCode(val text: String) : MdSpan()
internal class MdLink(val text: String, val url: String) : MdSpan()

private fun parseSpans(text: String): List<MdSpan> {
    val out = mutableListOf<MdSpan>()
    var i = 0
    while (i < text.length) {
        val rest = text.substring(i)
        when {
            rest.startsWith("**") -> {
                val end = rest.indexOf("**", 2)
                if (end > 2) {
                    out.add(MdBold(rest.substring(2, end)))
                    i += end + 2
                } else {
                    out.add(MdText("**")); i += 2
                }
            }
            rest.startsWith("*") -> {
                val end = rest.indexOf("*", 1)
                if (end > 1) {
                    out.add(MdItalic(rest.substring(1, end)))
                    i += end + 1
                } else {
                    out.add(MdText("*")); i += 1
                }
            }
            rest.startsWith("`") -> {
                val end = rest.indexOf("`", 1)
                if (end > 1) {
                    out.add(MdInlineCode(rest.substring(1, end)))
                    i += end + 1
                } else {
                    out.add(MdText("`")); i += 1
                }
            }
            rest.startsWith("[") -> {
                val close = rest.indexOf("](")
                if (close > 1) {
                    val urlEnd = rest.indexOf(")", close + 2)
                    if (urlEnd > close) {
                        out.add(MdLink(rest.substring(1, close), rest.substring(close + 2, urlEnd)))
                        i += urlEnd + 1
                        continue
                    }
                }
                out.add(MdText("[")); i += 1
            }
            else -> {
                var n = 1
                while (i + n < text.length) {
                    val c = text[i + n]
                    if (c == '*' || c == '`' || c == '[') break
                    n++
                }
                out.add(MdText(text.substring(i, i + n)))
                i += n
            }
        }
    }
    return out
}

private fun isTableRow(line: String): Boolean =
    line.trim().startsWith("|") && line.trim().endsWith("|")

private fun splitTableRow(line: String): List<String> =
    line.trim().trim('|').split("|").map { it.trim() }

/** Parses Markdown source into a list of renderable blocks. */
internal fun parseMarkdown(src: String): List<MdBlock> {
    val blocks = mutableListOf<MdBlock>()
    val lines = src.split("\n")
    var i = 0
    var codeBuf = mutableListOf<String>()
    var inCode = false
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        when {
            inCode -> {
                if (trimmed.startsWith("```")) {
                    blocks.add(MdCode(codeBuf)); codeBuf = mutableListOf(); inCode = false
                } else {
                    codeBuf.add(line)
                }
            }
            trimmed.startsWith("```") -> inCode = true
            trimmed.isBlank() -> {}
            trimmed.startsWith("![") -> {
                // ![alt](url) — image block (online / absolute local paths)
                val close = trimmed.indexOf("](")
                val urlEnd = trimmed.indexOf(")", close + 2)
                if (close > 1 && urlEnd > close) {
                    val alt = trimmed.substring(2, close)
                    val url = trimmed.substring(close + 2, urlEnd).trim()
                    if (url.startsWith("http://") || url.startsWith("https://") ||
                        url.startsWith("file:///")
                    ) {
                        blocks.add(MdImage(url, alt))
                    } else {
                        blocks.add(MdParagraph(parseSpans(trimmed)))
                    }
                } else {
                    blocks.add(MdParagraph(parseSpans(trimmed)))
                }
            }
            Regex("^#{1,6}\\s").containsMatchIn(trimmed) -> {
                val level = trimmed.takeWhile { it == '#' }.length
                blocks.add(MdHeader(level, trimmed.drop(level).trim()))
            }
            trimmed == "---" || trimmed == "***" || trimmed == "___" -> blocks.add(MdDivider())
            trimmed.startsWith("> ") -> blocks.add(MdQuote(parseSpans(trimmed.drop(2).trim())))
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> {
                val indent = line.takeWhile { it == ' ' }.length / 2
                blocks.add(MdBullet(indent, parseSpans(trimmed.drop(2).trim())))
            }
            isTableRow(line) -> {
                val header = splitTableRow(line)
                val rows = mutableListOf<List<String>>()
                var j = i + 1
                // skip the |---| separator row
                if (j < lines.size && lines[j].trim().matches(Regex("^\\|[-:|\\s]+\\|$"))) j++
                while (j < lines.size && isTableRow(lines[j])) {
                    rows.add(splitTableRow(lines[j])); j++
                }
                blocks.add(MdTable(header, rows))
                i = j - 1
            }
            else -> blocks.add(MdParagraph(parseSpans(trimmed)))
        }
        i++
    }
    if (inCode && codeBuf.isNotEmpty()) blocks.add(MdCode(codeBuf))
    return blocks
}

@Composable
private fun spansToAnnotated(spans: List<MdSpan>, linkColor: Color): AnnotatedString =
    buildAnnotatedString {
        spans.forEach { s ->
            when (s) {
                is MdText -> append(s.text)
                is MdBold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(s.text) }
                is MdItalic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(s.text) }
                is MdInlineCode -> withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = MaterialTheme.colorScheme.primaryContainer,
                    )
                ) { append(s.text) }
                is MdLink -> withStyle(
                    SpanStyle(
                        color = linkColor,
                        textDecoration = TextDecoration.Underline,
                    )
                ) { append(s.text) }
            }
        }
    }

/** Renders parsed Markdown as a scrollable, theme-aware preview. */
@Composable
fun MarkdownPreview(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    val linkColor = MaterialTheme.colorScheme.primary
    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        blocks.forEach { block ->
            when (block) {
                is MdHeader -> Text(
                    block.text,
                    fontSize = when (block.level) {
                        1 -> 26.sp; 2 -> 22.sp; 3 -> 19.sp; 4 -> 17.sp; 5 -> 15.sp; else -> 14.sp
                    },
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
                )
                is MdParagraph -> Text(
                    spansToAnnotated(block.spans, linkColor),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 3.dp),
                )
                is MdBullet -> Row(Modifier.padding(start = (14 + block.indent * 14).dp).padding(vertical = 2.dp)) {
                    Text("\u2022", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 8.dp))
                    Text(spansToAnnotated(block.spans, linkColor), style = MaterialTheme.typography.bodyMedium)
                }
                is MdQuote -> Text(
                    spansToAnnotated(block.spans, linkColor),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(paneChip())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
                is MdCode -> Text(
                    block.lines.joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(paneCard())
                        .padding(10.dp),
                )
                is MdDivider -> HorizontalDivider(
                    color = paneDivider(),
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                is MdImage -> {
                    // Render online / local absolute images via Coil; alt text on failure.
                    var failed by remember(block.url) { mutableStateOf(false) }
                    if (failed) {
                        Text(
                            block.alt.ifEmpty { block.url },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        androidx.compose.runtime.key(block.url) {
                            coil.compose.AsyncImage(
                                model = block.url,
                                contentDescription = block.alt,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                contentScale = ContentScale.FillWidth,
                                onError = { failed = true },
                            )
                        }
                    }
                }
                is MdTable -> {
                    if (block.header.isNotEmpty()) {
                        val allRows = listOf(block.header) + block.rows
                        val cellPad = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        Column(
                            Modifier
                                .padding(vertical = 4.dp)
                                .horizontalScroll(rememberScrollState())
                        ) {
                            allRows.forEachIndexed { idx, row ->
                                Row {
                                    row.forEach { cell ->
                                        Text(
                                            cell,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (idx == 0) FontWeight.Bold else null,
                                            modifier = Modifier
                                                .background(
                                                    if (idx == 0) paneCard() else Color.Transparent
                                                )
                                                .padding(cellPad),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
