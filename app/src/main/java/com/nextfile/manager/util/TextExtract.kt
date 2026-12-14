package com.nextfile.manager.util

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Turns a file into plain text for the full-text index.
 *
 * Two families are supported:
 *
 *  * plain text and source code, read directly (txt / md / log / csv and the
 *    ~70 code extensions), via [readPlain];
 *  * rich documents, through a tiny built-in parser: [PdfText] for text PDFs,
 *    [DocxText] / [XlsxText] / [PptxText] / [OdtText] for the ZIP-of-XML
 *    formats and [EpubText] for .epub. No third-party library is involved, so
 *    the APK does not grow.
 *
 * Old binary formats (.doc / .xls / .ppt) and .rtf are still out of scope.
 *
 * Every read is bounded so indexing a storage tree can never blow up the heap:
 * files above the limit are skipped rather than truncated (a truncated body
 * would produce hits that point at text the file does not actually contain at
 * that line).
 */
object TextExtract {

    /**
     * Files larger than this are not indexed. Matches the editor's read limit:
     * a file it refuses to open has no business being searchable.
     */
    const val DEFAULT_MAX_BYTES = 2 * 1024 * 1024

    private const val SNIFF_BYTES = 8192

    /**
     * Outcome of [readTimed].
     *
     * A plain `String?` cannot tell "this file has no text" from "this file never
     * answered", and the two need different handling: the first is normal and
     * costs nothing, the second has to be remembered so the next pass does not
     * sit through the same wait again.
     */
    sealed class ExtractResult {
        class Ok(val body: String) : ExtractResult()
        object None : ExtractResult()
        object Timeout : ExtractResult()

        /**
         * The document was not opened because the heap could not take it.
         *
         * This is not "the file has no text" and not "the file is broken": it
         * says the *device* was out of room at that moment, so the pass must
         * not remember it as a bad file — the same document parses fine once
         * the app is not holding a file list, a bitmap cache and a progress
         * page at the same time.
         */
        object Memory : ExtractResult()
    }

    /**
     * How long one document may take before it is given up on.
     *
     * The per-file `try/catch` added earlier only catches *thrown* failures; a
     * file that never throws — a parser loop that cannot make progress, a read
     * from a dying SD card, a FIFO — leaves the build parked on that file
     * forever, at the same counter value, on every retry. That is the report
     * this constant answers. Twenty-five seconds is several times a legitimate
     * worst case (a 12 MB PDF of dense text on a slow phone).
     */
    const val DEFAULT_PARSE_TIMEOUT_MS = 25_000L

