package com.nextfile.manager.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nextfile.manager.net.NetFavorite
import com.nextfile.manager.net.NetShare
import com.nextfile.manager.util.SecretBox
import java.io.File

/** Lightweight SharedPreferences wrapper (theme, language, layout, favorites, playback, net shares). */
object Preferences {

    private const val NAME = "next_file_prefs"
    private const val KEY_THEME_COLOR = "theme_color"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_DUAL_PANE = "dual_pane"
    private const val KEY_DUAL_PANE_ALLOWED = "dual_pane_allowed"
    private const val KEY_VIEW_MODE = "view_mode"
    private const val KEY_SORT = "sort"
    private const val KEY_SORT_ASC = "sort_asc"
    private const val KEY_FT_SORT = "ft_sort"
    private const val KEY_FT_SORT_ASC = "ft_sort_asc"
    private const val KEY_SHOW_HIDDEN = "show_hidden"
    private const val KEY_FAVORITES = "favorites"
    private const val KEY_FAV_TAGS = "favorite_tags"
    private const val KEY_FAV_OPENS = "favorite_opens"
    private const val KEY_FT_ENABLED = "fulltext_enabled"
    private const val KEY_FT_AUTO = "fulltext_auto_update"
    private const val KEY_FT_TIME = "fulltext_index_time"
    private const val KEY_FT_MODE = "fulltext_search_mode"
    private const val KEY_FT_SCOPE = "fulltext_scope_version"
    private const val KEY_FT_PENDING = "fulltext_build_pending"
    private const val KEY_FT_BAD = "fulltext_bad_files"
    private const val KEY_NOTIF_ASKED = "notification_permission_asked"
    private const val KEY_SEARCH_HIST = "search_history"
    private const val KEY_FT_HIST = "search_history_full"
    private const val KEY_NET_SHARES = "net_shares"
    private const val KEY_NET_CERT_PINS = "net_cert_pins"
    private const val KEY_NET_FAVORITES = "net_favorites"
    private const val KEY_RECYCLE_BIN = "recycle_bin"
    private const val KEY_INDEX_BUILT = "index_built"
    private const val KEY_INDEX_TIME = "index_time"
    private const val KEY_INDEX_TYPES = "index_types_v"
    private const val KEY_FINGERPRINT_LOCK = "fingerprint_lock"
    private const val KEY_LS_NAME = "localsend_name"
    private const val KEY_LS_PORT = "localsend_port"
    private const val KEY_LS_DIR = "localsend_dir"
    private const val KEY_LS_AUTO = "localsend_auto"
    private const val KEY_LS_FP = "localsend_fingerprint"
    private const val KEY_IMAGE_MODE = "image_mode"
    private const val KEY_PHOTO_HIDDEN = "photo_hidden_dirs"
    private const val KEY_PHOTO_EXCLUDED = "photo_excluded_dirs"
    private const val KEY_PHOTO_ALBUMS_ON = "photo_albums_enabled"
    private const val KEY_PHOTO_ALBUMS = "photo_albums"
    private const val KEY_EDITOR_FONT = "editor_font_sp"

    // 1.39.3: the index worker lives in :index. MODE_PRIVATE caches are
    // per-process, so a state written by the worker could stay invisible to
    // the UI process (and vice versa). Reload-on-get keeps both sides honest;
    // the index state writes below are synchronous commits.
    @Suppress("DEPRECATION")
    private fun prefs(c: Context) = c.getSharedPreferences(
        NAME, Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
    )

    fun indexBuiltOnce(c: Context): Boolean = prefs(c).getBoolean(KEY_INDEX_BUILT, false)
    fun markIndexBuilt(c: Context) = prefs(c).edit().putBoolean(KEY_INDEX_BUILT, true).apply()

    /** Wall-clock time of the last index refresh (0 = never indexed). */
    fun indexTime(c: Context): Long = prefs(c).getLong(KEY_INDEX_TIME, 0L)
    fun markIndexTime(c: Context, at: Long = System.currentTimeMillis()) =
        prefs(c).edit().putLong(KEY_INDEX_TIME, at).apply()

    /**
     * Version of the type mapping the index rows were written with.
     *
     * Adding a [com.nextfile.manager.util.FileType] (1.33.2: CODE) changes how
     * extensions are classified, but existing rows keep their old type text
     * until they are re-scanned — which would leave the new category empty for
     * up to 12 h. Bumping this value makes the next start re-scan once.
     */
    fun indexTypesVersion(c: Context): Int = prefs(c).getInt(KEY_INDEX_TYPES, 0)
    fun markIndexTypesVersion(c: Context, v: Int) =
        prefs(c).edit().putInt(KEY_INDEX_TYPES, v).apply()

    fun themeColor(c: Context): String = prefs(c).getString(KEY_THEME_COLOR, "blue") ?: "blue"
    fun setThemeColor(c: Context, v: String) = prefs(c).edit().putString(KEY_THEME_COLOR, v).apply()

    fun themeMode(c: Context): String = prefs(c).getString(KEY_THEME_MODE, "system") ?: "system"
    fun setThemeMode(c: Context, v: String) = prefs(c).edit().putString(KEY_THEME_MODE, v).apply()

