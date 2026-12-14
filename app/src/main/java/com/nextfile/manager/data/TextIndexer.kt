package com.nextfile.manager.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nextfile.manager.util.TextExtract
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the full-text index build.
 *
 * It used to run on `viewModelScope` + `Dispatchers.IO`, which meant two things
 * happened as soon as the screen went off: the CPU suspended the thread (so the
 * progress bar froze), and the process dropped to `cached` and could be killed
 * at any time (so the build silently disappeared). The work now lives in
 * [IndexService], a foreground service holding a wake lock, and the state below
 * is a process-wide singleton rather than a ViewModel field — leaving the page,
 * or even the Activity being recreated, no longer cancels anything.
 *
 * ## Cancelling
 *
 * A cancel request used to be *cooperative*: the worker only noticed it at its
 * next checkpoint, and a checkpoint cannot happen while a single call is
 * running (parsing one large PDF, one SQLite transaction). A 4-second grace
 * watchdog was added for that case, but it still failed on a wedged parse:
 * the worker stopped publishing its heartbeat, [IndexService.command] then
 * refused to deliver the intent, and the page stayed in "indexing" until the
 * 10-minute stall fallback. Since 1.39.10 there are three layers:
 *
 *  1. the stop intent is delivered regardless of heartbeat freshness;
 *  2. the UI process writes `running=false` itself on the tap, so the page is
 *     idle on its next 700 ms poll;
 *  3. [cancel] invalidates the worker's token, interrupts it, and calls
 *     [releaseUi] in the same call — no grace period, no waiting for a
 *     checkpoint. Committed documents are durable (one transaction per file);
 *     the interrupted one stays PENDING.
 *
 * [abandon] remains as the explicit "stop it now" action. A worker that
 * eventually wakes up cannot write state or data any more: its token is gone.
 */
object TextIndexer {

    enum class Phase { IDLE, PREPARING, CLEANING, COMPARING, READING, CANCELLING, DONE }

    // ---- Published state (Compose reads these; see `publish`) ----

    /** Compose state, written from the worker thread (Snapshot is thread safe). */
    var running by mutableStateOf(false)
        private set
    var done by mutableStateOf(0)
        private set
    var total by mutableStateOf(0)
        private set
    var phase by mutableStateOf(Phase.IDLE)
        private set

    /** The storage budget was exhausted, so some files were left out. */
    var capacityHit by mutableStateOf(false)
        private set

    /**
     * How many candidates this pass never got to because [capacityHit] stopped
     * it. The message used to say "some files are not indexed" with no number,
     * which reads like a failure even when it is one in a list of ten thousand.
     */
    var capacitySkipped by mutableStateOf(0)
        private set

    /**
     * Files skipped because reading or writing *that one file* threw.
     *
     * These used to end the whole pass: the only handler is a `catch` around
     * the entire loop, so one pathological document left the build stopping at
     * whatever number it had reached (the user saw it stall at 3188 out of ten
     * thousand with the capacity message absent). A failure is now contained to
     * the file that caused it and counted here so the UI can say so.
     */
    var errorSkipped by mutableStateOf(0)
        private set

    /** Name of the most recent file that had to be skipped, for the message. */
    var errorName by mutableStateOf("")
        private set

    /**
     * Documents this pass did not open because the heap was too tight.
     *
     * Different from [errorSkipped] on purpose: the file is fine, the device
     * was not. Counting them as failures would put a good document on the
     * "do not retry" list, and after a rebuild the same phone state would
     * produce the same list again.
     */
    var memorySkipped by mutableStateOf(0)
        private set

    /**
     * Documents that parsed cleanly but hold no text at all.
     *
     * A PDF made of scanned page images is not an error — there is simply
     * nothing to index, and the parser correctly returns nothing. It was also
     * completely invisible: not counted as a failure, so the file simply was
     * not in the index while the page claimed the build had finished, and a
     * search inside that book answered "no results" with no explanation. This
     * count is what lets the page say "N of your documents are image-only".
     */
    var noText by mutableStateOf(0)
        private set

    /**
     * The build found nothing to index because the *file* index was not ready.
     *
     * This is the difference between "there is genuinely nothing to index" and
     * "the storage scan has not finished yet", and the pass used to treat both
     * as success: it set [Phase.DONE], the page said the index was complete,
     * and every search afterwards returned nothing. Leaving it pending and
     * saying so is the only honest outcome.
     */
    var notReady by mutableStateOf(false)
        private set

    /**
     * Every row of the pass was refused by the database.
     *
     * `insertAll` swallows a failed transaction (there is nothing it can do
     * about a full disk), so without this the pass reported a clean finish
     * over an empty table — a second way to "finish" an index that answers no
     * search.
     */
    var writeFailed by mutableStateOf(false)
        private set

    /**
     * Bytes this build is allowed to use on disk.
     *
     * Derived from the free space at the start of the pass rather than fixed,
     * because "the index may take 512 MB" is wrong on a phone with 40 GB free
     * and dangerous on one with 1 GB left. Published so the settings page can
     * show used / allowed instead of a number the user has to guess at.
     */
    var budgetBytes by mutableStateOf(0L)
        private set

    /**
     * Name of the file being read right now.
     *
     * A 12 MB PDF takes a few seconds to parse on its own, and 819-page books
     * exist; without this the counters sit still for that whole time and the
     * build looks hung even though it is working.
     */
    var current by mutableStateOf("")
        private set

    // ---- Worker-private state ----

    @Volatile
    private var cancelRequested = false

    /**
     * Which worker owns the published state; 0 when nobody does.
     *
     * Bumped/invalidated by [abandon] so a worker stuck inside one call cannot
     * overwrite the state of the run that replaced it.
     */
    @Volatile
    private var activeToken = 0

    private val tokenSeq = AtomicInteger(0)

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var appCtx: Context? = null

    /** Raw counters: the source of truth, published to Compose state on a tick. */
    @Volatile
    private var rawDone = 0
    @Volatile
    private var rawTotal = 0
    @Volatile
    private var rawCurrent = ""

