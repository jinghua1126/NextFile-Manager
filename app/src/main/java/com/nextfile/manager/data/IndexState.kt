package com.nextfile.manager.data

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File

/**
 * The one state channel between the UI process and `:index`.
 *
 * [TextIndexer] is a Kotlin `object`: after the index build moved into its own
 * process, every `running / done / total / phase` field exists twice, once per
 * process, and the UI copy never changes. Binder is not an option here (the
 * documents themselves are far past the 1 MB transaction limit), so the worker
 * publishes a tiny JSON file and the UI polls it. SQLite and SharedPreferences
 * are deliberately not used for this: a SIGKILL must leave a coherent record.
 *
 * The heartbeat doubles as the "is the worker still alive" signal for
 * [IndexWatchdog] when a ROM refuses to list our own processes.
 */
object IndexState {

    private const val FILE = "index-state.json"
    private const val MIN_WRITE_MS = 200L
    private const val STALE_MS = 120_000L

    private val lock = Any()

    @Volatile
    private var lastWriteAt = 0L

    data class State(
        val running: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val phase: String = TextIndexer.Phase.IDLE.name,
        val capacityHit: Boolean = false,
        val capacitySkipped: Int = 0,
        val errorSkipped: Int = 0,
        val errorName: String = "",
        val noText: Int = 0,
        val memorySkipped: Int = 0,
        val notReady: Boolean = false,
        val writeFailed: Boolean = false,
        val budgetBytes: Long = 0L,
        val current: String = "",
        val heartbeat: Long = 0L,
        /** Boot id written by the worker. A stale one means the phone rebooted. */
        val bootId: String = "",
    ) {
        fun phaseEnum(): TextIndexer.Phase = try {
            TextIndexer.Phase.valueOf(phase)
        } catch (_: Throwable) {
            TextIndexer.Phase.IDLE
        }
    }

    /**
     * Kernel boot id. Unlike `elapsedRealtime()` this resets to a *new value*
     * on every reboot, so a state file left by a pre-reboot worker can never
     * be mistaken for a live one (the old heartbeat could be a larger uptime
     * than the fresh boot, which made `now - heartbeat` negative and looked
     * "fresh"). Unreadable on a broken ROM -> empty string; [isRunning] then
     * treats the record as not ours.
     */
    fun currentBootId(): String = try {
        File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
    } catch (_: Throwable) {
        ""
    }

    /** Called by the worker in `:index` on every publish tick. */
    fun publish(ctx: Context?, state: State, force: Boolean = false) {
        val c = ctx?.applicationContext ?: return
        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastWriteAt < MIN_WRITE_MS) return
            lastWriteAt = now
            write(c, state.copy(heartbeat = now, bootId = currentBootId()))
        }
    }

    /** Called by the UI process when it notices the worker vanished. */
    fun markStopped(ctx: Context) {
        synchronized(lock) {
            val s = read(ctx)
            write(
                ctx.applicationContext,
                s.copy(
                    running = false,
                    phase = TextIndexer.Phase.IDLE.name,
                    current = "",
                    heartbeat = SystemClock.elapsedRealtime(),
                ),
            )
        }
    }

    /**
     * Raw record with the "is this worker actually ours" test applied. A
     * pre-reboot record keeps its counters/snapshots (so the UI can still show
     * the last progress) but its `running` is cleared: the boot id no longer
     * matches, or the heartbeat is from the future / too old. Both the UI
     * poll and the watchdog use this, so a phantom `running` cannot freeze
     * auto-update or "正在索引" after a reboot.
     */
    fun readLive(ctx: Context): State {
        val s = read(ctx)
        if (!s.running) return s
        val boot = currentBootId()
        val now = SystemClock.elapsedRealtime()
        val ours = boot.isNotEmpty() && s.bootId == boot &&
            s.heartbeat <= now && now - s.heartbeat < STALE_MS
        return if (ours) s else s.copy(
            running = false,
            phase = TextIndexer.Phase.IDLE.name,
            current = "",
        )
    }

    /** The one liveness test, in terms of the same normalised read. */
    fun isRunning(ctx: Context): Boolean = readLive(ctx).running

    fun read(ctx: Context): State = try {
        val f = File(ctx.applicationContext.filesDir, FILE)
        if (!f.isFile) State()
        else {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            State(
                running = o.optBoolean("running", false),
                done = o.optInt("done", 0),
                total = o.optInt("total", 0),
                phase = o.optString("phase", TextIndexer.Phase.IDLE.name),
                capacityHit = o.optBoolean("capacityHit", false),
                capacitySkipped = o.optInt("capacitySkipped", 0),
                errorSkipped = o.optInt("errorSkipped", 0),
                errorName = o.optString("errorName", ""),
                noText = o.optInt("noText", 0),
                memorySkipped = o.optInt("memorySkipped", 0),
                notReady = o.optBoolean("notReady", false),
                writeFailed = o.optBoolean("writeFailed", false),
                budgetBytes = o.optLong("budgetBytes", 0L),
                current = o.optString("current", ""),
                heartbeat = o.optLong("heartbeat", 0L),
                bootId = o.optString("bootId", ""),
            )
        }
    } catch (_: Throwable) {
        State()
    }

    /** A complete snapshot, or nothing: never a half-written state file. */
    private fun write(c: Context, s: State) {
        try {
            val o = JSONObject()
            o.put("running", s.running)
            o.put("done", s.done)
            o.put("total", s.total)
            o.put("phase", s.phase)
            o.put("capacityHit", s.capacityHit)
            o.put("capacitySkipped", s.capacitySkipped)
            o.put("errorSkipped", s.errorSkipped)
            o.put("errorName", s.errorName)
            o.put("noText", s.noText)
            o.put("memorySkipped", s.memorySkipped)
            o.put("notReady", s.notReady)
            o.put("writeFailed", s.writeFailed)
            o.put("budgetBytes", s.budgetBytes)
            o.put("current", s.current)
            o.put("heartbeat", s.heartbeat)
            o.put("bootId", s.bootId)
            val dir = c.filesDir
            // PID in the temp name: the UI process and :index can write at the
            // same instant without clobbering each other's temp file.
            val tmp = File(dir, "$FILE.tmp.${android.os.Process.myPid()}")
            tmp.writeText(o.toString(), Charsets.UTF_8)
            val dest = File(dir, FILE)
            if (dest.exists() && !dest.delete()) {
                tmp.delete()
                return
            }
            if (!tmp.renameTo(dest)) tmp.delete()
        } catch (_: Throwable) {
            // Diagnostics and progress must never break the build.
        }
    }
}
