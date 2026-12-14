package com.nextfile.manager.util

import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Text extraction for DOCX and EPUB. Both formats are just ZIP archives full of
 * XML, so they need no dependency at all — unlike PDF, which is a binary format
 * and is handled by [PdfText].
 *
 * Only the text is kept: images, styling and layout are dropped, which is all a
 * full-text index needs.
 */
object DocxText {

    /** Above this the file is skipped: a docx is XML in memory while parsing. */
    const val MAX_BYTES = 24 * 1024 * 1024
    private const val MAX_CHARS = 2_000_000

    fun read(file: File): String? = try {
        if (!file.isFile) {
            null
        } else {
            val len = file.length()
            if (len <= 0 || len > MAX_BYTES) {
                null
            } else {
                ZipFile(file).use { zip ->
                    val entry = zip.getEntry("word/document.xml")
                        ?: zip.getEntry("word/document2.xml")
                    val xml = entry?.let { ZipText.read(zip, it) }
                    val text = xml?.let { ZipText.stripDocx(it) }
                    text?.let { ZipText.tidy(it, MAX_CHARS) }
                }
            }
        }
    } catch (e: Throwable) {
        null
    }
}

object EpubText {

    const val MAX_BYTES = 24 * 1024 * 1024
    private const val MAX_CHARS = 2_000_000

    /** A book has many chapter files; stop after this many to bound the work. */
    private const val MAX_DOCS = 500

    fun read(file: File): String? = try {
        if (!file.isFile) {
            null
        } else {
            val len = file.length()
            if (len <= 0 || len > MAX_BYTES) {
                null
            } else {
                ZipFile(file).use { zip -> readZip(zip) }
            }
        }
    } catch (e: Throwable) {
        null
    }

    private fun readZip(zip: ZipFile): String? {
        val container = ZipText.read(zip, zip.getEntry("META-INF/container.xml")) ?: return null
        val opfPath = FULL_PATH.find(container)?.groupValues?.get(1) ?: return null
        val opf = ZipText.read(zip, zip.getEntry(opfPath)) ?: return null
        val base = opfPath.substringBeforeLast('/', "")
        val hrefs = chapters(opf)
        if (hrefs.isEmpty()) return null

        val out = StringBuilder(64 * 1024)
        var docs = 0
        for (href in hrefs) {
            if (docs++ >= MAX_DOCS) break
            if (out.length >= MAX_CHARS) break
            val path = ZipText.resolve(base, href) ?: continue
            val html = ZipText.read(zip, zip.getEntry(path)) ?: continue
            out.append(ZipText.stripHtml(html)).append('\n')
        }
        return ZipText.tidy(out.toString(), MAX_CHARS)
    }

    /** Chapter hrefs in spine order; falls back to manifest order. */
    private fun chapters(opf: String): List<String> {
        val byId = LinkedHashMap<String, String>()
        for (m in ITEM.findAll(opf)) {
            val tag = m.value
            val id = attr(tag, "id") ?: continue
            val href = attr(tag, "href") ?: continue
            val type = attr(tag, "media-type") ?: ""
            if (type.contains("html", ignoreCase = true) || href.endsWith(".xhtml") ||
                href.endsWith(".html") || href.endsWith(".htm")
            ) {
                byId[id] = href
            }
        }
        if (byId.isEmpty()) return emptyList()
        val spine = ArrayList<String>()
        for (m in ITEMREF.findAll(opf)) {
            val idref = attr(m.value, "idref") ?: continue
            byId[idref]?.let { spine.add(it) }
        }
        return if (spine.isEmpty()) byId.values.toList() else spine
    }

    private fun attr(tag: String, name: String): String? =
        Regex("\\b" + name + "\\s*=\\s*\"([^\"]*)\"").find(tag)?.groupValues?.get(1)
            ?: Regex("\\b" + name + "\\s*=\\s*'([^']*)'").find(tag)?.groupValues?.get(1)

    private val FULL_PATH = Regex("full-path\\s*=\\s*\"([^\"]+)\"")
    private val ITEM = Regex("<item\\b[^>]*>")
    private val ITEMREF = Regex("<itemref\\b[^>]*>")
}