    fun language(c: Context): String = prefs(c).getString(KEY_LANGUAGE, "system") ?: "system"
    fun setLanguage(c: Context, v: String) = prefs(c).edit().putString(KEY_LANGUAGE, v).apply()

    fun dualPane(c: Context): Boolean = prefs(c).getBoolean(KEY_DUAL_PANE, false)
    fun setDualPane(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_DUAL_PANE, v).apply()

    /** Whether the user allows the dual-pane layout at all (off = locked single). */
    fun dualPaneAllowed(c: Context): Boolean = prefs(c).getBoolean(KEY_DUAL_PANE_ALLOWED, true)
    fun setDualPaneAllowed(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_DUAL_PANE_ALLOWED, v).apply()

    fun viewMode(c: Context): String = prefs(c).getString(KEY_VIEW_MODE, "list") ?: "list"
    fun setViewMode(c: Context, v: String) = prefs(c).edit().putString(KEY_VIEW_MODE, v).apply()

    fun sortBy(c: Context): String = prefs(c).getString(KEY_SORT, "name") ?: "name"
    fun setSortBy(c: Context, v: String) = prefs(c).edit().putString(KEY_SORT, v).apply()

    fun sortAsc(c: Context): Boolean = prefs(c).getBoolean(KEY_SORT_ASC, true)
    fun setSortAsc(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_SORT_ASC, v).apply()

    /**
     * Order of the full-text result list, deliberately separate from the file
     * listing's [sortBy]. A folder view preference must not silently reorder a
     * content search the user is reading. Defaults to the order the index scan
     * has always returned (date, descending).
     */
    fun ftSort(c: Context): String = prefs(c).getString(KEY_FT_SORT, "date") ?: "date"
    fun setFtSort(c: Context, v: String) = prefs(c).edit().putString(KEY_FT_SORT, v).apply()
    fun ftSortAsc(c: Context): Boolean = prefs(c).getBoolean(KEY_FT_SORT_ASC, false)
    fun setFtSortAsc(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_FT_SORT_ASC, v).apply()

    /** Image category view: "photos" (flat, date-grouped) or "albums" (folders). */
    fun imageMode(c: Context): String = prefs(c).getString(KEY_IMAGE_MODE, "photos") ?: "photos"
    fun setImageMode(c: Context, v: String) = prefs(c).edit().putString(KEY_IMAGE_MODE, v).apply()

    // ---- Photo category settings (hidden / excluded folders, network albums) ----
    //
    // Stored as one newline-separated string each rather than a StringSet:
    // a backup written by an older build is restored key by key with the type
    // already stored, and a Set has no restore branch — it would be dropped
    // silently. Paths never contain a newline.

    private fun readPathList(c: Context, key: String): List<String> =
        (prefs(c).getString(key, null) ?: "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun writePathList(c: Context, key: String, list: List<String>) =
        prefs(c).edit().putString(key, list.distinct().joinToString("\n")).apply()

    /**
     * Folders the Image category hides: they still exist everywhere else
     * (file lists, search, other categories), they are only kept out of the
     * albums / photo timeline.
     */
    fun photoHiddenDirs(c: Context): List<String> = readPathList(c, KEY_PHOTO_HIDDEN)

    fun setPhotoHiddenDirs(c: Context, list: List<String>) =
        writePathList(c, KEY_PHOTO_HIDDEN, list)

    /**
     * Folders excluded from the file index altogether: nothing under them is
     * scanned, so they no longer appear in the Image category, in search, or
     * in any other category. Rows already in the index are deleted when the
     * folder is excluded.
     */
    fun photoExcludedDirs(c: Context): List<String> = readPathList(c, KEY_PHOTO_EXCLUDED)

    fun setPhotoExcludedDirs(c: Context, list: List<String>) =
        writePathList(c, KEY_PHOTO_EXCLUDED, list)

    /** Master switch for network albums inside the Image category. */
    fun photoAlbumEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_PHOTO_ALBUMS_ON, false)

    fun setPhotoAlbumEnabled(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_PHOTO_ALBUMS_ON, v).apply()

