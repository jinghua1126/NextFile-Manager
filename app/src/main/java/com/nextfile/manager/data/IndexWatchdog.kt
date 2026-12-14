package com.nextfile.manager.data

import android.content.Context
import android.os.SystemClock
import com.nextfile.manager.util.DiagLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded recovery for the `:index` worker, running in the UI process.
 *
 * The worker cannot detect its own death (a low-memory kill takes the whole
 * process down with no Java callback), so the process that survives has to
 * notice. It deliberately does NOT ask ActivityManager for a process list:
 * several ROMs hide other processes of the same app, which used to make a
 * perfectly healthy worker look dead every three seconds and restart the build
 * from zero over and over. The only device-independent signals are the
 * worker's heartbeat and the durable `doc_state` table.
 *
 * A cold start never starts a build. Only a worker this process has actually
 * seen alive may be resumed, at most twice, and only while rows are still
 * PENDING. Completeness itself is guaranteed by the state table: an unfinished
 * build leaves PENDING rows that the daily refresh, the settings page and the
 * manual button all pick up.
 */
object IndexWatchdog {

    private const val POLL_MS = 1_500L
    private const val STALE_MS = 120_000L
    private const val MAX_RECOVERIES = 2
    private const val NO_PROGRESS_TICKS = 3

    private val started = AtomicBoolean(false)

    /** elapsedRealtime when the UI process started; older heartbeats are stale. */
    @Volatile
    private var processStart = 0L

    private var observedAlive = false
    private var recoveries = 0
    private var lastDone = -1
    private var lastPending = -1
    private var noProgressTicks = 0

    /** Called once from `Application.onCreate` in the main process only. */
    fun start(app: Context) {
        if (!started.compareAndSet(false, true)) return
        processStart = SystemClock.elapsedRealtime()
        val ctx = app.applicationContext
        Thread { loop(ctx) }.apply {
            name = "nextfile-index-watch"
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun loop(app: Context) {
        while (true) {
            SystemClock.sleep(POLL_MS)
            try {
                // 1.39.19: boot-validated. The old processStart check below
                // fails when a pre-reboot heartbeat is numerically larger than
                // this boot's uptime; the boot id does not.
                val s = IndexState.readLive(app)
                if (!s.running) {
                    noProgressTicks = 0
                    continue
                }
                // A running flag written by a previous UI process is stale no
                // matter how recent its timestamp looks: elapsedRealtime keeps
                // counting across process restarts. Checked BEFORE the fresh
                // test — otherwise a build killed seconds ago looks alive and
                // a cold start silently resumes it. This is the exact chain
                // behind "an error makes the build start over".
                if (s.heartbeat < processStart) {
                    DiagLog.line("WATCHDOG stale-running cleared")
                    IndexState.markStopped(app)
                    noProgressTicks = 0
                    continue
                }
                val fresh = SystemClock.elapsedRealtime() - s.heartbeat < STALE_MS
                if (fresh) {
                    observedAlive = true
                    lastDone = s.done
                    noProgressTicks = 0
                    continue
                }
                // running=true with a stale heartbeat, but this process never
                // saw a live worker: clear the flag, never start a build.
                if (!observedAlive) {
                    DiagLog.line("WATCHDOG unseen-worker cleared")
                    IndexState.markStopped(app)
                    noProgressTicks = 0
                    continue
                }
                val (pending, terminal) = try {
                    TextIndexDb.stateCounts(app)
                } catch (_: Throwable) {
                    0 to 0
                }
                if (pending == 0) {
                    DiagLog.line("WATCHDOG no-pending cleared")
                    IndexState.markStopped(app)
                    continue
                }
                if (recoveries >= MAX_RECOVERIES) {
                    DiagLog.line("WATCHDOG give-up pending=" + pending)
                    IndexState.markStopped(app)
                    continue
                }
                // The same durable clock the search page uses. Without it the
                // page and the watchdog could each start a pass for the same
                // PENDING rows, and a device that cannot resolve them would
                // index forever. A user action (Update / Retry) clears it.
                // 1.39.16 B: a stalled clock is about the SAME stubborn rows,
                // not about a document that was added afterwards. Short-circuit
                // keeps the 1.5 s poll from touching the database every tick.
                val stalled = Preferences.autoIndexStalled(app) &&
                    !TextIndexDb.hasFreshPending(app)
                if (stalled || !Preferences.autoIndexDue(app, pending)) {
                    DiagLog.line("WATCHDOG deferred pending=" + pending)
                    IndexState.markStopped(app)
                    continue
                }
                // Nothing moved since the last recovery: wait a few polls
                // before spending another one.
                if (lastPending > 0 && s.done >= lastDone && pending >= lastPending) {
                    if (++noProgressTicks < NO_PROGRESS_TICKS) continue
                }
                Preferences.noteAutoIndex(app, pending, terminal)
                noProgressTicks = 0
                lastDone = s.done
                lastPending = pending
                recoveries++
                DiagLog.line(
                    "WATCHDOG restart attempt=" + recoveries + " pending=" + pending
                )
                // Keeps done/total: markStopped only flips running and phase.
                IndexState.markStopped(app)
                IndexService.start(app, false)
            } catch (_: Throwable) {
                // Polling must never take the UI process down.
            }
        }
    }
}