/**
 * Text extraction for PowerPoint (.pptx).
 *
 * Like .docx it is a ZIP of XML: every slide is `ppt/slides/slideN.xml` and its
 * text lives in DrawingML runs (`<a:t>`), which also covers tables (each cell is
 * an `<a:tc>`) and grouped shapes. Speaker notes are read too — an example the
 * presenter says out loud is often only written down there.
 *
 * Charts and SmartArt keep their text in separate parts (the chart and diagram
 * XML under `ppt/`, never in the slide), and are deliberately skipped: those strings are
 * axis labels and generated placeholders, and pulling them in adds noise rather
 * than recall.
 *
 * Slides are ordered by their *number*, not by the order ZIP happens to list
 * them: slide10.xml sorts before slide2.xml as a string.
 */
object PptxText {

    const val MAX_BYTES = 24 * 1024 * 1024
    private const val MAX_CHARS = 2_000_000
    private const val MAX_PARTS = 500

    private val SLIDE = Regex("^ppt/slides/slide(\\d+)\\.xml$")
    private val NOTES = Regex("^ppt/notesSlides/notesSlide(\\d+)\\.xml$")

    fun read(file: File): String? = try {
        if (!file.isFile) {
            null
        } else {
            val len = file.length()
            if (len <= 0 || len > MAX_BYTES) null else ZipFile(file).use { readZip(it) }
        }
    } catch (e: Throwable) {
        null
    }

    private fun readZip(zip: ZipFile): String? {
        val slides = ZipText.numbered(zip, SLIDE)
        if (slides.isEmpty()) return null
        val out = StringBuilder(32 * 1024)
        for ((_, entry) in slides.take(MAX_PARTS)) {
            if (out.length >= MAX_CHARS) break
            val xml = ZipText.read(zip, zip.getEntry(entry)) ?: continue
            ZipText.stripDrawing(xml, out)
            out.append('\n')
        }
        for ((_, entry) in ZipText.numbered(zip, NOTES).take(MAX_PARTS)) {
            if (out.length >= MAX_CHARS) break
            val xml = ZipText.read(zip, zip.getEntry(entry)) ?: continue
            ZipText.stripDrawing(xml, out)
            out.append('\n')
        }
        return ZipText.tidy(out.toString(), MAX_CHARS)
    }
}

/**
 * Text extraction for Excel (.xlsx).
 *
 * Two passes, because a spreadsheet keeps its strings in two places: the shared
 * string table (`xl/sharedStrings.xml`, what every `t="s"` cell points at) and
 * the sheets themselves (inline strings, and text results of formulas). Cells
 * are replayed in sheet order so a row stays one line — searching "品名 数量"
 * should land on the row, not on a bag of unrelated cells.
 *
 * Numbers are skipped on purpose. `<v>45292</v>` is a date, not the number the
 * user typed, and indexing serial dates would fill the index with values nobody
 * searches for. Sheet names are kept: they are how people refer to a workbook.
 */
object XlsxText {

    const val MAX_BYTES = 24 * 1024 * 1024
    private const val MAX_CHARS = 2_000_000
    private const val MAX_SHEETS = 60

    /** Ceiling on the shared string table: entries, and characters in total. */
    private const val MAX_SHARED = 200_000
    private const val MAX_SHARED_CHARS = 4_000_000

    private val SHEET = Regex("^xl/worksheets/sheet(\\d+)\\.xml$")

    fun read(file: File): String? = try {
        if (!file.isFile) {
            null
        } else {
            val len = file.length()
            if (len <= 0 || len > MAX_BYTES) null else ZipFile(file).use { readZip(it) }
        }
    } catch (e: Throwable) {
        null
    }

    private fun readZip(zip: ZipFile): String? {
        val sheets = ZipText.numbered(zip, SHEET)
        if (sheets.isEmpty()) return null
        val shared = sharedStrings(zip)
        val names = sheetNames(zip)
        val out = StringBuilder(32 * 1024)
        for ((pos, pair) in sheets.take(MAX_SHEETS).withIndex()) {
            if (out.length >= MAX_CHARS) break
            if (pos < names.size) out.append(names[pos]).append('\n')
            val xml = ZipText.read(zip, zip.getEntry(pair.second)) ?: continue
            ZipText.stripCells(xml, shared, out)
            out.append('\n')
        }
        return ZipText.tidy(out.toString(), MAX_CHARS)
    }