    /** Notification refresher, installed by [IndexService]. */
    @Volatile
    var onProgress: ((Int, Int, Phase) -> Unit)? = null

    /** Removes the progress notification without waiting for the worker. */
    @Volatile
    var onDismiss: (() -> Unit)? = null

    /** Bypasses the service and builds on a plain thread (used as a fallback
     *  when the platform refuses to start a foreground service). */
    fun startWithoutService(ctx: Context, rebuild: Boolean) {
        if (running) return
        cancelRequested = false
        val app = ctx.applicationContext
        Thread {
            runNow(app, rebuild)
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /**
     * Asks the worker to stop.
     *
     * The flag alone used to be the whole implementation, which made the button
     * look dead: the request is only honoured at the next checkpoint. Later
     * versions added per-stage checkpoints, an interrupt and a 4-second grace
     * watchdog. That was still not enough: a build wedged inside one parse
     * stops publishing its heartbeat, and [IndexService.command] then refused
     * to deliver the intent at all — the page stayed in "indexing" for ten
     * minutes. 1.39.10 releases the UI *in this call*, so the page goes idle
     * on the next 700 ms poll no matter what the worker thread is doing.
     * Every committed document is already durable (one transaction per file),
     * so nothing written is lost. On a manual cancel the wedged document is
     * skipped at once (FAILED, retryable via "重试失败文件") so the next update
     * moves past it; an automatic stall still retries it up to three times.
     */
    fun cancel() {
        if (!running || cancelRequested) return
        if (activeToken == 0) return
        cancelRequested = true
        // 1.39.18: a manual cancel skips the wedged document immediately, so a
        // single tap lets the next update move past it (the user asked exactly
        // for "cancel should get me past"). The row is terminal (FAILED) but
        // stays retryable via "重试失败文件", so an only-intermittently wedged
        // file is not lost for good. The automatic 3-minute stall watchdog
        // (startStallWatch) still uses the bounded three-chance charge.
        chargeSkip("CANCELLED")
        // Breaks task.get() out of a timed parse and any blocking sleep.
        try {
            workerThread?.interrupt()
        } catch (_: Throwable) {
        }
        releaseUi(clearPending = true)
    }

    /**
     * Releases the UI from a worker that stopped responding.
     *
     * The thread is not killed (that is not possible in a safe way); it keeps
     * whatever call it is stuck in, and the moment it comes back it sees that
     * [activeToken] no longer matches and returns without touching anything.
     */
    fun abandon() {
        // 1.39.18: same immediate skip as cancel for a forced stop.
        chargeSkip("ABANDONED")
        releaseUi(clearPending = true)
    }

    /**
     * Forgets which files had to be skipped, so the next pass tries them again.
     *
     * A file is remembered by (path, mtime, size) when its parse times out or
     * throws, and that list survives until a full rebuild — which is what keeps
     * one pathological document from costing the same wait on every pass. The
     * side effect is that a document the parser *could* read, given a longer
     * deadline or after a fix, stays invisible with no way back short of wiping
     * the entire index. This is the way back: the retry only costs the read.
     */
    fun resetSkipped(ctx: Context) {
        // Every terminal non-OK row goes back to PENDING, so the same pass
        // retries them. This is the user-facing way back, on every device.
        TextIndexDb.retryFailed(ctx)
        Preferences.clearFtBadFiles(ctx)
        // The crash list survives a rebuild on purpose, so this explicit
        // "Retry failed files" action is the one place that drops it.
        Preferences.clearFtCrashPaths(ctx)
        com.nextfile.manager.util.CrashLog.clearReading()
        errorSkipped = 0
        errorName = ""
    }

    /**
     * Called once at process start, not only when a build begins, so a marker
     * left by a previous install is remembered even if the user just opens the
     * app. Older builds also stored crash files in ftBadFiles, which a rebuild
     * wipes: upgrade those entries once, by path, so the first rebuild after
     * installing this version cannot walk back into the same document.
     */
    fun rememberInterrupted(ctx: Context) {
        val app = ctx.applicationContext
        try {
            val interrupted = LinkedHashSet<String>()
            com.nextfile.manager.util.CrashLog.last(app)
                ?.takeIf { it.duringIndex }?.path
                ?.takeIf { it.isNotEmpty() }
                ?.let { interrupted.add(it) }
            com.nextfile.manager.util.CrashLog.lastReading()
                .takeIf { it.isNotEmpty() }
                ?.let { interrupted.add(it) }
            if (interrupted.isNotEmpty()) {
                Preferences.addFtCrashPaths(app, interrupted)
                // A death leaves pending=true forever (finally never ran).
                // Clear it here too, so no automatic resume can walk into the
                // next large document before the user decides to retry.
                Preferences.setFullTextPending(app, false)
            }
            if (!Preferences.crashListMigrated(app)) {
                val legacy = Preferences.ftBadFiles(app)
                    .map { it.substringBeforeLast('|').substringBeforeLast('|') }
                    .filter { it.isNotEmpty() }
                if (legacy.isNotEmpty()) Preferences.addFtCrashPaths(app, legacy)
                Preferences.markCrashListMigrated(app)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseUi(clearPending: Boolean) {
        if (!running) return
        activeToken = 0
        rawCurrent = ""
        current = ""
        // Keep the durable counters: a force-stop is not a fresh build.
        // A stopped run says nothing about whether the budget is exhausted;
        // leaving a "limit reached" line under a page that is now idle made it
        // look permanent.
        capacityHit = false
        capacitySkipped = 0
        phase = Phase.IDLE
        running = false
        cancelRequested = false
        publishState(true)
        if (clearPending) appCtx?.let { Preferences.setFullTextPending(it, false) }
        // Only remove the card: re-publishing a notification here would put a
        // fresh "准备中" one back on screen right after dismissing it.
        onDismiss?.invoke()
        // An abandoned worker may never reach its finally. The wake lock
        // belongs to the run, not to the published state, so give it back
        // here too; releaseCpuLock() is idempotent.
        releaseCpuLock()
    }

    /**
     * 1.39.17 (still used by the stall watchdog): consume the durable "reading"
     * marker and give that document one of its three chances. This is the
     * *bounded* path — a document frozen for 3 minutes is charged once, and only
     * after three such stalls does it become terminal. The marker is written
     * before the file is opened, so it survives a frozen thread; clearing it
     * here makes the charge idempotent (the next pass's `noteCrash` then sees
     * nothing). A process killed outright never reaches these paths, and its
     * marker is consumed by `runNow` on the next start.
     *
     * Manual cancel/force-stop no longer use this (see [chargeSkip]): the user
     * wants one tap to move past the file, not three.
     *
     * Deliberately confined to `:index`. `IndexWatchdog` lives in the UI
     * process with a different `CrashLog` handle; deleting the marker from
     * there would unlink the file the worker still has open.
     */
    private fun chargeInFlight(reason: String) {
        val ctx = appCtx ?: return
        try {
            val path = com.nextfile.manager.util.CrashLog.lastReading()
            if (path.isEmpty()) return
            com.nextfile.manager.util.CrashLog.clearReading()
            TextIndexDb.noteInFlight(ctx, path, reason)
            com.nextfile.manager.util.DiagLog.line("INFLIGHT " + reason + " " + path)
        } catch (_: Throwable) {
            // A stop path must never take either process down.
        }
    }

    /**
     * 1.39.18: like [chargeInFlight] but skips the document *immediately*
     * (terminal FAILED, still retryable via "重试失败文件") instead of waiting
     * for three chances. Used by the manual cancel and force-stop paths so a
     * single tap moves the next update past a wedged file.
     */
    private fun chargeSkip(reason: String) {
        val ctx = appCtx ?: return
        try {
            val path = com.nextfile.manager.util.CrashLog.lastReading()
            if (path.isEmpty()) return
            com.nextfile.manager.util.CrashLog.clearReading()
            TextIndexDb.noteInFlightSkipped(ctx, path, reason)
            com.nextfile.manager.util.DiagLog.line("SKIP " + reason + " " + path)
        } catch (_: Throwable) {
            // A stop path must never take either process down.
        }
    }

    /**
     * Watches for a build that stops making progress.
     *
     * The screen going off is the usual trigger: a ROM that stops the service
     * (and releases the wake lock with it) leaves the worker frozen, and
     * without this the page keeps showing a stuck bar forever with a cancel
     * button that has nothing to cancel. The heartbeat is
     * [SystemClock.elapsedRealtime], which keeps counting while the CPU is
     * asleep, so a frozen process is detected as soon as it wakes up.
     */
    private fun startStallWatch(my: Int) {
        Thread {
            while (true) {
                try {
                    Thread.sleep(STALL_POLL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (activeToken != my) return@Thread
                if (cancelRequested) continue
                val idle = android.os.SystemClock.elapsedRealtime() - lastProgressAt
                if (idle > STALL_TIMEOUT_MS) {
                    // 1.39.17: charge the document the worker never came back
                    // from. Without this a frozen parse kept attempts at 0 and
                    // the same file was first on every pass, forever.
                    chargeInFlight("STALLED")
                    // Keep `pending`: the build did not finish, it just stopped,
                    // so the next visit to the content page should resume it.
                    releaseUi(clearPending = false)
                    return@Thread
                }
            }
        }.apply {
            isDaemon = true
            name = "text-index-stall"
        }.start()
    }

    /**
     * Builds or refreshes the index. Called by [IndexService]; also reachable
     * directly so a failed service start still produces a working index.
     */
    fun runNow(ctx: Context, rebuild: Boolean) {
        if (running) return
        val my = tokenSeq.incrementAndGet()
        activeToken = my
        running = true
        workerThread = Thread.currentThread()
        appCtx = ctx.applicationContext
        cancelRequested = false
        capacityHit = false
        capacitySkipped = 0
        errorSkipped = 0
        errorName = ""
        memorySkipped = 0
        noText = 0
        notReady = false
        writeFailed = false
        rawDone = 0
        rawTotal = 0
        rawCurrent = ""
        done = 0
        total = 0
        current = ""
        notedDone = -1
        notedTotal = -1
        notedPhase = null
        notedCurrent = ""
        lastPublish = 0L
        // A previous pass may have used up the parse guard's allowance for
        // abandoned threads; a new build gets a fresh budget.
        TextExtract.resetGuard()
        // Set before anything slow: a build killed by the system (screen off,
        // process reclaimed) must be visible as "pending" when the app comes
        // back, otherwise the index silently stays half-written for a day.
        com.nextfile.manager.util.DiagLog.begin(ctx, rebuild)
        Preferences.setFullTextPending(ctx.applicationContext, true)
        // Hold our own wake lock for the duration of the build, in addition to
        // the one the service takes. The service path covers the normal case;
        // this covers the fallbacks (a device that refuses the foreground
        // service, or the service being stopped under us), which used to leave
        // the worker with nothing keeping the CPU awake — the screen went off
        // and the build simply stopped.
        acquireCpuLock(ctx)
        // Reset the phase *before* the first slow call. A rebuild deletes the
        // whole body table here, which can take a while; leaving the previous
        // run's phase in place made a fresh build show the old "正在取消…".
        phase = Phase.PREPARING
        // Progress is a property of the durable state table, not of this run.
        // Seed it with the terminal rows left by the previous pass so a restart
        // (or a bounded watchdog recovery) never shows "0 / N" again.
        val pre = TextIndexDb.stateSummary(ctx)
        rawDone = pre.terminal
        rawTotal = pre.terminal + pre.pending
        done = rawDone
        total = rawTotal
        // Tell the notification straight away: dropping a large table on a
        // rebuild can take a while, and until the first tick the card still
        // showed whatever the previous run left behind.
        publish(my, force = true)
        lastProgressAt = android.os.SystemClock.elapsedRealtime()
        startStallWatch(my)
        var completed = false
        // 1.39.15: the document currently open, so an exception that escapes
        // the per-file catch can be charged to that one row instead of leaving
        // it PENDING for the next pass to walk into again.
        var currentPath = ""
        try {
            if (rebuild) {
                com.nextfile.manager.util.DiagLog.line("RESET begin")
                TextIndexDb.reset(ctx)
                com.nextfile.manager.util.DiagLog.line("RESET end")
                // A rebuild is the user asking for a clean slate, so the list
                // of previously failing files is dropped with it — otherwise
                // "重建" could never retry the documents that made it fail.
                // Ordinary read failures get a clean slate. Crash files are
                // NOT here: see ftCrashPaths(). Clearing them too made a
                // rebuild walk straight back into the same document (1.38.8),
                // because the reading marker is consumed once and this list
                // was the only other record of the death.
                Preferences.clearFtBadFiles(ctx)
            }
            com.nextfile.manager.util.DiagLog.line("ENSURE begin")
            FileIndexDb.ensureReady(ctx)
            com.nextfile.manager.util.DiagLog.line("ENSURE end")
            // On a cold start the file index may still be scanning. Waiting
            // used to stop after 8 s, which on a library of ten thousand files
            // is right in the middle of the first scan: the pass then indexed
            // the handful of rows written so far — or none at all — and called
            // that a finished index. The wait is now long enough for a full
            // first scan, and it is still a checkpoint every 250 ms.
            var waited = 0L
            while (!FileIndexDb.built && waited < FILE_INDEX_WAIT_MS) {
                if (stop(my)) return
                // A cold scan can hold this loop for 90 s. Keep the heartbeat
                // fresh so the stall watchdog cannot mistake a legitimate wait
                // for a frozen worker after its timeout was shortened. Once a
                // second is plenty (the state file has a 200 ms write throttle).
                if (waited % 1000L == 0L) publish(my)
                Thread.sleep(250)
                waited += 250
            }

            phase = Phase.COMPARING
            com.nextfile.manager.util.DiagLog.line("COMPARING")
            // Keep the durable counters: zeroing them here is what made every
            // restart look like the build had started again from the first file.
            publish(my, force = true)
            // Every candidate, no byte budget here: the budget used to be spent
            // on *source* bytes while the list was ordered newest-first, so a
            // handful of PDFs (a few MB each) exhausted it, and everything past
            // the cut — including files that were already indexed — was then
            // treated as stale and deleted. Budgeting happens on extracted
            // characters below instead, and nothing is deleted for "not being
            // picked this round".
            val fileIndexReady = FileIndexDb.built
            val candidates = FileIndexDb
                .textCandidates(ctx, TextIndexDb.MAX_FILE_BYTES.toLong(), TextIndexDb.MAX_DOC_BYTES)
                .filter { indexablePath(it.path) }
            if (stop(my)) return
            // No candidates *and* no file index means the wait above ran out
            // while the storage scan was still going. Reporting DONE here is
            // what produced an index that says "完成" and answers nothing: the
            // table is empty, the counters read 0, and a search finds nothing
            // with no error to explain why. Say it instead.
            if (candidates.isEmpty() && !fileIndexReady) {
                notReady = true
                phase = Phase.IDLE
                return
            }
            rawTotal = candidates.size
            val wanted = candidates.mapTo(HashSet()) { it.path }
            val existing = TextIndexDb.metaFor(ctx, wanted) { _ ->
                publish(my)
                !stop(my)
            }
            if (stop(my)) return
            // A death in :index leaves a breadcrumb naming the document being
            // read. Charge it to that ONE row: two more chances, then a visible
            // FAILED row with a reason. The rule depends on the file's own
            // behaviour, not on a list of paths accumulated on this device.
            val interrupted = LinkedHashSet<String>()
            com.nextfile.manager.util.CrashLog.last(ctx)
                ?.takeIf { it.duringIndex }?.path
                ?.takeIf { it.isNotEmpty() }
                ?.let { interrupted.add(it) }
            com.nextfile.manager.util.CrashLog.lastReading()
                .takeIf { it.isNotEmpty() }
                ?.let { interrupted.add(it) }
            com.nextfile.manager.util.CrashLog.clearReading()
            for (p in interrupted) TextIndexDb.noteCrash(ctx, p)
            // Reconcile the durable state table once per pass. From here on
            // `rawDone` counts TERMINAL rows and `rawTotal` all candidates, so
            // neither the compare/clean phases nor a restart can reset it.
            val sync = TextIndexDb.syncStates(
                ctx,
                candidates.map { TextIndexDb.StateRow(it.path, it.lastModified, it.size) },
                existing,
            )
            rawDone = sync.terminal
            rawTotal = candidates.size
            publish(my, force = true)

            phase = Phase.CLEANING
            publish(my, force = true)
            // An empty candidate list means the file index is not ready (no
            // permission yet, or the scan is still running). Deleting on that
            // signal would wipe the whole index, so skip the pass entirely.
            if (candidates.isNotEmpty()) {
                // Streaming the table is quick (one column, sequential read), so
                // it only needs a cancel checkpoint, not a progress readout.
                val stale = TextIndexDb.stalePaths(ctx, wanted) { !stop(my) }
                if (stop(my)) return
                // The slow part is the per-path stat below, so that is what the
                // bar counts.
                val victims = ArrayList<String>()
                for ((i, path) in stale.withIndex()) {
                    if ((i and 127) == 0) {
                        if (stop(my)) return
                        publish(my)
                    }
                    val f = File(path)
                    when {
                        !f.exists() || !f.isFile -> victims.add(path)
                        // Still on disk but past the size limit (or no longer a
                        // supported type): its old body no longer matches.
                        f.length() > limitOf(f) -> victims.add(path)
                        // Everything else is merely "not collected by the file
                        // index yet"; keep what we have.
                    }
                }
                publish(my)
                // Deleted in chunks: one transaction covering tens of thousands
                // of rows would block the whole process (and every search) for
                // seconds, with no chance to honour a cancel request.
                var at = 0
                while (at < victims.size) {
                    if (stop(my)) return
                    val end = minOf(at + DELETE_CHUNK, victims.size)
                    TextIndexDb.deleteMany(ctx, victims.subList(at, end))
                    at = end
                }
            }
            if (stop(my)) return

            // Only PENDING rows are read this pass. A document that succeeded,
            // or failed with a recorded reason, is left alone until its content
            // changes or the user asks for a retry.
            val todo = candidates
                .filter { sync.pendingPaths.contains(it.path) }
                // 1.39.15: rows already tried several times go last. The old
                // order was fixed across passes, so a document that never
                // succeeded was always the first one opened and the pass ended
                // on it again while the rest of the library waited forever.
                .sortedWith(
                    compareBy(
                        { sync.pendingAttempts[it.path] ?: 0 },
                        { existing[it.path] == null },
                        { -it.lastModified },
                    )
                )

            var processed = 0
            phase = Phase.READING
            // Free space is read once: it does not move enough during one pass
            // to matter, and a StatFs call every 64 files would be pure waste.
            val budget = computeBudget(ctx)
            budgetBytes = budget
            publish(my, force = true)
            var chars = 0L
            // Documents the database actually accepted. A pass whose writes all
            // fail must not end as "done": that is a finished index with no
            // content, and every search after it comes back empty.
            var writtenDocs = 0
            val failed = ArrayList<String>()
            // Crash breadcrumbs are charged to the durable state table before
            // the candidate set is reconciled (see above), so no per-device
            // path blacklist is needed here any more.

            com.nextfile.manager.util.DiagLog.line(
                "CANDIDATES total=" + candidates.size + " pending=" + todo.size
            )
            for (c in todo) {
                if (stop(my)) return
                currentPath = c.path
                // Budget is checked against what is really on disk, not only
                // against the character count: the same 100 M characters are
                // ~100 MB of ASCII but ~300 MB of Chinese, and the number the
                // page shows the user is a byte size anyway. Checked every 64
                // files, which is the cheapest interval that still reacts long
                // before a pass overshoots by a whole file batch.
                var full = chars >= MAX_TOTAL_CHARS
                if (!full && (processed and 63) == 0) {
                    full = TextIndexDb.diskBytes(ctx) >= budget
                }
                if (full) {
                    capacityHit = true
                    capacitySkipped = todo.size - processed
                    // The remaining rows stay PENDING: storage pressure can
                    // change, it is not a property of those documents.
                    break
                }
                val f = File(c.path)
                processed++
                rawCurrent = c.name
                // Breadcrumb for the crash record: if the process dies while
                // this document is open, the durable state table still says
                // PENDING and the next pass picks it up.
                com.nextfile.manager.util.CrashLog.context = "index|READING|" + c.path
                com.nextfile.manager.util.CrashLog.markReading(c.path)
                com.nextfile.manager.util.DiagLog.line(
                    "PARSE " + c.path + " | " + c.size + " B | " + c.name
                )
                // One size rule for PDF. The parser refuses anything above 8 MB
                // while the candidate query allowed 12 MB, so those files used
                // to be counted as "no text" with no explanation at all.
                if (f.extension.equals("pdf", ignoreCase = true) &&
                    c.size > com.nextfile.manager.util.PdfText.MAX_BYTES.toLong()
                ) {
                    TextIndexDb.markState(
                        ctx, c.path, TextIndexDb.ST_TOO_LARGE, "PDF_OVER_8MB", 0
                    )
                    errorSkipped++
                    errorName = c.name
                    rawDone++
                    publish(my)
                    continue
                }
                // A truncated or mislabelled document is the usual trigger for
                // a native / LMK death. One 8-byte read keeps such a file out
                // of the parsers entirely.
                if (!headerLooksRight(f, c.name)) {
                    TextIndexDb.markState(ctx, c.path, TextIndexDb.ST_FAILED, "BAD_HEADER", 1)
                    errorSkipped++
                    errorName = c.name
                    rawDone++
                    publish(my)
                    continue
                }
                // True only when the file was never opened: its existing body
                // still matches the file on disk and must be kept.
                var refusedForHeap = false
                var stillPending = false
                val body = try {
                    val extract = TextExtract.readTimed(
                        f, TextIndexDb.MAX_FILE_BYTES, timeoutOf(f)
                    )
                    // 1.39.10: a cancel interrupts task.get() and readTimed
                    // answers Memory (PENDING). Writing any terminal state for
                    // a document that was never read would make it invisible
                    // for good, so leave before the state table is touched.
                    if (stop(my)) return
                    when (extract) {
                        is TextExtract.ExtractResult.Ok -> extract.body
                        TextExtract.ExtractResult.Timeout -> {
                            TextIndexDb.markState(ctx, c.path, TextIndexDb.ST_FAILED, "TIMEOUT", 1)
                            errorSkipped++
                            errorName = c.name
                            null
                        }
                        TextExtract.ExtractResult.Memory -> {
                            com.nextfile.manager.util.DiagLog.line("MEMORY-SKIP " + c.path)
                            // 1.39.15: still a device property on the first
                            // tries, but bounded. An unconditional PENDING
                            // meant a document the guard always refuses was
                            // re-opened at the head of every pass forever: the
                            // build "finished" with the same debt and the user
                            // could not get past that file.
                            // The document was never opened, so its old body is
                            // still the right one either way.
                            refusedForHeap = true
                            val gaveUp = TextIndexDb.noteMemorySkip(ctx, c.path)
                            if (gaveUp) {
                                errorSkipped++
                                errorName = c.name
                            } else {
                                memorySkipped++
                                stillPending = true
                            }
                            null
                        }
                        TextExtract.ExtractResult.None -> {
                            TextIndexDb.markState(
                                ctx, c.path, TextIndexDb.ST_NO_TEXT, "NO_TEXT", 0
                            )
                            if (isDocument(c.name)) noText++
                            null
                        }
                    }
                } catch (e: Throwable) {
                    TextIndexDb.markState(ctx, c.path, TextIndexDb.ST_FAILED, "EXCEPTION", 1)
                    errorSkipped++
                    errorName = c.name
                    null
                }
                if (body == null) {
                    // Unreadable or turned binary: do not keep a body that no
                    // longer matches the file on disk. A document the heap
                    // refused was never read at all, so its old body is still
                    // the right one.
                    if (!refusedForHeap && existing.containsKey(c.path)) failed.add(c.path)
                } else {
                    // Body and OK state in one transaction. A kill before the
                    // commit leaves PENDING, a kill after it leaves OK: there is
                    // no half-written document and no way to lose the truth.
                    val row = TextIndexDb.DocRow(
                        path = c.path,
                        name = c.name,
                        // File size, not body length: the incremental update
                        // compares this against the index.
                        size = f.length(),
                        mtime = f.lastModified(),
                        body = body,
                    )
                    if (TextIndexDb.commitDoc(ctx, row)) {
                        chars += body.length
                        writtenDocs++
                    } else {
                        TextIndexDb.markState(ctx, c.path, TextIndexDb.ST_FAILED, "DB_WRITE", 1)
                        errorSkipped++
                        errorName = c.name
                    }
                }
                // A large rich document leaves its byte array, its String and
                // inflated page buffers behind. A folder of 5 MB PDFs parsed
                // back to back overlapped those peaks until LMK reclaimed the
                // process with no Java exception to catch. Hand the garbage
                // back before the next document is opened; small files never
                // allocate enough to need this, and a refusal is still only a
                // skip for this pass (ExtractResult.Memory stores no bad key).
                if (c.size > 1024L * 1024) {
                    val ext = c.name.substringAfterLast('.', "").lowercase()
                    if (ext == "pdf" || ext == "docx" || ext == "epub" ||
                        ext == "pptx" || ext == "xlsx" || ext == "odt"
                    ) {
                        System.gc()
                        Thread.yield()
                    }
                }
                if (!stillPending) rawDone++
                publish(my)
            }
            currentPath = ""
            if (stop(my)) return
            // Text was read but not one row was accepted: the database refused
            // every batch (full disk, a corrupt table). That is a failed build,
            // not a finished one — and it is otherwise completely silent,
            // because `insertAll` cannot do anything but swallow the error.
            // `chars > 0` keeps "every candidate turned out to be unreadable"
            // (nothing to write, which is a normal outcome) out of this branch.
            if (chars > 0 && writtenDocs == 0) {
                writeFailed = true
                phase = Phase.IDLE
                return
            }
            // Same chunking as the pruning pass: a long list of unreadable
            // files used to run as one unbounded transaction.
            var at = 0
            while (at < failed.size) {
                if (stop(my)) return
                val end = minOf(at + DELETE_CHUNK, failed.size)
                TextIndexDb.deleteMany(ctx, failed.subList(at, end))
                at = end
            }
            // Do not stamp the build time when there was nothing to work with
            // (no storage permission yet, or the file index was still empty):
            // otherwise the automatic refresh would sit idle for 24 h after the
            // user grants access.
            if (candidates.isNotEmpty()) {
                Preferences.markFullTextIndexTime(ctx)
                Preferences.setFullTextScope(ctx, FT_SCOPE_VERSION)
            }
            val left = TextIndexDb.statePendingCount(ctx)
            phase = Phase.DONE
            com.nextfile.manager.util.DiagLog.line("DONE pending=" + left)
            // Complete means the durable table owes nothing, not "a worker
            // reached the end of its list". A device that ran out of memory
            // leaves PENDING rows behind and simply picks them up later.
            completed = left == 0
            if (completed) {
                com.nextfile.manager.util.CrashLog.clear(ctx)
            }
        } catch (e: Throwable) {
            // OutOfMemoryError on a hostile document is a real possibility and
            // must cost one build, not the process.
            completed = false
            com.nextfile.manager.util.DiagLog.line("EXCEPTION " + e.javaClass.name)
            // 1.39.15: if the failure happened while one document was open,
            // charge it to that row. Otherwise it stays PENDING and the next
            // pass starts on the very same file, reproduces the same failure
            // and ends again. A cancel must never write a terminal state.
            if (!stop(my) && currentPath.isNotEmpty()) {
                try {
                    TextIndexDb.markState(
                        ctx, currentPath, TextIndexDb.ST_FAILED, "EXCEPTION", 1
                    )
                } catch (_: Throwable) {
                    // An OutOfMemoryError is not an Exception; a second one
                    // here must not escape the catch block.
                }
            }
        } finally {
            com.nextfile.manager.util.DiagLog.line("FINALLY completed=" + completed)
            if (activeToken == my) {
                // 1.39.17: only the run that still owns the token may clear the
                // marker. An abandoned worker waking up later used to wipe the
                // marker of the run that replaced it.
                com.nextfile.manager.util.CrashLog.context = ""
                // A clean exit (done, cancelled or caught) is not a death: drop the
                // marker. Only a process killed outright leaves it on disk for the
                // next pass to consume.
                com.nextfile.manager.util.CrashLog.clearReading()
                activeToken = 0
                running = false
                rawCurrent = ""
                // Always the durable numbers: cancelling, crashing or being
                // killed must not make the progress bar jump back to zero.
                done = rawDone
                total = rawTotal
                // The build is no longer in flight: an interrupted one must not
                // be treated as "pending" on the next launch. A cancelled build
                // ends here too, which is what keeps it from restarting itself.
                appCtx?.let { Preferences.setFullTextPending(it, false) }
                onProgress?.invoke(done, total, Phase.IDLE)
                // Only clear our own handle: an abandoned worker must not wipe
                // the reference of the run that replaced it.
                workerThread = null
                current = ""
                // Written last on purpose: a cancel() racing with this cleanup
                // writes CANCELLING, and the final word must be IDLE.
                phase = Phase.IDLE
                publishState(true)
            }
            // Released even for an abandoned worker: this lock belongs to the
            // run, not to the published state.
            releaseCpuLock()
        }
    }

    /**
     * Writes one batch.
     *
     * The database now blames a single row instead of rolling the batch back
     * (see [TextIndexDb.insertAll]), so no retry loop is needed here: the
     * callback names the offender, the batch keeps its good rows and the pass
     * keeps going.
     */
    private fun writeBatch(
        ctx: Context,
        batch: MutableList<TextIndexDb.DocRow>,
        onFailed: (TextIndexDb.DocRow) -> Unit,
    ): Int {
        if (batch.isEmpty()) return 0
        val written = TextIndexDb.insertAll(ctx, batch, onFailed)
        batch.clear()
        return written
    }

    /** Identity of a document *version*: editing the file changes the mtime. */
    private fun badKey(path: String, mtime: Long, size: Long) = "$path|$mtime|$size"

    /**
     * Cheap structural gate before a document reaches a parser.
     *
     * Rich formats are the only ones that pull large buffers into the process;
     * a truncated or mislabelled one is exactly the kind of file that used to
     * kill it. Plain text is left to readPlain, which has its own size limit.
     */
    private fun headerLooksRight(f: File, name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        val pdf = ext == "pdf"
        val zip = ext == "docx" || ext == "epub" || ext == "pptx" ||
            ext == "xlsx" || ext == "odt"
        if (!pdf && !zip) return true
        if (!f.isFile || f.length() < 5) return false
        return try {
            val b = ByteArray(8)
            val n = java.io.FileInputStream(f).use { it.read(b) }
            if (n < 4) false
            else if (pdf) n >= 5 && b[0].toInt() == 0x25 && b[1].toInt() == 0x50 &&
                b[2].toInt() == 0x44 && b[3].toInt() == 0x46 && b[4].toInt() == 0x2D
            else b[0].toInt() == 0x50 && b[1].toInt() == 0x4B &&
                b[2].toInt() == 0x03 && b[3].toInt() == 0x04
        } catch (_: Throwable) {
            false
        }
    }

    /** True when this worker must stop: cancelled, or replaced by a newer one. */
    private fun stop(my: Int): Boolean = cancelRequested || activeToken != my

    // ---- Wake lock (see acquireCpuLock) ----

    @Volatile
    private var cpuLock: android.os.PowerManager.WakeLock? = null

    private fun acquireCpuLock(ctx: Context) {
        if (cpuLock != null) return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            cpuLock = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "NextFile:textIndexWorker",
            ).apply {
                setReferenceCounted(false)
                // Bounded: a build that somehow never ends must not hold the
                // CPU awake indefinitely.
                acquire(3 * 60 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseCpuLock() {
        try {
            cpuLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        cpuLock = null
    }

    /** True if a path may be indexed at all (system/vendor trees are skipped). */
    private fun indexablePath(path: String): Boolean =
        !(path.contains("/Android/data/") || path.contains("/Android/obb/") ||
            path.contains("/.git/") || path.contains("/node_modules/") ||
            path.contains("/NextFile/RecycleBin/"))

    /**
     * Publishes the counters to Compose state and to the notification.
     *
     * Both are throttled, and for different reasons. Writing Compose state from
     * a worker thread is fine per write, but the loop runs over tens of
     * thousands of files: publishing every one of them kept the main thread
     * recomposing continuously, which is one of the ways the page looked frozen
     * while indexing. The notification is a binder round-trip, so it ticks even
     * slower.
     */
    /**
     * Mirrors the whole in-memory state into the file the UI process polls.
     * Called before the UI tick throttle so a long parse still leaves a fresh
     * heartbeat; IndexState applies its own cheap write throttle.
     */
    private fun publishState(force: Boolean = false) {
        val ctx = appCtx ?: return
        IndexState.publish(
            ctx,
            IndexState.State(
                running = running,
                done = done,
                total = total,
                phase = phase.name,
                capacityHit = capacityHit,
                capacitySkipped = capacitySkipped,
                errorSkipped = errorSkipped,
                errorName = errorName,
                noText = noText,
                memorySkipped = memorySkipped,
                notReady = notReady,
                writeFailed = writeFailed,
                budgetBytes = budgetBytes,
                current = current,
            ),
            force,
        )
    }

    private fun publish(my: Int, force: Boolean = false) {
        if (activeToken != my) return
        lastProgressAt = android.os.SystemClock.elapsedRealtime()
        publishState(force)
        val now = System.nanoTime()
        if (!force && now - lastPublish < UI_TICK_NS) return
        lastPublish = now
        if (done != rawDone) done = rawDone
        if (total != rawTotal) total = rawTotal
        if (current != rawCurrent) current = rawCurrent
        // The notification is fed from the same snapshot as the page, on the
        // same tick, and only redrawn when something visible changed. It used to
        // keep a separate 800 ms clock and read the raw counters directly, so
        // the shade and the search page showed different numbers for the whole
        // build, and a phase change could reach the shade before the page.
        val p = phase
        if (force || done != notedDone || total != notedTotal ||
            p != notedPhase || current != notedCurrent
        ) {
            notedDone = done
            notedTotal = total
            notedPhase = p
            notedCurrent = current
            onProgress?.invoke(done, total, p)
        }
    }

    /** Timestamp of the last Compose-state publish (see [publish]). */
    @Volatile
    private var lastPublish = 0L

    /** `elapsedRealtime` of the last sign of life, for [startStallWatch]. */
    @Volatile
    private var lastProgressAt = 0L

    // Last snapshot pushed to the shade. Compared on every tick so the
    // notification and the page can never disagree, and so a redraw only costs
    // anything when the numbers or the phase actually moved.
    private var notedDone = -1
    private var notedTotal = -1
    private var notedPhase: Phase? = null
    private var notedCurrent = ""

    private fun limitOf(f: File): Long = when (f.extension.lowercase()) {
        "pdf", "docx", "epub", "pptx", "xlsx", "odt" -> TextIndexDb.MAX_DOC_BYTES
        else -> TextIndexDb.MAX_FILE_BYTES.toLong()
    }

    /**
     * Characters staged before a write transaction.
     *
     * It used to be 4 M characters (≈12 MB of text), which turned into a
     * multi-second uninterruptible transaction on a slow device: the progress
     * bar froze and a cancel request could not be honoured until the write
     * finished. 800 k still amortises the transaction cost while keeping each
     * write sub-second.
     */
    private const val FT_BATCH_CHARS = 800_000L

    /** Hard cap on rows per transaction, so tiny files still flush often. */
    private const val FT_BATCH_FILES = 32

    /** Rows deleted per transaction while pruning the index. */
    private const val DELETE_CHUNK = 200

    /**
     * How long a build waits for the storage scan on a cold start.
     *
     * Was 8 s, which on a library of tens of thousands of files lands in the
     * middle of the first scan: the pass then indexed whatever rows existed at
     * that instant — often none — and finished with an empty table.
     */
    private const val FILE_INDEX_WAIT_MS = 90_000L

    /**
     * How long one document may take before it is abandoned.
     *
     * Kept here rather than inline so the number sits next to the other budget
     * constants. It matters because a file that never returns is invisible to a
     * try/catch: every pass stopped at the same counter (3188 for one user) even
     * after per-file error tolerance was added.
     */
    private const val PARSE_TIMEOUT_MS = 25_000L

    /**
     * Deadline for a rich document (pdf / docx / epub).
     *
     * A text file's cost is its size, but a document's cost is its *object
     * graph*: a 10 MB PDF with tens of thousands of objects takes far longer
     * than a 10 MB .txt. Twenty-five seconds was measured against a 12 MB
     * dense-text PDF and is simply not enough for a book with a big font
     * table, so those files were timed out and then blacklisted — the content
     * stayed unsearchable forever even though the parser was working, just
     * slowly. Only the rich formats get the wider window; plain text keeps the
     * short one so a dying SD card still cannot park the build.
     */
    private const val DOC_PARSE_TIMEOUT_MS = 60_000L

    private fun timeoutOf(f: File): Long = when (f.extension.lowercase()) {
        "pdf", "docx", "epub", "pptx", "xlsx", "odt" -> DOC_PARSE_TIMEOUT_MS
        else -> PARSE_TIMEOUT_MS
    }

    /** True for the rich formats that may legitimately contain no text layer. */
    private fun isDocument(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in
            setOf("pdf", "docx", "epub", "pptx", "xlsx", "odt")

    /** How often [startStallWatch] looks at the heartbeat. */
    private const val STALL_POLL_MS = 30_000L

    /**
     * No progress for this long means the worker is not coming back by itself
     * (the screen-off case). Was 10 minutes, which is how long a wedged parse
     * kept the page in "indexing" after Cancel. Three minutes is still well
     * beyond any single file parse (60 s) or write transaction, and the cold
     * scan wait now publishes a heartbeat, so it cannot false-positive.
     */
    private const val STALL_TIMEOUT_MS = 3 * 60_000L

    /**
     * Bump when the indexed format set changes.
     *
     * 2: pdf / docx / epub.
     * 5: the disk budget became free-space based (was a fixed 512 MB) and a
     * rebuild now really frees the old file. Raising this makes every device
     * top its index up on the next visit, which is what pulls in the documents
     * that the old cap had silently dropped.
     * 6: pptx / xlsx / odt. Without the bump those files would stay invisible
     * until the daily refresh, and a device whose index is already complete
     * would never notice a new format exists.
     */
    const val FT_SCOPE_VERSION = 6

    /**
     * Progress refresh interval (250 ms), driving the page *and* the
     * notification.
     *
     * These used to run on two clocks (250 ms for Compose, 800 ms for the
     * shade), so the two could sit on different numbers for a whole build. One
     * tick now feeds both; a notification redraw is skipped when nothing
     * visible changed, which keeps the IPC cost below what the old 800 ms clock
     * spent anyway.
     */
    private const val UI_TICK_NS = 250_000_000L

    /**
     * Per-pass guard on the *extracted* text.
     *
     * Second line of defence only: the disk budget below is the real ceiling.
     * The counter restarts on every pass, so it is scaled together with
     * [MAX_DB_BYTES]: 3 G characters is roughly a 750 MB–3.7 GB database
     * depending on the language, i.e. it no longer cuts a full rebuild short
     * long before the 10 GB byte budget is reached.
     */
    private const val MAX_TOTAL_CHARS = 3_000_000_000L

    /**
     * Upper bound on `text_index.db` (+ WAL), whatever the device offers.
     *
     * Was 512 MB, which a real library of a few thousand documents already
     * fills: the build then stopped for good and every rebuild stopped again
     * immediately, because a rebuilt database keeps its old file size. Raised
     * to 10 GB so a large library is no longer cut off by the ceiling; chunk
     * scans get slower, which is the accepted trade-off for keeping every
     * document searchable. Free space still wins: [computeBudget] never offers
     * more than the device can spare.
     */
    private const val MAX_DB_BYTES = 10L * 1024 * 1024 * 1024

    /**
     * Space that must stay free no matter how large the index wants to grow.
     *
     * The index is derived data: it must never be the reason the phone cannot
     * take a photo or install an update.
     */
    private const val DISK_RESERVE_BYTES = 2L * 1024 * 1024 * 1024

    /** Floor for the budget, so a nearly full device still indexes something. */
    private const val MIN_DB_BYTES = 256L * 1024 * 1024

    /**
     * Bytes the index may occupy on this device right now.
     *
     * Free space minus [DISK_RESERVE_BYTES], capped at [MAX_DB_BYTES]. When the
     * device is already below the reserve, half of what is left is offered
     * instead of refusing to index at all.
     */
    private fun computeBudget(ctx: Context): Long {
        val free = try {
            android.os.StatFs(ctx.filesDir.path).availableBytes
        } catch (_: Throwable) {
            return MAX_DB_BYTES
        }
        val leave = free - DISK_RESERVE_BYTES
        val allow = if (leave < MIN_DB_BYTES) free / 2 else leave
        return allow.coerceIn(MIN_DB_BYTES, MAX_DB_BYTES)
    }

    /**
     * Live ceiling for the settings page. The persisted worker snapshot can
     * still carry the budget of an older build (for example right after the
     * cap was raised); printing it verbatim would show a stale limit until the
     * next indexing pass happens to run.
     */
    fun currentBudget(ctx: Context): Long = computeBudget(ctx)
}
