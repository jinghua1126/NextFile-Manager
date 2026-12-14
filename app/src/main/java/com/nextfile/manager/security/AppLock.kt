package com.nextfile.manager.security

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.nextfile.manager.data.Preferences

/**
 * Process-wide lock state.
 *
 * The lock is *not* owned by an Activity: MainActivity is recreated on rotation,
 * and a plain "isLocked" flag inside it would either re-prompt on every rotation
 * or be lost. Everything therefore lives here, keyed on how long the app has been
 * out of the foreground:
 *
 *  - cold start (nothing unlocked since the process started) → locked;
 *  - the app has had **no** started activity for [GRACE_MS] → locked on return;
 *  - returning from the editor, the player, a file picker or a share sheet —
 *    i.e. one of *our* activities is still started, or the gap was short —
 *    → not locked, so a picker result is never swallowed by a lock screen.
 *
 * Screen-off counts as leaving immediately, which is what a file manager user
 * expects when they pocket the phone.
 */
object AppLock {

    /** How long the app may stay in the background before it re-locks. */
    private const val GRACE_MS = 30_000L

    private var startedActivities = 0
    private var leftForegroundAt = 0L
    private var unlockedInProcess = false

    /**
     * Lock state read by the root composable.
     *
     * It lives here rather than in `remember` so that a configuration change
     * (rotation, theme switch, locale change — all of which recreate the
     * Activity) does not re-prompt, while a fresh process still starts locked
     * because [attach] initialises it before any UI is composed.
     */
    var locked by androidx.compose.runtime.mutableStateOf(false)
        private set

    fun attach(app: Application) {
        // No frame of the file list may be visible before the lock screen: the
        // initial value is decided here, before setContent.
        locked = Preferences.fingerprintLock(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                // Only the *last* activity stopping means "the app left the
                // screen"; internal navigation never arms the timer.
                if (startedActivities == 0) leftForegroundAt = SystemClock.elapsedRealtime()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        // Screen off behaves like an immediate background: returning from a
        // locked phone must always ask for the fingerprint again.
        try {
            // ContextCompat picks RECEIVER_NOT_EXPORTED where the platform
            // requires an explicit flag (targetSdk 33+); a bare registerReceiver
            // would throw on those versions.
            androidx.core.content.ContextCompat.registerReceiver(
                app,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (Preferences.fingerprintLock(app)) {
                            leftForegroundAt = SystemClock.elapsedRealtime() - GRACE_MS
                        }
                    }
                },
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (_: Throwable) {
            // A restricted process can refuse the registration; the grace window
            // alone still re-locks after a normal background trip.
        }
    }

    /** True when the UI should be covered by the lock screen right now. */
    fun shouldLock(context: Context): Boolean {
        if (!Preferences.fingerprintLock(context)) return false
        if (!unlockedInProcess) return true
        val leftAt = leftForegroundAt
        return leftAt > 0L && SystemClock.elapsedRealtime() - leftAt >= GRACE_MS
    }

    /** Re-evaluates [locked] (called when the app returns to the foreground). */
    fun refresh(context: Context) {
        locked = shouldLock(context)
        if (!locked) leftForegroundAt = 0L
    }

    /** Called by the lock screen after a successful authentication. */
    fun onUnlocked() {
        unlockedInProcess = true
        leftForegroundAt = 0L
        locked = false
    }

    /** The user turned the feature off: drop any pending lock. */
    fun onDisabled() {
        unlockedInProcess = true
        leftForegroundAt = 0L
        locked = false
    }

    /**
     * Turning the switch on should not lock the user out of the very screen they
     * are standing on, so enabling counts as an unlock for this process.
     */
    fun onEnabled() {
        unlockedInProcess = true
        leftForegroundAt = 0L
        locked = false
    }
}
