package com.nextfile.manager.util

import com.nextfile.manager.R
import com.nextfile.manager.net.NetEntry
import java.io.File

enum class FileType { FOLDER, IMAGE, VIDEO, AUDIO, ARCHIVE, DOCUMENT, CODE, TEXT, APK, OTHER }

data class FileItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
    val mime: String,
    val ext: String,
) {
    val type: FileType get() = FileUtils.typeOf(this)

    val typeLabelRes: Int
        get() = when (type) {
            FileType.FOLDER -> R.string.type_folder
            FileType.IMAGE -> R.string.type_image
            FileType.VIDEO -> R.string.type_video
            FileType.AUDIO -> R.string.type_audio
            FileType.ARCHIVE -> R.string.type_archive
            FileType.DOCUMENT -> R.string.type_document
            FileType.CODE -> R.string.type_code
            FileType.TEXT -> R.string.type_text
            FileType.APK -> R.string.type_apk
            FileType.OTHER -> R.string.type_other
        }

    companion object {
        fun from(f: File): FileItem {
            val ext = f.extension.lowercase()
            return FileItem(
                name = f.name,
                path = f.absolutePath,
                isDir = f.isDirectory,
                size = if (f.isDirectory) 0 else f.length(),
                lastModified = f.lastModified(),
                mime = MimeUtils.guess(ext),
                ext = ext,
            )
        }
    }
}

enum class SortBy(val key: String, val labelRes: Int) {
    NAME("name", R.string.sort_name),
    SIZE("size", R.string.sort_size),
    DATE("date", R.string.sort_date),
    TYPE("type", R.string.sort_type);

    companion object {
        fun fromKey(k: String): SortBy = entries.firstOrNull { it.key == k } ?: NAME
    }
}

enum class ViewMode(val key: String) {
    LIST("list"), GRID("grid");

    companion object {
        fun fromKey(k: String): ViewMode = entries.firstOrNull { it.key == k } ?: LIST
    }
}

/** File listing, sorting and recursive transfer helpers. */
object FileUtils {