    /** `<si>` entries, in table order: a `t="s"` cell stores one of these indexes. */
    private fun sharedStrings(zip: ZipFile): List<String> {
        val xml = ZipText.read(zip, zip.getEntry("xl/sharedStrings.xml")) ?: return emptyList()
        val out = ArrayList<String>()
        var chars = 0
        var i = 0
        val n = xml.length
        while (i < n) {
            // The table is held as a list *and* the XML it was parsed from is
            // still alive, so an unbounded table doubles the cost of the sheet
            // that uses it. Both ceilings are deliberately far above what a
            // real workbook needs (Excel itself caps a sheet at ~1 M rows) and
            // exist only to stop a pathological file.
            if (out.size >= MAX_SHARED || chars >= MAX_SHARED_CHARS) break
            val si = xml.indexOf("<si", i)
            if (si < 0) break
            val end = xml.indexOf("</si>", si)
            if (end < 0) break
            val text = StringBuilder()
            // One <si> may be split into several runs (<r><t>…); a phonetic
            // hint (<rPh>) is a reading aid, not the cell's text.
            val block = xml.substring(si, end)
            val clean = block.replace(RPH, "")
            ZipText.textRuns(clean, "t", text)
            out.add(text.toString())
            chars += text.length
            i = end + 5
        }
        return out
    }

    /** Sheet names in display order, from `xl/workbook.xml`. */
    private fun sheetNames(zip: ZipFile): List<String> {
        val xml = ZipText.read(zip, zip.getEntry("xl/workbook.xml")) ?: return emptyList()
        val out = ArrayList<String>()
        for (m in SHEET_TAG.findAll(xml)) {
            val name = attr(m.value, "name") ?: continue
            out.add(ZipText.decode(name))        }
        return out
    }

    private fun attr(tag: String, key: String): String? =
        Regex("\\b" + key + "\\s*=\\s*\"([^\"]*)\"").find(tag)?.groupValues?.get(1)

    private val SHEET_TAG = Regex("<sheet\\b[^>]*>")
    private val RPH = Regex("<rPh\\b[\\s\\S]*?</rPh>")
}

/**
 * Text extraction for OpenDocument Text (.odt).
 *
 * The same ZIP-of-XML trick as .docx; the payload is `content.xml`, and its
 * paragraphs are namespaced (`<text:p>`, `<text:h>`) so the generic HTML
 * stripper cannot be reused unchanged.
 */
object OdtText {

    const val MAX_BYTES = 24 * 1024 * 1024
    private const val MAX_CHARS = 2_000_000

    fun read(file: File): String? = try {
        if (!file.isFile) {
            null
        } else {
            val len = file.length()
            if (len <= 0 || len > MAX_BYTES) null else ZipFile(file).use { zip ->
                val xml = ZipText.read(zip, zip.getEntry("content.xml"))
                xml?.let { ZipText.stripOdt(it) }?.let { ZipText.tidy(it, MAX_CHARS) }
            }
        }
    } catch (e: Throwable) {
        null
    }
}

/** ZIP/XML plumbing shared by [DocxText] and [EpubText]. */
private object ZipText {

    /**
     * One XML part is read fully into memory, so it needs a hard cap.
     *
     * 8 MB of XML becomes a 16 MB UTF-16 string, and every parser then builds a
     * stripped copy on top of it: a single part can easily account for 40 MB of
     * heap. Ten times that (the old 12 MB cap, doubled by the string) is enough
     * for one document to be the reason a phone with a few hundred MB of heap
     * gives up — and the piece that dies is whatever allocates next, often the
     * main thread redrawing the progress page rather than the parser itself.
     */
    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024

