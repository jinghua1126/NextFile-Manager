package com.nextfile.manager.data

import android.content.Context
import com.google.gson.Gson
import com.nextfile.manager.net.NetEntry
import java.io.File

/**
 * On-disk copy of the last listing of each network album.
 *
 * The thumbnails themselves are cached by Coil, but the listing is what makes
 * them reachable: without it, an offline or unreachable share shows an error
 * page and the cached thumbnails have nothing to attach to. Kept in filesDir
 * rather than cacheDir so the system does not clear it under memory pressure.
 *
 * Only the fields a thumbnail needs are stored; the MIME type is derived from
 * the name (see NetEntry.mime).
 */
object AlbumListStore {

    private const val DIR = "net_album_lists"

    /** Bounded: this is a handful of albums, not an archive. */
    private const val MAX_ALBUMS = 40

    // Nullable on purpose: Gson fills fields by reflection without running
    // Kotlin's constructor, so a non-null String can still arrive null.
    private data class Row(
        val name: String? = null,
        val path: String? = null,
        val size: Long = 0,
        val lastModified: Long = 0,
    )

    fun load(ctx: Context, albumKey: String): List<NetEntry> {
        val f = file(ctx, albumKey)
        if (!f.isFile) return emptyList()
        return try {
            val rows = Gson().fromJson(f.readText(), Array<Row>::class.java)
                ?: return emptyList()
            rows.filter { !it.path.isNullOrEmpty() }.map {
                NetEntry(
                    name = it.name.orEmpty(),
                    path = it.path!!,
                    isDir = false,
                    size = it.size,
                    lastModified = it.lastModified,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(ctx: Context, albumKey: String, entries: List<NetEntry>) {
        try {
            val dir = File(ctx.filesDir, DIR).apply { mkdirs() }
            val rows = entries.map { Row(it.name, it.path, it.size, it.lastModified) }
            file(ctx, albumKey).writeText(Gson().toJson(rows))
            prune(dir)
        } catch (_: Exception) {
        }
    }

    fun remove(ctx: Context, albumKey: String) {
        try {
            file(ctx, albumKey).delete()
        } catch (_: Exception) {
        }
    }

    private fun file(ctx: Context, albumKey: String): File =
        File(File(ctx.filesDir, DIR), name(albumKey))

    /** Album keys contain slashes and colons; hash them into a safe file name. */
    private fun name(albumKey: String): String =
        Integer.toHexString(albumKey.hashCode()) + ".json"

    /** Keeps the most recently written [MAX_ALBUMS] listings. */
    private fun prune(dir: File) {
        val files = dir.listFiles() ?: return
        if (files.size <= MAX_ALBUMS) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_ALBUMS)
            .forEach { it.delete() }
    }
}