    /** Network albums: share snapshot + remote folder, same shape as a favorite. */
    fun photoAlbums(c: Context): List<NetFavorite> {
        val json = prefs(c).getString(KEY_PHOTO_ALBUMS, null) ?: return emptyList()
        return try {
            com.google.gson.JsonParser.parseString(json).asJsonArray.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val so = o.get("share")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: return@mapNotNull null
                val share = parseShare(so) ?: return@mapNotNull null
                NetFavorite(
                    share = share,
                    remotePath = o.get("remotePath")?.takeIf { !it.isJsonNull }?.asString ?: "/",
                    name = o.get("name")?.takeIf { !it.isJsonNull }?.asString ?: "",
                    isDir = true,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun savePhotoAlbums(c: Context, list: List<NetFavorite>) {
        val stored = list.map { it.copy(isDir = true, share = storedShare(it.share)) }
        prefs(c).edit().putString(KEY_PHOTO_ALBUMS, Gson().toJson(stored)).apply()
    }

    /** Editor text size in sp, shared by txt / md / html (pinch-to-zoom). */
    fun editorFontSize(c: Context): Float = prefs(c).getFloat(KEY_EDITOR_FONT, 14f)
    fun setEditorFontSize(c: Context, v: Float) =
        prefs(c).edit().putFloat(KEY_EDITOR_FONT, v).apply()

    fun showHidden(c: Context): Boolean = prefs(c).getBoolean(KEY_SHOW_HIDDEN, false)
    fun setShowHidden(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_SHOW_HIDDEN, v).apply()

    fun fingerprintLock(c: Context): Boolean = prefs(c).getBoolean(KEY_FINGERPRINT_LOCK, false)
    fun setFingerprintLock(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_FINGERPRINT_LOCK, v).apply()

    // ---- LocalSend ----

    fun lsName(c: Context): String =
        prefs(c).getString(KEY_LS_NAME, null) ?: android.os.Build.MODEL

    fun setLsName(c: Context, v: String) =
        prefs(c).edit().putString(KEY_LS_NAME, v.trim().ifEmpty { android.os.Build.MODEL }).apply()

    fun lsPort(c: Context): Int = prefs(c).getInt(KEY_LS_PORT, 53317)
    fun setLsPort(c: Context, v: Int) =
        prefs(c).edit().putInt(KEY_LS_PORT, v.coerceIn(1024, 65535)).apply()

    fun lsDir(c: Context): String {
        val saved = prefs(c).getString(KEY_LS_DIR, null)
        if (saved != null) return saved
        val base = android.os.Environment
            .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        // Neutral folder name: the receiving folder is user-visible, so it must
        // not carry another product's brand. An explicit choice is never
        // rewritten — only the fallback for installs that never picked one.
        return File(base, "NearbyTransfer").absolutePath
    }

    fun setLsDir(c: Context, v: String) =
        prefs(c).edit().putString(KEY_LS_DIR, v.ifBlank { lsDir(c) }).apply()

    fun lsAutoAccept(c: Context): Boolean = prefs(c).getBoolean(KEY_LS_AUTO, false)
    fun setLsAutoAccept(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_LS_AUTO, v).apply()

    /** Stable device fingerprint so peers remember us across app restarts. */
    fun lsFingerprint(c: Context): String {
        val p = prefs(c)
        p.getString(KEY_LS_FP, null)?.takeIf { it.length >= 16 }?.let { return it }
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        val fp = bytes.joinToString("") { "%02x".format(it) }
        p.edit().putString(KEY_LS_FP, fp).apply()
        return fp
    }

    // ---- Favorites (JSON list of absolute paths) ----
    fun favorites(c: Context): List<String> {
        val json = prefs(c).getString(KEY_FAVORITES, null) ?: return emptyList()
        return try {
            Gson().fromJson(json, object : TypeToken<List<String>>() {}.type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveFavorites(c: Context, list: List<String>) {
        prefs(c).edit().putString(KEY_FAVORITES, Gson().toJson(list)).apply()
    }

    fun toggleFavorite(c: Context, path: String): Boolean {
        val cur = favorites(c).toMutableList()
        val has = cur.contains(path)
        if (has) cur.remove(path) else cur.add(0, path)
        saveFavorites(c, cur)
        return !has
    }

    fun removeFavorite(c: Context, path: String) {
        val cur = favorites(c).toMutableList()
        if (cur.remove(path)) saveFavorites(c, cur)
    }

    fun isFavorite(c: Context, path: String): Boolean = favorites(c).contains(path)

    /**
     * Replaces the favorites list in a single write.
     *
     * Batch add/remove used to call [toggleFavorite] once per path, which is a
     * full JSON read + write each time — selecting a hundred files froze the
     * main thread. One write for the whole change.
     */
    fun setFavorites(c: Context, list: List<String>) = saveFavorites(c, list)

    // ---- Favorite tags (path -> tag name; absent = uncategorized) ----

    fun favoriteTags(c: Context): Map<String, String> {
        val json = prefs(c).getString(KEY_FAV_TAGS, null) ?: return emptyMap()
        return try {
            Gson().fromJson(json, object : TypeToken<Map<String, String>>() {}.type) ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** Batch writers: one JSON write for a whole selection instead of one per path. */
    fun setFavoriteTags(c: Context, map: Map<String, String>) {
        prefs(c).edit().putString(KEY_FAV_TAGS, Gson().toJson(map)).apply()
    }

    fun setFavoriteOpens(c: Context, map: Map<String, Int>) {
        prefs(c).edit().putString(KEY_FAV_OPENS, Gson().toJson(map)).apply()
    }

    fun setFavoriteTag(c: Context, path: String, tag: String?) {
        val cur = favoriteTags(c).toMutableMap()
        if (tag.isNullOrBlank()) cur.remove(path) else cur[path] = tag
        prefs(c).edit().putString(KEY_FAV_TAGS, Gson().toJson(cur)).apply()
    }

    fun favoriteTagOf(c: Context, path: String): String? = favoriteTags(c)[path]

    // ---- Favorite open counters (key -> how many times it was opened) ----
    //
    // The 收藏 page derives its fixed "常用" group from this: a favorite that
    // has been opened often enough shows up there *in addition to* whatever
    // tag group it belongs to (the tags themselves are never rewritten).

    fun favoriteOpens(c: Context): Map<String, Int> {
        val json = prefs(c).getString(KEY_FAV_OPENS, null) ?: return emptyMap()
        return try {
            Gson().fromJson(json, object : TypeToken<Map<String, Int>>() {}.type) ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** Counts one open of [key]; returns the new counter map. */
    fun noteFavoriteOpen(c: Context, key: String): Map<String, Int> {
        if (key.isBlank()) return favoriteOpens(c)
        val cur = favoriteOpens(c).toMutableMap()
        // Cap the counter: it is only used for ranking, and an Int overflow
        // would make a legendary favorite sort last.
        cur[key] = ((cur[key] ?: 0) + 1).coerceAtMost(9999)
        prefs(c).edit().putString(KEY_FAV_OPENS, Gson().toJson(cur)).apply()
        return cur
    }

    fun forgetFavoriteOpen(c: Context, key: String): Map<String, Int> {
        val cur = favoriteOpens(c).toMutableMap()
        if (cur.remove(key) != null) {
            prefs(c).edit().putString(KEY_FAV_OPENS, Gson().toJson(cur)).apply()
        }
        return cur
    }

    // ---- Full-text index ----

    /**
     * Master switch for content search. Off hides the 名称/全文 toggle entirely
     * and stops the index from being built, so a user who only ever searches
     * names neither sees the page nor pays for the index.
     */
    fun fullTextEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_FT_ENABLED, true)
    fun setFullTextEnabled(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_FT_ENABLED, v).apply()

    /** Whether the text index refreshes itself when the search page is opened. */
    fun fullTextAutoUpdate(c: Context): Boolean = prefs(c).getBoolean(KEY_FT_AUTO, true)
    fun setFullTextAutoUpdate(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_FT_AUTO, v).apply()

    /** Wall-clock time of the last successful text index build (0 = never). */
    fun fullTextIndexTime(c: Context): Long = prefs(c).getLong(KEY_FT_TIME, 0L)
    fun markFullTextIndexTime(c: Context, at: Long = System.currentTimeMillis()) =
        prefs(c).edit().putLong(KEY_FT_TIME, at).commit()

    /**
     * True while a build is in flight.
     *
     * The flag survives the process, which is the point: a build interrupted by
     * the screen turning off (the system reclaiming the process is not something
     * a foreground service can always prevent) leaves this set, and the next
     * visit to the content page resumes the top-up instead of pretending the
     * index is complete until the 24 h refresh.
     */
    fun fullTextPending(c: Context): Boolean = prefs(c).getBoolean(KEY_FT_PENDING, false)
    fun setFullTextPending(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_FT_PENDING, v).commit()

    // ---- Bounded automatic top-up (1.39.7) ---------------------------------
    //
    // Completeness is decided by `doc_state`, but a PENDING row that cannot be
    // resolved on a device (storage budget, no text layer, repeated LMK) must
    // not make the app start a new build on every visit. These three durable
    // values are a CLOCK, not a per-device blacklist: real progress lets the
    // next pass start immediately, three passes with no progress stop the
    // automatic attempts until the user acts (Update / Retry / Rebuild).
    // Deliberately excluded from backup: a fresh device starts with a clean
    // clock instead of inheriting another device's backoff.

    private const val KEY_FT_AUTO_AT = "fulltext_auto_at"
    private const val KEY_FT_AUTO_PENDING = "fulltext_auto_pending"
    private const val KEY_FT_AUTO_STALL = "fulltext_auto_stall"
    // 1.39.16: terminal count at the START of a pass. A pass that stored
    // bodies for five newly downloaded documents is real progress even though
    // it also created five new PENDING rows, leaving the PENDING count flat.
    private const val KEY_FT_AUTO_TERMINAL = "fulltext_auto_terminal"

    const val FT_AUTO_GAP_MS = 10 * 60 * 1000L
    private const val FT_AUTO_MAX_STALL = 3

    /** Three automatic passes in a row that reduced no PENDING row. */
    fun autoIndexStalled(c: Context): Boolean =
        prefs(c).getInt(KEY_FT_AUTO_STALL, 0) >= FT_AUTO_MAX_STALL

    /** True when an automatic build is worth starting now. */
    fun autoIndexDue(c: Context, pending: Int): Boolean {
        val p = prefs(c)
        val last = p.getLong(KEY_FT_AUTO_AT, 0L)
        // -1 = no previous pass. A missing value must NOT read as "infinitely
        // more pending than today", or every visit would look like progress.
        val before = p.getInt(KEY_FT_AUTO_PENDING, -1)
        return System.currentTimeMillis() - last >= FT_AUTO_GAP_MS ||
            (before >= 0 && pending < before)
    }

    /** Called immediately before ANY automatic build starts. */
    fun noteAutoIndex(c: Context, pending: Int, terminal: Int) =
        prefs(c).edit()
            .putLong(KEY_FT_AUTO_AT, System.currentTimeMillis())
            .putInt(KEY_FT_AUTO_PENDING, pending)
            .putInt(KEY_FT_AUTO_TERMINAL, terminal)
            .commit()

    /**
     * Called when a build ends. A routine refresh only moves the clock; a
     * pending-driven pass that made no progress increments the stall count and
     * starts the backoff from the moment it finished, not from when it began.
     */
    fun noteAutoIndexResult(c: Context, pendingAfter: Int, terminalAfter: Int) {
        val p = prefs(c)
        val before = p.getInt(KEY_FT_AUTO_PENDING, -1)
        if (before <= 0) {
            // A routine / user-initiated pass: record the clock AND the
            // resulting debt, so the next visit cannot be mistaken for
            // progress just because the key was absent.
            p.edit()
                .putLong(KEY_FT_AUTO_AT, System.currentTimeMillis())
                .putInt(KEY_FT_AUTO_PENDING, pendingAfter)
                .putInt(KEY_FT_AUTO_TERMINAL, terminalAfter)
                .commit()
            return
        }
        val stall = p.getInt(KEY_FT_AUTO_STALL, 0)
        val terminalBefore = p.getInt(KEY_FT_AUTO_TERMINAL, -1)
        // 1.39.16: the PENDING count alone cannot describe a pass that both
        // adopted new files and finished them: +N PENDING, +N terminal, net 0.
        // Judging that "no progress" stalled the whole device after three
        // such passes and hid every later download from content search.
        val progressed = pendingAfter < before ||
            (terminalBefore >= 0 && terminalAfter > terminalBefore)
        p.edit()
            .putLong(KEY_FT_AUTO_AT, System.currentTimeMillis())
            .putInt(
                KEY_FT_AUTO_STALL,
                if (progressed) 0 else (stall + 1).coerceAtMost(FT_AUTO_MAX_STALL)
            )
            .commit()
    }

    /** A user action clears the automatic backoff and gives it a fresh start. */
    fun resetAutoIndex(c: Context) =
        prefs(c).edit()
            .remove(KEY_FT_AUTO_AT)
            .remove(KEY_FT_AUTO_PENDING)
            .remove(KEY_FT_AUTO_STALL)
            .remove(KEY_FT_AUTO_TERMINAL)
            .commit()

    // ---- Files whose extraction keeps failing ----
    //
    // Keyed by "path|mtime|size", not by path: a file the user edits gets a new
    // mtime and is retried automatically. Without this list a single hostile
    // document was re-read on every pass, and each attempt cost the pass its
    // place (one file ended a ten-thousand-file build at 3188).

    private const val FT_BAD_MAX = 400

    fun ftBadFiles(c: Context): Set<String> =
        try {
            prefs(c).getStringSet(KEY_FT_BAD, emptySet()) ?: emptySet()
        } catch (e: Exception) {
            emptySet()
        }

    fun addFtBadFiles(c: Context, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val cur = ftBadFiles(c).toMutableSet()
        cur.addAll(keys)
        // The set is unordered, so once it is full it is replaced wholesale
        // rather than trimmed: rereading a few previously failed files is
        // cheaper than keeping a list that never forgets.
        val next = if (cur.size > FT_BAD_MAX) keys.toSet() else cur
        prefs(c).edit().putStringSet(KEY_FT_BAD, next).commit()
    }

    fun clearFtBadFiles(c: Context) {
        prefs(c).edit().remove(KEY_FT_BAD).commit()
    }

    // ---- Documents that killed the process while being parsed (1.38.9) ----
    //
    // Stored by path, with no mtime or size, in a key of its own. A rebuild
    // clears ftBadFiles, and the one-shot reading marker was already consumed
    // by the previous build, so in 1.38.8 the very same document was parsed
    // again and killed the app a second time. Only "Retry failed files" drops
    // this list.
    private const val KEY_FT_CRASH = "fulltext_crash_paths"
    private const val KEY_FT_CRASH_MIGRATED = "fulltext_crash_migrated"
    private const val FT_CRASH_MAX = 200

    fun ftCrashPaths(c: Context): Set<String> =
        try {
            prefs(c).getStringSet(KEY_FT_CRASH, emptySet()) ?: emptySet()
        } catch (e: Exception) {
            emptySet()
        }

    fun addFtCrashPaths(c: Context, paths: Collection<String>) {
        val fresh = paths.filter { it.isNotEmpty() }
        if (fresh.isEmpty()) return
        val cur = ftCrashPaths(c).toMutableSet()
        cur.addAll(fresh)
        val next = if (cur.size > FT_CRASH_MAX) fresh.toSet() else cur
        prefs(c).edit().putStringSet(KEY_FT_CRASH, next).commit()
    }

    fun clearFtCrashPaths(c: Context) {
        prefs(c).edit().remove(KEY_FT_CRASH).commit()
    }

    /** One-time upgrade from builds that could not tell a crash from a timeout. */
    fun crashListMigrated(c: Context): Boolean =
        prefs(c).getBoolean(KEY_FT_CRASH_MIGRATED, false)

    fun markCrashListMigrated(c: Context) =
        prefs(c).edit().putBoolean(KEY_FT_CRASH_MIGRATED, true).commit()

    /**
     * Whether the Android 13 notification permission has been asked for.
     *
     * Asked exactly once, from the content search page: a second automatic
     * prompt after a "deny" is both useless (the system stops showing the
     * dialog) and annoying. The page falls back to an inline hint that links to
     * the system settings, so the choice stays reversible.
     */
    fun notifAsked(c: Context): Boolean = prefs(c).getBoolean(KEY_NOTIF_ASKED, false)
    fun setNotifAsked(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_NOTIF_ASKED, v).apply()

    /**
     * Version of the set of file formats the index covers. When the app learns
     * to read a new format this goes up, and the next visit to the content
     * search page tops the index up instead of waiting for the 24 h refresh.
     */
    fun fullTextScope(c: Context): Int = prefs(c).getInt(KEY_FT_SCOPE, 0)
    fun setFullTextScope(c: Context, v: Int) =
        prefs(c).edit().putInt(KEY_FT_SCOPE, v).commit()

    /**
     * Exact / regex matching for content search.
     *
     * `"fuzzy"` is a leftover: fuzzy matching was removed, and a stored value
     * from an older install maps to exact through [TextSearchMode.fromKey].
     */
    fun fullTextMode(c: Context): String = prefs(c).getString(KEY_FT_MODE, "exact") ?: "exact"
    fun setFullTextMode(c: Context, mode: TextSearchMode) =
        prefs(c).edit().putString(KEY_FT_MODE, mode.key).apply()

    // ---- Search history (query -> timestamp, newest first) ----
    //
    // Two independent lists. They used to share one key, so opening the history
    // on the content page showed the queries typed on the name page (and the
    // other way round) — the two searches answer completely different
    // questions, so their histories have no business being merged.

    private data class SearchEntry(val q: String, val t: Long)

    private fun historyOf(c: Context, key: String): List<Pair<String, Long>> {
        val json = prefs(c).getString(key, null) ?: return emptyList()
        return try {
            val entries: List<SearchEntry> =
                Gson().fromJson(json, object : TypeToken<List<SearchEntry>>() {}.type)
                    ?: emptyList()
            entries.map { it.q to it.t }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun pushHistory(c: Context, key: String, q: String, newest: Boolean) {
        val now = System.currentTimeMillis()
        val cur = historyOf(c, key).toMutableList()
        cur.removeAll { it.first == q }
        if (newest) cur.add(0, q to now) else cur.add(q to now)
        val keep = cur.take(50)
        prefs(c).edit()
            .putString(key, Gson().toJson(keep.map { SearchEntry(it.first, it.second) }))
            .apply()
    }

    fun searchHistory(c: Context): List<Pair<String, Long>> = historyOf(c, KEY_SEARCH_HIST)

    fun addSearchHistory(c: Context, q: String) = pushHistory(c, KEY_SEARCH_HIST, q, true)

    fun clearSearchHistory(c: Context) {
        prefs(c).edit().remove(KEY_SEARCH_HIST).apply()
    }

    // ---- Content-search history (separate list, same format) ----

    fun ftSearchHistory(c: Context): List<Pair<String, Long>> = historyOf(c, KEY_FT_HIST)

    fun addFtSearchHistory(c: Context, q: String) = pushHistory(c, KEY_FT_HIST, q, true)

    fun clearFtSearchHistory(c: Context) {
        prefs(c).edit().remove(KEY_FT_HIST).apply()
    }

    /**
     * Drops the per-file playback positions written by older versions.
     *
     * The player used to save `pos_<path>` every few seconds while nothing ever
     * read it back — the resume feature was never wired up — so the keys only
     * accumulated, one per video ever opened, and rode along with every backup.
     * The writer is gone; this clears what it left behind.
     */
    fun purgePlaybackPositions(c: Context) {
        val p = prefs(c)
        val stale = p.all.keys.filter { it.startsWith("pos_") }
        if (stale.isEmpty()) return
        val e = p.edit()
        for (k in stale) e.remove(k)
        e.apply()
    }

    // ---- Network shares (SMB / WebDAV / FTP) ----
    //
    // Passwords are persisted *sealed* (SecretBox: AES/GCM with a device-bound
    // Keystore key). `NetShare.pass` is @Transient, so it can never be written
    // by Gson; the stored JSON only carries `passEnc`. Legacy entries that still
    // hold a plaintext "pass" are read once here and rewritten in sealed form by
    // [migrateSecrets] on app start.

    /**
     * Reads one stored share.
     *
     * Built field by field instead of via Gson on purpose: NetShare has no
     * no-arg constructor, so Gson would allocate it with Unsafe and leave every
     * non-serialised (transient) field — including the password — as a null
     * that Kotlin's non-null type does not expect.
     */
    private fun parseShare(o: com.google.gson.JsonObject): NetShare? {
        fun str(key: String): String? =
            o.get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
        val id = str("id")?.takeIf { it.isNotEmpty() } ?: return null
        val rawType = str("type")
        val type = com.nextfile.manager.net.ShareType.entries.firstOrNull {
            it.key.equals(rawType, ignoreCase = true) || it.name.equals(rawType, ignoreCase = true)
        } ?: com.nextfile.manager.net.ShareType.SMB
        val sealed = str("passEnc").orEmpty()
        val legacy = str("pass").orEmpty()
        // A sealed value wins; if it cannot be opened (restored on another
        // device) the password stays empty instead of leaking anything.
        val plain = if (sealed.isNotEmpty()) SecretBox.open(sealed).orEmpty() else legacy
        val port = o.get("port")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrDefault(0)
        } ?: 0
        return NetShare(
            id = id,
            type = type,
            name = str("name").orEmpty(),
            host = str("host").orEmpty(),
            port = port,
            path = str("path") ?: "/",
            user = str("user").orEmpty(),
            pass = plain,
            passEnc = sealed,
            scheme = str("scheme") ?: "http",
        )
    }

    /** Copy that is safe to persist: plaintext dropped, password sealed. */
    private fun storedShare(share: NetShare): NetShare {
        val enc = when {
            share.pass.isNotEmpty() -> SecretBox.seal(share.pass) ?: share.passEnc
            else -> share.passEnc
        }
        return share.copy(pass = "", passEnc = enc)
    }

    fun netShares(c: Context): List<NetShare> {
        val json = prefs(c).getString(KEY_NET_SHARES, null) ?: return emptyList()
        return try {
            com.google.gson.JsonParser.parseString(json).asJsonArray
                .mapNotNull { el -> if (el.isJsonObject) parseShare(el.asJsonObject) else null }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveNetShares(c: Context, list: List<NetShare>) {
        val stored = list.map { storedShare(it) }
        // A server that has been removed from the list loses its pinned
        // certificate: that is the only way back in after a NAS is reinstalled
        // (and therefore presents a new self-signed certificate), and keeping a
        // pin for a share the user deleted serves no purpose.
        val before = netShares(c).map { pinHost(it.host) }.toSet()
        val after = list.map { pinHost(it.host) }.toSet()
        (before - after).forEach { forgetCertPin(c, it) }
        prefs(c).edit().putString(KEY_NET_SHARES, Gson().toJson(stored)).apply()
    }

    // ---- Certificate trust-on-first-use, per WebDAV/FTP host ----

    /**
     * Bare host name for certificate pinning, from whatever the user typed
     * (`https://nas.local:5006/dav` -> `nas.local`).
     */
    fun pinHost(rawHost: String): String {
        var h = rawHost.trim().trimEnd('/')
        if (h.contains("://")) h = h.substringAfter("://")
        h = h.substringBefore('/')
        // Strip the port, unless this is an IPv6 literal (several colons).
        val colon = h.lastIndexOf(':')
        if (colon > 0 && h.indexOf(':') == colon) h = h.substring(0, colon)
        return h.lowercase()
    }

    private fun certPins(c: Context): Map<String, String> {
        val json = prefs(c).getString(KEY_NET_CERT_PINS, null) ?: return emptyMap()
        return try {
            Gson().fromJson<Map<String, String>>(
                json, object : TypeToken<Map<String, String>>() {}.type,
            ) ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun certPin(c: Context, host: String): String? = certPins(c)[host]

    fun setCertPin(c: Context, host: String, pin: String) {
        prefs(c).edit().putString(
            KEY_NET_CERT_PINS, Gson().toJson(certPins(c) + (host to pin)),
        ).apply()
    }

    fun forgetCertPin(c: Context, host: String) {
        val pins = certPins(c)
        if (host !in pins) return
        prefs(c).edit().putString(KEY_NET_CERT_PINS, Gson().toJson(pins - host)).apply()
    }

    // ---- Network favorites (JSON list of share snapshots + remote path) ----

    fun netFavorites(c: Context): List<NetFavorite> {
        val json = prefs(c).getString(KEY_NET_FAVORITES, null) ?: return emptyList()
        return try {
            com.google.gson.JsonParser.parseString(json).asJsonArray.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val so = o.get("share")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: return@mapNotNull null
                val share = parseShare(so) ?: return@mapNotNull null
                NetFavorite(
                    share = share,
                    remotePath = o.get("remotePath")?.takeIf { !it.isJsonNull }?.asString ?: "/",
                    name = o.get("name")?.takeIf { !it.isJsonNull }?.asString ?: "",
                    isDir = o.get("isDir")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
                    tag = o.get("tag")?.takeIf { !it.isJsonNull }?.asString,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveNetFavorites(c: Context, list: List<NetFavorite>) {
        val stored = list.map { it.copy(share = storedShare(it.share)) }
        prefs(c).edit().putString(KEY_NET_FAVORITES, Gson().toJson(stored)).apply()
    }

    /** Rewrites any legacy plaintext password in sealed form (idempotent). */
    fun migrateSecrets(c: Context) {
        try {
            val shares = netShares(c)
            if (shares.any { it.pass.isNotEmpty() && it.passEnc.isEmpty() }) saveNetShares(c, shares)
            val favs = netFavorites(c)
            if (favs.any { it.share.pass.isNotEmpty() && it.share.passEnc.isEmpty() }) {
                saveNetFavorites(c, favs)
            }
        } catch (_: Throwable) {
            // Never block startup on the keystore.
        }
    }

    fun toggleNetFavorite(c: Context, fav: NetFavorite): Boolean {
        val cur = netFavorites(c).toMutableList()
        val has = cur.any { it.key == fav.key }
        if (has) cur.removeAll { it.key == fav.key }
        else cur.add(0, fav)
        saveNetFavorites(c, cur)
        return !has
    }

    fun removeNetFavorite(c: Context, fav: NetFavorite) {
        val cur = netFavorites(c).toMutableList()
        if (cur.removeAll { it.key == fav.key }) {
            saveNetFavorites(c, cur)
        }
    }

    fun netFavoriteTagOf(c: Context, fav: NetFavorite): String? =
        netFavorites(c).firstOrNull { it.key == fav.key }?.tag

    fun setNetFavoriteTag(c: Context, fav: NetFavorite, tag: String?) {
        val cur = netFavorites(c).toMutableList()
        val idx = cur.indexOfFirst { it.key == fav.key }
        if (idx >= 0) {
            cur[idx] = cur[idx].copy(tag = tag?.takeIf { it.isNotBlank() })
            saveNetFavorites(c, cur)
        }
    }

    // ---- Recycle bin ----

    fun recycleBinEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_RECYCLE_BIN, true)

    fun setRecycleBinEnabled(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_RECYCLE_BIN, v).apply()

    // ---- Remember last opened folder ----

    const val KEY_REMEMBER_LAST = "remember_last_path"
    const val KEY_LAST_PATH_LEFT = "last_path_left"
    const val KEY_LAST_PATH_RIGHT = "last_path_right"

    fun rememberLastPath(c: Context): Boolean = prefs(c).getBoolean(KEY_REMEMBER_LAST, true)

    fun setRememberLastPath(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean(KEY_REMEMBER_LAST, v).apply()

    fun lastPath(c: Context, side: String): String? =
        prefs(c).getString(if (side == "right") KEY_LAST_PATH_RIGHT else KEY_LAST_PATH_LEFT, null)

    fun saveLastPath(c: Context, side: String, path: String) {
        prefs(c).edit()
            .putString(if (side == "right") KEY_LAST_PATH_RIGHT else KEY_LAST_PATH_LEFT, path)
            .apply()
    }

    // ---- Single-pane mode: which pane is shown (left/right) ----

    private const val KEY_SINGLE_PANE_SIDE = "single_pane_side"

    fun singlePaneSide(c: Context): String = prefs(c).getString(KEY_SINGLE_PANE_SIDE, "left") ?: "left"

    fun setSinglePaneSide(c: Context, v: String) =
        prefs(c).edit().putString(KEY_SINGLE_PANE_SIDE, v).apply()

    // ---- Folders opened from favorites/search: which pane to use in dual mode ----

    private const val KEY_OPEN_DIR_SIDE = "open_dir_side"

    fun openDirSide(c: Context): String = prefs(c).getString(KEY_OPEN_DIR_SIDE, "left") ?: "left"

    fun setOpenDirSide(c: Context, v: String) =
        prefs(c).edit().putString(KEY_OPEN_DIR_SIDE, v).apply()

    // ---- Backup / restore helpers ----
    //
    // The snapshot deliberately skips machine-local bookkeeping (index state,
    // the LocalSend fingerprint) and per-file playback positions, which would
    // bloat the file with one entry per played video. Network shares/favorites
    // are handled separately by ConfigBackup so their passwords can be sealed
    // with the user's backup passphrase instead of copied verbatim.

    /**
     * Keys stored as Float. A backup serialises 14.0 as the JSON number "14.0",
     * which a generic importer would hand back as an Int/Long — and
     * SharedPreferences throws on `getFloat` for a key written as an Int, so
     * restoring a backup could crash the editor on its next open.
     */
    private val FLOAT_KEYS = setOf(KEY_EDITOR_FONT)

    private val NO_BACKUP_KEYS = setOf(
        KEY_INDEX_BUILT,
        KEY_INDEX_TIME,
        KEY_LS_FP,
        KEY_FT_BAD,
        KEY_FT_AUTO_AT,
        KEY_FT_AUTO_PENDING,
        KEY_FT_AUTO_STALL,
        KEY_FT_AUTO_TERMINAL,
        KEY_NET_SHARES,
        KEY_NET_FAVORITES,
    )

    fun snapshot(c: Context): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((k, v) in prefs(c).all) {
            if (k in NO_BACKUP_KEYS) continue
            if (k.startsWith("pos_")) continue
            when (v) {
                is Boolean, is Int, is Long, is Float, is String -> out[k] = v
                else -> Unit
            }
        }
        return out
    }

    /**
     * Applies [values] (from a backup file) on top of the current settings.
     *
     * Numbers are written back with the *same type* the key already has, or —
     * for a fresh install where the key does not exist yet — as Int when the
     * value fits. SharedPreferences throws a ClassCastException when a key is
     * read with a different type than it was written with, so this keeps an
     * imported backup from poisoning later reads.
     */
    fun restore(c: Context, values: Map<String, Any>): Int {
        val p = prefs(c)
        val current = p.all
        val e = p.edit()
        var n = 0
        for ((k, v) in values) {
            if (k.startsWith("pos_") || k in NO_BACKUP_KEYS) continue
            val existing = current[k]
            when {
                existing is Boolean -> if (v is Boolean) { e.putBoolean(k, v); n++ }
                existing is Int -> if (v is Number) { e.putInt(k, v.toInt()); n++ }
                existing is Long -> if (v is Number) { e.putLong(k, v.toLong()); n++ }
                existing is Float -> if (v is Number) { e.putFloat(k, v.toFloat()); n++ }
                existing is String -> { e.putString(k, v.toString()); n++ }
                v is Boolean -> { e.putBoolean(k, v); n++ }
                v is Int -> { e.putInt(k, v); n++ }
                v is Long -> {
                    if (k in FLOAT_KEYS) {
                        e.putFloat(k, v.toFloat())
                    } else if (v in Int.MIN_VALUE..Int.MAX_VALUE) {
                        e.putInt(k, v.toInt())
                    } else {
                        e.putLong(k, v)
                    }
                    n++
                }
                v is Float -> { e.putFloat(k, v); n++ }
                v is String -> { e.putString(k, v); n++ }
            }
        }
        e.apply()
        return n
    }
}
