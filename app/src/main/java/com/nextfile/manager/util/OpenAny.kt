package com.nextfile.manager.util

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/**
 * Opens a local file the way the file browser does.
 *
 * Used by the LocalSend pages, whose "received files" list used to be inert:
 * tapping a row did nothing, so the only way to look at what had just arrived
 * was to leave the app and find it again in a file manager.
 *
 * Media goes to the built-in player, images to the built-in viewer, text and
 * source code to the built-in editor and .zip to the built-in archive manager —
 * all of them already exist for the browser, so this is a dispatcher, not a
 * second implementation. Everything else falls back to the system's ACTION_VIEW.
 */
object OpenAny {

    /** True when [path] exists and something in this app can show it. */
    fun open(ctx: Context, path: String): Boolean {
        val f = File(path)
        if (!f.isFile) return false
        return try {
            // Type detection is inside the guard too: it looks up the MIME type
            // and the extension sets, and a caller that shows a "file no longer
            // exists" message when this returns false is better than a crash.
            val item = FileItem.from(f)
            when (item.type) {
                FileType.IMAGE -> start(
                    ctx,
                    com.nextfile.manager.image.ImageViewerActivity.intent(ctx, listOf(path), 0),
                )
                FileType.AUDIO, FileType.VIDEO -> start(
                    ctx,
                    com.nextfile.manager.player.PlayerActivity.intent(
                        ctx, path, null, listOf(path), 0,
                    ),
                )
                FileType.TEXT, FileType.CODE -> start(
                    ctx,
                    com.nextfile.manager.text.TextEditorActivity.intent(ctx, path),
                )
                FileType.ARCHIVE -> if (path.lowercase().endsWith(".zip")) {
                    start(
                        ctx,
                        Intent(ctx, com.nextfile.manager.zip.ZipViewerActivity::class.java)
                            .putExtra("zip_path", path),
                    )
                } else {
                    system(ctx, f, item)
                }
                FileType.APK -> install(ctx, f)
                else -> system(ctx, f, item)
            }
        } catch (e: Throwable) {
            // Never propagate: the two callers are list rows, and a row that
            // cannot open a file must show a message, not close the app. The
            // log line names the offender so a real bug is still traceable.
            android.util.Log.e("NextFileOpen", "open failed path=$path type=${f.extension}", e)
            false
        }
    }

    /**
     * Hands an APK to the system installer.
     *
     * ACTION_VIEW with the package mime type is not enough on Android 8+: it
     * needs the "install unknown apps" grant, so the settings screen is opened
     * when it is missing — otherwise tapping a received APK did nothing at all.
     */
    private fun install(ctx: Context, f: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !ctx.packageManager.canRequestPackageInstalls()
        ) {
            try {
                ctx.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:${ctx.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                try {
                    ctx.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:${ctx.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                }
            }
            return true
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        return true
    }

    private fun start(ctx: Context, i: Intent): Boolean {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        return true
    }

    private fun system(ctx: Context, f: File, item: FileItem): Boolean {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, item.mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        return true
    }
}
