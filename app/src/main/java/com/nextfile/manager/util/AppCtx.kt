package com.nextfile.manager.util

import android.content.Context

/**
 * Application context for the few places that have none.
 *
 * `LocalSendCore` and `LocalSendTls` are singletons driven by sockets: they hold
 * no Context, so their failure messages used to be Chinese string literals and
 * showed up untranslated in every other language. Attached once from
 * `NextFileApp.onCreate`.
 */
object AppCtx {

    @Volatile
    private var app: Context? = null

    fun attach(context: Context) {
        app = context.applicationContext
    }

    /** The application context, or null before `NextFileApp.onCreate` ran. */
    fun get(): Context? = app

    /** Localised string, or "" when the process has not started the App yet. */
    fun str(resId: Int, vararg args: Any): String {
        val ctx = app ?: return ""
        return try {
            ctx.getString(resId, *args)
        } catch (e: Exception) {
            ""
        }
    }
}
