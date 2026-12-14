package com.nextfile.manager.text

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nextfile.manager.ui.paneSurface
import com.nextfile.manager.ui.paneTextSelection

/**
 * Read-only source preview: monospace, line-number gutter, four-colour
 * highlighting.
 *
 * This is the "preview" half of the code editor. It is deliberately *not* a
 * parser: no language is tokenised properly, one linear pass finds comments,
 * strings and numbers, and keywords come from a shared word list. That is
 * enough to make a file scannable on a phone, costs no dependency, and cannot
 * go wrong on a file it does not understand — worst case it renders like plain
 * text with a grey comment here and there.
 *
 * The preview is also the only way to read a file the editor refuses to save
 * (>2 MB): highlighting is skipped above [MAX_HIGHLIGHT_CHARS] so a large log
 * or minified bundle still opens instantly.
 */

/** Comment/string syntax family, picked from the extension. */
private enum class Syntax { C_LIKE, HASH, SQL, HTML, LUA, NONE }

private val HASH_EXTS = setOf(
    "py", "pyw", "rb", "sh", "bash", "zsh", "fish", "pl", "pm", "r", "yml", "yaml",
    "toml", "ini", "cfg", "conf", "properties", "mk", "cmake", "tf", "hcl", "rkt",
    "nim", "jl", "ps1", "ex", "exs", "dockerfile", "gitignore",
)

private val HTML_EXTS = setOf("html", "htm", "xhtml", "xml", "svg", "vue", "svelte", "asp", "jsp", "ejs", "erb")

private fun syntaxOf(ext: String): Syntax = when (ext) {
    in HASH_EXTS -> Syntax.HASH
    "sql" -> Syntax.SQL
    "lua" -> Syntax.LUA
    in HTML_EXTS -> Syntax.HTML
    "txt", "log", "csv", "tsv", "srt", "vtt", "" -> Syntax.NONE
    else -> Syntax.C_LIKE
}

/**
 * Reserved words that show up across most languages.
 *
 * One shared list keeps this at a few hundred bytes instead of a per-language
 * table; a word that is not a keyword in the current language is simply a
 * highlighted identifier, which nobody notices in a preview.
 */
private val KEYWORDS = setOf(
    "abstract", "and", "as", "assert", "async", "await", "begin", "break", "case",
    "catch", "class", "const", "continue", "data", "default", "def", "defer", "del",
    "do", "elif", "else", "end", "enum", "except", "export", "extends", "external",
    "false", "final", "finally", "fn", "for", "from", "fun", "func", "function",
    "global", "go", "if", "impl", "implements", "import", "in", "inline", "instanceof",
    "interface", "internal", "is", "lambda", "let", "loop", "match", "module", "mut",
    "namespace", "new", "nil", "none", "not", "null", "object", "open", "operator",
    "or", "override", "package", "pass", "private", "protected", "pub", "public",
    "raise", "readonly", "record", "repeat", "require", "rescue", "return", "sealed",
    "self", "static", "struct", "super", "switch", "synchronized", "then", "this",
    "throw", "throws", "trait", "transient", "true", "try", "type", "typeof", "union",
    "unless", "until", "use", "val", "var", "void", "volatile", "when", "where",
    "while", "with", "yield",
    // primitive types double as keywords in most of these languages
    "bool", "byte", "char", "double", "float", "int", "long", "short", "string", "uint",
)

/** Highlighting is skipped past this size to keep the preview instant. */
private const val MAX_HIGHLIGHT_CHARS = 200_000

private data class CodeColors(
    val keyword: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
)

private fun isWordStart(c: Char): Boolean = c.isLetter() || c == '_'

