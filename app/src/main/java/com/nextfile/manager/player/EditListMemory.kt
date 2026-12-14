package com.nextfile.manager.player

import android.content.Context

/**
 * Files whose MP4 edit list has to be ignored, remembered across sessions.
 *
 * A local file can always be re-inspected in a few milliseconds, but the
 * decision still has to be stored for the *remote* case: those bytes come from
 * a share, and re-probing on every open costs a handful of LAN round trips.
 * Remembering the answer keeps the second play as instant as the first.
 *
 * Keys are stable identities, never raw URIs — a streamed file is played
 * through `http://host:port/play/<token>` and the token is minted fresh for
 * every single playback, so storing it would never match again.
 */
internal object EditListMemory {

    private const val PREFS = "player_compat"
    private const val KEY_TRAPS = "edit_list_files"

    fun isTrap(context: Context, key: String?): Boolean {
        if (key.isNullOrEmpty()) return false
        return try {
            prefs(context).getStringSet(KEY_TRAPS, null)?.contains(key) ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun remember(context: Context, key: String?) {
        if (key.isNullOrEmpty()) return
        try {
            val p = prefs(context)
            val known = p.getStringSet(KEY_TRAPS, null)?.toMutableSet() ?: mutableSetOf()
            // Bounded: this is a handful of lecture files, not an archive.
            if (known.size > 400) known.clear()
            if (known.add(key)) p.edit().putStringSet(KEY_TRAPS, known).apply()
        } catch (_: Exception) {
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
