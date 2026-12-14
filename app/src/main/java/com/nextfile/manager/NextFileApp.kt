package com.nextfile.manager

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import com.nextfile.manager.data.FileIndexDb
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.util.LocaleManager
import java.util.concurrent.atomic.AtomicBoolean

class NextFileApp : Application(), coil.ImageLoaderFactory {

    /**
     * The loader Coil builds for `AsyncImage` when no loader is passed.
     *
     * Declared here so the animated decoders are registered once for the whole
     * process: a GIF only animates if the loader that reads it has the decoder,
     * and most call sites just say `AsyncImage(model = ...)`.
     */
    override fun newImageLoader(): coil.ImageLoader =
        com.nextfile.manager.util.AnimatedImages.defaultLoader(this)

    override fun attachBaseContext(base: Context) {
        val indexProcess = isIndexProcess()
        // startup-trace.txt is a single file rewritten on flush; letting the
        // worker process write it would overwrite the UI process's timeline.
        if (!indexProcess) {
            com.nextfile.manager.util.StartupTrace.attach(base)
            com.nextfile.manager.util.StartupTrace.mark("attach")
        }
        // The worker has no UI, but its foreground notification is user-facing
        // text: keep the app's chosen locale so the card is not in the wrong
        // language on devices set to another one.
        super.attachBaseContext(LocaleManager.applyLocale(base))
        if (!indexProcess) com.nextfile.manager.util.StartupTrace.mark("locale")
    }

    override fun onCreate() {
        val indexProcess = isIndexProcess()
        if (!indexProcess) com.nextfile.manager.util.StartupTrace.mark("app-oncreate")
        super.onCreate()
        // Both processes need the crash handler: :index writes the reading
        // marker through CrashLog, and a Java exception there still deserves a
        // last-crash.txt. AppCtx is a plain Context holder used by singletons.
        com.nextfile.manager.util.CrashLog.attach(this)
        com.nextfile.manager.util.AppCtx.attach(this)
        if (indexProcess) {
            // Nothing else. No locale, no Coil loader registration, no
            // fingerprint lock, no SharedPreferences migration, no full
            // filesystem walk, no startup trace, no watchdog. The worker only
            // parses documents and writes the index.
            return
        }
        com.nextfile.manager.util.StartupTrace.attach(this)
        com.nextfile.manager.util.StartupTrace.mark("app-super")
        // Sockets-only singletons (LocalSend) have no Context of their own and
        // need one to turn a failure into a localised message.
        // Fingerprint lock: tracks background time and seeds the lock state
        // before the first Activity composes anything.
        com.nextfile.manager.security.AppLock.attach(this)
        // Lets the watchdog append to index-trace.txt without starting a pass
        // (DiagLog.begin is owned by the worker).
        com.nextfile.manager.util.DiagLog.attach(this)
        // The UI process is the only one that survives a worker's death.
        com.nextfile.manager.data.IndexWatchdog.start(this)

        // Startup IO used to start right here, on two daemon threads, while the
        // main thread was parsing the whole SharedPreferences XML for the
        // launch-window colour and constructing the ViewModel. A stale file
        // index makes ensureReady() kick off a full recursive filesystem walk,
        // so three threads competed for the same flash storage and the same
        // prefs monitor before the first frame: the flat launch window then sat
        // on screen for seconds. Clearing app data made it fast again, which is
        // the giveaway. Deferring is safe — every search, category and index
        // pass calls FileIndexDb.ensureReady() itself.
        val app = applicationContext
        val work = Runnable {
            if (deferredStarted.compareAndSet(false, true)) startDeferredWork(app)
        }
        deferredWork = work
        // Absolute safety net: the job must still run when no frame is ever
        // produced (started from a service/receiver, or the screen turns off
        // immediately). Network passwords must not stay in plaintext just
        // because that migration was waiting for a frame.
        mainHandler.postDelayed(work, STARTUP_FALLBACK_MS)
    }

    companion object {
        private const val STARTUP_FALLBACK_MS = 5_000L

        /**
         * `Application` is created once per process. The index worker runs in
         * `:index`, so its copy must skip every UI-only initialisation.
         * `/proc/self/cmdline` is the pre-P fallback and needs no permission.
         */
        private fun isIndexProcess(): Boolean = try {
            val name = if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.app.Application.getProcessName()
            } else {
                val raw = java.io.File("/proc/self/cmdline").readBytes()
                val end = raw.indexOf(0.toByte()).let { if (it < 0) raw.size else it }
                String(raw, 0, end, Charsets.UTF_8)
            }
            name?.endsWith(":index") == true
        } catch (_: Throwable) {
            false
        }

        private val deferredStarted = AtomicBoolean(false)

        @Volatile
        private var deferredWork: Runnable? = null

        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        /**
         * Called by [MainActivity] right after `setContent`. Two frame
         * callbacks are used because the first fires *before* the frame is
         * drawn; only the second means a frame has actually been presented.
         * The delayed fallback is cancelled at that point.
         */
        fun afterFirstFrame() {
            val work = deferredWork ?: return
            val ch = Choreographer.getInstance()
            ch.postFrameCallback {
                ch.postFrameCallback {
                    if (deferredWork === work) deferredWork = null
                    mainHandler.removeCallbacks(work)
                    work.run()
                }
            }
        }

        /** One thread, not two: both jobs touch the same SharedPreferences. */
        private fun startDeferredWork(app: Context) {
            com.nextfile.manager.util.StartupTrace.mark("deferred-io")
            com.nextfile.manager.util.StartupTrace.flush()
            Thread {
                try {
                    // Remember any document that killed a previous process,
                    // before any build can be started from this one.
                    com.nextfile.manager.data.TextIndexer.rememberInterrupted(app)
                    // Network passwords used to be stored in plain text;
                    // rewrite them in sealed form (device-bound Keystore key)
                    // before anything can read or export the preferences file.
                    Preferences.migrateSecrets(app)
                    // Playback positions are no longer written (nothing ever
                    // read them); clear the ones an older build left behind.
                    Preferences.purgePlaybackPositions(app)
                } catch (_: Throwable) {
                }
                try {
                    // Rows already on disk are usable instantly; a missing or
                    // stale index is refreshed on this low-priority thread.
                    FileIndexDb.ensureReady(app)
                } catch (_: Throwable) {
                }
            }.apply {
                name = "nextfile-startup-io"
                priority = Thread.MIN_PRIORITY
                isDaemon = true
            }.start()
        }
    }
}
