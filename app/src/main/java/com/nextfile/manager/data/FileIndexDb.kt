package com.nextfile.manager.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.MediaStore
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType
import com.nextfile.manager.util.MimeUtils
import com.nextfile.manager.util.StorageUtils
import java.io.File

/**
 * Local file index: one storage scan is written to SQLite, and the category
 * screens plus keyword search then answer from SQL (tens of milliseconds)
 * instead of walking the filesystem on every visit.
 *
 * The index used to be dead code: nothing ever called [rebuild], so [built]
 * stayed false for the lifetime of every process and both features silently
 * took the slow fallback (MediaStore queries, or a full recursive scan of
 * every storage root). [ensureReady] fixes that: existing rows are usable the
 * moment the process starts, and only a missing or stale index triggers a
 * background rescan.
 */
object FileIndexDb {

    private const val DB_NAME = "file_index.db"

    /**
     * 2: composite indexes for the two hot category queries.
     *
     * They filter by `type` and sort by `mtime` (the category list) or group by
     * `parent` (album totals), and the single-column indexes forced SQLite to
     * read every row of that type and sort it in a temp table — on a phone with
     * tens of thousands of photos that is what made the category tab slow to
     * open. The composite index lets it walk the index in the requested order
     * and stop at LIMIT.
     */
    private const val DB_VERSION = 2
    private const val TBL = "files"

    /** An index older than this is refreshed in the background at startup. */
    private const val MAX_AGE_MS = 12L * 60 * 60 * 1000

    /** Rows per write transaction while scanning. */
    private const val BATCH = 1500

    /** Rows per DELETE statement while pruning (SQLite allows 999 variables). */
    private const val PRUNE_BATCH = 500

    /**
     * Bump whenever [com.nextfile.manager.util.FileUtils.typeOf] changes — and
     * for a one-time repair scan after an upgrade.
     *
     * 3: a copy that had to be renamed ("名字 (1).ext") was indexed under the
     * source name and therefore had no row of its own; every device needs one
     * full pass to pick those files up.
     */
    private const val TYPES_VERSION = 3

    private val lock = Any()

    @Volatile
    var building = false
        private set

    /** True when the table holds usable rows (may be updated in background). */
    @Volatile
    var built = false
        private set

    @Volatile
    var entryCount = 0
        private set

    private var helper: SQLiteOpenHelper? = null

    private fun db(ctx: Context): SQLiteDatabase = synchronized(lock) {
        if (helper == null) {
            helper = object : SQLiteOpenHelper(ctx.applicationContext, DB_NAME, null, DB_VERSION) {
                override fun onCreate(d: SQLiteDatabase) {
                    d.execSQL(
                        "CREATE TABLE $TBL (" +
                            "path TEXT PRIMARY KEY, name TEXT NOT NULL, parent TEXT NOT NULL, " +
                            "is_dir INTEGER NOT NULL, type TEXT NOT NULL, mtime INTEGER NOT NULL, size INTEGER NOT NULL)"
                    )
                    d.execSQL("CREATE INDEX idx_name ON $TBL(name)")
                    d.execSQL("CREATE INDEX idx_parent ON $TBL(parent)")
                    d.execSQL("CREATE INDEX idx_type ON $TBL(type)")
                    d.execSQL("CREATE INDEX idx_mtime ON $TBL(mtime)")
                    // Hot paths, `is_dir` included because every one of these
                    // queries filters on it: category list (type + is_dir,
                    // ordered by mtime), album totals (type + is_dir, grouped by
                    // parent) and folder contents (parent + is_dir, by mtime).
                    d.execSQL("CREATE INDEX IF NOT EXISTS idx_type_mtime ON $TBL(type, is_dir, mtime)")
                    d.execSQL("CREATE INDEX IF NOT EXISTS idx_type_parent ON $TBL(type, is_dir, parent)")
                    d.execSQL("CREATE INDEX IF NOT EXISTS idx_parent_mtime ON $TBL(parent, is_dir, mtime)")
                }

                override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {
                    // Indexes only; the table itself is untouched, so an upgrade
                    // is a one-off build (sub-second on an existing index) and
                    // never a rescan.
                    if (o < 2) {
                        d.execSQL("CREATE INDEX IF NOT EXISTS idx_type_mtime ON $TBL(type, is_dir, mtime)")
                        d.execSQL("CREATE INDEX IF NOT EXISTS idx_type_parent ON $TBL(type, is_dir, parent)")
                        d.execSQL("CREATE INDEX IF NOT EXISTS idx_parent_mtime ON $TBL(parent, is_dir, mtime)")
                    }
                }
            }
        }
        helper!!.writableDatabase
    }

    @Volatile
    private var lastAttempt = 0L

    /** Rate limit for [syncNewFiles]: it runs per category / search visit. */
    private const val MEDIA_SYNC_GAP_MS = 20_000L

    /** Bounds for the on-disk half of [syncNewFiles]. */
    private const val DISK_SYNC_MAX = 3000
    private const val DISK_SYNC_DEPTH = 2

    /** 1.39.14: entries [diskNameHits] may look at in one search. */
    private const val DISK_NAME_SCAN_BUDGET = 6000

