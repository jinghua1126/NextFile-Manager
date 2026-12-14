package com.nextfile.manager.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/** One full-text hit: the file, the line the match starts on, and a snippet. */
data class TextHit(
    val path: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    /** 1-based line number of the match, for the "第 N 行" label and the jump. */
    val line: Int,
    /** A single-line excerpt around the match. */
    val snippet: String,
    /** Offset of the match inside [snippet] (for highlighting). */
    val hitStart: Int,
    /** Length of the match inside [snippet]. */
    val hitLength: Int,
    /**
     * 0-based character offset of the match in the file's extracted text, or
     * -1 when unknown.
     *
     * The preview needs to reopen the file at the match, and this is the only
     * coordinate that cannot drift: the scanner knows the chunk and the offset
     * inside it, and chunks are cut at a fixed character count, so the absolute
     * position is one multiplication away. Everything else the hit carries is a
     * *summary* — [line] is a count of newlines that a re-index can invalidate,
     * and [snippet] is clipped to one line, so the end of a match that spans a
     * line break is missing from it.
     */
    val pos: Int = -1,
)

/** How a content query is matched. Persisted by key, so the names are ABI. */
enum class TextSearchMode(val key: String) {
    /** Literal substring, case-sensitive. */
    EXACT("exact"),

    /** Kotlin [Regex], case-insensitive and multiline. */
    REGEX("regex");

    companion object {
        /**
         * A stored key wins; anything else — including `"fuzzy"` from an
         * install that predates the mode being removed — lands on [EXACT],
         * which is what the UI offers.
         */
        fun fromKey(k: String?): TextSearchMode =
            entries.firstOrNull { it.key.equals(k, ignoreCase = true) } ?: EXACT
    }
}

/**
 * Full-text index: the text of every indexed file, stored in fixed-size chunks.
 *
 * Kept in its own database on purpose. [FileIndexDb] already carries the file
 * tree, and adding a body column to it would multiply the size of a table that
 * every search keystroke reads; a separate file can also be deleted wholesale
 * (and rebuilt) without touching the file index.
 *
 * ## Why chunks instead of one row per file
 *
 * A single row holding a whole 2 MB file cannot be read back: Android fills a
 * `CursorWindow` (2 MB by default) with whole rows and throws
 * `SQLiteException: Row too big to fit into CursorWindow` when one row exceeds
 * it, which aborts the *entire* query — one large file poisoned every search.
 * Bodies are therefore split into [CHUNK_CHARS] pieces, each far below the
 * window limit, and the searcher stitches them back together by carrying
 * [CHUNK_OVERLAP] characters of right context so a match straddling a chunk
 * edge is still found exactly once.
 *
 * Search is a linear scan done in Kotlin rather than `LIKE '%kw%'` in SQL.
 * Reasons: one code path can then serve exact / regular-expression queries,
 * the snippet/highlight offsets fall out of the same match, and SQL
 * has no sane way to return "where in this 50 KB body did it hit".
 *
 * The scan is bounded by the number of rows and the stored text size, not by a
 * document count. Which files become candidates is decided by
 * [FileIndexDb.textCandidates]; the budget on how much text is worth keeping
 * lives in [TextIndexer], where it is measured on extracted characters rather
 * than on the size of the source file.
 */
object TextIndexDb {

    private const val DB_NAME = "text_index.db"

    /**
     * 2 = bodies moved out of one row per file into chunks; 3 = per-chunk
     * character fingerprints, which is what turns a full read into a lookup;
     * 4 = a durable per-document state table, so "is the index complete" is
     * answered by the database instead of by a worker's memory;
     * 5 = per-document content fingerprint [COL_CF] on the state table, so a
     * file whose bytes changed while mtime/size were preserved is still
     * re-indexed (1.39.19 / 3.1).
     */
    private const val DB_VERSION = 5
    private const val COL_CF = "cf"
    private const val TBL_DOC = "docs"
    private const val TBL_BODY = "body"
    private const val TBL_SIG = "sig"
    private const val TBL_STATE = "doc_state"

    /** Text and code files above this size are skipped (editor read limit). */
    const val MAX_FILE_BYTES = 2 * 1024 * 1024

    /**
     * Documents (pdf / docx / epub) get a larger allowance: a real PDF or Word
     * file is routinely bigger than 2 MB, and only its *text* reaches the
     * index — images never do. The parsers keep their own hard caps as well.
     *
     * 12 MB, not 24: [com.nextfile.manager.util.PdfText] already refuses
     * anything above 12 MB, so the larger allowance could only produce
     * "documents with no text" — a 20 MB PDF was opened, rejected by the
     * parser as too big, counted as image-only and retried on every rebuild.
     * It also lets the heap guard in [com.nextfile.manager.util.TextExtract]
     * plan for a peak it can actually defend.
     */
    const val MAX_DOC_BYTES = 12L * 1024 * 1024

    /**
     * Characters per body row. 60 k characters is at most 180 KB of UTF-8, an
     * order of magnitude below the cursor window limit.
     */
    private const val CHUNK_CHARS = 60_000

    /**
     * Characters of the next chunk repeated at the end of each row, so a match
     * starting near the edge still sees its whole text. Also the longest
     * literal/regex match that can span a chunk edge.
     */
    private const val CHUNK_OVERLAP = 512

    /** Paths per `WHERE path IN (...)` query (SQLite's variable limit is 999). */
    private const val META_CHUNK = 400

    /**
     * Upper bound on hits collected before sorting by date, to cap memory.
     * 1.39.19 (2.4): raised 2000 -> 20000 so "newest 200" is chosen from a
     * much wider pool; being hit is now reported to the UI as truncation
     * instead of being passed off as the true total. ~20k TextHits is a few MB.
     */
    private const val MAX_HITS = 20_000

    /**
     * Matches enumerated for the single file the user expanded in the results.
     *
     * Not a search limit: the search itself stops at the first match per file.
     * This one bounds the list a row can unfold to, so a document that mentions
     * the word eight hundred times cannot make one tap expensive.
     */
    const val MAX_MATCHES_PER_FILE = 500

    /** Workers the scan is split across, at most. */
    private const val PARALLEL_MAX_THREADS = 4

    /**
     * Documents needed before splitting is worth it. Below this the whole scan
     * fits in a couple of seconds anyway, and four cursors would cost more in
     * window memory and contention than they save.
     */
    private const val PARALLEL_MIN_FILES = 2_000

    /** "no lower bound" / "no upper bound" for a scan range. */
    private const val NO_LOW = Long.MIN_VALUE
    private const val NO_HIGH = Long.MAX_VALUE

    /** How much of the index SQLite may map into memory, in bytes. */
    private const val MMAP_BYTES = 128L * 1024 * 1024

    /**
     * Bytes per chunk fingerprint: 4 KB, i.e. 32 768 slots for character pairs.
     *
     * Measured on real Chinese prose (the净土 PDFs the user reported on), a
     * 60 000-character chunk holds ~14 000 distinct character pairs, so about
     * 34% of the bitmap is set. A six-character query carries five pairs, and
     * a chunk survives only if it holds all five: 0.34^5 ≈ 0.5%. On a
     * 25 000-chunk index (roughly 1.5 GB of text) that is ~125 chunks read
     * instead of all of them.
     *
     * A *character* bitmap was tried first and thrown away: Chinese prose uses
     * ~2 500 distinct characters, so every chunk contains `的`, `是`, `不` and
     * most of any real word's characters — it filtered almost nothing. Pairs
     * carry the ordering, which is the information a substring query needs.
     */
    private const val SIG_BYTES = 4096
    private const val SIG_SLOTS = SIG_BYTES * 8

    /** Chunks read per transaction while building fingerprints. */
    private const val SIG_BATCH = 50

    /**
     * Give up on fingerprints when this share of chunks looks like a candidate.
     *
     * Common characters (`的`, `是`) appear in nearly every chunk, and a query
     * made only of them would turn the filter into "read everything, twice".
     * The scan notices and falls back to reading the table straight.
     */
    private const val SIG_FALLBACK_SHARE = 0.6f
    private const val SIG_MIN_CANDIDATES = 64

    private val lock = Any()
    private var helper: SQLiteOpenHelper? = null

    /**
     * Bumped by [reset] every time the index file is replaced.
     *
     * [reset] has to close the connection to delete the file, and a query that
     * is already walking that connection then fails instead of answering. The
     * two are only ever concurrent when the user rebuilds the index with a
     * full-text search running — rare, but it used to surface as a crash rather
     * than as "no results this time".
     */
    @Volatile
    private var gen = 0

