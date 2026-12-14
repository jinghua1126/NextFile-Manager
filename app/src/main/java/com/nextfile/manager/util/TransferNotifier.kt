package com.nextfile.manager.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.nextfile.manager.MainActivity
import com.nextfile.manager.R

/**
 * One notification that mirrors the transfer currently in flight.
 *
 * Downloads (SMB / WebDAV / FTP) and LocalSend transfers used to report only
 * inside the app: the moment the user switched away — which is exactly what
 * people do with a large transfer — there was no way to tell whether it was
 * still running, how far along it was, or which file it was on. This posts a
 * single low-priority card with a real progress bar (bytes done / bytes total)
 * and the file name, updated at most [TICK_MS] apart.
 *
 * Not a foreground service: transfers are short enough, and the build index
 * already owns the one FGS this app declares. On Android 13+ the card only
 * appears when POST_NOTIFICATIONS was granted (the content-search page asks for
 * it once); otherwise every call here is a silent no-op.
 */
object TransferNotifier {

    private const val CHANNEL_ID = "file_transfer"
    private const val NOTIF_ID = 0x4E49

    /** Binder IPC is not free and a 2 GB transfer ticks thousands of times. */
    private const val TICK_MS = 500L

    @Volatile
    private var visible = false

    @Volatile
    private var lastPost = 0L

    /** A transfer starts: post immediately so the card appears before the wait. */
    fun start(ctx: Context, title: String, name: String, total: Long) {
        visible = true
        lastPost = 0L
        post(ctx, title, name, 0L, total, ongoing = true)
    }

    /**
     * Reports progress. Also acts as a start: some callers (the batch copy /
     * move loop) only learn the file name once bytes start moving, so a
     * separate [start] would have to repeat the same arguments.
     */
    fun progress(ctx: Context, title: String, name: String, done: Long, total: Long) {
        if (!visible) {
            start(ctx, title, name, total)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastPost < TICK_MS) return
        lastPost = now
        post(ctx, title, name, done, total, ongoing = true)
    }

    /**
     * Removes the card. Called on success, failure and cancel alike: the app's
     * own transfer panel and toast already say what happened, and a stack of
     * "finished" cards is noise.
     */
    fun finish(ctx: Context) {
        visible = false
        try {
            val nm = ctx.applicationContext.getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    private fun post(
        ctx: Context,
        title: String,
        name: String,
        done: Long,
        total: Long,
        ongoing: Boolean,
    ) {
        val app = ctx.applicationContext
        val nm = try {
            app.getSystemService(NotificationManager::class.java)
        } catch (_: Exception) {
            null
        } ?: return
        // Posting into a disabled channel or without the runtime permission
        // would just throw or be dropped; skip the work.
        if (!nm.areNotificationsEnabled()) return
        ensureChannel(app, nm)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(app, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(app)
        }
        val sizeText = if (total > 0) {
            "${Formats.size(done)} / ${Formats.size(total)}"
        } else {
            Formats.size(done)
        }
        builder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(name)
            .setSubText(sizeText)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    app, 0, Intent(app, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        if (total > 0) {
            val pct = (done * 100 / total).coerceIn(0, 100).toInt()
            builder.setProgress(100, pct, false)
        } else {
            // Size unknown (a remote upload never announces it): indeterminate
            // beats a bar stuck at 0 %.
            builder.setProgress(0, 0, true)
        }
        try {
            nm.notify(NOTIF_ID, builder.build())
        } catch (_: Exception) {
        }
    }

    private fun ensureChannel(ctx: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            ctx.getString(R.string.transfer_notif_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }
}