    /**
     * Runs [read] with a wall-clock deadline.
     *
     * The parse runs on its own daemon thread so a stuck call cannot hold the
     * indexing thread. On timeout the task is interrupted (the PDF loops check
     * for that) and the executor is thrown away — a single-thread executor
     * whose thread is still spinning would otherwise never run another task.
     *
     * Leaked threads are capped: after [MAX_LEAKED] timeouts the guard stops
     * opening rich documents for the rest of the pass, so a device with a
     * whole folder of hostile files cannot turn into a thread explosion.
     * Those documents stay PENDING — they are never parsed on the indexing
     * thread without a deadline (1.39.10).
     */
    fun readTimed(
        file: File,
        maxBytes: Int = DEFAULT_MAX_BYTES,
        timeoutMs: Long = DEFAULT_PARSE_TIMEOUT_MS,
    ): ExtractResult {
        // Refuse a document the heap cannot hold *before* opening it.
        //
        // Every parser below is already wrapped in `catch (Throwable)`, so an
        // OutOfMemoryError inside one costs that file and nothing else — but
        // only if it is *that* thread that allocates when the heap runs out.
        // While a build is running the main thread is redrawing the progress
        // page four times a second, and it is perfectly capable of being the
        // one that asks for the last megabyte: its OOM is not caught by
        // anything, and the process dies. That is the "indexing reached one
        // file and the app just closed" report — the file is not the culprit,
        // the peak it asks for is.
        val rich = isRich(file)
        if (rich && !fitsHeap(file)) return ExtractResult.Memory

        // 1.39.10: never parse on the indexing thread without a deadline.
        // The old fallback ("inline()") ran the parser right here once the
        // guard was exhausted; one unresponsive document then parked the whole
        // build forever, with no heartbeat and no way to cancel. A rich
        // document is left PENDING for a later pass instead. Plain text still
        // gets its own timed task below: it is capped at 2 MB and decoded in
        // pure Java, so it cannot be the stuck call and must not be dropped
        // because of an unrelated PDF.
        if (!timedUseful && rich) return ExtractResult.Memory

        // Only one *document* may be open at a time.
        //
        // A parse that runs past its deadline is interrupted, but a parser that
        // is stuck inside a native call does not notice, and its 12 MB file
        // string, inflated page buffers and text copies stay alive. The old
        // code allowed up to six of those (MAX_LEAKED) before giving up, so a
        // batch of heavy PDFs accumulated six overlapping peaks: the *main*
        // thread then died of an OutOfMemoryError nobody can catch, which is
        // what "it closes on this PDF" looked like. Refusing to open a second
        // document until the first one has really returned caps the peak at
        // one — plus one, if the first has been stuck for longer than a build
        // can afford to wait.
        //
        // Plain text is exempt: a 2 MB file peaks at a few megabytes, it cannot
        // be the reason the heap runs out, and gating it would stall the whole
        // pass behind a stubborn PDF.
        if (rich && activeParses.get() > 0) {
            if (activeParses.get() >= 2) {
                // Two are already stuck: stop paying for timeout threads for
                // the rest of this pass. The old code fell back to parsing on
                // this thread with no deadline at all ("slow but bounded" was
                // simply wrong — a parser that never returns is unbounded).
                // Leave this document PENDING and let the pass end normally.
                timedUseful = false
                return ExtractResult.Memory
            }
            if (System.currentTimeMillis() - lastParseStartAt < BUSY_GIVEUP_MS) {
                return ExtractResult.Memory
            }
        }
        // The slot taken below has to be handed back exactly once, however the
        // parse ends. The worker's own `finally` only runs when the worker
        // actually unwinds: a parse abandoned by the deadline and stuck inside
        // a native call never reaches it, so the counter stayed above zero for
        // the rest of the process. Every later rich document then either waited
        // out BUSY_GIVEUP_MS or, once a second parse was refused, was bounced
        // as Memory — which is what "full-text search stops after the first few
        // PDFs" looked like. `released` makes the hand-back idempotent so both
        // sides can call it.
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun release() {
            if (released.compareAndSet(false, true)) parseFinished()
        }
        val task = java.util.concurrent.FutureTask(
            java.util.concurrent.Callable {
                try {
                    read(file, maxBytes)
                } finally {
                    release()
                }
            }
        )
        lastParseStartAt = System.currentTimeMillis()
        activeParses.incrementAndGet()
        return try {
            executor().execute(task)
            val body = try {
                task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                task.cancel(true)
                discardExecutor()
                if (++leaked >= MAX_LEAKED) timedUseful = false
                // Give the slot back here instead of waiting for a worker that
                // may never return. A zombie still holding its buffers is
                // covered by fitsHeap(), which prices the next document against
                // the heap that is free *right now* — the counter was only ever
                // a coarse second line of defence.
                release()
                return ExtractResult.Timeout
            }
            noteHeap()
            if (body != null) ExtractResult.Ok(body) else ExtractResult.None
        } catch (e: InterruptedException) {
            // cancel() interrupts the worker to break out of task.get().
            // Reporting None here used to mark that document NO_TEXT for good,
            // i.e. an interrupted read became a permanent, invisible skip.
            // Keep it PENDING so the next pass reads it again.
            task.cancel(true)
            discardExecutor()
            release()
            Thread.currentThread().interrupt()
            ExtractResult.Memory
        } catch (e: Throwable) {
            // RejectedExecution (executor shut down under us) or an Error from
            // the worker: the file is unreadable, not the build.
            task.cancel(true)
            discardExecutor()
            release()
            ExtractResult.None
        }
    }

    /** Parses currently in flight (see [readTimed]). */
    private val activeParses = java.util.concurrent.atomic.AtomicInteger(0)

