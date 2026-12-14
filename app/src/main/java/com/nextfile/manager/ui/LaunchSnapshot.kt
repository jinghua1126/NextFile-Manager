package com.nextfile.manager.ui

import android.content.Context
import com.nextfile.manager.StoragePermission
import com.nextfile.manager.util.FileItem
import com.nextfile.manager.util.FileType
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.ViewMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Last file listing, kept as plain data so the very first frame of a cold
 * start can paint the real file page instead of a blank window.
 *
 * This is deliberately *not* a ViewModel, a database query or a directory
 * listing: the first frame must be a handful of JSON fields read synchronously
 * (a few tens of KB), with no permission checks beyond one cheap stat per pane
 * and no IO for thumbnails. Anything slower would put the blank window back.
 *
 * The window background skeleton (1.39.2) stays in place as the fallback for
 * devices that have no usable snapshot yet.
 */
object LaunchSnapshot {

    private const val FILE = "launch_snapshot.json"
    private const val SCHEMA = 1
    private const val MAX_ENTRIES = 40
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_BYTES = 256 * 1024

    private val lock = Any()

    /** Avoids rewriting a byte-identical snapshot (the timestamp usually differs). */
    @Volatile
    private var lastWritten: String? = null

    data class Entry(
        val name: String,
        val type: FileType,
        /** Already formatted: size + date, or type label + date. */
        val sub: String,
    )

    data class Pane(
        val path: String,
        val entries: List<Entry>,
    )

    data class Data(
        val left: Pane,
        val right: Pane,
        val viewMode: ViewMode,
        val dualPane: Boolean,
        val activePane: PaneKey,
    )

    /**
     * Builds the snapshot text on the caller's thread (Compose state is read
     * here), so [write] can be called from any IO thread.
     */
    fun snapshot(context: Context, vm: MainViewModel): String {
        val root = JSONObject()
        root.put("v", SCHEMA)
        root.put("at", System.currentTimeMillis())
        root.put("view", vm.viewMode.key)
        root.put("dual", vm.dualPane)
        root.put("active", vm.activePane.name)
        root.put("left", paneJson(context, vm.left))
        root.put("right", paneJson(context, vm.right))
        return root.toString()
    }

    private fun paneJson(context: Context, pane: PaneState): JSONObject {
        val o = JSONObject()
        o.put("path", pane.path)
        val arr = JSONArray()
        for (item in pane.items.take(MAX_ENTRIES)) {
            val e = JSONObject()
            e.put("n", item.name)
            e.put("t", item.type.name)
            e.put("s", sub(context, item))
            arr.put(e)
        }
        o.put("items", arr)
        return o
    }

    /** Same wording as the real row: no formatting work is left for frame one. */
    private fun sub(context: Context, item: FileItem): String =
        if (item.isDir) {
            context.getString(item.typeLabelRes) + " · " + Formats.date(item.lastModified)
        } else {
            Formats.size(item.size) + " · " + Formats.date(item.lastModified)
        }

    /** Single-file atomic replace: a killed process cannot leave a half file. */
    fun write(context: Context, json: String) {
        if (json == lastWritten) return
        synchronized(lock) {
            if (json == lastWritten) return
            try {
                val dir = context.applicationContext.filesDir
                val tmp = File(dir, "$FILE.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                val dest = File(dir, FILE)
                if (dest.exists() && !dest.delete()) {
                    tmp.delete()
                    return
                }
                if (!tmp.renameTo(dest)) {
                    tmp.delete()
                    return
                }
                lastWritten = json
            } catch (_: Throwable) {
                // A snapshot is a convenience; never let it break the app.
            }
        }
    }

    /**
     * Synchronous read for the first frame. Stale schemas, expired snapshots,
     * missing directories and revoked storage access all resolve to an empty
     * pane (or null), so no deleted file name is ever painted as if it existed.
     */
    fun load(context: Context): Data? = try {
        val f = File(context.applicationContext.filesDir, FILE)
        if (!f.isFile || f.length() > MAX_BYTES) null
        else {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val age = System.currentTimeMillis() - o.optLong("at", 0L)
            if (o.optInt("v", 0) != SCHEMA || age > MAX_AGE_MS || age < 0L) null
            else {
                val granted = StoragePermission.isGranted(context)
                Data(
                    left = readPane(o.optJSONObject("left"), granted),
                    right = readPane(o.optJSONObject("right"), granted),
                    viewMode = ViewMode.fromKey(o.optString("view", "list")),
                    dualPane = o.optBoolean("dual", true),
                    activePane = if (o.optString("active", "LEFT") == "RIGHT")
                        PaneKey.RIGHT else PaneKey.LEFT,
                )
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun readPane(o: JSONObject?, granted: Boolean): Pane {
        val path = o?.optString("path", "") ?: ""
        // One stat per pane. Never stat the individual entries: that is exactly
        // the work that made the old launch window sit there for seconds.
        val accessible = granted && path.isNotEmpty() && try {
            val d = File(path)
            d.isDirectory && d.canRead()
        } catch (_: Throwable) {
            false
        }
        if (!accessible) return Pane(path, emptyList())
        val arr = o?.optJSONArray("items") ?: JSONArray()
        val entries = ArrayList<Entry>(arr.length().coerceAtMost(MAX_ENTRIES))
        for (i in 0 until arr.length().coerceAtMost(MAX_ENTRIES)) {
            val e = arr.optJSONObject(i) ?: continue
            val type = try {
                FileType.valueOf(e.optString("t", "OTHER"))
            } catch (_: Throwable) {
                FileType.OTHER
            }
            entries.add(Entry(e.optString("n", ""), type, e.optString("s", "")))
        }
        return Pane(path, entries)
    }
}
