package com.nextfile.manager.util

import android.content.Context
import android.os.Environment
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nextfile.manager.data.Preferences
import java.io.File

/**
 * Recycle bin: deleted items are moved under <storage>/NextFile/RecycleBin with
 * an index file recording their original paths, so they can be restored later.
 */
object RecycleBin {

    private const val INFO = ".info.json"

    data class Item(
        val name: String,
        val path: String,
        val origPath: String,
        val movedAt: Long,
        val size: Long,
        val isDir: Boolean,
    )

    fun root(): File = File(Environment.getExternalStorageDirectory(), "NextFile/RecycleBin")

    private fun indexFile(): File = File(root(), INFO)

    fun enabled(c: Context): Boolean = Preferences.recycleBinEnabled(c)

    private fun readIndex(): Map<String, Map<String, Any>> {
        val f = indexFile()
        if (!f.exists()) return emptyMap()
        return try {
            val json = f.readText()
            val type = object : TypeToken<Map<String, Map<String, Any>>>() {}.type
            Gson().fromJson(json, type) ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun writeIndex(map: Map<String, Map<String, Any>>) {
        root().mkdirs()
        indexFile().writeText(Gson().toJson(map))
    }

    /** Moves [paths] into the recycle bin; returns number of successes. */
    fun moveToRecycle(paths: List<String>): Int = moveToRecycleDetailed(paths).size

    /**
     * Same move, but reports *which* paths made it in.
     *
     * Callers have to keep the file index in step with the disk; a count alone
     * forced them to assume "all or nothing" and left deleted files indexed (or
     * live files dropped from the lists) whenever one item failed.
     */
    fun moveToRecycleDetailed(paths: List<String>): List<String> {
        val bin = root()
        bin.mkdirs()
        if (!bin.exists()) return emptyList()
        val done = ArrayList<String>(paths.size)
        val idx = readIndex().toMutableMap()
        for (p in paths) {
            val src = File(p)
            if (!src.exists()) continue
            val unique = uniqueNameIn(bin, src.name)
            val dst = File(bin, unique)
            // renameTo fails across mount points (EXDEV), so deleting anything
            // from an SD card or a secondary volume always reported "delete
            // failed" and left the file in place. Moving across volumes is a
            // copy followed by a delete, which is what every file manager does.
            val moved = if (src.renameTo(dst)) true else {
                val copied = FileUtils.copyRecursive(src, bin, unique, { false }, { _, _, _ -> })
                if (copied && !FileUtils.deleteRecursive(src)) {
                    // The copy must not survive a failed delete: it would show
                    // up in the bin while the original is still there, and a
                    // later restore would then collide with it.
                    FileUtils.deleteRecursive(dst)
                    false
                } else copied
            }
            if (moved) {
                idx[unique] = mapOf(
                    "orig" to p,
                    "movedAt" to System.currentTimeMillis(),
                )
                done.add(p)
            }
        }
        writeIndex(idx)
        return done
    }

    fun list(): List<Item> {
        val bin = root()
        if (!bin.exists()) return emptyList()
        val idx = readIndex()
        return bin.listFiles()?.mapNotNull { f ->
            if (f.name == INFO) return@mapNotNull null
            val meta = idx[f.name] ?: emptyMap<String, Any>()
            Item(
                name = f.name,
                path = f.absolutePath,
                origPath = meta["orig"] as? String ?: "",
                movedAt = (meta["movedAt"] as? Double)?.toLong() ?: f.lastModified(),
                // `length()` on a directory is the size of its inode, not its
                // contents, so a whole deleted folder used to read "0 B" and
                // gave no idea whether clearing it was worth it.
                size = if (f.isDirectory) FileUtils.totalBytes(f) else f.length(),
                isDir = f.isDirectory,
            )
        }?.sortedByDescending { it.movedAt } ?: emptyList()
    }

    /**
     * Restores one entry and returns where it landed, or null on failure.
     *
     * The path is returned rather than a boolean because a restore can end up
     * under a different name (the original one is taken again); the caller
     * needs the real path to put the entry back into the file index.
     */
    fun restore(name: String): String? {
        val src = File(root(), name)
        if (!src.exists()) return null
        val orig = readIndex()[name]?.get("orig") as? String ?: return null
        val wanted = File(orig)
        wanted.parentFile?.mkdirs()
        // Something with that name has appeared since the delete (a re-shot
        // photo, a fresh download). Restoring next to it beats refusing: the
        // old behaviour failed forever on that entry, leaving permanent delete
        // as the only way out of the bin.
        val target = if (wanted.exists()) {
            val dir = wanted.parentFile ?: return null
            File(dir, uniqueNameIn(dir, wanted.name))
        } else wanted
        val ok = if (src.renameTo(target)) {
            true
        } else {
            val dir = target.parentFile ?: return null
            val copied = FileUtils.copyRecursive(src, dir, target.name, { false }, { _, _, _ -> })
            if (copied) FileUtils.deleteRecursive(src) else false
        }
        if (!ok) return null
        val idx = readIndex().toMutableMap()
        idx.remove(name)
        writeIndex(idx)
        return target.absolutePath
    }

    fun purge(name: String): Boolean {
        val f = File(root(), name)
        if (!f.exists()) return false
        val ok = f.deleteRecursively()
        if (ok) {
            val idx = readIndex().toMutableMap()
            idx.remove(name)
            writeIndex(idx)
        }
        return ok
    }

    fun empty(): Boolean {
        val bin = root()
        if (!bin.exists()) return true
        var ok = true
        bin.listFiles()?.forEach { f ->
            if (f.name != INFO) ok = f.deleteRecursively() && ok
        }
        if (ok) indexFile().delete()
        return ok
    }

    /** Permanently deletes items older than [days]; returns how many were purged. */
    fun purgeExpired(days: Long = 90): Int {
        val cutoff = System.currentTimeMillis() - days * 24 * 60 * 60 * 1000L
        val stale = list().filter { it.movedAt < cutoff }
        var purged = 0
        stale.forEach { if (purge(it.name)) purged++ }
        return purged
    }

    private fun uniqueNameIn(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (File(dir, "$base ($i)$ext").exists()) i++
        return "$base ($i)$ext"
    }
}
