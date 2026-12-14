package com.nextfile.manager.util

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.FileInputStream

/**
 * Temporary, read-only diagnostics for the 1.39.0 index-crash investigation.
 *
 * A low-memory kill or a native crash takes the whole process down before any
 * Java handler can run, so the only evidence is what was already on disk.
 * This writes an append-only phase trace: every stage transition and every
 * document about to be parsed. A pass that dies leaves its last line behind,
 * which tells us whether the death happened in the database, the scan, or a
 * particular parser - without guessing and without changing a single branch.
 *
 * No buffering: each line is an open/write/close, so it is in the kernel's
 * page cache when SIGKILL arrives. All failures are swallowed; diagnostics
 * must never affect the index build.
 */
object DiagLog {

    private const val TRACE = "index-trace.txt"
    private const val KEEP = 160
    private const val SHOW = 60
    private val lock = Any()

    @Volatile
    private var app: Context? = null

    private fun dir(c: Context): File? = try {
        File(c.applicationContext.filesDir, "diag")
    } catch (_: Throwable) {
        null
    }

    /**
     * Gives a non-worker process (the UI watchdog) a Context so it can append
     * a line. Unlike [begin] this never truncates the trace.
     */
    fun attach(c: Context) {
        app = c.applicationContext
    }

    /** One call at the start of a pass; keeps the tail of the previous one. */
    fun begin(c: Context, rebuild: Boolean) {
        app = c.applicationContext
        synchronized(lock) {
            try {
                val d = dir(c) ?: return
                if (!d.isDirectory && !d.mkdirs()) return
                val f = File(d, TRACE)
                val prev = if (f.isFile) f.readLines(Charsets.UTF_8) else emptyList()
                val tail = if (prev.size > KEEP) prev.takeLast(KEEP) else prev
                val sb = StringBuilder()
                for (l in tail) sb.append(l).append('\n')
                sb.append("=== RUN ").append(System.currentTimeMillis())
                    .append(" rebuild=").append(rebuild).append(" ===\n")
                f.writeText(sb.toString(), Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }
    }

    fun line(text: String) {
        val c = app ?: return
        synchronized(lock) {
            try {
                val d = dir(c) ?: return
                if (!d.isDirectory && !d.mkdirs()) return
                File(d, TRACE).appendText(
                    SystemClock.elapsedRealtime().toString() + "  " + text + "\n",
                    Charsets.UTF_8,
                )
            } catch (_: Throwable) {
            }
        }
    }

    /** Everything needed to locate a crash, as one copyable block. */
    fun report(c: Context): String {
        val sb = StringBuilder()
        val d = try {
            File(c.applicationContext.filesDir, "diag")
        } catch (_: Throwable) {
            null
        }
        // Read the installed version at runtime. AGP 8 does not generate
        // BuildConfig by default, and a hardcoded label went stale at 1.39.1.
        val ver = try {
            c.packageManager.getPackageInfo(c.packageName, 0).versionName
        } catch (_: Throwable) {
            null
        }
        sb.append("build ").append(ver ?: "?").append(" diag\n")
        try {
            val crash = CrashLog.last(c)
            sb.append("java-crash: ").append(
                if (crash == null) "none" else crash.type + " | " + crash.breadcrumb
            ).append('\n')
        } catch (_: Throwable) {
            sb.append("java-crash: ?\n")
        }
        val reading = try {
            CrashLog.lastReading()
        } catch (_: Throwable) {
            ""
        }
        sb.append("reading-marker: ").append(reading.ifEmpty { "none" }).append('\n')
        if (reading.isNotEmpty()) {
            try {
                val f = File(reading)
                sb.append("marker-file: exists=").append(f.isFile)
                    .append(" size=").append(f.length()).append('\n')
                if (f.isFile) {
                    val b = ByteArray(16)
                    val n = FileInputStream(f).use { it.read(b) }
                    sb.append("magic: ").append(
                        b.take(n).joinToString(" ") {
                            (it.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase()
                        }
                    ).append('\n')
                }
            } catch (_: Throwable) {
                sb.append("marker-file: unreadable\n")
            }
        }
        try {
            sb.append("pending: ").append(
                com.nextfile.manager.data.Preferences.fullTextPending(c)
            ).append('\n')
            val cp = com.nextfile.manager.data.Preferences.ftCrashPaths(c)
            sb.append("crash-paths(").append(cp.size).append("): ")
                .append(cp.joinToString(" ; ")).append('\n')
            sb.append("bad-files: ").append(
                com.nextfile.manager.data.Preferences.ftBadFiles(c).size
            ).append('\n')
        } catch (_: Throwable) {
            sb.append("prefs: ?\n")
        }
        sb.append("\n--- startup-trace.txt ---\n")
        sb.append(tail(File(d, "startup-trace.txt"), 20)).append('\n')
        sb.append("\n--- index-trace.txt (tail) ---\n")
        sb.append(tail(File(d, TRACE), SHOW)).append('\n')
        return sb.toString()
    }

    private fun tail(f: File?, n: Int): String = try {
        if (f == null || !f.isFile) "(none)"
        else {
            val lines = f.readLines(Charsets.UTF_8)
            (if (lines.size > n) lines.takeLast(n) else lines).joinToString("\n")
        }
    } catch (_: Throwable) {
        "(unreadable)"
    }
}