    /** `System.currentTimeMillis()` of the newest parse that was started. */
    @Volatile
    private var lastParseStartAt = 0L

    /** Decrements without ever going negative, even if a leak is double-counted. */
    private fun parseFinished() {
        if (activeParses.get() > 0) activeParses.decrementAndGet()
    }

    /** After this long a stuck parse stops blocking the next document. */
    private const val BUSY_GIVEUP_MS = 20_000L

    /** True for the formats that are parsed rather than decoded as text. */
    private fun isRich(file: File): Boolean =
        file.extension.lowercase() in RICH

    private val RICH = setOf("pdf", "docx", "epub", "pptx", "xlsx", "odt")

    /**
     * What one document needs on top of its own bytes, in bytes.
     *
     * Both families are bounded by their own caps rather than by the file: the
     * text of a .docx is at most one 8 MB XML part (16 MB as a string, plus the
     * stripped copy), and a PDF is mapped to a string of twice its size plus
     * one 4 MB page of drawing operators. Measured peaks stay under 60 MB.
     */
    private const val PEAK_EXTRA = 32L * 1024 * 1024

    /** Multiplier on the file itself: a 2-byte-per-char string plus a copy. */
    private const val PEAK_FACTOR = 2L

    /**
     * A PDF's peak is dominated by decoded object streams, CMap copies and page
     * buffers, not by the file length. Two times the file plus 32 MB badly
     * underestimated a 3~5 MB CJK book: its process RSS can jump by hundreds of
     * MB, which is what the low-memory killer acts on and what no Java-side
     * catch can intercept. This only ever refuses more than the old estimate.
     */
    private const val PDF_PEAK_FACTOR = 3L
    private const val PDF_PEAK_EXTRA = 64L * 1024 * 1024

    /**
     * Share of the *free* heap one document may plan to occupy.
     *
     * Well under half is left to the rest of the app on purpose: the file list,
     * the image cache and the progress page are all alive while a build runs,
     * and it is the main thread — not the parser — that dies when the last
     * megabyte is handed out.
     */
    private const val HEAP_SHARE = 0.6

    /** Below this much free heap the pass stops opening big documents. */
    private const val HEAP_LOW_WATER = 24L * 1024 * 1024

    /** Once the heap got this tight, nothing above this size is opened again. */
    private const val DEGRADED_DOC_BYTES = 4L * 1024 * 1024

    /**
     * When a parse last left the heap tight; 0 means "not degraded".
     *
     * This used to be a plain latch, cleared only when a build started. On a
     * phone whose heap hovers around the low-water mark one hit suppressed
     * every document above [DEGRADED_DOC_BYTES] for the rest of the pass, even
     * after a collection had freed tens of megabytes — the pass then finished
     * having indexed a handful of files, which is the other half of the
     * "search only finds the first few documents" report. It is a cooldown now:
     * large documents are held back for [DEGRADED_COOLDOWN_MS], then measured
     * again.
     */
    @Volatile
    private var degradedAt = 0L

    /** How long a tight-heap reading suppresses large documents. */
    private const val DEGRADED_COOLDOWN_MS = 45_000L

    private fun degradedNow(): Boolean =
        degradedAt != 0L && System.currentTimeMillis() - degradedAt < DEGRADED_COOLDOWN_MS

    /** Bytes the runtime could still hand out right now, without collecting. */
    private fun freeNow(): Long {
        val rt = Runtime.getRuntime()
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        return if (free > 0) free else 0
    }

    /**
     * True when this document fits in the room that is actually available.
     *
     * A refusal is checked twice: the second reading is taken after a
     * collection, because the first one sees whatever garbage the previous
     * document left behind and would answer "no room" when a collection frees
     * tens of megabytes. Collecting only in the doubtful case keeps the check
     * free for the thousands of files that fit anyway.
     */
    /**
     * LMK ranks processes by PSS, not by the Java heap. fitsHeap() alone
     * could answer "yes" while this process was already the first one the
     * kernel would reclaim - which is exactly the report where opening a
     * 5 MB PDF closed the whole app with no Java crash record. Both readings
     * come from /proc (no Context, no permission) and are taken before the
     * file is opened. A kernel that does not expose them returns 0 and the
     * old heap-only check stays in force: this gate can only ever refuse a
     * document, never allow one that used to be refused.
     */
    private const val LMK_SYSTEM_RESERVE = 256L * 1024 * 1024
    private const val LMK_PROCESS_RSS = 240L * 1024 * 1024