    /** True when [t] means "the connection was closed under this query". */
    fun isIndexClosed(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 4) {
            if (c is IllegalStateException && c.message?.contains("closed", true) == true) return true
            if (c is android.database.sqlite.SQLiteException) {
                val m = c.message ?: ""
                if (m.contains("closed", true) || m.contains("not open", true)) return true
            }
            c = c.cause
        }
        return false
    }

    /**
     * Whether every body chunk has a fingerprint: 0 unknown, 1 yes, 2 no.
     *
     * Asked once per process instead of once per query — it is two `COUNT(*)`
     * over tables with tens of thousands of rows. Any write flips it back to
     * unknown, and [backfillSignatures] sets it to 1 when it finishes.
     */
    @Volatile
    private var sigState = 0

    private fun db(ctx: Context): SQLiteDatabase = synchronized(lock) {
        if (helper == null) {
            helper = object : SQLiteOpenHelper(ctx.applicationContext, DB_NAME, null, DB_VERSION) {
                override fun onCreate(d: SQLiteDatabase) = createSchema(d)

                /**
                 * Maps part of the index into the process instead of copying it
                 * through `read()` for every page.
                 *
                 * A search walks the whole body table — gigabytes of pages —
                 * and the copy from the page cache into a SQLite buffer was
                 * pure overhead on that path. Capped at [MMAP_BYTES] so a 32-bit
                 * device still has address space left for the app itself, and
                 * ignored if the SQLite build has no mmap.
                 */
                override fun onConfigure(d: SQLiteDatabase) {
                    try {
                        d.execSQL("PRAGMA mmap_size=$MMAP_BYTES")
                    } catch (_: Exception) {
                    }
                    // 1.39.19 (2.5): freed pages go to the freelist, which
                    // reclaimSpace() drains after a rebuild. Only takes effect
                    // on a fresh DB (SQLite ignores it once tables exist unless
                    // VACUUMed) — old libraries simply keep the old behaviour,
                    // no data loss and no forced VACUUM on upgrade.
                    try {
                        d.execSQL("PRAGMA auto_vacuum=INCREMENTAL")
                    } catch (_: Exception) {
                    }
                }

                override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {
                    // The chunked layout cannot be derived from the old
                    // one-row-per-file shape in place, so anything older than
                    // 2 starts over. From 2 upwards the schema only gains
                    // tables, and [createSchema] is idempotent — dropping a
                    // multi-gigabyte index (hours of PDF parsing) to add an
                    // empty table would be pure loss. The fingerprints are
                    // filled in by [backfillSignatures] afterwards.
                    if (o < 2) {
                        d.execSQL("DROP TABLE IF EXISTS $TBL_BODY")
                        d.execSQL("DROP TABLE IF EXISTS $TBL_SIG")
                        d.execSQL("DROP TABLE IF EXISTS $TBL_DOC")
                        d.execSQL("DROP TABLE IF EXISTS $TBL_STATE")
                    }
                    createSchema(d)
                    // 1.39.19 (3.1): 0 means "unknown" for every pre-existing
                    // row. syncStates fills it in on the next pass without
                    // re-parsing anything — an upgrade must not rebuild a
                    // multi-gigabyte index just to add a column.
                    if (o < 5) {
                        try {
                            d.execSQL(
                                "ALTER TABLE $TBL_STATE ADD COLUMN $COL_CF INTEGER NOT NULL DEFAULT 0"
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            // Write-ahead logging: the index build writes large transactions
            // while the search page (and the preview pane) read the same file.
            // In rollback-journal mode every read waits for the writer, which
            // is what made the whole page feel frozen while indexing.
            try {
                helper!!.setWriteAheadLoggingEnabled(true)
            } catch (_: Exception) {
            }
        }
        helper!!.writableDatabase
    }

    private fun createSchema(d: SQLiteDatabase) {
        d.execSQL(
            "CREATE TABLE IF NOT EXISTS $TBL_DOC (" +
                "path TEXT PRIMARY KEY, name TEXT NOT NULL, " +
                "size INTEGER NOT NULL, mtime INTEGER NOT NULL)"
        )
        d.execSQL("CREATE INDEX IF NOT EXISTS idx_docs_mtime ON $TBL_DOC(mtime)")
        d.execSQL(
            "CREATE TABLE IF NOT EXISTS $TBL_BODY (" +
                "path TEXT NOT NULL, seq INTEGER NOT NULL, text TEXT NOT NULL, " +
                "PRIMARY KEY(path, seq))"
        )
        // One fingerprint per body chunk, in the same order (`nl` is the line
        // count the scanner needs to keep line numbers right without reading
        // the chunk). Kept beside the text rather than inside it so a search
        // can walk this table alone: it is ~1/350th the size of the bodies.
        d.execSQL(
            "CREATE TABLE IF NOT EXISTS $TBL_SIG (" +
                "path TEXT NOT NULL, seq INTEGER NOT NULL, nl INTEGER NOT NULL, " +
                "fp BLOB NOT NULL, PRIMARY KEY(path, seq))"
        )
        // One row per candidate document. PENDING is the only state a killed
        // worker can leave behind, so a SIGKILL can never make a file look
        // finished. It is deliberately separate from `docs`: a file with no
        // text still needs a row explaining why it is not searchable.
        d.execSQL(
            "CREATE TABLE IF NOT EXISTS $TBL_STATE (" +
                "path TEXT PRIMARY KEY, mtime INTEGER NOT NULL, size INTEGER NOT NULL, " +
                "state TEXT NOT NULL, reason TEXT NOT NULL, " +
                "attempts INTEGER NOT NULL, updated INTEGER NOT NULL, " +
                "$COL_CF INTEGER NOT NULL DEFAULT 0)"
        )
        d.execSQL("CREATE INDEX IF NOT EXISTS idx_doc_state_state ON $TBL_STATE(state)")
    }

    /** A document staged for writing; [body] is split into chunks on insert. */
    data class DocRow(
        val path: String,
        val name: String,
        val size: Long,
        val mtime: Long,
        val body: String,
    )

    /** path -> (mtime, size) of what is currently indexed. */
    data class DocMeta(val mtime: Long, val size: Long)

    private data class HitMeta(val name: String, val size: Long, val mtime: Long)

    /**
     * (mtime, size) of the rows already indexed among [paths].
     *
     * Read in chunks of 400 paths instead of `SELECT path, mtime, size` over
     * the whole table: with tens of thousands of rows the full read alone cost
     * 20–30 MB of heap, and only the candidates can ever need an entry.
     */
    fun metaFor(
        ctx: Context,
        paths: Collection<String>,
        onChunk: (Int) -> Boolean = { true },
    ): Map<String, DocMeta> {
        if (paths.isEmpty()) return emptyMap()
        val out = HashMap<String, DocMeta>(paths.size)
        val all = paths.toList()
        val d = db(ctx)
        var i = 0
        while (i < all.size) {
            if (!onChunk(i)) return out
            val chunk = all.subList(i, minOf(i + META_CHUNK, all.size))
            val sql = "SELECT path, mtime, size FROM $TBL_DOC WHERE path IN (" +
                chunk.joinToString(",") { "?" } + ")"
            try {
                d.rawQuery(sql, chunk.toTypedArray())?.use { c ->
                    while (c.moveToNext()) out[c.getString(0)] = DocMeta(c.getLong(1), c.getLong(2))
                }
            } catch (_: Exception) {
            }
            i += META_CHUNK
        }
        return out
    }

    /**
     * Indexed paths that are no longer candidates, streamed one row at a time.
     * Only the stale paths themselves are kept, so a huge index cannot blow up
     * the heap just to find a handful of deleted files.
     *
     * [onRow] receives the number of rows scanned so far and returns false to
     * abort: streaming tens of thousands of rows without a checkpoint was one
     * of the places where "取消" appeared to do nothing.
     */
    fun stalePaths(
        ctx: Context,
        wanted: Set<String>,
        onRow: (Int) -> Boolean = { true },
    ): List<String> {
        val out = ArrayList<String>()
        var scanned = 0
        try {
            db(ctx).rawQuery("SELECT path FROM $TBL_DOC", null)?.use { c ->
                while (c.moveToNext()) {
                    scanned++
                    val p = c.getString(0) ?: continue
                    if (p !in wanted) out.add(p)
                    if ((scanned and 1023) == 0 && !onRow(scanned)) return out
                }
            }
        } catch (_: Exception) {
        }
        onRow(scanned)
        return out
    }

    fun count(ctx: Context): Int = try {
        db(ctx).rawQuery("SELECT COUNT(*) FROM $TBL_DOC", null)?.use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        } ?: 0
    } catch (_: Exception) {
        0
    }

    /**
     * Number of body chunks stored.
     *
     * `count` above counts documents; this counts the text those documents
     * contribute. The pair is what tells "the index is fine" apart from "the
     * index lists files but holds no text at all" — the state where a search
     * legitimately returns nothing while every screen says the build finished.
     * Counting rows on a primary-key index is cheap even at hundreds of
     * thousands of chunks.
     */
    fun bodyRows(ctx: Context): Int = try {
        db(ctx).rawQuery("SELECT COUNT(*) FROM $TBL_BODY", null)?.use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        } ?: 0
    } catch (_: Exception) {
        0
    }

    /** Chunks that carry a fingerprint. Equal to [bodyRows] when covered. */
    fun sigRows(ctx: Context): Int = try {
        db(ctx).rawQuery("SELECT COUNT(*) FROM $TBL_SIG", null)?.use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        } ?: 0
    } catch (_: Exception) {
        0
    }

    /**
     * True when some chunk has no fingerprint yet — an index built by an older
     * version, which [backfillSignatures] has to visit once.
     */
    fun needsSignatures(ctx: Context): Boolean {
        if (sigState == 1) return false
        if (sigState == 2) return true
        val body = bodyRows(ctx)
        // Nothing to cover: an empty index must not send the UI into a
        // "building the fast index" state that ends immediately.
        if (body == 0) {
            sigState = 1
            return false
        }
        val ok = sigRows(ctx) >= body
        sigState = if (ok) 1 else 2
        return !ok
    }

    /**
     * Builds the fingerprints for chunks that were stored before they existed.
     *
     * This reads the *bodies*, not the original files: no PDF is parsed again,
     * so a multi-gigabyte index is covered in the time it takes to decompress
     * its text once (well under a minute), not the hours the parse took. The
     * rows are read in batches and written in their own transaction per batch,
     * so an interrupted run leaves a partially covered table — which the
     * searcher detects and falls back from — and simply starts over next time.
     */
    fun backfillSignatures(
        ctx: Context,
        onProgress: ((Int, Int) -> Unit)? = null,
        stop: (() -> Boolean)? = null,
    ): Boolean {
        val d = db(ctx)
        val total = bodyRows(ctx)
        if (total == 0) {
            sigState = 1
            return true
        }
        try {
            d.delete(TBL_SIG, null, null)
        } catch (_: Exception) {
            return false
        }
        var last = 0L
        var done = 0
        var complete = true
        while (true) {
            // One batch at a time rather than a cursor held across the writes:
            // 50 chunks is ~6 MB of text (a 60 000-character chunk is 120 KB of
            // String), so the heap stays flat while the table is walked.
            val rows = ArrayList<Array<Any>>(SIG_BATCH)
            try {
                d.rawQuery(
                    "SELECT rowid, path, seq, text FROM $TBL_BODY WHERE rowid > ? " +
                        "ORDER BY rowid LIMIT $SIG_BATCH",
                    arrayOf(last.toString()),
                )?.use { c ->
                    while (c.moveToNext()) {
                        rows.add(arrayOf(c.getLong(0), c.getString(1) ?: "", c.getInt(2), c.getString(3) ?: ""))
                    }
                }
            } catch (_: Exception) {
                complete = false
                break
            }
            if (rows.isEmpty()) break
            try {
                d.beginTransaction()
                try {
                    for (r in rows) {
                        val text = r[3] as String
                        val cv = ContentValues(4).apply {
                            put("path", r[1] as String)
                            put("seq", r[2] as Int)
                            put("nl", countNewlines(text, minOf(CHUNK_CHARS, text.length)))
                            put("fp", fingerprint(text))
                        }
                        d.insertWithOnConflict(TBL_SIG, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        done++
                    }
                    d.setTransactionSuccessful()
                } finally {
                    d.endTransaction()
                }
            } catch (_: Exception) {
                complete = false
                break
            }
            last = rows.last()[0] as Long
            onProgress?.invoke(done, total)
            if (stop?.invoke() == true) {
                complete = false
                break
            }
        }
        sigState = if (complete && done >= total) 1 else 2
        return sigState == 1
    }

    fun totalBytes(ctx: Context): Long = try {
        db(ctx).rawQuery("SELECT SUM(size) FROM $TBL_DOC", null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        } ?: 0L
    } catch (_: Exception) {
        0L
    }

    /**
     * Bytes the index currently occupies on disk, WAL included.
     *
     * This is what the build's budget is measured against. `SUM(size)` is the
     * size of the source files, which says nothing about how much room the
     * index itself needs — and in WAL mode the rows just written are still in
     * `-wal`, so counting the database file alone would under-report by a whole
     * transaction batch.
     */
    fun diskBytes(ctx: Context): Long = try {
        val main = ctx.getDatabasePath(DB_NAME)
        var total = 0L
        for (suffix in arrayOf("", "-wal")) {
            val f = java.io.File(main.path + suffix)
            if (f.isFile) total += f.length()
        }
        total
    } catch (_: Exception) {
        0L
    }

    fun clear(ctx: Context) {
        try {
            val d = db(ctx)
            d.delete(TBL_BODY, null, null)
            d.delete(TBL_SIG, null, null)
            d.delete(TBL_DOC, null, null)
            sigState = 0
        } catch (_: Exception) {
        }
    }

    /**
     * Drops every indexed document under [prefix] (that folder and everything
     * below it). Used when the user excludes a folder: the text index would
     * otherwise keep answering with documents whose files are no longer part of
     * the library at all.
     */
    fun deleteUnder(ctx: Context, prefix: String) {
        try {
            val d = db(ctx)
            // substr() rather than LIKE: a folder named "Camera_2024" used to
            // take the rows of "Camera-2024" with it (both "_" and "%" are
            // wildcards), so documents that were still on disk stopped matching.
            val p = prefix.trimEnd('/')
            // length() is SQLite's, not Kotlin's: see FileIndexDb.remove.
            val args = arrayOf(p, p, "$p/")
            d.beginTransaction()
            try {
                for (t in arrayOf(TBL_BODY, TBL_SIG, TBL_DOC)) {
                    d.delete(t, "path = ? OR substr(path,1,length(?)+1)=?", args)
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Rewrites indexed rows from [oldPath]'s subtree to [newPath]'s.
     *
     * Renaming a document used to leave the old-path rows in place (a
     * full-text hit that opened nothing) or, if they were deleted, make the
     * file unfindable until a full rescan — there is no single-file indexer to
     * rebuild just that one document.
     */
    fun renameUnder(ctx: Context, oldPath: String, newPath: String) {
        val o = oldPath.trimEnd('/')
        val n = newPath.trimEnd('/')
        if (o.isEmpty() || o == n) return
        try {
            val d = db(ctx)
            d.beginTransaction()
            try {
                for (t in arrayOf(TBL_BODY, TBL_SIG, TBL_DOC)) {
                    // The renamed node itself…
                    d.execSQL(
                        "UPDATE OR REPLACE $t SET path = ? WHERE path = ?",
                        arrayOf<Any>(n, o),
                    )
                    // …and everything under it keeps its relative suffix.
                    d.execSQL(
                        "UPDATE OR REPLACE $t SET path = ? || substr(path, length(?)+1) " +
                            "WHERE substr(path, 1, length(?)+1) = ?",
                        arrayOf<Any>(n, o, o, "$o/"),
                    )
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Throws the whole index away *and* gives the space back.
     *
     * A rebuild used to call [clear], which only deletes rows: the database
     * file keeps every page it ever allocated, and SQLite does not return them
     * to the filesystem on its own. The build's budget is measured on the file
     * size, so right after "重建索引" the next pass saw a file that was still
     * as large as the previous build and stopped at once with "已达索引容量
     * 上限" — the index never grew again no matter how many times it was
     * rebuilt. Deleting the file is instant and exact, and the schema is
     * recreated on the next open.
     */
    fun reset(ctx: Context) {
        synchronized(lock) {
            gen++
            // 1.39.3: the index build runs in :index while the UI process keeps
            // its own connection open. Deleting the db / -wal / -shm files here
            // used to invalidate that live connection and could corrupt it, and
            // -shm is shared between processes. Wipe the rows in place instead:
            // WAL already serialises writers from both processes.
            sigState = 0
            try {
                val d = db(ctx)
                // 1.39.19 (2.1): the four DELETEs used to be separate
                // auto-commits. A kill between "body deleted" and "state
                // deleted" left docs+state=OK with no body — a file that
                // looked indexed but could never be searched, and which
                // syncStates would keep adopting because mtime/size matched.
                // One transaction makes the wipe all-or-nothing.
                d.beginTransaction()
                try {
                    d.execSQL("DELETE FROM $TBL_BODY")
                    d.execSQL("DELETE FROM $TBL_SIG")
                    d.execSQL("DELETE FROM $TBL_DOC")
                    d.execSQL("DELETE FROM $TBL_STATE")
                    d.setTransactionSuccessful()
                } finally {
                    d.endTransaction()
                }
                // 1.39.19 (2.5): return the freed pages to the filesystem.
                // auto_vacuum is enabled at DB creation; incremental_vacuum
                // drains the freelist without the 2x-space VACUUM needs, and
                // is safe with the UI process' live connection. The cursor
                // MUST be consumed — SQLite yields one row per page and only
                // applies the drain as the rows are fetched.
                reclaimSpace(d)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 1.39.19 (2.5): hand freed pages back after a rebuild. No-op on a library
     * created before auto_vacuum was enabled (PRAGMA returns 0); those get the
     * mode the next time the DB is recreated. Bounded by the freelist itself.
     */
    private fun reclaimSpace(d: SQLiteDatabase) {
        try {
            val mode = d.rawQuery("PRAGMA auto_vacuum", null)?.use {
                if (it.moveToNext()) it.getInt(0) else 0
            } ?: 0
            if (mode != 2) return // 2 = INCREMENTAL
            d.rawQuery("PRAGMA incremental_vacuum", null)?.use { c ->
                while (c.moveToNext()) { /* drain: each row frees one page */ }
            }
        } catch (_: Exception) {
        }
    }

    fun deleteMany(ctx: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        try {
            val d = db(ctx)
            d.beginTransaction()
            try {
                for (p in paths) {
                    d.delete(TBL_BODY, "path = ?", arrayOf(p))
                    d.delete(TBL_SIG, "path = ?", arrayOf(p))
                    d.delete(TBL_DOC, "path = ?", arrayOf(p))
                }
                // doc_state rows are deliberately NOT deleted here: this call
                // also runs for files whose new body could not be extracted,
                // and their FAILED/NO_TEXT reason must survive. Rows for files
                // that really disappeared are removed by syncStates().
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    // ---- Durable per-document state (1.39.6) --------------------------------
    //
    // A build is complete when no row is PENDING. That answer lives in the
    // database, not in a worker's memory, so it survives a SIGKILL, a reboot
    // and a different device. Device properties (LMK thresholds, a ROM's
    // process list, free RAM) can only change *when* the remaining rows are
    // picked up, never *which* rows the index is still missing.

    const val ST_PENDING = "PENDING"
    const val ST_OK = "OK"
    const val ST_FAILED = "FAILED"
    const val ST_NO_TEXT = "NO_TEXT"
    const val ST_TOO_LARGE = "TOO_LARGE"

    data class StateRow(val path: String, val mtime: Long, val size: Long)

    data class StateIssue(
        val path: String,
        val state: String,
        val reason: String,
        val attempts: Int,
    )

    data class StateSummary(
        val pending: Int = 0,
        val ok: Int = 0,
        /** Documents in a terminal state: OK, FAILED, NO_TEXT or TOO_LARGE. */
        val terminal: Int = 0,
        val pendingPaths: Set<String> = emptySet(),
        val issues: List<StateIssue> = emptyList(),
        /** How many times each PENDING row has already been tried. */
        val pendingAttempts: Map<String, Int> = emptyMap(),
    )

    private data class StateRec(
        val mtime: Long,
        val size: Long,
        val state: String,
        val reason: String,
        val attempts: Int,
        val cf: Long,
    )

    /**
     * 1.39.19 (3.1): a cheap content fingerprint of the *source file*, not the
     * extracted text. Reads at most three 4 KB windows (head / middle / tail)
     * plus the size, so a cloud-sync restore that preserves mtime but changes
     * bytes still detects a change. 0 means "could not sample" and is treated
     * as unknown (never triggers a re-parse on its own).
     */
    private fun contentFingerprint(path: String, size: Long): Long {
        if (size <= 0L) return 0L
        // FNV-1a 64 offset basis 0xcbf29ce484222325, written as the signed
        // Long literal Kotlin accepts (the hex form is "out of range").
        var hash = -5814224200798847083L
        val win = 4096
        val regions = longArrayOf(
            0L,
            (size / 2).coerceAtMost(size - 1),
            (size - win).coerceAtLeast(0L),
        )
        val buf = ByteArray(win)
        var any = false
        try {
            java.io.RandomAccessFile(path, "r").use { f ->
                for (at in regions) {
                    f.seek(at)
                    val n = f.read(buf)
                    if (n <= 0) continue
                    any = true
                    for (i in 0 until n) {
                        hash = (hash xor (buf[i].toLong() and 0xFFL)) * 0x100000001b3L
                    }
                }
            }
        } catch (_: Throwable) {
            return 0L
        }
        if (!any) return 0L
        hash = (hash xor size) * 0x100000001b3L
        return if (hash == 0L) 1L else hash
    }

    private const val STATE_ISSUE_LIMIT = 200

    /** A compact, UI-safe picture of what the index is still missing. */
    fun stateSummary(ctx: Context, withPaths: Boolean = false): StateSummary = try {
        val d = db(ctx)
        var pending = 0
        var ok = 0
        var terminal = 0
        d.rawQuery("SELECT state, COUNT(*) FROM $TBL_STATE GROUP BY state", null)?.use { c ->
            while (c.moveToNext()) {
                val n = c.getInt(1)
                when (c.getString(0)) {
                    ST_PENDING -> pending = n
                    ST_OK -> {
                        ok = n
                        terminal += n
                    }
                    else -> terminal += n
                }
            }
        }
        val issues = ArrayList<StateIssue>()
        d.rawQuery(
            "SELECT path, state, reason, attempts FROM $TBL_STATE " +
                "WHERE state <> ? AND state <> ? ORDER BY updated DESC LIMIT ?",
            arrayOf(ST_OK, ST_PENDING, STATE_ISSUE_LIMIT.toString()),
        )?.use { c ->
            while (c.moveToNext()) {
                issues.add(
                    StateIssue(c.getString(0), c.getString(1), c.getString(2), c.getInt(3))
                )
            }
        }
        // 1.39.15: a PENDING row records how many passes already tried it.
        // Files that were refused more often move to the back of the next
        // pass's queue, so one stubborn document cannot keep the rest of the
        // library from ever getting a turn.
        var tries = emptyMap<String, Int>()
        val paths = if (withPaths) {
            val set = HashSet<String>(pending.coerceAtLeast(1))
            val map = HashMap<String, Int>(pending.coerceAtLeast(1))
            d.rawQuery(
                "SELECT path, attempts FROM $TBL_STATE WHERE state = ?",
                arrayOf(ST_PENDING),
            )?.use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0)
                    set.add(p)
                    map[p] = c.getInt(1)
                }
            }
            tries = map
            set
        } else emptySet()
        StateSummary(pending, ok, terminal, paths, issues, tries)
    } catch (_: Exception) {
        StateSummary()
    }

    fun statePendingCount(ctx: Context): Int = try {
        db(ctx).rawQuery(
            "SELECT COUNT(*) FROM $TBL_STATE WHERE state = ?", arrayOf(ST_PENDING)
        )?.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 } ?: 0
    } catch (_: Exception) {
        0
    }

    /** Counts of (PENDING, all terminal) rows, read in one pass. */
    fun stateCounts(ctx: Context): Pair<Int, Int> = try {
        var pending = 0
        var terminal = 0
        db(ctx).rawQuery(
            "SELECT state, COUNT(*) FROM $TBL_STATE GROUP BY state", null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) == ST_PENDING) pending = c.getInt(1)
                else terminal += c.getInt(1)
            }
        }
        pending to terminal
    } catch (_: Exception) {
        0 to 0
    }

    /**
     * 1.39.16: is there a PENDING row that has never been tried?
     * A global "three stalled passes" backoff must not hide a document that
     * arrived afterwards: attempts is 0 only for a row syncStates just created
     * (or one the user explicitly retried), never for a stubborn file that
     * noteMemorySkip already bumped. One-row query, no path list.
     */
    fun hasFreshPending(ctx: Context): Boolean = try {
        db(ctx).rawQuery(
            "SELECT 1 FROM $TBL_STATE WHERE state = ? AND attempts = 0 LIMIT 1",
            arrayOf(ST_PENDING),
        )?.use { c -> c.moveToFirst() } ?: false
    } catch (_: Exception) {
        false
    }

    /**
     * 1.39.19 (2.1): repair libraries damaged by an old (pre-transaction)
     * rebuild that was killed after deleting `body` but before `doc_state`.
     * Those rows are `OK` with an entry in `docs` yet no body chunk — they look
     * indexed but can never be searched, and `syncStates` would keep adopting
     * them because mtime/size match. A body-free document never reaches
     * [commitDoc] (empty text is reported as NO_TEXT), so `OK` + no body is
     * always corruption, never a legitimate empty file. Re-queue such rows as
     * PENDING so the current pass re-parses them; no user rebuild needed.
     */
    fun healOkWithoutBody(ctx: Context): Int = try {
        val d = db(ctx)
        val victims = ArrayList<String>()
        d.rawQuery(
            "SELECT s.path FROM $TBL_STATE s " +
                "WHERE s.state = ? AND NOT EXISTS " +
                "(SELECT 1 FROM $TBL_BODY b WHERE b.path = s.path)",
            arrayOf(ST_OK),
        )?.use { c ->
            while (c.moveToNext()) victims.add(c.getString(0))
        }
        // Cursor closed before writing the same table: an open read cursor on
        // one connection can otherwise invalidate the write / lock it out.
        if (victims.isEmpty()) {
            0
        } else {
            d.beginTransaction()
            try {
                val now = System.currentTimeMillis()
                for (p in victims) {
                    d.execSQL(
                        "UPDATE $TBL_STATE SET state = ?, reason = ?, attempts = 0, updated = ? " +
                            "WHERE path = ? AND state = ?",
                        arrayOf<Any>(ST_PENDING, "NO_BODY", now, p, ST_OK),
                    )
                }
                d.setTransactionSuccessful()
                victims.size
            } finally {
                d.endTransaction()
            }
        }
    } catch (_: Exception) {
        0
    }

    /**
     * Aligns the state table with the current candidate set in ONE transaction.
     *
     * Rows for files that disappeared are dropped; a file whose (mtime, size)
     * changed goes back to PENDING; files already present in `docs` with the
     * same signature are adopted as OK, so upgrading an existing library never
     * re-parses every PDF. A failed file whose content did not change keeps its
     * state and reason — it is not silently retried on every visit.
     */
    fun syncStates(
        ctx: Context,
        candidates: List<StateRow>,
        indexed: Map<String, DocMeta>,
    ): StateSummary {
        // 1.39.19 (2.1): self-heal a pre-transaction rebuild that was killed
        // mid-wipe, *before* reading the state snapshot below, so the OK rows
        // with no body are already PENDING and get re-parsed this pass.
        healOkWithoutBody(ctx)
        val existing = HashMap<String, StateRec>()
        try {
            db(ctx).rawQuery(
                "SELECT path, mtime, size, state, reason, attempts, $COL_CF FROM $TBL_STATE", null
            )?.use { c ->
                while (c.moveToNext()) {
                    existing[c.getString(0)] = StateRec(
                        c.getLong(1), c.getLong(2), c.getString(3),
                        c.getString(4), c.getInt(5), c.getLong(6),
                    )
                }
            }
        } catch (_: Exception) {
            return stateSummary(ctx, true)
        }
        val wanted = HashSet<String>(candidates.size)
        for (c in candidates) wanted.add(c.path)
        val now = System.currentTimeMillis()
        try {
            val d = db(ctx)
            d.beginTransaction()
            try {
                for (p in existing.keys) {
                    if (p !in wanted) d.delete(TBL_STATE, "path = ?", arrayOf(p))
                }
                for (c in candidates) {
                    val old = existing[c.path]
                    // 1.39.19 (3.1): mtime/size are the fast path, but a cloud
                    // restore can rewrite bytes while preserving both. For an
                    // OK row whose metadata matches, compare the sampled
                    // content fingerprint as well. cf==0 means "unknown" (an
                    // upgraded row) — fill it once and keep the state; only a
                    // real change re-queues the file. Non-OK terminal rows
                    // keep the old "never silently retry" behaviour.
                    var contentChanged = false
                    if (old != null && old.mtime == c.mtime && old.size == c.size) {
                        if (old.state == ST_OK) {
                            val nowCf = contentFingerprint(c.path, c.size)
                            if (nowCf == 0L || nowCf == old.cf) continue
                            if (old.cf == 0L) {
                                d.execSQL(
                                    "UPDATE $TBL_STATE SET $COL_CF = ? WHERE path = ?",
                                    arrayOf<Any>(nowCf, c.path),
                                )
                                continue
                            }
                            contentChanged = true
                        } else {
                            continue
                        }
                    }
                    val meta = indexed[c.path]
                    val adopted = !contentChanged && meta != null &&
                        meta.mtime == c.mtime && meta.size == c.size
                    val cv = ContentValues(8).apply {
                        put("path", c.path)
                        put("mtime", c.mtime)
                        put("size", c.size)
                        put("state", if (adopted) ST_OK else ST_PENDING)
                        put("reason", "")
                        put("attempts", 0)
                        put("updated", now)
                        put(COL_CF, contentFingerprint(c.path, c.size))
                    }
                    d.insertWithOnConflict(
                        TBL_STATE, null, cv, SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
        return stateSummary(ctx, true)
    }

    /**
     * Body and OK state in ONE transaction. If the process is killed between
     * the read and this call, the row is still PENDING and the next pass picks
     * it up — the only thing a crash can cost is the document being read.
     */
    fun commitDoc(ctx: Context, row: DocRow): Boolean = try {
        val d = db(ctx)
        d.beginTransaction()
        try {
            writeRow(d, row)
            // 1.39.19 (3.1): store the source fingerprint alongside the OK
            // state so the next pass can detect a same-mtime byte change.
            val cv = ContentValues(8).apply {
                put("path", row.path)
                put("mtime", row.mtime)
                put("size", row.size)
                put("state", ST_OK)
                put("reason", "")
                put("attempts", 0)
                put("updated", System.currentTimeMillis())
                put(COL_CF, contentFingerprint(row.path, row.size))
            }
            d.insertWithOnConflict(TBL_STATE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        true
    } catch (_: Exception) {
        false
    }

    /** Records why one document is not searchable, without touching bodies. */
    fun markState(
        ctx: Context,
        path: String,
        state: String,
        reason: String,
        bumpAttempts: Int,
    ) {
        try {
            db(ctx).execSQL(
                "UPDATE $TBL_STATE SET state = ?, reason = ?, " +
                    "attempts = attempts + ?, updated = ? WHERE path = ?",
                arrayOf<Any>(
                    state, reason, bumpAttempts, System.currentTimeMillis(), path
                ),
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Bounded retry for a document the memory / parse guard refused.
     *
     * A refusal is a property of the device at that moment, not of the file,
     * so it must not be written as a terminal state on the first pass. But a
     * PENDING row is picked again on every pass: when the guard's answer never
     * changes (a large PDF on a device whose RSS is already near the LMK
     * limit), the same file is tried first on every rebuild, the pass ends with
     * the row still PENDING, and the index can never report completion.
     *
     * Three chances are enough for a real memory squeeze to clear. After that
     * the row becomes a visible, retryable FAILED/MEMORY_BLOCKED instead of an
     * invisible debt. Returns true when the row just became terminal.
     */
    fun noteMemorySkip(ctx: Context, path: String): Boolean = try {
        val d = db(ctx)
        d.execSQL(
            "UPDATE $TBL_STATE SET attempts = attempts + 1, " +
                "reason = CASE WHEN attempts + 1 >= $MAX_ATTEMPTS " +
                "THEN 'MEMORY_BLOCKED' ELSE 'MEMORY' END, " +
                "state = CASE WHEN attempts + 1 >= $MAX_ATTEMPTS " +
                "THEN '$ST_FAILED' ELSE '$ST_PENDING' END, " +
                "updated = ? WHERE path = ? AND state = ?",
            arrayOf<Any>(System.currentTimeMillis(), path, ST_PENDING),
        )
        d.rawQuery("SELECT state FROM $TBL_STATE WHERE path = ?", arrayOf(path))
            ?.use { c -> c.moveToFirst() && c.getString(0) != ST_PENDING } ?: false
    } catch (_: Exception) {
        false
    }

    /** "Retry failed files": every terminal non-OK row becomes PENDING again. */
    fun retryFailed(ctx: Context) {
        try {
            db(ctx).execSQL(
                "UPDATE $TBL_STATE SET state = ?, reason = '', attempts = 0, " +
                    "updated = ? WHERE state <> ? AND state <> ?",
                arrayOf<Any>(
                    ST_PENDING, System.currentTimeMillis(), ST_OK, ST_PENDING
                ),
            )
        } catch (_: Exception) {
        }
    }

    /**
     * One document gets at most three chances, whether it was refused by the
     * memory guard or survived a process death. The counter is durable and is
     * reset when the file's (mtime, size) changes or the user retries.
     */
    private const val MAX_ATTEMPTS = 3

    /**
     * Charges one death to the document that was being read. It stays PENDING
     * for the first two deaths (so the next pass simply picks it up) and only
     * then becomes a visible FAILED row with a reason. No path list and no
     * device-specific blacklist: the same three chances apply everywhere.
     */
    fun noteCrash(ctx: Context, path: String) {
        try {
            db(ctx).execSQL(
                "UPDATE $TBL_STATE SET attempts = attempts + 1, reason = 'CRASHED', " +
                    "updated = ?, state = CASE WHEN attempts + 1 >= ? THEN ? ELSE ? END " +
                    "WHERE path = ?",
                arrayOf<Any>(
                    System.currentTimeMillis(), MAX_ATTEMPTS,
                    ST_FAILED, ST_PENDING, path,
                ),
            )
        } catch (_: Exception) {
        }
    }

    /**
     * 1.39.17: charges ONE parse that never came back to Java.
     *
     * All three older bookkeeping paths require the worker to return:
     * [noteMemorySkip] needs `readTimed()` to answer Memory, `runNow`'s outer
     * catch needs a Throwable to reach it, and [noteCrash] needs the NEXT pass
     * to start. A worker frozen inside a native parse does none of those, so
     * `attempts` stayed 0, the same document stayed first in every `todo`
     * list, and the bar sat at 1418/2084 forever.
     *
     * The durable reading marker is written BEFORE the file is opened, so it
     * names exactly that document even when nothing returns. Charging it here
     * gives the same three chances as a death, with no new column, no new
     * state and no change to the fresh-PENDING (`attempts = 0`) semantics the
     * 1.39.16 stall gate relies on. The `state = PENDING` guard makes a repeat
     * charge on an already-terminal row a no-op.
     */
    fun noteInFlight(ctx: Context, path: String, reason: String) {
        try {
            db(ctx).execSQL(
                "UPDATE $TBL_STATE SET attempts = attempts + 1, reason = ?, " +
                    "updated = ?, state = CASE WHEN attempts + 1 >= ? THEN ? ELSE ? END " +
                    "WHERE path = ? AND state = ?",
                arrayOf<Any>(
                    reason, System.currentTimeMillis(), MAX_ATTEMPTS,
                    ST_FAILED, ST_PENDING, path, ST_PENDING,
                ),
            )
        } catch (_: Exception) {
        }
    }

    /**
     * 1.39.18: a *manual* cancel or force-stop skips the wedged document at
     * once, so one tap lets the next update move past it (the user asked for
     * exactly "cancel should get me past"). The row becomes terminal (FAILED)
     * but stays retryable through "重试失败文件" (`retryFailed`), so a document
     * that was only intermittently wedged is not lost for good. Unlike
     * [noteInFlight] this does not wait for three chances.
     */
    fun noteInFlightSkipped(ctx: Context, path: String, reason: String) {
        try {
            db(ctx).execSQL(
                "UPDATE $TBL_STATE SET attempts = attempts + 1, reason = ?, " +
                    "updated = ?, state = ? WHERE path = ? AND state = ?",
                arrayOf<Any>(reason, System.currentTimeMillis(), ST_FAILED, path, ST_PENDING),
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Writes [rows] in one transaction; returns how many documents were stored.
     *
     * Each document's chunks are replaced wholesale (a shortened file must not
     * leave its old tail behind), which is also why the body rows are deleted
     * before the insert rather than updated.
     */
    fun insertAll(
        ctx: Context,
        rows: List<DocRow>,
        onRowFailed: ((DocRow) -> Unit)? = null,
    ): Int {
        if (rows.isEmpty()) return 0
        var written = 0
        try {
            val d = db(ctx)
            d.beginTransaction()
            try {
                for (r in rows) {
                    // One document the database refuses must cost that document.
                    // This used to be a single try around the whole loop, so a
                    // body SQLite would not store rolled the transaction back
                    // and the caller never learned which file was at fault —
                    // the build then reported a full batch and moved on, which
                    // is how an index ends up stuck short of its total.
                    try {
                        writeRow(d, r)
                        written++
                    } catch (e: Exception) {
                        try {
                            d.delete(TBL_BODY, "path = ?", arrayOf(r.path))
                            d.delete(TBL_SIG, "path = ?", arrayOf(r.path))
                        } catch (_: Exception) {
                        }
                        onRowFailed?.invoke(r)
                    }
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
        return written
    }

    /**
     * Writes one document and all of its chunks.
     *
     * Throws on the first refusal so [insertAll] can blame this row instead of
     * the batch: the caller then records the file and carries on.
     */
    private fun writeRow(d: SQLiteDatabase, r: DocRow) {
        d.delete(TBL_BODY, "path = ?", arrayOf(r.path))
        d.delete(TBL_SIG, "path = ?", arrayOf(r.path))
        var start = 0
        var seq = 0
        while (start < r.body.length) {
            val end = minOf(start + CHUNK_CHARS + CHUNK_OVERLAP, r.body.length)
            val text = r.body.substring(start, end)
            val cv = ContentValues(3).apply {
                put("path", r.path)
                put("seq", seq)
                put("text", text)
            }
            if (d.insertWithOnConflict(TBL_BODY, null, cv, SQLiteDatabase.CONFLICT_REPLACE) < 0) {
                throw IllegalStateException("body chunk rejected")
            }
            // Written as the chunk is written, so the fingerprints can never
            // fall out of step with the text: whatever the index holds has a
            // signature, and the search never has to fall back.
            val sig = ContentValues(4).apply {
                put("path", r.path)
                put("seq", seq)
                put("nl", countNewlines(text, minOf(CHUNK_CHARS, text.length)))
                put("fp", fingerprint(text))
            }
            d.insertWithOnConflict(TBL_SIG, null, sig, SQLiteDatabase.CONFLICT_REPLACE)
            start += CHUNK_CHARS
            seq++
        }
        val meta = ContentValues(4).apply {
            put("path", r.path)
            put("name", r.name)
            put("size", r.size)
            put("mtime", r.mtime)
        }
        if (d.insertWithOnConflict(TBL_DOC, null, meta, SQLiteDatabase.CONFLICT_REPLACE) < 0) {
            throw IllegalStateException("doc row rejected")
        }
    }

    /**
     * Full scan with [q], matched according to [mode]:
     *
     *  * [TextSearchMode.EXACT] — literal substring, case-sensitive;
     *  * [TextSearchMode.REGEX] — case-insensitive, multiline so `^import`
     *    matches per line.
     *
     * @param onProgress called every few hundred chunks with (scanned, total),
     *        so a scan over a multi-gigabyte index can say what it is doing.
     *        Reading tens of pages of text per second looks exactly like a hang
     *        otherwise, and "spinner forever" was reported as "search finds
     *        nothing".
     * @throws IllegalArgumentException when [mode] is REGEX and [q] does not
     *         compile — the caller surfaces that as "正则表达式有误".
     */
    fun search(
        ctx: Context,
        q: String,
        mode: TextSearchMode = TextSearchMode.EXACT,
        limit: Int = 200,
        stop: (() -> Boolean)? = null,
        onProgress: ((Int, Int) -> Unit)? = null,
        /** 1.39.19 (2.4): real number of matched files before the top-N cut. */
        onTotal: ((Int) -> Unit)? = null,
    ): List<TextHit> = try {
        searchIndexed(ctx, q, mode, limit, stop, onProgress, onTotal)
    } catch (e: Throwable) {
        // A rebuild closed the index mid-scan: report "nothing found" instead
        // of taking the process down, and let the user retry.
        if (isIndexClosed(e)) emptyList() else throw e
    }

    private fun searchIndexed(
        ctx: Context,
        q: String,
        mode: TextSearchMode,
        limit: Int,
        stop: (() -> Boolean)?,
        onProgress: ((Int, Int) -> Unit)?,
        onTotal: ((Int) -> Unit)?,
    ): List<TextHit> {
        if (q.isEmpty()) {
            onTotal?.invoke(0)
            return emptyList()
        }
        // Compile up front: a bad pattern must fail before any row is read.
        val matcher = Matcher(q, mode)
        val d = db(ctx)
        // Fingerprints first. One bit test per query character rejects a chunk
        // that cannot contain the query, so a search reads a few dozen chunks
        // instead of the whole table — the difference between a few seconds and
        // a fraction of one on a multi-gigabyte index. Everything that cannot
        // be expressed this way (a real regular expression, fingerprints not
        // built yet, a query of nothing but common characters) falls through to
        // the linear scan, which is also what confirms every survivor.
        val groups = sigQuery(q, mode)
        val fast = if (groups != null && sigReady(d)) {
            scanSignatures(d, groups, matcher, stop, onProgress)
        } else {
            null
        }
        val found = fast ?: scanAll(d, prefilter(q, mode), matcher, stop, onProgress)
        // 1.39.19 (2.4): report how many files actually matched before the
        // top-N cut, so the UI can say "showing first N of M" instead of
        // pretending N is the true total. Capped at MAX_HITS, hence ">=".
        onTotal?.invoke(found.size)
        if (found.isEmpty()) return emptyList()

        val meta = hitMeta(ctx, found.mapTo(HashSet()) { it.path })
        val out = ArrayList<TextHit>(minOf(found.size, limit))
        for (h in found) {
            // A hit whose `docs` row is missing is still a real match: the body
            // is there, so the file is there. Dropping it (the old `?: continue`)
            // meant one missing metadata row could empty the whole result list
            // while the scan had in fact matched — indistinguishable from "no
            // results" for the user.
            val m = meta[h.path]
            out.add(
                if (m != null) {
                    h.copy(name = m.name, size = m.size, mtime = m.mtime)
                } else {
                    h.copy(name = h.path.substringAfterLast('/'), size = 0L, mtime = 0L)
                }
            )
        }
        // The scan walks the table in insertion order, so the "newest first"
        // order is applied at the end.
        out.sortByDescending { it.mtime }
        return if (out.size > limit) ArrayList(out.subList(0, limit)) else out
    }

    /** One match plus the row it came from, so workers can be merged in order. */
    private class RowHit(val rowid: Long, val hit: TextHit)

    /**
     * Runs the scan, splitting it across cores when the index is large.
     *
     * The split is by document, never by chunk. Line numbers are accumulated
     * from a file's first chunk, so a worker that began in the middle of a file
     * would report every line number in it wrong. A document's chunks are
     * written back to back, so the first rowid of each document is all the
     * split needs — and those few thousand integers come off the primary-key
     * index, costing a fraction of one pass over the bodies.
     *
     * Reading is what dominates a scan like this: the bodies are gigabytes, and
     * one thread can only ask the storage for so much at a time. Four workers
     * each walking a contiguous range is the difference between "search takes
     * half a minute" and "search takes a few seconds".
     */
    /** Rowids per progress slice. A slice boundary is also a cancellation point. */
    private const val PROGRESS_SLICE_ROWS = 512L
    private const val MAX_PROGRESS_SLICES = 64

    /**
     * Walk [lo, hi) in rowid slices, reporting each finished slice.
     *
     * A `LIKE` prefilter is evaluated inside SQLite: the cursor only yields
     * rows that matched, so counting returned rows (the old tick) cannot say
     * how much of the table has been read. A two-character query can return a
     * dozen rows out of twenty thousand, which left the progress at 0% until
     * the result list replaced the spinner. Splitting the rowid range makes
     * the unit of work visible again without pulling every body across JNI:
     * each query still filters in C, Kotlin only ever sees the hits.
     */
    private fun scanPaged(
        d: SQLiteDatabase,
        filter: Prefilter?,
        lo: Long,
        hi: Long,
        matcher: Matcher,
        stop: (() -> Boolean)?,
        onSlice: (Long) -> Unit,
    ): List<RowHit> {
        val width = hi - lo
        if (width <= 0) return emptyList()
        val slices = minOf(
            MAX_PROGRESS_SLICES.toLong(),
            (width + PROGRESS_SLICE_ROWS - 1) / PROGRESS_SLICE_ROWS,
        ).toInt().coerceAtLeast(1)
        val step = (width + slices.toLong() - 1L) / slices.toLong()
        val rows = ArrayList<RowHit>()
        var at = lo
        while (at < hi) {
            if (stop?.invoke() == true) break
            val next = minOf(at + step, hi)
            rows.addAll(scanRange(d, filter, at, next, matcher, stop, null))
            onSlice(next - at)
            at = next
        }
        return rows
    }

    private fun scanAll(
        d: SQLiteDatabase,
        filter: Prefilter?,
        matcher: Matcher,
        stop: (() -> Boolean)?,
        onProgress: ((Int, Int) -> Unit)?,
    ): List<TextHit> {
        val span = rowidSpan(d) ?: return emptyList()
        val total = span.second

        // Only WAL gives SQLiteDatabase a pool of read connections. Without it
        // every query shares one connection, so four workers would take turns
        // and pay the hand-off on top of the scan that one worker would do alone.
        val threads = if (d.isWriteAheadLoggingEnabled) {
            minOf(PARALLEL_MAX_THREADS, Runtime.getRuntime().availableProcessors())
        } else {
            1
        }
        val starts = if (threads > 1) fileStarts(d) else null
        val parts = if (starts != null && starts.size >= PARALLEL_MIN_FILES) threads else 1

        if (parts == 1) {
            // One worker: the counts reach the callback straight from here, so a
            // small library still shows movement instead of a frozen 0%.
            var done = 0L
            // Progress is the rowid span covered, not the rows a LIKE filter
            // happened to return: with few hits the two differ by orders of
            // magnitude and the bar would sit at 0% for the whole scan.
            val rows = scanPaged(d, filter, span.first, span.first + total, matcher, stop) { delta ->
                done += delta
                onProgress?.invoke(done.coerceIn(0L, total).toInt(), total.toInt())
            }
            onProgress?.invoke(total.toInt(), total.toInt())
            return finish(rows)
        }

        val pool = Executors.newFixedThreadPool(parts)
        try {
            val acc = AtomicLong()
            val jobs = ArrayList<Future<List<RowHit>>>(parts)
            for (k in 0 until parts) {
                val from = starts!!.size * k / parts
                val to = starts.size * (k + 1) / parts
                val lo = starts[from]
                val hi = if (to < starts.size) starts[to] else NO_HIGH
                jobs.add(pool.submit(Callable {
                    // NO_HIGH is a sentinel, not a rowid: turn it into the real
                    // upper bound before slicing, or the arithmetic overflows.
                    val end = if (hi == NO_HIGH) span.first + total else hi
                    scanPaged(d, filter, lo, end, matcher, stop) { delta -> acc.addAndGet(delta) }
                }))
            }
            // The progress callback writes Compose state, so it is called from
            // this thread only — several workers reporting at once is asking
            // for a snapshot conflict — and the workers just move a counter.
            var reported = -1
            while (onProgress != null) {
                val at = acc.get().coerceIn(0L, total).toInt()
                if (at > reported) {
                    reported = at
                    onProgress.invoke(at, total.toInt())
                }
                if (jobs.all { it.isDone }) break
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            val rows = ArrayList<RowHit>()
            for (j in jobs) rows.addAll(j.get())
            onProgress?.invoke(total.toInt(), total.toInt())
            // Merge order is rowid, the order one thread would have seen them.
            return finish(rows)
        } catch (_: Exception) {
            // A worker that died must not silently shorten the result list: the
            // fallback re-reads everything on this thread instead.
            val rows = scanRange(d, filter, NO_LOW, NO_HIGH, matcher, null, null)
            onProgress?.invoke(total.toInt(), total.toInt())
            return finish(rows)
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * One contiguous range of the table, oldest rowid first.
     *
     * @param lo first rowid to read, or [NO_LOW] for "from the beginning".
     * @param hi exclusive upper bound, or [NO_HIGH] for "to the end".
     * @param tick called every few dozen rows with the number of rows passed,
     *        so the caller can drive a progress bar without being hit per row.
     */
    private fun scanRange(
        d: SQLiteDatabase,
        filter: Prefilter?,
        lo: Long,
        hi: Long,
        matcher: Matcher,
        stop: (() -> Boolean)?,
        tick: ((Long) -> Unit)?,
    ): List<RowHit> {
        val conds = ArrayList<String>(3)
        val args = ArrayList<String>(3)
        if (lo != NO_LOW) {
            conds.add("rowid >= ?")
            args.add(lo.toString())
            if (hi != NO_HIGH) {
                conds.add("rowid < ?")
                args.add(hi.toString())
            }
        }
        if (filter != null) {
            conds.add("(" + filter.where + ")")
            args.addAll(filter.args)
        }
        val where = if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")

        val found = ArrayList<RowHit>(16)
        val seen = HashSet<String>()
        var curPath: String? = null
        var lastSeq = -1
        var linesBefore = 0
        var fileDone = false
        var lastRowid = if (lo == NO_LOW) 0L else lo - 1
        var n = 0
        var c: Cursor? = null
        try {
            // Walked in rowid order, not (path, seq) order.
            //
            // `ORDER BY path, seq` made SQLite read through
            // `sqlite_autoindex_body_1` and jump back to the table for the
            // `text` column of every row — a random page read per chunk, on a
            // table that is several gigabytes on a real library. `writeRow`
            // inserts a document's chunks one after another, so rowid order
            // already puts each file's chunks together and in seq order; the
            // index sort bought nothing but seek time. The check below is the
            // belt for a table written by something else.
            c = d.rawQuery(
                "SELECT rowid, path, seq, text FROM $TBL_BODY$where ORDER BY rowid",
                args.toTypedArray(),
            )
            while (c.moveToNext()) {
                val rid = c.getLong(0)
                // Once every 64 rows: bail out if the query has been replaced,
                // and move the progress counter. Testing per row would show up
                // in a scan that is almost entirely substring matching.
                if ((++n and 63) == 0) {
                    if (stop != null && stop()) break
                    if (tick != null) {
                        tick((rid - lastRowid).coerceAtLeast(0L))
                        lastRowid = rid
                    }
                }
                val path = c.getString(1) ?: continue
                val seq = c.getInt(2)
                val text = c.getString(3) ?: continue
                if (path != curPath || seq <= lastSeq) {
                    curPath = path
                    linesBefore = 0
                    fileDone = false
                }
                lastSeq = seq
                // One hit per file: the first match in reading order.
                if (fileDone) continue
                val range = matcher.find(text)
                if (range != null && range.first < CHUNK_CHARS) {
                    val start = range.first
                    val len = range.last - start + 1
                    val lineStart = text.lastIndexOf('\n', (start - 1).coerceAtLeast(0)) + 1
                    val (snippet, offset) = snippet(text, lineStart, start, len)
                    if (seen.add(path)) {
                        found.add(
                            RowHit(
                                rowid = rid,
                                hit = TextHit(
                                    path = path,
                                    name = "",
                                    size = 0,
                                    mtime = 0,
                                    line = linesBefore + countLines(text, start),
                                    snippet = snippet,
                                    hitStart = offset,
                                    hitLength = minOf(len, snippet.length - offset).coerceAtLeast(0),
                                    pos = seq * CHUNK_CHARS + start,
                                ),
                            )
                        )
                    }
                    fileDone = true
                    if (found.size >= MAX_HITS) break
                }
                // Newlines in the non-overlapping part, so the next chunk starts
                // counting from the right line.
                linesBefore += countNewlines(text, minOf(CHUNK_CHARS, text.length))
            }
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return found
    }

    /** Merges the workers' hits back into one reading order, one hit per file. */
    private fun finish(rows: List<RowHit>): List<TextHit> {
        if (rows.isEmpty()) return emptyList()
        val sorted = rows.sortedBy { it.rowid }
        val out = ArrayList<TextHit>(minOf(sorted.size, MAX_HITS))
        val seen = HashSet<String>(sorted.size * 2)
        for (r in sorted) {
            if (seen.add(r.hit.path)) out.add(r.hit)
            if (out.size >= MAX_HITS) break
        }
        return out
    }

    /**
     * First rowid of every document, in table order: the offsets the scan may
     * be split at without cutting a file in half.
     *
     * Collected into a growing list rather than a `Cursor.count`-sized array:
     * a count that came back short (or -1) would silently trim the list, and
     * every document past the cut would stop being searched.
     */
    private fun fileStarts(d: SQLiteDatabase): LongArray? = try {
        d.rawQuery("SELECT MIN(rowid) FROM $TBL_BODY GROUP BY path ORDER BY MIN(rowid)", null)?.use { c ->
            val out = ArrayList<Long>(4096)
            while (c.moveToNext()) out.add(c.getLong(0))
            if (out.size < PARALLEL_MIN_FILES) null else out.toLongArray()
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Every place the query occurs inside one indexed file, in reading order.
     *
     * The search deliberately stops at the first match per file, because a
     * result row shows one place. Expanding a file asks the opposite question —
     * "where else does it say this" — and that has to read the whole file. It is
     * affordable for one file and not for the two thousand the search covers,
     * which is why this runs when a row is opened rather than during the search.
     *
     * The chunk rules are [scanRange]'s, unchanged: a match belongs to the chunk
     * that owns its first character, so the repeated tail at the end of each row
     * is skipped instead of reporting a straddling match twice, and line numbers
     * accumulate over the owned part only.
     *
     * @return the matches, at most [cap]. An empty list means either "this file
     *         has nothing beyond the match already shown" or "the index could
     *         not be read"; the caller renders both the same way.
     */
    fun matchesIn(
        ctx: Context,
        path: String,
        q: String,
        mode: TextSearchMode = TextSearchMode.EXACT,
        cap: Int = MAX_MATCHES_PER_FILE,
    ): List<TextHit> {
        return try {
            matchesInIndexed(ctx, path, q, mode, cap)
        } catch (e: Throwable) {
            // A rebuild can close the connection under this read. That is not a
            // fault of the query, just "there is no list to show".
            if (isIndexClosed(e)) emptyList() else throw e
        }
    }

    private fun matchesInIndexed(
        ctx: Context,
        path: String,
        q: String,
        mode: TextSearchMode,
        cap: Int,
    ): List<TextHit> {
        if (q.isEmpty() || cap <= 0) return emptyList()
        val matcher = Matcher(q, mode)
        val d = db(ctx)
        val meta = hitMeta(ctx, setOf(path))[path]
        val out = ArrayList<TextHit>(16)
        var linesBefore = 0
        var c: Cursor? = null
        try {
            c = d.rawQuery(
                "SELECT seq, text FROM $TBL_BODY WHERE path = ? ORDER BY seq ASC",
                arrayOf(path),
            )
            while (c.moveToNext()) {
                val seq = c.getInt(0)
                val text = c.getString(1) ?: continue
                // Characters this row owns. The tail repeats the next row's
                // opening, so a match across the edge exists in both rows but
                // belongs to the one that owns its first character.
                val owned = minOf(CHUNK_CHARS, text.length)
                for (range in matcher.findAll(text, cap - out.size)) {
                    val start = range.first
                    if (start >= owned) break
                    val len = range.last - start + 1
                    val lineStart = text.lastIndexOf('\n', (start - 1).coerceAtLeast(0)) + 1
                    val (line, offset) = snippet(text, lineStart, start, len)
                    out.add(
                        TextHit(
                            path = path,
                            name = meta?.name ?: path.substringAfterLast('/'),
                            size = meta?.size ?: 0L,
                            mtime = meta?.mtime ?: 0L,
                            line = linesBefore + countLines(text, start),
                            snippet = line,
                            hitStart = offset,
                            hitLength = minOf(len, line.length - offset).coerceAtLeast(0),
                            pos = seq * CHUNK_CHARS + start,
                        )
                    )
                    if (out.size >= cap) break
                }
                if (out.size >= cap) break
                // Newlines in the owned part only, so the next chunk starts
                // counting from the right line (same rule as the scan).
                linesBefore += countNewlines(text, owned)
            }
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return out
    }

    /** A SQL condition and the arguments it binds. */
    private class Prefilter(val where: String, val args: Array<String>)

    /**
     * SQL condition that every real match must also satisfy, or null when the
     * query cannot be constrained that way.
     *
     * This is a *necessary* condition only: SQLite discards rows, and the
     * Kotlin matcher still confirms every survivor. That matters because the
     * three modes disagree in the details (case folding, punctuation width,
     * whitespace runs) and a filter even slightly too strict would silently
     * hide hits — the exact failure that sends someone to a "search is broken"
     * report.
     *
     * What it buys: on a 20 000-file index the scan used to pull every stored
     * character across the JNI boundary and decode it into a Java String before
     * comparing anything — gigabytes of UTF-8→UTF-16 conversion and tens of
     * thousands of 60 000-character strings thrown away immediately, which is
     * what made a search look like a hang. `instr()` runs inside SQLite, in C,
     * and only matching rows are handed back.
     *
     * The condition is deliberately built from the *text itself*, never from a
     * folded copy of it: `lower(text)` allocates a second copy of every body
     * before comparing, which measured slower than not filtering at all.
     */
    private fun prefilter(q: String, mode: TextSearchMode): Prefilter? {
        if (q.isEmpty()) return null
        return when (mode) {
            // `LIKE` folds ASCII case while [Matcher] does not, so this lets
            // through a few rows the real match then rejects. That direction is
            // the safe one: an over-eager filter costs a little work, an
            // under-eager one would hide hits. Measured
            // on a 517 MB index, `LIKE '%q%'` (1.6 s) beats `instr(text, q)`
            // (2.4 s) because `instr` also has to count characters to report a
            // position.
            TextSearchMode.EXACT -> {
                val core = if (q.length > CHUNK_OVERLAP) q.substring(0, CHUNK_OVERLAP) else q
                if (core.isEmpty()) null else like(core)
            }

            // Only a pattern made purely of literal characters is guaranteed to
            // appear in the text; `(foo|bar)` is not.
            TextSearchMode.REGEX ->
                if (q.any { it in REGEX_META }) null else probe(q)
        }
    }

    /**
     * True when SQLite's `LIKE` and Kotlin's `ignoreCase` agree about [c].
     *
     * SQLite folds ASCII only; Kotlin folds the whole of Unicode. Both agree on
     * ASCII and on every script without case (Han, kana, Hangul, punctuation).
     * Cased non-ASCII letters — Greek, Cyrillic, accented Latin, full-width
     * letters — are the ones they disagree on, and a run containing one cannot
     * be pushed down without risking a missed hit.
     */
    private fun foldSafe(c: Char): Boolean =
        c.code < 0x80 || c.lowercaseChar() == c.uppercaseChar()

    /** `LIKE '%s%'`, with `|` as the escape so `%` and `_` stay literal. */
    private fun like(s: String): Prefilter {
        val esc = s.replace("|", "||").replace("%", "|%").replace("_", "|_")
        return Prefilter("text LIKE ? ESCAPE '|'", arrayOf("%$esc%"))
    }

    /**
     * The longest run of [v] that SQLite can test by itself, or null when
     * nothing in it is safe.
     *
     * Whitespace is never part of a run: the run is only a *necessary*
     * condition pushed down to `LIKE`, and the body text keeps its newlines, so
     * a run spanning one would filter out rows that do match. The run is used
     * as a `LIKE` pattern rather than through `instr`, which is both faster here
     * and the only one of the two that folds ASCII case the way the
     * case-insensitive regex match does.
     */
    private fun probe(v: String): Prefilter? {
        var best = ""
        var i = 0
        while (i < v.length) {
            if (v[i].isWhitespace() || !foldSafe(v[i])) {
                i++
                continue
            }
            val start = i
            while (i < v.length && !v[i].isWhitespace() && foldSafe(v[i])) i++
            if (i - start > best.length) best = v.substring(start, i)
        }
        return if (best.isEmpty()) null else like(best)
    }

    /**
     * (first rowid, span) of the body table, so the scan can report progress
     * from the row it is on rather than from how many rows it has kept.
     */
    private fun rowidSpan(d: SQLiteDatabase): Pair<Long, Long>? = try {
        d.rawQuery("SELECT MIN(rowid), MAX(rowid) FROM $TBL_BODY", null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(1)) {
                val lo = c.getLong(0)
                val hi = c.getLong(1)
                if (hi >= lo) lo to (hi - lo + 1) else null
            } else {
                null
            }
        }
    } catch (_: Exception) {
        null
    }

    /** Characters that make a regex something other than a literal. */
    private const val REGEX_META = ".^$*+?()[]{}|\\"

    /**
     * Up to [radius] lines either side of [line], as (line number, text) pairs.
     *
     * Used by the preview pane: the body is already in the index, so showing
     * the surroundings of a hit costs one row read instead of parsing the file
     * again (a PDF would take hundreds of milliseconds on every arrow press),
     * and it works identically for text, PDF, DOCX and EPUB.
     *
     * Lines are counted exactly the way the scanner counts them: only the first
     * [CHUNK_CHARS] characters of a row are "new" (the tail repeats context for
     * matching), and a chunk that ends mid-line does *not* own that half line —
     * it is glued to the head of the next chunk, which is where the scanner
     * counts it. Counting the cut-off tail as a line of its own here made the
     * numbers drift by one per preceding chunk, which is why the window used to
     * open several paragraphs above the hit.
     */
    fun contextAround(
        ctx: Context,
        path: String,
        line: Int,
        radius: Int = 24,
    ): List<Pair<Int, String>> {
        if (line < 1) return emptyList()
        return try {
            contextAroundIndexed(ctx, path, line, radius)
        } catch (e: Throwable) {
            if (isIndexClosed(e)) emptyList() else throw e
        }
    }

    private fun contextAroundIndexed(
        ctx: Context,
        path: String,
        line: Int,
        radius: Int,
    ): List<Pair<Int, String>> {
        if (line < 1) return emptyList()
        val from = (line - radius).coerceAtLeast(1)
        val to = line + radius
        val out = ArrayList<Pair<Int, String>>(to - from + 1)
        val d = try {
            db(ctx)
        } catch (_: Exception) {
            return emptyList()
        }
        val total = try {
            var n = 0
            d.rawQuery("SELECT COUNT(*) FROM $TBL_BODY WHERE path = ?", arrayOf(path))?.use {
                if (it.moveToNext()) n = it.getInt(0)
            }
            n
        } catch (_: Exception) {
            0
        }
        if (total <= 0) return emptyList()

        // Which chunk holds the hit: the signature table's `nl` column already
        // holds "newlines in the first CHUNK_CHARS of this chunk" — the same
        // quantity the scanner adds up — so the read can start one chunk before
        // the hit instead of decoding the file from the beginning (a 6 MB text
        // is a hundred chunks, and the hit is often near the end).
        var fromSeq = 0
        var lineNo = 1
        val nls = ArrayList<Int>(total)
        try {
            d.rawQuery(
                "SELECT nl FROM $TBL_SIG WHERE path = ? ORDER BY seq ASC", arrayOf(path),
            )?.use { c ->
                while (c.moveToNext()) nls.add(c.getInt(0))
            }
        } catch (_: Exception) {
        }
        if (nls.size == total) {
            var first = 1
            for (seq in 0 until nls.size) {
                if (line <= first + nls[seq]) {
                    fromSeq = (seq - 1).coerceAtLeast(0)
                    break
                }
                first += nls[seq]
            }
            for (seq in 0 until fromSeq) lineNo += nls[seq]
        }

        var carry: String? = null
        var c: Cursor? = null
        try {
            c = d.rawQuery(
                "SELECT seq, text FROM $TBL_BODY WHERE path = ? AND seq >= ? ORDER BY seq ASC",
                arrayOf(path, fromSeq.toString()),
            )
            while (c.moveToNext()) {
                val seq = c.getInt(0)
                val raw = c.getString(1) ?: continue
                val cut = if (raw.length > CHUNK_CHARS) raw.substring(0, CHUNK_CHARS) else raw
                val more = seq < total - 1
                var start = 0
                var stop = false
                while (start < cut.length) {
                    val nl = cut.indexOf('\n', start)
                    val end = if (nl < 0) cut.length else nl
                    val piece = cut.substring(start, end)
                    if (nl < 0 && more) {
                        // Half a line: no line number here, it continues below.
                        carry = (carry ?: "") + piece
                        break
                    }
                    val head = carry
                    carry = null
                    val text = if (head != null) head + piece else piece
                    if (lineNo in from..to) out.add(lineNo to text)
                    lineNo++
                    if (lineNo > to) {
                        stop = true
                        break
                    }
                    if (nl < 0) break
                    start = nl + 1
                }
                if (stop) break
            }
        } catch (_: Exception) {
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
        return out
    }

    /** Rows for the preview pane, and which of them holds the match. */
    class Preview(val rows: List<Pair<Int, String>>, val anchor: Int)

    /**
     * Lines around one hit, opened at the match.
     *
     * Three ways to find it, tried in this order; each one is only used when it
     * is *trustworthy*, which is not the same as "it found something".
     *
     * 1. **Absolute position** ([TextHit.pos]). The scanner knows the chunk and
     *    the offset inside it, and chunks are cut every [CHUNK_CHARS]
     *    characters, so the position is a multiplication away. Nothing is
     *    searched for, so nothing can be found in the wrong place.
     * 2. **The matched text, only when it is unique in the file.** This is the
     *    fallback for a hit that carries no position — an index rebuilt between
     *    the search and the preview. A short or repeated phrase is refused on
     *    purpose: anchoring to its *first* occurrence is exactly what used to
     *    open the preview at the top of a file whose result row said line 1783,
     *    because the snippet of a match that spans a line break only holds the
     *    first few characters of it.
     * 3. **Counting lines from the start of the file** ([contextAround]).
     *
     * Whichever way the characters were found, the rows are numbered from
     * [TextHit.line], so the marked row and the "第 N 行" label never disagree.
     */
    fun preview(ctx: Context, path: String, hit: TextHit, radius: Int = 24): Preview = try {
        previewIndexed(ctx, path, hit, radius)
    } catch (e: Throwable) {
        if (isIndexClosed(e)) Preview(emptyList(), 0) else throw e
    }

    private fun previewIndexed(ctx: Context, path: String, hit: TextHit, radius: Int): Preview {
        if (hit.line < 1) return Preview(emptyList(), 0)
        val d = try {
            db(ctx)
        } catch (_: Exception) {
            return Preview(emptyList(), 0)
        }
        val total = try {
            var n = 0
            d.rawQuery("SELECT COUNT(*) FROM $TBL_BODY WHERE path = ?", arrayOf(path))?.use {
                if (it.moveToNext()) n = it.getInt(0)
            }
            n
        } catch (_: Exception) {
            0
        }
        if (total <= 0) return Preview(emptyList(), 0)

        if (hit.pos >= 0) {
            val seq = hit.pos / CHUNK_CHARS
            val pos = hit.pos % CHUNK_CHARS
            if (seq < total) {
                aroundChunk(d, path, seq, pos, total, hit.line, radius)?.let { return it }
            }
        }

        val needle = matchedText(hit)
        if (needle.isNotEmpty()) {
            val place = uniquePlace(d, path, needle)
            if (place != null) {
                // The whole row, tail included: a match in the repeated tail is
                // the same one the next chunk owns, and the concatenation below
                // maps that offset onto the right characters anyway.
                aroundChunk(d, path, place.first, place.second, total, hit.line, radius)
                    ?.let { return it }
            }
        }

        val rows = contextAround(ctx, path, hit.line, radius)
        val at = rows.indexOfFirst { it.first == hit.line }
        return Preview(rows, if (at >= 0) at else minOf(2, (rows.size - 1).coerceAtLeast(0)))
    }

    /**
     * The matched characters, straight out of the snippet.
     *
     * Only ever a *hint* for [uniquePlace], which refuses anything that is not
     * unique: the snippet is clipped to a single line, so for a match that
     * spans a line break this returns a few characters off the end of the first
     * line — far too little to say which occurrence of a common word was hit.
     */
    private fun matchedText(hit: TextHit): String {
        val start = hit.hitStart.coerceIn(0, hit.snippet.length)
        val end = (start + hit.hitLength.coerceAtLeast(0)).coerceAtMost(hit.snippet.length)
        if (end <= start) return ""
        val t = hit.snippet.substring(start, end)
        if (t.length > 64) return t.substring(0, 64)
        // The snippet is flattened: tabs and newlines were turned into single
        // spaces, so a match containing one cannot be looked up in the body
        // verbatim. The longest run without any still can.
        if (t.none { it.isWhitespace() || it == '\u3000' }) return t
        val run = t.split(' ', '\t', '\n', '\u3000').maxByOrNull { it.length } ?: return ""
        return if (run.length >= 3) run else ""
    }

    /**
     * Where [needle] sits — but only if it sits in exactly one place.
     *
     * One row of `body` per chunk, so "a second chunk also contains it" and
     * "it appears twice in this chunk" are both cheap to check and both mean
     * the text cannot say *which* occurrence was matched. Returning null is the
     * useful answer there: the caller then counts lines instead of guessing.
     */
    private fun uniquePlace(d: SQLiteDatabase, path: String, needle: String): Pair<Int, Int>? = try {
        val esc = needle.replace("|", "||").replace("%", "|%").replace("_", "|_")
        val seqs = ArrayList<Int>(2)
        d.rawQuery(
            "SELECT seq FROM $TBL_BODY WHERE path = ? AND text LIKE ? ESCAPE '|' " +
                "ORDER BY seq ASC LIMIT 2",
            arrayOf(path, "%$esc%"),
        )?.use { c ->
            while (c.moveToNext()) seqs.add(c.getInt(0))
        }
        if (seqs.size != 1) {
            null
        } else {
            val raw = chunkRaw(d, path, seqs[0])
            val at = raw?.indexOf(needle) ?: -1
            if (raw == null || at < 0) {
                null
            } else if (raw.indexOf(needle, at + 1) >= 0) {
                null
            } else {
                seqs[0] to at
            }
        }
    } catch (_: Exception) {
        null
    }

    /** One chunk as stored, tail included. */
    private fun chunkRaw(d: SQLiteDatabase, path: String, seq: Int): String? = try {
        d.rawQuery(
            "SELECT text FROM $TBL_BODY WHERE path = ? AND seq = ?",
            arrayOf(path, seq.toString()),
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) {
        null
    }

    /** The "new" part of one chunk; the tail only repeats context for matching. */
    private fun chunkCore(d: SQLiteDatabase, path: String, seq: Int): String? {
        val raw = chunkRaw(d, path, seq) ?: return null
        return if (raw.length > CHUNK_CHARS) raw.substring(0, CHUNK_CHARS) else raw
    }

    /**
     * Lines around character [pos] of chunk [seq], with the row holding it
     * marked. Numbers are laid out from [line] so they agree with the
     * "第 N 行" the result row shows, whichever way the hit's own count went.
     */
    private fun aroundChunk(
        d: SQLiteDatabase,
        path: String,
        seq: Int,
        pos: Int,
        total: Int,
        line: Int,
        radius: Int,
    ): Preview? {
        val lo = (seq - 1).coerceAtLeast(0)
        val hi = (seq + 1).coerceAtMost(total - 1)
        val sb = StringBuilder()
        var anchorAt = -1
        for (s in lo..hi) {
            val text = chunkCore(d, path, s) ?: return null
            if (s == seq) anchorAt = sb.length + pos
            sb.append(text)
        }
        if (anchorAt < 0 || anchorAt > sb.length) return null
        val body = sb.toString()

        val starts = ArrayList<Int>(64)
        val texts = ArrayList<String>(64)
        var st = 0
        while (st <= body.length) {
            val nl = body.indexOf('\n', st)
            val end = if (nl < 0) body.length else nl
            starts.add(st)
            texts.add(body.substring(st, end))
            if (nl < 0) break
            st = nl + 1
        }
        var at = 0
        for (i in starts.indices) {
            if (starts[i] <= anchorAt) at = i else break
        }
        val from = (at - radius).coerceAtLeast(0)
        val to = (at + radius).coerceAtMost(texts.size - 1)
        val out = ArrayList<Pair<Int, String>>(to - from + 1)
        for (i in from..to) out.add((line + (i - at)) to texts[i])
        return Preview(out, at - from)
    }

    /** Display fields for the files that actually matched. */
    private fun hitMeta(ctx: Context, paths: Set<String>): Map<String, HitMeta> {
        if (paths.isEmpty()) return emptyMap()
        val out = HashMap<String, HitMeta>(paths.size)
        val all = paths.toList()
        val d = db(ctx)
        var i = 0
        while (i < all.size) {
            val chunk = all.subList(i, minOf(i + META_CHUNK, all.size))
            val sql = "SELECT path, name, size, mtime FROM $TBL_DOC WHERE path IN (" +
                chunk.joinToString(",") { "?" } + ")"
            try {
                d.rawQuery(sql, chunk.toTypedArray())?.use { c ->
                    while (c.moveToNext()) {
                        out[c.getString(0)] = HitMeta(c.getString(1), c.getLong(2), c.getLong(3))
                    }
                }
            } catch (_: Exception) {
            }
            i += META_CHUNK
        }
        return out
    }

    // --------------------------------------------------------- chunk fingerprints

    /**
     * Slot a character *pair* occupies in a chunk fingerprint.
     *
     * A hash rather than a table because the index has to cover every script
     * the app can open, not just the 7 000 common Han characters: a collision
     * only makes the filter answer "maybe" where the truth is "no", which costs
     * one chunk read, while a false "no" is impossible — the same pair always
     * lands in the same slot.
     */
    private fun gramCode(a: Char, b: Char): Int = (a.code shl 16) or b.code

    private fun sigSlot(gram: Int): Int {
        var h = gram
        h *= -1640531527          // 0x9E3779B9, the golden-ratio step
        h = h xor (h ushr 16)
        h *= -2048144789          // 0x85EC2E6B, mixes the high bits down
        h = h xor (h ushr 13)
        return h and (SIG_SLOTS - 1)
    }

    private fun setSlot(fp: ByteArray, gram: Int) {
        val i = sigSlot(gram)
        fp[i ushr 3] = (fp[i ushr 3].toInt() or (1 shl (i and 7))).toByte()
    }

    private fun hasSlot(fp: ByteArray, gram: Int): Boolean {
        val i = sigSlot(gram)
        return (fp[i ushr 3].toInt() shr (i and 7)) and 1 == 1
    }

    /**
     * Which character pairs a chunk contains.
     *
     * The whole chunk is covered — the 512-character tail that repeats the next
     * chunk included — because a match that starts three characters before the
     * chunk edge lives *only* here: the next chunk begins after its first
     * character, so it can never match it, and a fingerprint over the "new"
     * part alone would drop the only chunk that could answer.
     *
     * Whitespace breaks a pair instead of being hashed: the body keeps its
     * newlines, and a query may contain a space that the file spells as one,
     * so requiring a particular whitespace character would hide real hits.
     * Characters are folded to lower case so a case-insensitive query (REGEX)
     * still finds its chunk. EXACT is case-sensitive, but folding only widens
     * the candidate set — a necessary condition is allowed to be too generous,
     * the matcher rejects the extras.
     */
    private fun fingerprint(text: String): ByteArray {
        val fp = ByteArray(SIG_BYTES)
        var prev = '\u0000'
        var have = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                have = false
                continue
            }
            val c = ch.lowercaseChar()
            if (have) setSlot(fp, gramCode(prev, c))
            prev = c
            have = true
        }
        return fp
    }

    /**
     * The character pairs a chunk must contain for [q] to have any chance, or
     * null when the query cannot be expressed that way.
     *
     * Every group is an alternative (one spelling of a query); a chunk passes
     * when it holds every pair of at least one group. That is a *necessary*
     * condition only — the real matcher still runs on every surviving chunk —
     * so an over-eager filter is impossible: a chunk holding a true match
     * necessarily holds the adjacent pairs the match is made of.
     *
     * Pairs are taken **within** words, never across whitespace: the body text
     * is stored with its newlines, so a pair spanning one would be a condition
     * no chunk could satisfy.
     */
    private fun sigQuery(q: String, mode: TextSearchMode): Array<IntArray>? {
        val forms = when (mode) {
            // A match longer than the overlap cannot span chunks in the first
            // place, so only its first CHUNK_OVERLAP characters can exist.
            TextSearchMode.EXACT -> listOf(if (q.length > CHUNK_OVERLAP) q.substring(0, CHUNK_OVERLAP) else q)
            TextSearchMode.REGEX -> {
                // Structural characters stand for something that is not in the
                // text, so their own glyphs carry no information.
                if (q.any { it in REGEX_META }) return null
                listOf(q)
            }
        }
        val out = ArrayList<IntArray>(forms.size)
        for (f in forms) {
            val grams = ArrayList<Int>(f.length)
            var prev = '\u0000'
            var have = false
            for (ch in f) {
                if (ch.isWhitespace()) {
                    have = false
                    continue
                }
                val c = ch.lowercaseChar()
                if (have) grams.add(gramCode(prev, c))
                prev = c
                have = true
            }
            // One pair is not worth filtering on: a two-character query would
            // keep ~40% of the chunks, and reading 40% only to fall back and
            // read everything is slower than reading everything once.
            if (grams.size < 2) return null
            out.add(grams.toIntArray())
        }
        return if (out.isEmpty()) null else out.toTypedArray()
    }

    private fun sigMayContain(fp: ByteArray, groups: Array<IntArray>): Boolean {
        for (group in groups) {
            var all = true
            for (gram in group) {
                if (!hasSlot(fp, gram)) {
                    all = false
                    break
                }
            }
            if (all) return true
        }
        return false
    }

    private fun countOf(d: SQLiteDatabase, table: String): Int = try {
        d.rawQuery("SELECT COUNT(*) FROM $table", null)?.use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        } ?: 0
    } catch (_: Exception) {
        0
    }

    /** True when every body chunk has a fingerprint, so the scan may skip bodies. */
    private fun sigReady(d: SQLiteDatabase): Boolean {
        if (sigState == 1) return true
        if (sigState == 2) return false
        val body = countOf(d, TBL_BODY)
        val ok = body > 0 && countOf(d, TBL_SIG) >= body
        sigState = if (ok) 1 else 2
        return ok
    }

    private fun chunkText(d: SQLiteDatabase, rowid: Long): String? = try {
        d.rawQuery("SELECT text FROM $TBL_BODY WHERE rowid = ?", arrayOf(rowid.toString()))?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    /** A chunk worth reading: its rowid, its document, its first line, its seq. */
    private class Cand(val rowid: Long, val path: String, val firstLine: Int, val seq: Int)

    /**
     * Search that reads the fingerprints first and only the candidate chunks
     * after.
     *
     * The fingerprints are 512 bytes per 60 000 characters — about 10 MB for a
     * two-gigabyte index — so walking all of them is a fraction of a second,
     * while reading the bodies is the gigabytes the old scan spent its time on.
     * Line numbers come from the per-chunk newline counts stored alongside, so
     * the skipped chunks do not have to be read to keep them right.
     *
     * @return the hits, or null when this path should not be trusted (no
     *         fingerprints, or so many candidates that reading them all would
     *         beat the plain scan) — the caller then does the full scan.
     */
    private fun scanSignatures(
        d: SQLiteDatabase,
        groups: Array<IntArray>,
        matcher: Matcher,
        stop: (() -> Boolean)?,
        onProgress: ((Int, Int) -> Unit)?,
    ): List<TextHit>? {
        val total = countOf(d, TBL_SIG)
        if (total <= 0) return null
        val maxCandidates = maxOf(SIG_MIN_CANDIDATES, (total * SIG_FALLBACK_SHARE).toInt())

        val cands = ArrayList<Cand>(64)
        var curPath: String? = null
        var lineStart = 1
        var n = 0
        var c: Cursor? = null
        try {
            c = d.rawQuery("SELECT rowid, path, nl, fp, seq FROM $TBL_SIG ORDER BY rowid", null)
            while (c.moveToNext()) {
                if ((++n and 127) == 0) {
                    if (stop?.invoke() == true) break
                    onProgress?.invoke(n, total)
                }
                val rid = c.getLong(0)
                val path = c.getString(1) ?: continue
                val nl = c.getInt(2)
                val fp = c.getBlob(3) ?: continue
                if (path != curPath) {
                    curPath = path
                    lineStart = 1
                }
                val firstLine = lineStart
                lineStart += nl
                if (!sigMayContain(fp, groups)) continue
                if (cands.size >= maxCandidates) return null
                // The chunk number is read rather than counted: the preview
                // divides the hit's absolute position by CHUNK_CHARS to get it
                // back, and a counter that drifted from the column (a chunk
                // rewritten on its own) would move the preview by whole chunks.
                cands.add(Cand(rid, path, firstLine, c.getInt(4)))
            }
        } finally {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }

        onProgress?.invoke(total, total)
        if (cands.isEmpty()) return emptyList()

        // Candidates are in rowid order, which is (path, seq) order — the order
        // the plain scan reads them in — so "the first match in the file" stays
        // the first match in reading order.
        val hits = ArrayList<TextHit>(minOf(cands.size, 16))
        val done = HashSet<String>(cands.size * 2)
        for (cand in cands) {
            if (cand.path in done) continue
            val text = chunkText(d, cand.rowid) ?: continue
            val range = matcher.find(text) ?: continue
            if (range.first >= CHUNK_CHARS) continue
            val start = range.first
            val len = range.last - start + 1
            val lineStartIdx = text.lastIndexOf('\n', (start - 1).coerceAtLeast(0)) + 1
            val (snippet, offset) = snippet(text, lineStartIdx, start, len)
            hits.add(
                TextHit(
                    path = cand.path,
                    name = "",
                    size = 0,
                    mtime = 0,
                    line = (cand.firstLine - 1) + countLines(text, start),
                    snippet = snippet,
                    hitStart = offset,
                    hitLength = minOf(len, snippet.length - offset).coerceAtLeast(0),
                    pos = cand.seq * CHUNK_CHARS + start,
                )
            )
            done.add(cand.path)
            if (hits.size >= MAX_HITS) break
        }
        return hits
    }

    // ------------------------------------------------------------------ matching

    /** Compiled form of one query, reusable across every chunk of every file. */
    private class Matcher(private val q: String, private val mode: TextSearchMode) {

        private val regex: Regex? = if (mode == TextSearchMode.REGEX) {
            Regex(q, setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        } else {
            null
        }

        fun find(text: String): IntRange? = when (mode) {
            TextSearchMode.REGEX -> regex?.find(text)?.range
            // Case-sensitive, on purpose. The `ignoreCase` overload is a Kotlin
            // loop comparing character by character, while `indexOf(String)` is
            // a runtime intrinsic: measured on a 60 000-character chunk, a miss
            // costs 0.98 ms folded vs 0.04 ms plain — 25x. Multiplied by a
            // full-library scan that is the difference between seconds and a
            // progress bar parked at 100%. Case-folded searching did not
            // disappear with FUZZY: REGEX is case-insensitive by default.
            TextSearchMode.EXACT -> text.indexOf(q).let {
                if (it < 0) null else it until it + q.length
            }
        }

        /**
         * Every non-overlapping match in [text], in reading order, at most [cap].
         *
         * [find] answers "is there one, and where"; this answers "where are all
         * of them", which is only ever asked for the one file the user expanded.
         * The per-mode semantics are [find]'s — case sensitivity included, and
         * for the same reason: the folded overload re-scans character by
         * character.
         */
        fun findAll(text: String, cap: Int): List<IntRange> {
            if (cap <= 0) return emptyList()
            val out = ArrayList<IntRange>(8)
            when (mode) {
                TextSearchMode.REGEX -> {
                    val r = regex ?: return emptyList()
                    for (m in r.findAll(text)) {
                        // `a*` matches the empty string at every offset: a
                        // zero-width hit has nothing to highlight and would
                        // fill the list with nothing to look at.
                        if (m.range.isEmpty()) continue
                        out.add(m.range)
                        if (out.size >= cap) break
                    }
                }
                TextSearchMode.EXACT -> {
                    if (q.isEmpty()) return emptyList()
                    var from = 0
                    while (out.size < cap) {
                        val at = text.indexOf(q, from)
                        if (at < 0) break
                        out.add(at until at + q.length)
                        from = at + q.length
                    }
                }
            }
            return out
        }
    }

    // ------------------------------------------------------------------ snippets

    private fun countNewlines(text: String, end: Int): Int {
        var n = 0
        var i = 0
        while (i < end) {
            if (text[i] == '\n') n++
            i++
        }
        return n
    }

    /** 1-based line number of [pos], counted with the same `\n` the editor sees. */
    private fun countLines(text: String, pos: Int): Int = 1 + countNewlines(text, pos)

    /**
     * One single-line excerpt around the match: the whole line when it is
     * short, otherwise a window with an ellipsis on each trimmed side.
     */
    private fun snippet(text: String, lineStart: Int, start: Int, len: Int): Pair<String, Int> {
        val lineEnd = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        var from = lineStart
        var to = lineEnd
        var prefix = false
        var suffix = false
        if (to - from > 160) {
            from = (start - 50).coerceAtLeast(lineStart)
            // Always keep the match itself inside the window, even when the
            // pattern is longer than the window.
            to = (start + len + 90).coerceAtMost(lineEnd).coerceAtLeast(start + len)
            prefix = from > lineStart
            suffix = to < lineEnd
        }
        // A regex may match across a newline: never return more than the text.
        to = to.coerceIn(from, text.length)
        val raw = text.substring(from, to)
        val offset = (start - from).coerceIn(0, raw.length)
        val builder = StringBuilder()
        if (prefix) builder.append('…')
        builder.append(raw)
        if (suffix) builder.append('…')
        val shift = if (prefix) 1 else 0
        // Tabs and newlines would break the one-line result row; both are
        // replaced 1:1 so [offset] stays valid.
        val flat = builder.toString().replace('\t', ' ').replace('\n', ' ')
        return flat to (offset + shift).coerceIn(0, flat.length)
    }
}
