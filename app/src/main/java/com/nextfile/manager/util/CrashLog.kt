package com.nextfile.manager.util

import android.content.Context
import java.io.File

/**
 * Keeps the last uncaught exception on disk, and what the app was doing.
 *
 * A crash in a background build leaves nothing a user can report: the process
 * is gone, the log is not readable without a cable, and "索引到某个文件就闪退"
 * is all that survives — no file name, no exception, no way to tell an
 * OutOfMemoryError from a bug in the parser. This writes a six-line header
 * (time, thread, type, message, breadcrumb, heap) plus the stack trace before
 * the default handler takes the process down, and the full-text settings page
 * shows the header once the app is back.
 *
 * It is deliberately tiny and allocation-light: it runs while the heap may
 * already be exhausted, so the stack trace is streamed straight to the writer
 * instead of being formatted into a string first, and every step is wrapped.
 */
object CrashLog {

    private const val DIR = "diag"
    private const val NAME = "last-crash.txt"

    /** One-line breadcrumb written *before* each document is parsed. */
    private const val READING = "index-reading.txt"

    /** Header lines kept out of the file, ahead of the stack trace. */
    private const val HEADER = 6

    @Volatile
    private var installed = false

    @Volatile
    private var dir: File? = null

    /** Kept open for the whole build: one write() per file, no open/close churn. */
    private var readingHandle: java.io.RandomAccessFile? = null

    /**
     * What the app is doing, as `area|phase|detail`.
     *
     * Written by whoever has the most useful answer — the indexer sets
     * `index|READING|报告.pdf` before opening each file — and read once, at
     * crash time. A plain volatile string, so the hot loop pays one reference
     * store per file and nothing else.
     */
    @Volatile
    var context: String = ""

    fun attach(ctx: Context) {
        dir = File(ctx.applicationContext.filesDir, DIR)
        if (installed) return
        installed = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                write(t, e)
            } catch (_: Throwable) {
            }
            // Unchanged behaviour: the system still kills the process, or the
            // previous handler (a test runner, for instance) still sees it.
            try {
                prev?.uncaughtException(t, e)
            } catch (_: Throwable) {
            }
        }
    }

    /** One crash, as far as the settings page needs it. */
    data class Record(
        val time: Long,
        val thread: String,
        val type: String,
        val message: String,
        val breadcrumb: String,
    ) {
        /** True when the crash happened inside the full-text build. */
        val duringIndex: Boolean get() = breadcrumb.startsWith("index|")

        /**
         * Full path of the document being parsed, or "" when unknown.
         *
         * The breadcrumb carries the *path*, not just the name: the next build
         * has to be able to skip that exact file (a name alone cannot be turned
         * back into a `File`), which is the only way a document that reliably
         * kills the process stops killing it on every retry.
         */
        val path: String
            get() = if (duringIndex) breadcrumb.substringAfter("index|READING|", "") else ""

        /** File name the build was on, or "" when unknown. */
        val file: String get() = path.substringAfterLast('/')
    }

    fun last(ctx: Context): Record? {
        val f = File(File(ctx.applicationContext.filesDir, DIR), NAME)
        if (!f.isFile) return null
        return try {
            val lines = ArrayList<String>(HEADER)
            f.bufferedReader().use { r ->
                while (lines.size < HEADER) {
                    lines.add(r.readLine() ?: break)
                }
            }
            if (lines.size < HEADER) return null
            Record(
                time = lines[0].toLongOrNull() ?: 0L,
                thread = lines[1],
                type = lines[2],
                message = lines[3],
                breadcrumb = lines[4],
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Drops the record; called when a build finishes cleanly again. */
    fun clear(ctx: Context) {
        try {
            File(File(ctx.applicationContext.filesDir, DIR), NAME).delete()
        } catch (_: Throwable) {
        }
    }

    /**
     * Records the document about to be parsed, on disk, *before* it is opened.
     *
     * [last] only exists if the Java uncaught-exception handler got to run.
     * A low-memory kill (SIGKILL) and a native crash both bypass it, so on
     * exactly the devices where a huge document most often takes the process
     * down there is no crash record at all — and the next build walks straight
     * back into the same file. This marker needs no handler: the write is
     * already in the kernel's page cache when the process is killed. It holds
     * one short line, and the build clears it in its `finally` block, so a
     * completed pass leaves nothing behind.
     */
    @Synchronized
    fun markReading(path: String) {
        val d = dir ?: return
        try {
            if (!d.isDirectory && !d.mkdirs()) return
            val r = readingHandle ?: java.io.RandomAccessFile(File(d, READING), "rw")
                .also { readingHandle = it }
            val bytes = path.toByteArray(Charsets.UTF_8)
            r.seek(0)
            r.write(bytes)
            // A shorter path must not leave the tail of the previous one.
            r.setLength(bytes.size.toLong())
        } catch (_: Throwable) {
        }
    }

    /** Path left behind by a process that died mid-parse, or "". */
    fun lastReading(): String {
        val d = dir ?: return ""
        return try {
            val f = File(d, READING)
            if (!f.isFile) "" else f.readText(Charsets.UTF_8).substringBefore('\n').trim()
        } catch (_: Throwable) {
            ""
        }
    }

    /** Consumed once by the next build, and on every clean exit of this one. */
    @Synchronized
    fun clearReading() {
        try {
            readingHandle?.close()
        } catch (_: Throwable) {
        }
        readingHandle = null
        try {
            dir?.let { File(it, READING).delete() }
        } catch (_: Throwable) {
        }
    }

    /**
     * Runs on the dying thread. Everything here must tolerate a full heap:
     * no string building, no formatting, one small writer.
     */
    private fun write(t: Thread, e: Throwable) {
        val d = dir ?: return
        if (!d.isDirectory && !d.mkdirs()) return
        val rt = Runtime.getRuntime()
        try {
            java.io.PrintWriter(File(d, NAME).writer(), false).use { w ->
                w.println(System.currentTimeMillis().toString())
                w.println(oneLine(t.name, 64))
                w.println(e.javaClass.name)
                w.println(oneLine(e.message ?: "", 200))
                w.println(oneLine(context, 300))
                w.println(
                    "heap " + (rt.totalMemory() - rt.freeMemory()) / 1048576 + "/" +
                        rt.maxMemory() / 1048576 + "MB"
                )
                w.flush()
                // Streamed, not formatted into a string: this is the one place
                // where an extra allocation cannot be afforded.
                e.printStackTrace(w)
            }
        } catch (_: Throwable) {
        }
    }

    /** Collapses newlines so the header stays one line per field. */
    private fun oneLine(s: String, max: Int): String {
        if (s.isEmpty()) return ""
        val n = if (s.length > max) max else s.length
        val sb = StringBuilder(n)
        for (i in 0 until n) {
            val c = s[i]
            sb.append(if (c == '\n' || c == '\r') ' ' else c)
        }
        return sb.toString()
    }
}
