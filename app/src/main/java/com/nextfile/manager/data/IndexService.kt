package com.nextfile.manager.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.nextfile.manager.MainActivity
import com.nextfile.manager.R

/**
 * Foreground service that keeps the text index build alive.
 *
 * Without it the build died in two ways whenever the screen turned off: the
 * CPU suspended the worker thread (progress frozen until the screen came back)
 * and the process became `cached`, which made it a prime target for the low
 * memory killer. A foreground service raises the process priority, and the
 * partial wake lock keeps the CPU running; the notification doubles as a
 * progress display while the user is elsewhere.
 */
class IndexService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var worker: Thread? = null

    /** Identifies the current worker so a stale one cannot stop the service. */
    private var runId = 0

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Commands from the UI process: only the owner of the worker can stop
        // it, because TextIndexer is a per-process singleton now.
        when (intent?.action) {
            ACTION_CANCEL -> {
                // 1.39.10: cancel() releases the published state in the same
                // call, so TextIndexer.running is already false here and
                // onDestroy can no longer write pending=true behind our back.
                // The old "let the worker's finally stop the service" rule
                // only applied while running stayed true; with a wedged worker
                // it left the service alive and the page stuck.
                TextIndexer.cancel()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FORCE_STOP -> {
                TextIndexer.abandon()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // A second start request while a worker is alive would spawn a thread
        // that returns immediately from runNow and then releases the first
        // one's wake lock; ignore it. An *abandoned* worker still counts as
        // alive but no longer owns the state, so that case starts a fresh run
        // instead of silently ignoring the user's tap.
        //
        // The early return still has to promote the service: a start issued
        // through startForegroundService that never reaches startForeground
        // makes the platform kill the process ("did not then call
        // Service.startForeground"), and that happens to be a build in flight.
        if (worker?.isAlive == true && TextIndexer.running) {
            try {
                startForegroundCompat(
                    buildNotification(
                        TextIndexer.done, TextIndexer.total, TextIndexer.phase,
                    )
                )
            } catch (_: Exception) {
            }
            return START_NOT_STICKY
        }
        val rebuild = intent?.getBooleanExtra(EXTRA_REBUILD, false) ?: false
        val nm = getSystemService(NotificationManager::class.java)
        // Must reach startForeground within five seconds of the start request.
        try {
            startForegroundCompat(buildNotification(0, 0, TextIndexer.Phase.PREPARING))
        } catch (e: Exception) {
            // Foreground start refused (rare, e.g. restricted background):
            // build on a plain thread so the action still has an effect.
            TextIndexer.onProgress = null
            stopSelf()
            TextIndexer.startWithoutService(applicationContext, rebuild)
            return START_NOT_STICKY
        }
        acquireWakeLock()
        TextIndexer.onProgress = { done, total, phase ->
            try {
                // IDLE is the "build over" signal: remove the card instead of
                // drawing an empty "准备中" one.
                if (phase == TextIndexer.Phase.IDLE) {
                    nm.cancel(NOTIF_ID)
                } else {
                    nm.notify(NOTIF_ID, buildNotification(done, total, phase))
                }
            } catch (_: Exception) {
            }
        }
        // Used when a stuck build is abandoned: the card must disappear even
        // though the worker thread has not returned yet.
        TextIndexer.onDismiss = {
            mainHandler.post {
                try {
                    stopForegroundCompat()
                } catch (_: Exception) {
                }
            }
        }
        val myRun = ++runId
        worker = Thread({
            try {
                TextIndexer.runNow(applicationContext, rebuild)
            } finally {
                // Only the run that is still current may tear the service
                // down: an abandoned worker finishing late must not remove the
                // notification or stop the service of the run that replaced it.
                if (myRun == runId) {
                    TextIndexer.onProgress = null
                    TextIndexer.onDismiss = null
                    releaseWakeLock()
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }, "text-index").apply {
            priority = Thread.MIN_PRIORITY
            start()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        // The system can stop a foreground service (FGS limits, a ROM's own
        // policy, a task swipe) without killing the process. The worker thread
        // then keeps running with no wake lock, which is exactly the state that
        // looks like "索引在锁屏后卡住了": mark the build as pending so the
        // next visit to the content page resumes it instead of trusting a
        // half-written index for the next 24 hours.
        if (worker?.isAlive == true && TextIndexer.running) {
            Preferences.setFullTextPending(applicationContext, true)
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------- notification

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    /** Drops the progress card while keeping the service itself alive. */
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun buildNotification(done: Int, total: Int, phase: TextIndexer.Phase): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        // Title names the job, body says what it is doing right now, and the
        // current file goes to the sub-text. The title used to be
        // "正在更新全文索引" *and* the body "正在更新索引 3188 / 12000", so the
        // shade showed the same sentence twice.
        val title = getString(R.string.ft_notif_title)
        val body = when (phase) {
            TextIndexer.Phase.CLEANING -> getString(R.string.ft_phase_cleaning)
            TextIndexer.Phase.COMPARING -> getString(R.string.ft_phase_comparing)
            TextIndexer.Phase.CANCELLING -> getString(R.string.ft_phase_cancelling)
            TextIndexer.Phase.READING ->
                if (total > 0) getString(R.string.ft_notif_body_reading, done, total)
                else getString(R.string.ft_phase_comparing)
            else -> getString(R.string.ft_index_preparing)
        }
        val currentName = TextIndexer.current
        builder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        if (currentName.isNotEmpty() && phase != TextIndexer.Phase.IDLE) {
            builder.setSubText(currentName)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setColorized(false)
        }
        if (total > 0) {
            builder.setProgress(100, (done * 100 / total).coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.ft_notif_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    // --------------------------------------------------------------- wake lock

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NextFile:textIndex").apply {
                setReferenceCounted(false)
                // Bounded so a stuck build cannot drain the battery forever;
                // the worker finishes long before this in practice. Long enough
                // for a first build over tens of thousands of files, which the
                // old 30-minute cap could cut in half on a slow device.
                acquire(3 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    companion object {
        const val EXTRA_REBUILD = "rebuild"
        const val ACTION_CANCEL = "com.nextfile.manager.index.CANCEL"
        const val ACTION_FORCE_STOP = "com.nextfile.manager.index.FORCE_STOP"

        private const val CHANNEL_ID = "text_index"
        private const val NOTIF_ID = 0x4E46

        /**
         * Starts the build in `:index`. The old `TextIndexer.running` guard
         * read the UI process's copy of the singleton and was always false
         * after the split; the durable state file is process-independent.
         */
        fun start(ctx: Context, rebuild: Boolean): Boolean {
            val app = ctx.applicationContext
            if (IndexState.isRunning(app)) return false
            val intent = Intent(app, IndexService::class.java)
                .putExtra(EXTRA_REBUILD, rebuild)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
                true
            } catch (e: Exception) {
                // Never fall back to a thread in the *calling* process: every
                // parse must stay inside :index or a hostile PDF takes the UI
                // down with it. The service has its own in-process fallback
                // when startForeground itself is refused (see onStartCommand).
                false
            }
        }

        /** Stop / abandon requests are delivered as intents, not in-memory calls. */
        fun command(ctx: Context, action: String) {
            val app = ctx.applicationContext
            // 1.39.10: a STOP request must never depend on the worker's
            // heartbeat. A build wedged inside one file stops publishing it,
            // and isRunning() goes false after 120 s — exactly when the user
            // reaches for Cancel. Dropping the intent left the page in
            // "indexing" until the 10-minute stall fallback. Sending it is
            // cheap and harmless when no worker is alive: the handler no-ops
            // and stops the service again.
            val isStop = action == ACTION_CANCEL || action == ACTION_FORCE_STOP
            if (!isStop && !IndexState.isRunning(app)) return
            try {
                app.startService(Intent(app, IndexService::class.java).setAction(action))
            } catch (_: Exception) {
            }
        }
    }
}