    /** Entry bytes as text; null when the entry is missing or absurdly large. */
    fun read(zip: ZipFile, entry: java.util.zip.ZipEntry?): String? {
        if (entry == null || entry.isDirectory) return null
        val size = entry.size
        if (size > MAX_ENTRY_BYTES) return null
        return try {
            zip.getInputStream(entry).use { input ->
                String(readAll(input, MAX_ENTRY_BYTES), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun readAll(input: InputStream, cap: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            if (out.size() > cap) break
        }
        return out.toByteArray()
    }

    /** WordprocessingML: paragraphs become lines, tabs and breaks are kept. */
    fun stripDocx(xml: String): String {
        val out = StringBuilder(xml.length / 4)
        var i = 0
        val n = xml.length
        // Whitespace between tags is XML indentation, not document text; only
        // whitespace inside <w:t> is meaningful.
        var inRunText = false
        // Inside a table cell a paragraph break is a cell boundary, not a line
        // break: keeping "品名" and "数量" on one line is what makes a table
        // row searchable as a phrase.
        var cellDepth = 0
        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) {
                if (inRunText) appendText(xml, i, n, out)
                break
            }
            if (lt > i && inRunText) appendText(xml, i, lt, out)
            val gt = xml.indexOf('>', lt)
            if (gt < 0) break
            val tag = xml.substring(lt + 1, gt)
            when {
                tag.startsWith("!--") -> {
                    val end = xml.indexOf("-->", lt + 4)
                    i = if (end < 0) n else end + 3
                    continue
                }
                tag == "w:t" || tag.startsWith("w:t ") -> inRunText = true
                tag == "/w:t" -> inRunText = false
                // `w:tabs` is a tab-stop definition, not a tab character;
                // `w:tab` appears both as `<w:tab/>` and `<w:tab .../>`.
                tag.startsWith("w:tab") && !tag.startsWith("w:tabs") -> out.append('\t')
                tag.startsWith("w:br") || tag.startsWith("w:cr") -> out.append('\n')
                tag == "w:tc" || tag.startsWith("w:tc ") -> cellDepth++
                tag == "/w:p" -> if (cellDepth == 0) out.append('\n')
                tag == "/w:tc" -> {
                    if (cellDepth > 0) cellDepth--
                    out.append('\t')
                }
                tag == "/w:tr" -> out.append('\n')
            }
            i = gt + 1
        }
        return out.toString()
    }

    /** XHTML: block elements become line breaks, scripts and styles are dropped. */
    fun stripHtml(html: String): String {
        val out = StringBuilder(html.length / 3)
        var i = 0
        val n = html.length
        while (i < n) {
            val lt = html.indexOf('<', i)
            if (lt < 0) {
                appendText(html, i, n, out)
                break
            }
            if (lt > i) appendText(html, i, lt, out)
            val gt = html.indexOf('>', lt)
            if (gt < 0) break
            val raw = html.substring(lt + 1, gt)
            if (raw.startsWith("!--")) {
                val end = html.indexOf("-->", lt + 4)
                i = if (end < 0) n else end + 3
                continue
            }
            if (raw.startsWith("?") || raw.startsWith("!")) {
                i = gt + 1
                continue
            }
            val closing = raw.startsWith("/")
            val name = raw.trimStart('/', ' ').substringBefore(' ').substringBefore('/')
                .substringBefore('\t').substringBefore('\n').lowercase()
            // <head> holds the title, the stylesheet and the scripts — all of
            // it either duplicated by the body or not text at all.
            if (!closing && (name == "script" || name == "style" || name == "head")) {
                val close = html.indexOf("</$name", gt)
                if (close < 0) {
                    i = gt + 1
                    continue
                }
                val cgt = html.indexOf('>', close)
                i = if (cgt < 0) n else cgt + 1
                out.append('\n')
                continue
            }
            if (name == "br") out.append('\n')
            else if (name in BLOCK_TAGS) out.append('\n')
            else if (name == "td" || name == "th") out.append('\t')
            i = gt + 1
        }
        return out.toString()
    }

    private val BLOCK_TAGS = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr", "section",
        "article", "blockquote", "pre", "hr", "table", "ul", "ol", "body", "figure",
    )