    private fun procValue(path: String, prefix: String): Long = try {
        java.io.BufferedReader(java.io.FileReader(path)).use { r ->
            var found = 0L
            while (true) {
                val l = r.readLine() ?: break
                if (l.startsWith(prefix)) {
                    found = l.removePrefix(prefix).trim().split(Regex("\\s+"))[0]
                        .toLongOrNull()?.times(1024L) ?: 0L
                    break
                }
            }
            found
        }
    } catch (_: Throwable) {
        0L
    }

    /** False only when the system, or this process, is already near an LMK kill. */
    private fun systemHasRoom(need: Long): Boolean {
        val avail = procValue("/proc/meminfo", "MemAvailable:")
        if (avail > 0L && avail < LMK_SYSTEM_RESERVE + need) return false
        val rss = procValue("/proc/self/status", "VmRSS:")
        if (rss > 0L && rss + need > LMK_PROCESS_RSS) return false
        return true
    }

    private fun fitsHeap(file: File): Boolean {
        val len = file.length()
        if (len <= 0) return false
        if (degradedNow() && len > DEGRADED_DOC_BYTES) return false
        val need = if (file.extension.equals("pdf", ignoreCase = true)) {
            len * PDF_PEAK_FACTOR + PDF_PEAK_EXTRA
        } else {
            len * PEAK_FACTOR + PEAK_EXTRA
        }
        if (!systemHasRoom(need)) return false
        if (need <= (freeNow() * HEAP_SHARE).toLong()) return true
        System.gc()
        return need <= (freeNow() * HEAP_SHARE).toLong()
    }

    /**
     * Low-water check after each document (the parsers swallow their own OOM).
     *
     * Same double reading as [fitsHeap]: a build that has just parsed a 12 MB
     * PDF looks out of memory until its garbage is collected, and taking the
     * first reading seriously would suppress every large document for the rest
     * of the pass for no reason.
     */
    private fun noteHeap() {
        if (degradedNow()) return
        if (freeNow() >= HEAP_LOW_WATER) return
        System.gc()
        if (freeNow() < HEAP_LOW_WATER) degradedAt = System.currentTimeMillis()
    }

    /** Cleared when too many parses had to be abandoned; restored by [resetGuard].
     *  When false, rich documents are skipped as PENDING instead of being
     *  parsed without a deadline. */
    @Volatile
    private var timedUseful = true

    @Volatile
    private var leaked = 0

    @Volatile
    private var exec: java.util.concurrent.ExecutorService? = null

    private const val MAX_LEAKED = 6