private fun isWordPart(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

/**
 * One linear pass over [text], appending spans as it goes.
 *
 * Order matters and mirrors how a reader parses code: a comment marker wins
 * over everything to its right on that line, a string swallows any keyword or
 * number inside it, and keywords/numbers are only recognised outside both.
 */
private fun highlightCode(text: String, ext: String, colors: CodeColors): AnnotatedString {
    if (text.length > MAX_HIGHLIGHT_CHARS) return AnnotatedString(text)
    val syntax = syntaxOf(ext)
    if (syntax == Syntax.NONE) return AnnotatedString(text)

    val lineComment = when (syntax) {
        Syntax.C_LIKE -> "//"
        Syntax.HASH -> "#"
        Syntax.SQL -> "--"
        Syntax.LUA -> "--"
        else -> null
    }
    val blockOpen = when (syntax) {
        Syntax.C_LIKE, Syntax.SQL -> "/*"
        Syntax.HTML -> "<!--"
        Syntax.LUA -> "--[["
        else -> null
    }
    val blockClose = when (syntax) {
        Syntax.C_LIKE, Syntax.SQL -> "*/"
        Syntax.HTML -> "-->"
        Syntax.LUA -> "]]"
        else -> null
    }
    val quoteChars = buildString {
        append('"')
        append('\'')
        if (syntax == Syntax.C_LIKE) append('`')
    }

    return buildAnnotatedString {
        var i = 0
        var plainFrom = 0

        fun flushPlain(upTo: Int) {
            if (upTo > plainFrom) append(text.substring(plainFrom, upTo))
        }

        fun span(from: Int, to: Int, style: SpanStyle) {
            flushPlain(from)
            withStyle(style) { append(text.substring(from, to)) }
            plainFrom = to
            i = to
        }

        while (i < text.length) {
            val c = text[i]
            // ---- comments ----
            if (blockOpen != null && blockClose != null && text.startsWith(blockOpen, i)) {
                val end = text.indexOf(blockClose, i + blockOpen.length)
                val to = if (end < 0) text.length else end + blockClose.length
                span(i, to, SpanStyle(color = colors.comment, fontStyle = FontStyle.Italic))
                continue
            }
            if (lineComment != null && text.startsWith(lineComment, i)) {
                val end = text.indexOf('\n', i)
                val to = if (end < 0) text.length else end
                span(i, to, SpanStyle(color = colors.comment, fontStyle = FontStyle.Italic))
                continue
            }
            // ---- strings (single line; no attempt at escapes spanning lines) ----
            if (c in quoteChars) {
                var j = i + 1
                while (j < text.length) {
                    if (text[j] == '\\') { j += 2; continue }
                    if (text[j] == c || text[j] == '\n') break
                    j++
                }
                val to = if (j < text.length && text[j] == c) j + 1 else j
                span(i, to, SpanStyle(color = colors.string))
                continue
            }
            // ---- numbers ----
            if (c.isDigit()) {
                var j = i
                while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '.' || text[j] == '_')) j++
                span(i, j, SpanStyle(color = colors.number))
                continue
            }
            // ---- keywords ----
            if (isWordStart(c)) {
                var j = i
                while (j < text.length && isWordPart(text[j])) j++
                val word = text.substring(i, j)
                if (word.lowercase() in KEYWORDS) {
                    span(i, j, SpanStyle(color = colors.keyword, fontWeight = FontWeight.Medium))
                } else {
                    i = j
                }
                continue
            }
            i++
        }
        flushPlain(text.length)
    }
}

/** Read-only, scrollable source view with a line-number gutter. */
@Composable
fun CodePreview(text: String, ext: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val colors = remember(scheme) {
        CodeColors(
            keyword = scheme.primary,
            string = scheme.tertiary,
            comment = scheme.onSurfaceVariant,
            number = scheme.secondary,
        )
    }
    val highlighted = remember(text, ext, colors) { highlightCode(text, ext, colors) }
    val lineCount = remember(text) {
        var n = 1
        for (ch in text) if (ch == '\n') n++
        n
    }
    val gutter = remember(lineCount) {
        val sb = StringBuilder(lineCount * 4)
        for (n in 1..lineCount) {
            if (n > 1) sb.append('\n')
            sb.append(n)
        }
        sb.toString()
    }
    val vScroll = rememberScrollState()
    val hScroll = rememberScrollState()
    // 文本选区专用色，不是列表行的 paneSelection：后者浅得看不出选了哪几个字。
    // 与 HitPreviewPane 共用，正文对比度由 PanePalette.textSelection 守 4.5:1。
    val selectionColors = TextSelectionColors(
        handleColor = scheme.primary,
        backgroundColor = paneTextSelection(),
    )
    val mono = MaterialTheme.typography.bodySmall.copy(
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        // Identical metrics on both columns is what keeps the numbers lined up
        // with the code; they scroll vertically together inside one container.
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    )

    Box(
        modifier
            .fillMaxSize()
            .background(paneSurface(0))
            .verticalScroll(vScroll)
    ) {
        Row(Modifier.padding(top = 8.dp, bottom = 24.dp)) {
            Text(
                gutter,
                style = mono,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier
                    .padding(start = 10.dp, end = 10.dp)
                    .width((lineCount.toString().length * 8 + 4).dp),
            )
            Box(
                Modifier
                    .horizontalScroll(hScroll)
            ) {
                CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
                    SelectionContainer {
                        Text(
                            highlighted,
                            style = mono,
                            softWrap = false,
                            color = scheme.onSurface,
                            modifier = Modifier.padding(end = 16.dp),
                        )
                    }
                }
            }
        }
    }
}