    /** Entries whose name matches [pattern], ordered by the number it captures. */
    fun numbered(zip: ZipFile, pattern: Regex): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            val num = pattern.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            out.add(num to name)
        }
        out.sortBy { it.first }
        return out
    }

    /** Decodes the five XML entities plus numeric references in an attribute. */
    fun decode(s: String): String {
        if (s.indexOf('&') < 0) return s
        val out = StringBuilder(s.length)
        appendText(s, 0, s.length, out)
        return out.toString()
    }

    /**
     * DrawingML (a slide): runs are `<a:t>`, a paragraph `<a:p>` is a line, a
     * table cell `<a:tc>` is a column.
     */
    fun stripDrawing(xml: String, out: StringBuilder) {
        var i = 0
        val n = xml.length
        var inRun = false
        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) {
                if (inRun) appendText(xml, i, n, out)
                break
            }
            if (lt > i && inRun) appendText(xml, i, lt, out)
            val gt = xml.indexOf('>', lt)
            if (gt < 0) break
            val tag = xml.substring(lt + 1, gt)
            when {
                tag == "a:t" || tag.startsWith("a:t ") -> inRun = true
                tag == "/a:t" -> inRun = false
                tag == "/a:p" -> out.append('\n')
                tag == "/a:tc" -> out.append('\t')
                tag.startsWith("a:br") -> out.append('\n')
            }
            i = gt + 1
        }
    }

    /** Every `<tag>` body in [xml], concatenated (rich text is several runs). */
    fun textRuns(xml: String, tag: String, out: StringBuilder) {
        val open = "<$tag>"
        val openAttr = "<$tag "
        val close = "</$tag>"
        var i = 0
        while (true) {
            val a = xml.indexOf(open, i).takeIf { it >= 0 } ?: Int.MAX_VALUE
            val b = xml.indexOf(openAttr, i).takeIf { it >= 0 } ?: Int.MAX_VALUE
            val start = minOf(a, b)
            if (start == Int.MAX_VALUE) break
            val gt = xml.indexOf('>', start)
            if (gt < 0) break
            val end = xml.indexOf(close, gt)
            if (end < 0) break
            appendText(xml, gt + 1, end, out)
            i = end + close.length
        }
    }

    /**
     * One worksheet, replayed row by row: `t="s"` cells are shared-string
     * indexes, inline and formula strings carry their own text, and numeric
     * cells (`<v>`) are skipped because a date is stored as a serial number.
     */
    fun stripCells(xml: String, shared: List<String>, out: StringBuilder) {
        var i = 0
        val n = xml.length
        while (i < n) {
            val c = xml.indexOf("<c", i)
            if (c < 0) break
            // `<c` must start a tag, not a longer name.
            val after = xml.getOrNull(c + 2) ?: ' '
            if (after != ' ' && after != '>' && after != '/') {
                i = c + 2
                continue
            }
            val gt = xml.indexOf('>', c)
            if (gt < 0) break
            val head = xml.substring(c, gt)
            if (head.endsWith("/")) {
                // Self-closing: an empty cell still separates its neighbours.
                out.append('\t')
                i = gt + 1
                continue
            }
            val end = xml.indexOf("</c>", gt)
            if (end < 0) break
            val inner = xml.substring(gt + 1, end)
            val type = attrOf(head, "t")
            when (type) {
                "s" -> {
                    val idx = simpleValue(inner)?.toIntOrNull()
                    if (idx != null && idx in shared.indices) out.append(shared[idx])
                }
                "inlineStr" -> {
                    val text = StringBuilder()
                    textRuns(inner, "t", text)
                    out.append(text)
                }
                "str" -> simpleValue(inner)?.let { out.append(decode(it)) }
                // Numeric and boolean cells carry no searchable text.
                else -> Unit
            }
            out.append('\t')
            i = end + 4
            // A row ends where the next one starts; keep rows whole lines.
            val rowEnd = xml.indexOf("</row>", i)
            val next = xml.indexOf("<c", i)
            if (rowEnd in i until (if (next < 0) n else next)) out.append('\n')
        }
    }

    private fun simpleValue(inner: String): String? {
        val v = inner.indexOf("<v>")
        if (v < 0) return null
        val end = inner.indexOf("</v>", v)
        if (end < 0) return null
        return inner.substring(v + 3, end).trim()
    }

    private fun attrOf(tag: String, key: String): String? =
        Regex("\\b" + key + "\\s*=\\s*\"([^\"]*)\"").find(tag)?.groupValues?.get(1)

    /**
     * OpenDocument text: `<text:p>` / `<text:h>` are lines, table cells and
     * `<text:tab/>` are columns.
     */
    fun stripOdt(xml: String): String {
        val out = StringBuilder(xml.length / 4)
        var i = 0
        val n = xml.length
        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) {
                appendText(xml, i, n, out)
                break
            }
            if (lt > i) appendText(xml, i, lt, out)
            val gt = xml.indexOf('>', lt)
            if (gt < 0) break
            val raw = xml.substring(lt + 1, gt)
            val closing = raw.startsWith("/")
            val name = raw.removePrefix("/").substringBefore(' ').substringBefore('/')
            when {
                closing && (name == "text:p" || name == "text:h") -> out.append('\n')
                closing && name == "table:table-cell" -> out.append('\t')
                !closing && name == "text:tab" -> out.append('\t')
                !closing && name == "text:line-break" -> out.append('\n')
                !closing && name == "text:s" -> out.append(' ')
            }
            i = gt + 1
        }
        return out.toString()
    }

    /** Entity-aware copy of `s[from, to)` into [out]. */
    private fun appendText(s: String, from: Int, to: Int, out: StringBuilder) {
        var i = from
        while (i < to) {
            val c = s[i]
            if (c == '&') {
                val semi = s.indexOf(';', i)
                if (semi in (i + 1) until to) {
                    val e = s.substring(i + 1, semi)
                    val decoded = entity(e)
                    if (decoded != null) {
                        out.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
    }

    private fun entity(e: String): String? = when {
        e == "amp" -> "&"
        e == "lt" -> "<"
        e == "gt" -> ">"
        e == "quot" -> "\""
        e == "apos" -> "'"
        e == "nbsp" -> " "
        e == "ndash" -> "\u2013"
        e == "mdash" -> "\u2014"
        e == "hellip" -> "\u2026"
        e == "ldquo" -> "\u201C"
        e == "rdquo" -> "\u201D"
        e == "lsquo" -> "\u2018"
        e == "rsquo" -> "\u2019"
        e.startsWith("#x") || e.startsWith("#X") -> e.substring(2).toIntOrNull(16)?.toChar()?.toString()
        e.startsWith("#") -> e.substring(1).toIntOrNull()?.toChar()?.toString()
        else -> null
    }

    /** Resolves an OPF-relative href against the OPF's own directory. */
    fun resolve(base: String, href: String): String? {
        var h = href.trim()
        if (h.isEmpty()) return null
        h = h.substringBefore('#')
        if (h.isEmpty()) return null
        h = h.replace("%20", " ")
        val parts = ArrayList<String>()
        if (!h.startsWith("/") && base.isNotEmpty()) {
            base.split('/').filter { it.isNotEmpty() }.forEach { parts.add(it) }
        }
        for (seg in h.trimStart('/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(seg)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("/")
    }

    /** Collapses the whitespace the stripping leaves behind. */
    fun tidy(raw: String, maxChars: Int): String? {
        val sb = StringBuilder(minOf(raw.length, maxChars + 1024))
        var spaces = 0
        var newlines = 0
        for (c in raw) {
            if (sb.length >= maxChars) break
            when {
                c == '\n' -> {
                    if (newlines < 1 && sb.isNotEmpty()) {
                        sb.append('\n')
                        newlines++
                    }
                    spaces = 0
                }
                c == '\t' -> {
                    if (spaces < 1 && sb.isNotEmpty()) {
                        sb.append(' ')
                        spaces++
                    }
                }
                c == ' ' || c == '\u00A0' -> {
                    if (spaces < 1 && sb.isNotEmpty()) {
                        sb.append(' ')
                        spaces++
                    }
                }
                c.code < 0x20 -> Unit
                else -> {
                    sb.append(TextNorm.fix(c))
                    spaces = 0
                    newlines = 0
                }
            }
        }
        val text = sb.toString().trim()
        return if (text.length < 2) null else text
    }
}
