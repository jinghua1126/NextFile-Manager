package com.nextfile.manager

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import com.nextfile.manager.util.StartupTrace
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.nextfile.manager.player.PlayerActivity
import com.nextfile.manager.ui.NextFileAppRoot

/** All-files access check / request (MANAGE_EXTERNAL_STORAGE on R+, WRITE on older). */
object StoragePermission {

    fun isGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.os.Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }

    /**
     * Whether the OS will actually let this app see files created by others.
     *
     * [isGranted] only answers "did the user press allow". On Android 10 that
     * is not the same question: the app can hold the storage permission and
     * still live inside scoped storage, where `/storage/emulated/0` lists as
     * empty and every [java.io.File] open fails — silently, with no exception
     * to catch. HarmonyOS 2/3 are built on that API level, so their phones hit
     * this constantly: the permission screen says "allowed" and the file
     * manager sees nothing.
     *
     * `requestLegacyExternalStorage` in the manifest is what restores legacy
     * mode on API 29; [Environment.isExternalStorageLegacy] reports whether it
     * took effect, which is the only honest way to tell the two states apart.
     * From API 30 the flag is ignored and all-files access is the real gate.
     */
    fun hasFullAccess(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            android.os.Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            android.os.Environment.isExternalStorageLegacy() && isGranted(context)
        else -> isGranted(context)
    }

    /**
     * True when the shared root lists without error. A directory that cannot be
     * opened returns null here while still looking like a valid directory to
     * [java.io.File.isDirectory] — the same blind spot that made an unreadable
     * folder render as "empty folder".
     */
    fun canListSharedRoot(): Boolean = try {
        java.io.File(android.os.Environment.getExternalStorageDirectory().absolutePath)
            .listFiles() != null
    } catch (_: Exception) {
        false
    }

    fun request(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    )
                )
            } catch (e: Exception) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            (context as? Activity)?.let {
                ActivityCompat.requestPermissions(
                    it, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 100
                )
            }
        }
    }
}

class MainActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupTrace.mark("activity")
        super.onCreate(savedInstanceState)
        StartupTrace.mark("activity-super")
        handleViewIntent(intent)
        StartupTrace.mark("setcontent")
        // 1.39.4: the launch window draws nothing of its own (transparent
        // windowBackground plus a transparent system splash in themes.xml),
        // so compose the real UI tree on the very first frame. No skeleton,
        // no snapshot of the last listing, no two-frame placeholder delay.
        StartupTrace.mark("root-compose")
        setContent {
            NextFileAppRoot()
        }
        // Deferred startup IO still waits for a drawn frame; see NextFileApp.
        NextFileApp.afterFirstFrame()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    /** Forward video/audio VIEW intents from other apps to the built-in player. */
    private fun handleViewIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val mime = intent.type ?: contentResolver.getType(uri)
        if (mime != null && (mime.startsWith("video") || mime.startsWith("audio"))) {
            startActivity(
                PlayerActivity.intentForUri(this, uri, intent.getStringExtra(Intent.EXTRA_TITLE))
            )
        }
    }
}
