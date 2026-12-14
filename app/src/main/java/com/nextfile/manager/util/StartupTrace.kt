package com.nextfile.manager.util

import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.File

/**
 * Where the cold-start seconds actually go.
 *
 * The flat launch window stays on screen from zygote fork until the Activity
 * draws its first frame, so timing the app from `onCreate` alone misses the
 * part that runs before any of our code. `Process.getStartElapsedRealtime()`
 * is the process birth time; every mark is elapsed milliseconds since then.
 *
 * Nothing here adds a dependency, a string resource or a UI label: the trace
 * goes to `files/diag/startup-trace.txt`, and the loading plate shows the
 * current number as plain digits. Marks are idempotent by tag so recomposing
 * the root does not fill the file with duplicates.
 */
object StartupTrace {

    private const val NAME = "startup-trace.txt"

    @Volatile
    private var app: Context? = null

    private val rows = ArrayList<String>(16)
    private val seen = HashSet<String>(16)

    /** Process birth, in the same clock as [SystemClock.elapsedRealtime]. */
    private val birth = try {
        Process.getStartElapsedRealtime()
    } catch (_: Throwable) {
        0L
    }

    fun attach(ctx: Context) {
        // attachBaseContext() runs before the Application is fully attached;
        // applicationContext can still be null there. Keeping the base itself
        // is enough for filesDir, and onCreate() attaches again with a live
        // Application. Without this every flush() returned early and the trace
        // file was never written, even though the digits on the loading plate
        // (computed from a static process timestamp) looked fine.
        app = ctx.applicationContext ?: ctx
    }

    @Synchronized
    fun mark(tag: String) {
        if (!seen.add(tag)) return
        rows.add(elapsedMs().toString() + " ms  " + tag)
    }

    fun elapsedMs(): Long =
        if (birth > 0L) SystemClock.elapsedRealtime() - birth else 0L

    /** Rewrites the whole (tiny) file; called once the first frame settles. */
    @Synchronized
    fun flush() {
        val c = app ?: return
        try {
            val dir = File(c.filesDir, "diag")
            if (!dir.isDirectory && !dir.mkdirs()) return
            val sb = StringBuilder("start " + birth + "\n")
            for (r in rows) sb.append(r).append('\n')
            File(dir, NAME).writeText(sb.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }
}
