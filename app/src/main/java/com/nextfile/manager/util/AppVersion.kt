package com.nextfile.manager.util

import android.content.Context

/** Reads the real app versionName from the installed package. */
object AppVersion {
    fun name(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }
}