    val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg", "ico", "avif", "psd")
    val videoExt = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "3gp", "3g2", "m4v", "ts", "mpg", "mpeg", "rmvb", "rm", "f4v", "m2ts")
    val audioExt = setOf("mp3", "wav", "flac", "aac", "ogg", "oga", "m4a", "wma", "opus", "mid", "midi", "amr", "aiff", "ape")
    private val archiveExt = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "jar", "iso")

    /**
     * Source code and markup/config formats — one category of its own.
     *
     * They used to be lumped into [textExt], which meant a project folder read
     * as "documents" and the code category could not exist. `txt` and `md` are
     * deliberately *not* here: they stay in [textExt] (the 文档 category), which
     * is what the user asked for.
     */
    val codeExt = setOf(
        // JVM / Android
        "kt", "kts", "java", "gradle", "groovy", "scala", "clj", "cljs", "sc",
        // scripts & shells
        "py", "pyw", "rb", "php", "pl", "pm", "lua", "sh", "bash", "zsh", "fish",
        "bat", "cmd", "ps1",
        // web (`ts` is deliberately absent: .ts files are MPEG transport
        // streams in [videoExt], which is checked first, so listing it here
        // would only promise something the type can never deliver)
        "js", "mjs", "cjs", "jsx", "tsx", "vue", "svelte", "css", "scss",
        "sass", "less", "html", "htm", "xhtml", "asp", "jsp", "ejs", "erb",
        // systems languages
        "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs", "go", "rs", "swift",
        "m", "mm", "dart", "zig", "nim", "asm", "s", "v", "sv", "vhd", "vhdl",
        // data / config / markup
        "json", "jsonc", "xml", "yml", "yaml", "toml", "ini", "cfg", "conf",
        "properties", "mk", "cmake", "proto", "graphql", "gql", "tf", "hcl",
        // query / docs-as-code / misc
        "sql", "tex", "bib", "ipynb", "hs", "ex", "exs", "erl", "hrl", "jl",
        "rkt", "r",
    )

    private val textExt = setOf("txt", "log", "md", "markdown", "mdown", "mkd", "csv", "tsv", "srt", "vtt")
    private val documentExt = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx")

    fun typeOf(item: FileItem): FileType = when {
        item.isDir -> FileType.FOLDER
        item.ext in imageExt -> FileType.IMAGE
        item.ext in videoExt -> FileType.VIDEO
        item.ext in audioExt -> FileType.AUDIO
        item.ext in archiveExt -> FileType.ARCHIVE
        item.ext == "apk" -> FileType.APK
        item.ext in documentExt -> FileType.DOCUMENT
        item.ext in codeExt -> FileType.CODE
        item.ext in textExt -> FileType.TEXT
        else -> FileType.OTHER
    }

    /**
     * Collator for display names, per thread.
     *
     * [java.text.Collator] is not thread-safe and two panes can sort at the same
     * time, so each thread gets its own instance. PRIMARY strength makes
     * "Apple" and "apple" compare equal (the case tie-break below still keeps the
     * order deterministic) and sorts CJK by pinyin instead of by code point,
     * which is what users expect from a file list.
     */
    private val nameCollator = object : ThreadLocal<java.text.Collator>() {
        override fun initialValue(): java.text.Collator =
            java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
                strength = java.text.Collator.PRIMARY
                decomposition = java.text.Collator.CANONICAL_DECOMPOSITION
            }
    }

    /**
     * Natural name comparison: digit runs compare as numbers, everything else
     * through the locale collator.
     *
     * Plain `String.compareTo` put "第10章" before "第2章" and "file10" before
     * "file2", which is exactly what made remote listings look randomly sorted.
     * Equal results fall back to a case-sensitive comparison so the order never
     * depends on the input order.
     */
    fun compareNames(a: String, b: String): Int {
        if (a == b) return 0
        val coll = nameCollator.get()!!
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i
                while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j
                while (ej < b.length && b[ej].isDigit()) ej++
                // Strip leading zeros before comparing lengths, so "007" == "7".
                var si = i
                while (si < ei - 1 && a[si] == '0') si++
                var sj = j
                while (sj < ej - 1 && b[sj] == '0') sj++
                val la = ei - si
                val lb = ej - sj
                if (la != lb) return if (la < lb) -1 else 1
                val c = a.substring(si, ei).compareTo(b.substring(sj, ej))
                if (c != 0) return if (c < 0) -1 else 1
                i = ei
                j = ej
            } else {
                var ei = i
                while (ei < a.length && !a[ei].isDigit()) ei++
                var ej = j
                while (ej < b.length && !b[ej].isDigit()) ej++
                val c = coll.compare(a.substring(i, ei), b.substring(j, ej))
                if (c != 0) return if (c < 0) -1 else 1
                i = ei
                j = ej
            }
        }
        // A prefix sorts before the longer name ("file" < "file1").
        val restA = a.length - i
        val restB = b.length - j
        if (restA != restB) return if (restA < restB) -1 else 1
        val c = a.compareTo(b)
        return if (c < 0) -1 else if (c > 0) 1 else 0
    }

    /** Comparator for one sort field; [asc] applied here so the sort stays stable. */
    private fun <T> comparatorFor(
        by: SortBy,
        asc: Boolean,
        name: (T) -> String,
        size: (T) -> Long,
        date: (T) -> Long,
        ext: (T) -> String,
        tie: (T) -> String,
    ): Comparator<T> = Comparator { a, b ->
        val c = when (by) {
            SortBy.NAME -> compareNames(name(a), name(b))
            SortBy.SIZE -> size(a).compareTo(size(b))
            SortBy.DATE -> date(a).compareTo(date(b))
            SortBy.TYPE -> {
                val ea = ext(a)
                val eb = ext(b)
                if (ea == eb) compareNames(name(a), name(b)) else compareNames(ea, eb)
            }
        }
        val directed = if (asc) c else -c
        // Total order: equal keys never depend on the incoming (network)
        // order, which used to reshuffle rows between two identical loads.
        if (directed != 0) directed else compareNames(tie(a), tie(b))
    }

    /** Folders first, then files; sort order applies inside each group. */
    fun sort(items: List<FileItem>, by: SortBy, asc: Boolean, showHidden: Boolean): List<FileItem> {
        val visible = items.filter { showHidden || !it.name.startsWith(".") }
        val comparator = comparatorFor<FileItem>(
            by, asc,
            name = { it.name },
            size = { it.size },
            date = { it.lastModified },
            ext = { it.ext },
            tie = { it.path },
        )
        val dirs = visible.filter { it.isDir }.sortedWith(comparator)
        val files = visible.filter { !it.isDir }.sortedWith(comparator)
        return dirs + files
    }

    /** Same sort semantics as [sort] for remote listings (folders first, then
     *  name/size/date/type within each group, asc/desc within the group).
     *  TYPE compares the extension, mirroring the local comparator. */
    fun sortNet(entries: List<NetEntry>, by: SortBy, asc: Boolean): List<NetEntry> {
        val comparator = comparatorFor<NetEntry>(
            by, asc,
            name = { it.name },
            size = { it.size },
            date = { it.lastModified },
            ext = { it.name.substringAfterLast('.', "").lowercase() },
            tie = { it.path },
        )
        val dirs = entries.filter { it.isDir }.sortedWith(comparator)
        val files = entries.filter { !it.isDir }.sortedWith(comparator)
        return dirs + files
    }

    /** Returns name (with suffix if needed) so that dir/name does not exist yet. */
    fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (File(dir, "$base ($i)$ext").exists()) i++
        return "$base ($i)$ext"
    }

    fun countFiles(f: File): Long =
        if (f.isFile) 1 else f.listFiles()?.sumOf { countFiles(it) } ?: 0

    /** Total bytes under [f] (recursive), for byte-level progress. */
    fun totalBytes(f: File): Long =
        if (f.isFile) f.length()
        else f.listFiles()?.sumOf { totalBytes(it) } ?: 0

    private fun canonical(f: File): String? = try {
        f.canonicalPath
    } catch (e: Exception) {
        null
    }

    /** True when [dst] is [src] itself or lies inside it. */
    fun isInside(src: File, dst: File): Boolean {
        val s = canonical(src) ?: return false
        val d = canonical(dst) ?: return false
        return d == s || d.startsWith(s + File.separator)
    }

    /**
     * Copies [src] into [dstDir] under [targetName].
     *
     * Files are streamed in 64 KiB chunks so large copies show live progress
     * and respond to cancellation mid-file.
     *
     * The copy is built under a temporary name in [dstDir] and only takes the
     * real name once every byte arrived and the length checks out. That is what
     * makes an *overwrite* safe: the previous target is moved aside (not
     * truncated), the finished copy is renamed into place, and only then is the
     * old version dropped. A failure or a cancel at any point leaves the
     * existing target exactly as it was — before, the target was opened for
     * writing first, so a broken overwrite destroyed both copies.
     *
     * Progress callback fires per chunk with cumulative bytes.
     * Returns false on failure or cancellation.
     */
    fun copyRecursive(
        src: File,
        dstDir: File,
        targetName: String = src.name,
        isCancelled: () -> Boolean,
        onProgress: (done: Long, total: Long, current: String) -> Unit,
    ): Boolean {
        // Copying a folder into itself (or into its own subtree) is a request to
        // recurse forever: the new folder becomes a child of the source while the
        // walk is still reading it, so the tree grows as fast as it is copied.
        // The old code followed it until the stack or the storage gave out.
        if (src.isDirectory && isInside(src, dstDir)) return false
        // Zero-byte trees (an empty folder, an empty file) are legitimate: the
        // byte count is compared against the real total, while the progress
        // denominator stays >= 1 so the bar never divides by zero. The old
        // check compared against the clamped value, so an empty folder could
        // never be copied.
        val realTotal = totalBytes(src)
        val total = realTotal.coerceAtLeast(1)
        val stamp = System.nanoTime().toString(16)
        val tmp = File(dstDir, ".nfcopy-$stamp")
        var done = 0L
        fun copyInto(s: File, d: File): Boolean {
            if (isCancelled()) return false
            if (s.isDirectory) {
                if (!d.isDirectory && !d.mkdirs()) return false
                val kids = s.listFiles() ?: return false
                return kids.all { copyInto(it, File(d, it.name)) }
            }
            d.parentFile?.mkdirs()
            val fileTotal = s.length()
            var streamOk = true
            try {
                s.inputStream().use { ins ->
                    d.outputStream().use { outs ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (isCancelled()) { streamOk = false; break }
                            val n = ins.read(buf)
                            if (n < 0) break
                            outs.write(buf, 0, n)
                            done += n
                            onProgress(done, total, s.name)
                        }
                    }
                }
            } catch (e: Exception) {
                streamOk = false
            }
            if (!streamOk || d.length() != fileTotal) {
                try { d.delete() } catch (_: Exception) {}
                return false
            }
            return true
        }
        val copied = try {
            copyInto(src, tmp)
        } catch (e: Throwable) {
            // A deeply nested tree can overflow the stack; the parser-style
            // catch is deliberate so it fails as "not copied", not as a crash.
            false
        }
        if (!copied || done != realTotal) {
            try { tmp.deleteRecursively() } catch (_: Throwable) {}
            return false
        }
        val target = File(dstDir, targetName)
        // Move the old version out of the way instead of deleting it: if the
        // final rename fails, the old file goes back and nothing is lost.
        var backup: File? = null
        if (target.exists()) {
            val b = File(dstDir, ".nfbak-$stamp")
            if (!target.renameTo(b)) {
                try { tmp.deleteRecursively() } catch (_: Throwable) {}
                return false
            }
            backup = b
        }
        if (!tmp.renameTo(target)) {
            backup?.renameTo(target)
            try { tmp.deleteRecursively() } catch (_: Throwable) {}
            return false
        }
        try { backup?.deleteRecursively() } catch (_: Throwable) {}
        onProgress(done, total, src.name)
        return true
    }

    fun deleteRecursive(f: File): Boolean = f.deleteRecursively()

    /**
     * Cheap "is this really text?" probe for extensions that mean two different
     * things.
     *
     * `.ts` is both an MPEG transport stream (video) and TypeScript (source),
     * and the type is decided from the extension alone — so a source file was
     * handed to the video player and could not be read at all. Sniffing the
     * head is enough to tell them apart: text has no NUL byte, and almost
     * everything in it is a printable character or a newline/tab.
     *
     * Deliberately conservative: anything above 4 MB, empty, or with a single
     * NUL in the first [probe] bytes is treated as binary, because that is the
     * common case for this extension and the cost of a wrong "text" verdict is
     * opening a video as mojibake.
     */
    fun looksLikeText(file: File, probe: Int = 4096): Boolean {
        return try {
            if (!file.isFile || file.length() == 0L) return false
            if (file.length() > 4L * 1024 * 1024) return false
            val buf = ByteArray(probe)
            val n = file.inputStream().use { it.read(buf) }
            if (n <= 0) return false
            var printable = 0
            for (i in 0 until n) {
                val b = buf[i].toInt() and 0xFF
                if (b == 0) return false
                if (b == 9 || b == 10 || b == 13 || b >= 32) printable++
            }
            printable * 10 >= n * 9
        } catch (e: Exception) {
            false
        }
    }
}