    /** Half-written downloads must not become (permanent) index rows. */
    private fun isPartialDownload(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".part") || n.endsWith(".tmp") ||
            n.endsWith(".crdownload") || n.endsWith(".download") ||
            n.endsWith(".partial")
    }

    @Volatile
    private var lastMediaSync = 0L

    private val syncLock = Any()

    /**
     * Opens the index and makes it readable as early as possible.
     * Cheap enough to call from every entry point: it only touches the DB
     * when a refresh is actually due.
     */
    fun ensureReady(ctx: Context) {
        if (built || building) return
        val app = ctx.applicationContext
        var rows = 0
        synchronized(lock) {
            if (built || building) return
            rows = countRows(app)
            if (rows > 0) {
                entryCount = rows
                // Rows are on disk: search and categories are usable now, no
                // need to wait for (or block on) a fresh scan.
                built = true
            }
        }
        val age = System.currentTimeMillis() - Preferences.indexTime(app)
        // A type-mapping change (1.33.2: FileType.CODE) leaves old rows holding
        // their previous type text, so the new category would stay empty until
        // the 12 h refresh. One re-scan after an upgrade fixes every existing
        // row, because the scan upserts (CONFLICT_REPLACE) each path.
        val staleTypes = Preferences.indexTypesVersion(app) != TYPES_VERSION
        if (rows == 0 || age > MAX_AGE_MS || age < 0 || staleTypes) {
            // Empty tables happen before the storage permission is granted;
            // retry at most every 30 s instead of on every search keystroke.
            val now = System.currentTimeMillis()
            if (now - lastAttempt > 30_000) {
                lastAttempt = now
                refreshAsync(app)
            }
        }
    }

    /** Scans in the background, merging into the existing rows (never clears). */
    fun refreshAsync(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (building) return
            building = true
        }
        Thread {
            try {
                scanAll(app)
            } catch (_: Exception) {
            } finally {
                synchronized(lock) { building = false }
            }
        }.apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }.start()
    }

    /** Insert or update one file entry. */
    fun put(ctx: Context, f: File) {
        try {
            putRaw(db(ctx), f)
        } catch (_: Exception) {}
    }

    /**
     * Indexes [f] and — when it is a directory — everything below it.
     *
     * Used the moment a copy or a download lands: the table is only rebuilt on a
     * full scan (up to 12 h apart), and a file that is on disk but not in the
     * table is invisible to every category and to the name search. That is how a
     * copy could sit in its folder while nothing found it.
     */
    fun putTree(ctx: Context, f: File) {
        val d = try {
            db(ctx)
        } catch (_: Exception) {
            return
        }
        try {
            d.beginTransaction()
            try {
                putTreeRaw(d, f)
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Indexes [files] in a single transaction.
     *
     * Extracting an archive produces hundreds of rows at once; one `putTree`
     * each would open (and fsync) one transaction per file, which costs more
     * than unpacking them did.
     */
    fun putAll(ctx: Context, files: Collection<java.io.File>) {
        if (files.isEmpty()) return
        val d = try {
            db(ctx)
        } catch (_: Exception) {
            return
        }
        try {
            d.beginTransaction()
            try {
                for (f in files) putRaw(d, f)
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (_: Throwable) {
        }
    }

    private fun putTreeRaw(d: SQLiteDatabase, f: File) {
        putRaw(d, f)
        if (!f.isDirectory) return
        val kids = try {
            f.listFiles()
        } catch (e: Exception) {
            null
        } ?: return
        for (k in kids) {
            if (k.name.startsWith(".")) continue
            putTreeRaw(d, k)
        }
    }

    private fun putRaw(d: SQLiteDatabase, f: File) {
        try {
            val vals = ContentValues().apply {
                put("path", f.absolutePath)
                put("name", f.name)
                put("parent", parentOf(f.absolutePath))
                put("is_dir", if (f.isDirectory) 1 else 0)
                put("type", FileItem.from(f).type.name.lowercase())
                put("mtime", f.lastModified())
                put("size", if (f.isFile) f.length() else 0L)
            }
            d.insertWithOnConflict(TBL, null, vals, SQLiteDatabase.CONFLICT_REPLACE)
        } catch (_: Exception) {
        }
    }

    /** Remove one entry and all of its descendants. */
    fun remove(ctx: Context, path: String) {
        try {
            // substr() instead of LIKE: "_" and "%" are LIKE wildcards, so
            // removing ".../Camera_2024" also wiped ".../Camera-2024" and
            // ".../CameraX2024" — files that were still on disk then vanished
            // from the categories and from the name search until a full scan.
            val p = path.trimEnd('/')
            // The length comes from SQLite's own length(), not from
            // `p.length`: Kotlin counts UTF-16 units while SQLite counts
            // characters, so a path with an emoji (2 units, 1 character) made
            // the prefix one too long and the whole subtree stayed in the index.
            db(ctx).delete(
                TBL,
                "path = ? OR substr(path,1,length(?)+1)=?",
                arrayOf(p, p, "$p/"),
            )
        } catch (_: Exception) {}
    }

    /**
     * Rows under [root] whose file is no longer on disk.
     *
     * Used after a cut whose source could only be deleted in part: the top
     * folder is still there, so removing its whole subtree from the index would
     * hide files that exist, while keeping it leaves rows for the children that
     * did vanish — and those open onto a missing file.
     */
    fun missingUnder(ctx: Context, root: String): List<String> {
        val p = root.trimEnd('/')
        // A volume that is not mounted has no parent directory either; treat
        // that as "cannot judge" rather than "everything under it is gone".
        if (File(p).parentFile?.exists() != true) return emptyList()
        val prefix = "$p/"
        val out = ArrayList<String>()
        try {
            db(ctx).rawQuery(
                "SELECT path FROM $TBL WHERE substr(path,1,length(?)+1)=?",
                arrayOf(prefix, prefix),
            )?.use { c ->
                while (c.moveToNext()) {
                    val child = c.getString(0) ?: continue
                    if (!File(child).exists()) out.add(child)
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Full rescan: drops the table content first. Used by "rebuild index". */    fun rebuild(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (building) return
            building = true
            built = false // Nothing readable while the table is being rewritten.
        }
        try {
            db(app).execSQL("DELETE FROM $TBL")
            scanAll(app)
        } finally {
            synchronized(lock) { building = false }
        }
    }

    /**
     * Walks every storage root and upserts rows in batches of [BATCH] rows.
     * One auto-commit per file (the old behaviour) turned a 50k-file scan into
     * thousands of fsyncs; batching keeps the pass to a fraction of that, and
     * committing every few thousand rows means a file operation from the UI
     * never waits behind the whole scan.
     */
    private fun scanAll(ctx: Context) {
        val database = db(ctx)
        var count = 0
        var pending = 0
        var inTx = false

        fun begin() {
            database.beginTransaction()
            inTx = true
        }

        fun commit() {
            database.setTransactionSuccessful()
            database.endTransaction()
            inTx = false
        }

        try {
            begin()
            // Read once for the whole pass: the recursion must not hit
            // SharedPreferences per directory.
            val excluded = Preferences.photoExcludedDirs(ctx)
            // Roots this pass could actually list. Only those are trusted when
            // pruning: a card that is unplugged right now must keep its rows,
            // otherwise re-inserting it would find an empty index.
            val walked = ArrayList<String>()
            val onHit = {
                count++
                pending++
                if (pending >= BATCH) {
                    commit()
                    begin()
                    pending = 0
                }
            }
            for (root in StorageUtils.getRoots()) {
                if (scanInto(database, root, excluded, onHit)) walked.add(root.absolutePath)
            }
            if (inTx) commit()
            pruneMissing(database, walked, count)
        } finally {
            if (inTx) {
                try {
                    database.endTransaction()
                } catch (_: Exception) {
                }
            }
        }
        entryCount = count
        // An empty pass (no permission yet, or nothing readable) must not mark
        // the index as usable, otherwise the callers stop retrying.
        built = count > 0
        Preferences.markIndexBuilt(ctx)
        Preferences.markIndexTime(ctx)
        Preferences.markIndexTypesVersion(ctx, TYPES_VERSION)
    }

    /**
     * Upserts everything under [dir]; false when the directory could not be
     * listed at all (no permission, or it vanished mid-pass).
     */
    private fun scanInto(
        database: SQLiteDatabase,
        dir: File,
        excluded: List<String>,
        onHit: () -> Unit,
    ): Boolean {
        val base = dir.absolutePath
        if (skipTree(base) || isExcluded(base, excluded)) return false
        val children = try {
            dir.listFiles() ?: return false
        } catch (e: Exception) {
            return false
        }
        for (f in children) {
            if (f.name.startsWith(".")) continue
            putRaw(database, f)
            onHit()
            if (f.isDirectory) scanInto(database, f, excluded, onHit)
        }
        return true
    }

    /**
     * Deletes rows whose file is no longer there.
     *
     * The scan only ever upserts, so a row outlived its file. That is exactly
     * what a cut to a network share leaves behind: the local file is deleted
     * after the upload, the row stays, and the file keeps showing up in its
     * category and in the name search — and opening it fails, because nothing
     * is at that path any more. Deleting it from another app, or a file on a
     * card that was removed, used to look the same way.
     *
     * [roots] must be the directories this pass managed to list; anything else
     * (an absent SD card, an unreadable folder) keeps its rows untouched.
     */
    private fun pruneMissing(d: SQLiteDatabase, roots: List<String>, seen: Int) {
        if (roots.isEmpty() || seen <= 0) return
        val doomed = ArrayList<String>()
        for (root in roots) {
            val prefix = "$root/"
            try {
                // substr() rather than LIKE: a path may contain % or _, and an
                // escaped pattern per root is not worth the trouble.
                d.rawQuery(
                    "SELECT path FROM $TBL WHERE substr(path, 1, length(?)+1) = ?",
                    arrayOf(prefix, prefix),
                )?.use { c ->
                    while (c.moveToNext()) {
                        val p = c.getString(0)
                        val f = File(p)
                        if (!f.exists()) doomed.add(p)
                    }
                }
            } catch (_: Exception) {
            }
        }
        // A pass that saw far fewer files than it is about to delete is not
        // evidence of a cleanup — it is what a revoked permission, a volume
        // that is still mounting, or a walk that broke off looks like. The
        // count has to back the verdict, or the index empties itself.
        if (doomed.size > seen) return
        var at = 0
        while (at < doomed.size) {
            val end = minOf(at + PRUNE_BATCH, doomed.size)
            val chunk = doomed.subList(at, end)
            try {
                d.delete(
                    TBL,
                    "path IN (${chunk.joinToString(",") { "?" }})",
                    chunk.toTypedArray(),
                )
            } catch (_: Exception) {
            }
            at = end
        }
    }

    private fun countRows(ctx: Context): Int = try {
        db(ctx).rawQuery("SELECT COUNT(*) FROM $TBL", null)?.use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        } ?: 0
    } catch (_: Exception) {
        0
    }

    /**
     * Keyword search on the index: name contains [q], case-insensitive.
     *
     * [types] and [suffixes] narrow the search *inside* SQLite rather than on
     * the returned page. Filtering afterwards was visibly wrong once the name
     * matched more than [max] rows: the type chips then only re-filtered the
     * first 400 hits, so "config" narrowed to source files could come back
     * empty while hundreds of matches sat just past the cut. The two are OR'd
     * because a category such as "ebooks" is an extension list, not a
     * [FileType]; pass null for "no narrowing".
     */
    fun queryName(
        ctx: Context,
        q: String,
        max: Int,
        types: List<FileType>? = null,
        suffixes: List<String>? = null,
    ): List<FileItem> {
        val out = ArrayList<FileItem>()
        // % and _ are wildcards in LIKE; a user typing them must not turn the
        // query into "match everything".
        val escaped = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val args = ArrayList<String>()
        args.add("%$escaped%")
        val where = StringBuilder("name LIKE ? ESCAPE '\\'")
        val ors = ArrayList<String>()
        if (!types.isNullOrEmpty()) {
            ors.add("type IN (" + types.joinToString(",") { "?" } + ")")
            for (t in types) args.add(t.name.lowercase())
        }
        if (!suffixes.isNullOrEmpty()) {
            for (e in suffixes) {
                ors.add("lower(name) LIKE ?")
                args.add("%." + e.lowercase())
            }
        }
        if (ors.size == 1) {
            where.append(" AND ").append(ors[0])
        } else if (ors.size > 1) {
            where.append(" AND (").append(ors.joinToString(" OR ")).append(")")
        }
        args.add(max.toString())
        try {
            db(ctx).rawQuery(
                "SELECT path, name, is_dir, type, mtime, size FROM $TBL " +
                    "WHERE $where ORDER BY is_dir DESC, name COLLATE NOCASE LIMIT ?",
                args.toTypedArray(),
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {}
        return out
    }

    /** Entries of the given type, newest first. */
    fun queryType(ctx: Context, types: List<FileType>, max: Int): List<FileItem> {
        val out = ArrayList<FileItem>()
        if (types.isEmpty()) return out
        try {
            val placeholders = types.joinToString(",") { "?" }
            db(ctx).query(
                TBL, arrayOf("path", "name", "is_dir", "type", "mtime", "size"),
                "type IN ($placeholders) AND is_dir = 0",
                types.map { it.name.lowercase() }.toTypedArray(),
                null, null, "mtime DESC", max.toString(),
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * Calendar days that hold entries of [types], newest first, as local
     * midnight timestamps.
     *
     * Grouping happens inside SQLite (`localtime` modifier, same time zone the
     * timeline uses for its day headers), which is what lets the photo
     * timeline page by *whole days* instead of by rows. Paging by rows was the
     * reason the header counts were wrong: the category was capped at 600
     * entries, so the oldest visible day was cut in half and reported a
     * smaller number than the folder actually holds.
     */
    fun dayBuckets(ctx: Context, types: List<FileType>, maxDays: Int): List<Long> {
        val out = ArrayList<Long>()
        if (types.isEmpty()) return out
        val placeholders = types.joinToString(",") { "?" }
        val args = types.map { it.name.lowercase() }.toTypedArray() +
            arrayOf(maxDays.toString())
        // "localtime" makes SQLite use the device zone; the resulting
        // yyyy-MM-dd string is parsed back at midnight of that same zone.
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            isLenient = false
        }
        try {
            db(ctx).rawQuery(
                "SELECT date(mtime / 1000, 'unixepoch', 'localtime') AS d FROM $TBL " +
                    "WHERE type IN ($placeholders) AND is_dir = 0 " +
                    "GROUP BY d ORDER BY d DESC LIMIT ?",
                args,
            )?.use { c ->
                while (c.moveToNext()) {
                    val s = c.getString(0) ?: continue
                    try {
                        fmt.parse(s)?.let { out.add(it.time) }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Entries of [types] whose mtime falls in [fromMs, toMs), newest first. */
    fun between(
        ctx: Context,
        types: List<FileType>,
        fromMs: Long,
        toMs: Long,
    ): List<FileItem> {
        val out = ArrayList<FileItem>()
        if (types.isEmpty()) return out
        val placeholders = types.joinToString(",") { "?" }
        val args = types.map { it.name.lowercase() }.toTypedArray() +
            arrayOf(fromMs.toString(), toMs.toString())
        try {
            db(ctx).rawQuery(
                "SELECT path, name, is_dir, type, mtime, size FROM $TBL " +
                    "WHERE type IN ($placeholders) AND is_dir = 0 " +
                    "AND mtime >= ? AND mtime < ? ORDER BY mtime DESC",
                args,
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * Entries whose file name ends in one of [exts], newest first. Used for
     * categories the type column cannot express (ebooks: pdf/epub/mobi/...).
     */
    /**
     * Per-folder totals for one category.
     *
     * The category screens used to derive their folder list (and every album
     * cover, count and size) from `queryType(…, 600)`, so an album with no file
     * among the newest 600 did not exist on screen at all, and the numbers next
     * to the ones that did were counts of a truncated sample. GROUP BY parent
     * asks the database for the totals it already knows instead.
     *
     * [cover] is the newest file in that folder, which is what the album grid
     * shows as its thumbnail.
     */
    data class FolderAgg(
        val parent: String,
        val count: Int,
        val lastModified: Long,
        val totalSize: Long,
        val cover: String,
    )

    fun queryFolders(
        ctx: Context,
        types: List<FileType> = emptyList(),
        exts: Collection<String> = emptyList(),
        max: Int = 4000,
    ): List<FolderAgg> {
        val out = ArrayList<FolderAgg>()
        // Built with an explicit qualifier so the very same condition can drive
        // the outer GROUP BY and the correlated cover subquery. They must agree:
        // the cover used to be "newest file of any type in that folder", so an
        // album was covered by whatever the phone wrote last — usually a video
        // in DCIM/Camera, which decodes to nothing and painted the album blank.
        fun cond(p: String): String? = when {
            types.isNotEmpty() -> "${p}type IN (${types.joinToString(",") { "?" }})"
            exts.isNotEmpty() ->
                exts.joinToString(" OR ", prefix = "(", postfix = ")") { "${p}path LIKE ?" }
            else -> null
        }
        val outer = cond("") ?: return out
        val cover = cond("x.") ?: return out
        val selArgs = when {
            types.isNotEmpty() -> types.map { it.name.lowercase() }
            else -> exts.map { "%.${it.lowercase()}" }
        }
        // Argument order follows the SQL text, and the cover subquery sits in
        // the SELECT list — i.e. *before* the outer WHERE.
        val args = selArgs + selArgs + max.toString()
        return try {
            db(ctx).rawQuery(
                "SELECT parent, COUNT(*), MAX(mtime), SUM(size), " +
                    "(SELECT x.path FROM $TBL x WHERE x.parent = f.parent AND x.is_dir = 0 " +
                    "AND $cover ORDER BY x.mtime DESC LIMIT 1) " +
                    "FROM $TBL f WHERE $outer AND is_dir = 0 " +
                    "GROUP BY parent ORDER BY MAX(mtime) DESC LIMIT ?",
                args.toTypedArray(),
            )?.use { c ->
                while (c.moveToNext()) {
                    val parent = c.getString(0) ?: continue
                    out.add(
                        FolderAgg(
                            parent = parent,
                            count = c.getInt(1),
                            lastModified = c.getLong(2),
                            totalSize = c.getLong(3),
                            cover = c.getString(4) ?: "",
                        ),
                    )
                }
                out
            } ?: out
        } catch (e: Exception) {
            out
        }
    }

    /**
     * Files directly inside [parent], newest first.
     *
     * The album grid used to be carved out of `queryType(…, CATEGORY_LIMIT)`,
     * so one big album could only ever show the part of itself that happened
     * to sit inside the category-wide cap — an 881-photo camera roll showed
     * its newest few hundred and silently stopped. Asking for one folder, with
     * its own (much larger) cap, is both correct and cheaper.
     */
    fun queryParent(
        ctx: Context,
        parent: String,
        types: List<FileType> = emptyList(),
        exts: Collection<String> = emptyList(),
        max: Int = 3000,
    ): List<FileItem> {
        val out = ArrayList<FileItem>()
        val where = when {
            types.isNotEmpty() -> "type IN (${types.joinToString(",") { "?" }})"
            exts.isNotEmpty() -> exts.joinToString(" OR ", prefix = "(", postfix = ")") {
                "path LIKE ?"
            }
            else -> return out
        }
        val args = ArrayList<String>(8)
        args.add(parent)
        if (types.isNotEmpty()) args.addAll(types.map { it.name.lowercase() })
        else args.addAll(exts.map { "%.${it.lowercase()}" })
        args.add(max.toString())
        try {
            db(ctx).rawQuery(
                "SELECT path, name, is_dir, type, mtime, size FROM $TBL " +
                    "WHERE parent = ? AND is_dir = 0 AND ($where) ORDER BY mtime DESC LIMIT ?",
                args.toTypedArray(),
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * Upserts files that appeared after the last full walk, through two
     * independent discovery channels.
     *
     * 1. MediaStore — fast and indexed, but on Android 10+ it only knows files
     *    that were actually scanned in. A .docx saved by a browser or a
     *    messenger into Download/ frequently has no row there at all (and its
     *    DATE_ADDED may be missing or older than the last full scan), so this
     *    channel alone could never surface a document downloaded today.
     * 2. A bounded walk of the folders where new documents land (Download/,
     *    Documents/, the LAN receive folder). It reads the filesystem, so it
     *    does not depend on MediaStore at all.
     *
     * `file_index` is the single source for the recent category, the name
     * search AND the full-text candidate list; a missing row therefore makes a
     * file invisible in all three, and no amount of background text-index
     * passes can fix it (the file is not a candidate, so `syncStates` never
     * creates a doc_state row for it). The next full walk is up to 12 h away.
     *
     * Only genuinely new or changed rows are written. The old pass upserted
     * every MediaStore hit on every visit and called that "added", which made
     * the photo timeline reload (and lose its scroll position) on each tab
     * switch; a permanently non-zero count would also re-trigger the text
     * indexer on every search.
     *
     * Returns rows actually written; failures are silent.
     */
    fun syncNewFiles(ctx: Context, sinceMs: Long, max: Int = 600): Int {
        val app = ctx.applicationContext
        // The whole pass is serialised, not just rate-limited. The category
        // list, the photo timeline and both search pages can all arrive
        // together; a caller that comes mid-pass waits here and then sees the
        // rows instead of reading past an open transaction.
        synchronized(syncLock) {
            val now = System.currentTimeMillis()
            if (now - lastMediaSync < MEDIA_SYNC_GAP_MS) return 0
            lastMediaSync = now
            val excluded = Preferences.photoExcludedDirs(app)
            val found = LinkedHashMap<String, File>()

            // ---- Channel 1: MediaStore ------------------------------------
            if (sinceMs > 0L) {
                try {
                    val sinceSec = (sinceMs / 1000).toString()
                    app.contentResolver.query(
                        MediaStore.Files.getContentUri("external"),
                        arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DATE_ADDED),
                        "${MediaStore.MediaColumns.DATE_ADDED} >= ?",
                        arrayOf(sinceSec),
                        "${MediaStore.MediaColumns.DATE_ADDED} DESC",
                    )?.use { c ->
                        val col = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                        if (col >= 0) {
                            var n = 0
                            while (c.moveToNext() && n < max) {
                                val path = c.getString(col) ?: continue
                                n++
                                if (skipTree(path) || isExcluded(path, excluded)) continue
                                val f = File(path)
                                if (f.isFile && !isPartialDownload(f.name)) found[path] = f
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            // ---- Channel 2: the folders new files actually land in ---------
            for (root in diskSyncRoots(app)) collectNew(root, 0, excluded, found)

            if (found.isEmpty()) return 0
            val d = try {
                db(app)
            } catch (_: Exception) {
                return 0
            }
            // Every caller (search, category, timeline) is a UI path: a locked
            // or corrupt database must degrade to "no new rows", never throw.
            return try {
                val before = existingSignatures(d, found.keys)
                var written = 0
                d.beginTransaction()
                try {
                    for ((path, f) in found) {
                        if (before[path] == signatureOf(f)) continue
                        putRaw(d, f)
                        written++
                    }
                    d.setTransactionSuccessful()
                } finally {
                    d.endTransaction()
                }
                // Rows only ever get added here, so the count stays a lower
                // bound — which is all `built` needs it for.
                if (written > 0) entryCount += written
                written
            } catch (_: Exception) {
                0
            }
        }
    }

    /** (mtime, size) of the rows we are about to touch, read in bounded batches. */
    private fun existingSignatures(
        d: SQLiteDatabase, paths: Collection<String>,
    ): HashMap<String, String> {
        val out = HashMap<String, String>(paths.size)
        val list = paths.toList()
        var at = 0
        while (at < list.size) {
            val end = minOf(at + 400, list.size)
            val chunk = list.subList(at, end)
            val marks = chunk.joinToString(",") { "?" }
            try {
                d.rawQuery(
                    "SELECT path, mtime, size FROM $TBL WHERE path IN ($marks)",
                    chunk.toTypedArray(),
                )?.use { c ->
                    while (c.moveToNext()) out[c.getString(0)] = "${c.getLong(1)}|${c.getLong(2)}"
                }
            } catch (_: Exception) {
            }
            at = end
        }
        return out
    }

    private fun signatureOf(f: File): String =
        "${f.lastModified()}|${if (f.isFile) f.length() else 0L}"

    /** Download/, Documents/ and the user-chosen LAN receive folder. */
    private fun diskSyncRoots(ctx: Context): List<File> {
        val roots = LinkedHashSet<String>()
        android.os.Environment
            .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            ?.let { roots.add(it.absolutePath) }
        android.os.Environment
            .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS)
            ?.let { roots.add(it.absolutePath) }
        roots.add(Preferences.lsDir(ctx))
        return roots.map { File(it) }.filter { it.isDirectory && it.canRead() }
    }

    /** At most [DISK_SYNC_MAX] files and [DISK_SYNC_DEPTH] levels deep. */
    private fun collectNew(
        dir: File, depth: Int, excluded: List<String>, found: MutableMap<String, File>,
    ) {
        if (depth > DISK_SYNC_DEPTH || found.size >= DISK_SYNC_MAX) return
        val base = dir.absolutePath
        if (skipTree(base) || isExcluded(base, excluded)) return
        val kids = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return
        val dirs = ArrayList<File>(8)
        // 1.39.14: visit this level's files before descending. A download
        // lands in the top level; with the old walk a large cache folder that
        // happened to come first in listFiles() filled the 3000-row budget
        // inside it, so the new file was never collected at all — and stayed
        // invisible in the recent category and the full-text candidate set.
        for (f in kids) {
            if (found.size >= DISK_SYNC_MAX) break
            if (f.name.startsWith(".")) continue
            val p = f.absolutePath
            if (skipTree(p) || isExcluded(p, excluded)) continue
            if (f.isDirectory) dirs.add(f)
            else if (f.isFile && !isPartialDownload(f.name)) found[p] = f
        }
        for (d in dirs) {
            if (found.size >= DISK_SYNC_MAX) break
            collectNew(d, depth + 1, excluded, found)
        }
    }

    /**
     * 1.39.14: a bounded filesystem answer for the name search.
     *
     * [queryName] is a 400-row SQL snapshot ordered directory-first by name.
     * A document written since the last full walk can be absent from that page
     * for several independent reasons: the 400-row cut, a top-up pass that has
     * not committed yet (or was skipped by its 20 s gate), or a row written
     * before the download finished. The recent category sorts by mtime and the
     * full-text search reads a different database, so those two surfaced the
     * new file while the name search did not.
     *
     * This walks only the folders [syncNewFiles] already covers, with the same
     * bounds, hidden-file and partial-download skips; the caller merges by
     * path, so rows already in the SQL answer are neither duplicated nor
     * reordered. Returns fresh [FileItem]s straight from disk, not from the
     * index snapshot.
     */
    fun diskNameHits(
        ctx: Context,
        q: String,
        max: Int,
        keep: (FileItem) -> Boolean,
    ): List<FileItem> {
        val app = ctx.applicationContext
        val excluded = Preferences.photoExcludedDirs(app)
        val out = ArrayList<FileItem>()
        var visited = 0
        fun walk(dir: File, depth: Int) {
            if (depth > DISK_SYNC_DEPTH || out.size >= max || visited >= DISK_NAME_SCAN_BUDGET) return
            val base = dir.absolutePath
            if (skipTree(base) || isExcluded(base, excluded)) return
            val kids = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: return
            val dirs = ArrayList<File>(8)
            // Files first. A download lands in the top level, so a deep cache
            // folder must not consume the whole budget before we get to it —
            // the same cut that [collectNew] imposes at 3000 accumulated rows.
            for (f in kids) {
                if (out.size >= max || visited >= DISK_NAME_SCAN_BUDGET) break
                visited++
                val name = f.name
                if (name.startsWith(".")) continue
                val p = f.absolutePath
                if (skipTree(p) || isExcluded(p, excluded)) continue
                if (f.isDirectory) {
                    dirs.add(f)
                    continue
                }
                if (!name.contains(q, ignoreCase = true)) continue
                if (!f.isFile || isPartialDownload(name)) continue
                val item = FileItem.from(f)
                if (keep(item)) out.add(item)
            }
            for (d in dirs) {
                if (out.size >= max || visited >= DISK_NAME_SCAN_BUDGET) break
                walk(d, depth + 1)
            }
        }
        for (root in diskSyncRoots(app)) walk(root, 0)
        return out
    }

    fun queryExt(ctx: Context, exts: Collection<String>, max: Int): List<FileItem> {
        val out = ArrayList<FileItem>()
        if (exts.isEmpty()) return out
        try {
            val clause = exts.joinToString(" OR ") { "path LIKE ?" }
            val args = exts.map { "%.${it.lowercase()}" }.toTypedArray() + max.toString()
            db(ctx).rawQuery(
                "SELECT path, name, is_dir, type, mtime, size FROM $TBL " +
                    "WHERE is_dir = 0 AND ($clause) ORDER BY mtime DESC LIMIT ?",
                args,
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * Files the full-text index can ingest: text/code files up to [maxText]
     * bytes, plus the documents the built-in parsers understand (pdf / docx /
     * epub) up to [maxDoc] bytes.
     *
     * There is deliberately no count limit *and* no byte budget here. It used
     * to stop once the running total reached 300 MB of source bytes, which was
     * harmless while only text was a candidate but broke as soon as PDFs were
     * added: a few dozen books exhausted the budget, everything past the cut
     * dropped out of the candidate list, and the indexer then deleted those
     * rows as "stale" — the index got smaller the more formats it supported.
     * Budgeting happens on extracted characters in the indexer instead, where
     * the unit actually means something.
     *
     * Reusing the file index here means building the text index needs no
     * filesystem walk of its own — the same scan that feeds the category pages
     * also decides what is worth reading. Documents are picked by extension
     * because they do not share one FileType (a .pdf is DOCUMENT, an .epub is
     * OTHER).
     */
    /**
     * Extensions the built-in parsers understand, as a `LIKE` disjunction.
     *
     * This query is the only gate between the file index and the text index: a
     * format missing here never reaches [com.nextfile.manager.util.TextExtract],
     * however good its parser is — the file simply never becomes a candidate,
     * and the pass looks like it ran fine.
     */
    private val DOC_LIKE: String =
        listOf("pdf", "docx", "epub", "pptx", "xlsx", "odt")
            .joinToString(" OR ") { "name LIKE '%.$it'" }

    fun textCandidates(ctx: Context, maxText: Long, maxDoc: Long): List<FileItem> {
        val out = ArrayList<FileItem>()
        val selection = "is_dir = 0 AND size > 0 AND (" +
            "(type IN ('text', 'code') AND size <= ?) OR " +
            "(size <= ? AND (" + DOC_LIKE + ")))"
        try {
            db(ctx).query(
                TBL, arrayOf("path", "name", "is_dir", "type", "mtime", "size"),
                selection, arrayOf(maxText.toString(), maxDoc.toString()),
                null, null, "mtime DESC", null,
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {}
        return out
    }

    /** Recent files (any type), newest first. */
    fun queryRecent(ctx: Context, max: Int): List<FileItem> {
        val out = ArrayList<FileItem>()
        try {
            db(ctx).query(
                TBL, arrayOf("path", "name", "is_dir", "type", "mtime", "size"),
                "is_dir = 0", null, null, null, "mtime DESC", max.toString(),
            )?.use { c ->
                while (c.moveToNext()) out.add(fromRow(c))
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * Total bytes per index type ("image", "video", ...), for the category grid.
     *
     * A single GROUP BY over an indexed column — the grid shows every category
     * at once, so querying the category file lists eight times would be eight
     * passes over up to tens of thousands of rows, and those lists are capped
     * at 600 entries anyway (the number would undercount).
     */
    fun usageByType(ctx: Context): Map<String, Long> {
        val out = HashMap<String, Long>()
        try {
            db(ctx).rawQuery(
                "SELECT type, SUM(size) FROM $TBL WHERE is_dir = 0 GROUP BY type",
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0) ?: continue
                    out[key] = c.getLong(1)
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * Total bytes of files whose path ends in one of [exts].
     *
     * The index has no per-extension index, but this still runs once per screen
     * and only for categories the type column cannot express (ebooks ship as
     * PDF/DOCUMENT or TEXT depending on the format).
     */
    fun usageForExts(ctx: Context, exts: Collection<String>): Long {
        if (exts.isEmpty()) return 0L
        return try {
            val clause = exts.joinToString(" OR ") { "path LIKE ?" }
            val args = exts.map { "%.${it.lowercase()}" }.toTypedArray()
            db(ctx).rawQuery(
                "SELECT SUM(size) FROM $TBL WHERE is_dir = 0 AND ($clause)",
                args,
            )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * Builds a FileItem straight from the index row — no per-row stat calls.
     * The old implementation did File(path).exists()/isDirectory()/length()/
     * lastModified() per result (≈4 syscalls × 600 rows), which made the
     * category and search screens take 1-2 s. App file operations keep the
     * index in sync, so only files deleted outside the app can briefly linger
     * (tapping them surfaces a normal "missing" error and they disappear
     * after the next app-driven change in the same folder).
     */
    private fun fromRow(c: Cursor): FileItem {
        val path = c.getString(0)
        val ext = path.substringAfterLast('.', "").lowercase()
        return FileItem(
            name = c.getString(1),
            path = path,
            isDir = c.getInt(2) != 0,
            size = c.getLong(5),
            lastModified = c.getLong(4),
            mime = MimeUtils.guess(ext),
            ext = ext,
        )
    }

    /** Same directory string logic as [FileItem] consumers use, without File(). */
    private fun parentOf(path: String): String {
        val i = path.lastIndexOf('/')
        return when {
            i < 0 -> "/"
            i == 0 -> "/"
            else -> path.substring(0, i)
        }
    }

    /** Protected / cache trees: unreadable on Android 11+ or pure noise. */
    fun skipTree(path: String): Boolean =
        path.startsWith("/storage/emulated/0/Android") ||
            path.contains("/Android/data") ||
            path.contains("/Android/obb") ||
            path.contains("/.thumbnails") ||
            // The recycle bin lives inside the user's own tree
            // (NextFile/RecycleBin). Indexing it made deleted photos reappear
            // in the image category and in search on the next full scan, which
            // reads as "delete did not work".
            path.contains("/NextFile/RecycleBin") ||
            path.startsWith("/storage/emulated/0/LOST.DIR")

    /**
     * True when [path] is one of the folders the user excluded from the index,
     * or lives inside one. Excluding is the stronger of the two photo settings:
     * the folder is not scanned at all, so its files leave every list (image
     * category, search, all categories) — which is what "excluded" means.
     */
    fun isExcluded(path: String, excluded: List<String>): Boolean =
        excluded.any { it.isNotEmpty() && (path == it || path.startsWith("$it/")) }
}
