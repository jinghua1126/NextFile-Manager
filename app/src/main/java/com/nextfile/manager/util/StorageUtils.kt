package com.nextfile.manager.util

import android.content.Context
import android.os.Environment
import android.os.StatFs
import com.nextfile.manager.R
import java.io.File

/** Enumerates visible storage roots and reports capacity. */
object StorageUtils {

    fun getRoots(): List<File> {
        val roots = LinkedHashSet<File>()
        val seen = HashSet<String>()
        fun add(f: File) {
            if (!f.exists() || !f.isDirectory) return
            // /storage/emulated is the *parent* of every user's home directory,
            // not a storage of its own: nothing that lives at that level can be
            // listed, and treating it as a root handed the second pane a path
            // that only ever rendered as "can't read storage". /storage/self is
            // the same indirection under another name.
            val abs = f.absolutePath.trimEnd('/')
            if (abs == "/storage/emulated" || abs == "/storage/self") return
            // /sdcard and /storage/emulated/0 are the same directory (symlink):
            // dedupe by resolved canonical path so the drawer shows one storage.
            val canon = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }
            if (seen.add(canon)) roots.add(f)
        }
        Environment.getExternalStorageDirectory().let { add(it) }
        File("/storage").listFiles()?.forEach { if (it.isDirectory && it.canRead()) add(it) }
        File("/sdcard").let { add(it) }
        return roots.toList()
    }

    fun name(f: File, context: Context): String {
        val internal = Environment.getExternalStorageDirectory()
        return when {
            f.absolutePath == internal.absolutePath || f.absolutePath == "/storage/emulated/0" ->
                context.getString(R.string.storage_internal)
            f.absolutePath.startsWith("/storage/") -> f.name.ifEmpty { f.absolutePath }
            else -> f.absolutePath
        }
    }

    fun freeSpace(f: File): Long = try {
        StatFs(f.absolutePath).availableBytes
    } catch (e: Exception) {
        0L
    }

    fun totalSpace(f: File): Long = try {
        StatFs(f.absolutePath).totalBytes
    } catch (e: Exception) {
        0L
    }
}