    @Synchronized
    private fun executor(): java.util.concurrent.ExecutorService =
        exec ?: java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "text-extract").apply { isDaemon = true }
        }.also { exec = it }

    @Synchronized
    private fun discardExecutor() {
        val old = exec ?: return
        exec = null
        try {
            old.shutdownNow()
        } catch (_: Throwable) {
        }
        // Give the abandonned parse a moment to unwind before the next one
        // starts. Without this the two documents are alive at the same time —
        // the timed-out one still holding its byte array, string and inflate
        // buffer — and their peaks add up, which is how a single pathological
        // file could take the whole process down a few files later.
        try {
            old.awaitTermination(ABANDON_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    /** How long a timed-out parse gets to release its buffers. */
    private const val ABANDON_WAIT_MS = 2_000L

    /** Called when a build starts so one bad pass does not disable the guard. */
    @Synchronized
    fun resetGuard() {
        leaked = 0
        timedUseful = true
        degradedAt = 0L
    }

    /** Returns the file's text, or null when it is binary, empty, too big or unreadable. */
    fun read(file: File, maxBytes: Int = DEFAULT_MAX_BYTES): String? {
        return try {
            when (file.extension.lowercase()) {
                "pdf" -> return PdfText.read(file)
                "docx" -> return DocxText.read(file)
                "epub" -> return EpubText.read(file)
                "pptx" -> return PptxText.read(file)
                "xlsx" -> return XlsxText.read(file)
                "odt" -> return OdtText.read(file)
                // Old binary Office formats (.doc / .xls / .ppt) are OLE
                // compound files: reading them as text would index noise, and
                // a real parser needs a FAT reader plus three record formats.
                // .rtf is a markup format, not plain text, and is left out for
                // the same reason: without its control-word parser it would
                // index `\pard\f0\fs24` as if it were content.
                "doc", "xls", "ppt", "rtf" -> return null
                else -> Unit
            }
            readPlain(file, maxBytes)
        } catch (e: OutOfMemoryError) {
            // The parsers swallow their own OOM, but `readPlain` (a 2 MB byte
            // array plus its decoding) can still surface one here. Remember it
            // so the remaining documents are opened only if they are small.
            degradedAt = System.currentTimeMillis()
            null
        } catch (e: Throwable) {
            null
        }
    }

    private fun readPlain(file: File, maxBytes: Int): String? {
        return try {
            if (!file.isFile) return null
            val len = file.length()
            if (len <= 0 || len > maxBytes) return null
            val bytes = file.readBytes()
            if (bytes.size > maxBytes) return null
            // 1.39.19 (3.2): UTF-16/32 text is full of NUL bytes and would be
            // rejected by the ratio test. A recognised BOM is proof of text,
            // so decode it before the binary sniff; a file with no BOM still
            // goes through looksBinary unchanged.
            if (bomCharset(bytes) == null && looksBinary(bytes)) return null
            val text = decode(bytes) ?: return null
            // Normalise line endings once, so a hit's line number is computed
            // on the same text the editor will show.
            TextNorm.fix(text.replace("\r\n", "\n").replace('\r', '\n'))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * A NUL byte is the cheapest reliable signal: UTF-8 / GBK text never
     * contains one, while archives, images, office files and APKs are full of
     * them. The >1% threshold tolerates the odd stray NUL in a text file.
     */
    private fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, SNIFF_BYTES)
        var zeros = 0
        for (i in 0 until n) if (bytes[i] == 0.toByte()) zeros++
        return zeros > n / 100
    }

    /**
     * 1.39.19 (3.2): BOM -> charset + number of bytes to skip. UTF-32 is
     * checked first: LE32's first two bytes are also UTF-16LE's BOM. Android's
     * charset names accept "UTF-16LE"/"UTF-32BE" etc. on all API levels.
     */
    private fun bomCharset(bytes: ByteArray): Pair<Charset, Int>? = when {
        bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() &&
            bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte() ->
            Charset.forName("UTF-32LE") to 4
        bytes.size >= 4 && bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
            bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte() ->
            Charset.forName("UTF-32BE") to 4
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
            Charset.forName("UTF-16LE") to 2
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
            Charset.forName("UTF-16BE") to 2
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte() -> Charsets.UTF_8 to 3
        else -> null
    }

    private fun decode(bytes: ByteArray): String? {
        // 1.39.19 (3.2): an explicit BOM decides the encoding outright — do
        // not try UTF-8 first on UTF-16 bytes (that would produce mojibake).
        bomCharset(bytes)?.let { (cs, skip) ->
            return strict(bytes, skip, cs)
        }
        // UTF-8 first, and *strictly*: GBK Chinese text is very often valid
        // UTF-8 by accident, so a lenient decode would silently produce
        // mojibake rather than falling through to the GBK branch.
        strict(bytes, 0, Charsets.UTF_8)?.let { return it }
        // GB18030 is a strict superset of GBK: same bytes for the common
        // range, plus the four-byte sequences GBK cannot represent. Trying
        // GBK first keeps the legacy path byte-for-byte identical; GB18030
        // only picks up what GBK would reject.
        return try {
            strict(bytes, 0, Charset.forName("GBK"))
                ?: strict(bytes, 0, Charset.forName("GB18030"))
        } catch (e: Exception) {
            null
        }
    }

    private fun strict(bytes: ByteArray, offset: Int, cs: Charset): String? = try {
        cs.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
            .toString()
    } catch (e: CharacterCodingException) {
        null
    }
}
