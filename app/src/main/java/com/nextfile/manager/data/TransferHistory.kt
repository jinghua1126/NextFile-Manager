package com.nextfile.manager.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * One finished LocalSend transfer.
 *
 * Only received files are kept, matching the official app: a file this device
 * sent is still on this device, so a history row for it would point at nothing
 * the user cannot already see in the folder they sent it from. The [sent] flag
 * survives for one reason — records written by earlier versions still have it,
 * and they are dropped on read rather than shown.
 */
data class TransferRecord(
    /** Wall clock, milliseconds. */
    val t: Long,
    /** true = this device sent it (legacy rows only), false = received. */
    val sent: Boolean,
    val name: String,
    val size: Long,
    /** Device name of the other side. */
    val peer: String,
    /** Local path; empty for outgoing transfers (the file is the source, not a result). */
    val path: String,
)

/**
 * LocalSend receive history.
 *
 * Kept in its own preferences file, not in [Preferences]: this is log data, and
 * putting it in the settings store would drag it into config export/import,
 * where a restore from an old backup would resurrect records for files that no
 * longer exist.
 *
 * Retention is ten days, enforced in both directions — on write and on read —
 * because the app can be closed for longer than that, and a list that only
 * prunes while transferring would show a stale year-old entry the moment the
 * user opens the page.
 */
object TransferHistory {

    const val KEEP_DAYS = 10

    private const val PREFS = "next_file_transfer_history"
    private const val KEY = "records"
    private const val MAX = 400

    private val type = object : TypeToken<List<TransferRecord>>() {}.type

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun cutoff(): Long =
        System.currentTimeMillis() - KEEP_DAYS * 24L * 60L * 60L * 1000L

    /** Records newer than [KEEP_DAYS], newest first. Prunes what it drops. */
    fun list(c: Context): List<TransferRecord> {
        val raw = prefs(c).getString(KEY, null) ?: return emptyList()
        val all: List<TransferRecord> = try {
            Gson().fromJson<List<TransferRecord>>(raw, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val limit = cutoff()
        // Gson builds the object without calling the constructor, so a record
        // written by an older version (or a corrupted file) can carry nulls in
        // non-null fields. Normalising here keeps a bad row from crashing the
        // list.
        //
        // filterNotNull comes first on purpose: a literal `null` element in the
        // stored array (hand-edited file, truncated write) would throw inside
        // `it.t` — an NPE that no caller expects and that takes the page down
        // the moment it opens.
        val keep = try {
            all.filterNotNull()
                .filter { it.t >= limit }
                // Received only. Rows written before this rule existed would
                // otherwise sit in the list for up to ten days pointing at
                // files this device already had.
                .filter { !it.sent }
                .map {
                    it.copy(
                        name = it.name.orEmpty(),
                        peer = it.peer.orEmpty(),
                        path = it.path.orEmpty(),
                    )
                }
                .sortedByDescending { it.t }
        } catch (e: Throwable) {
            // Unreadable log data is not worth a crash: drop it and start over.
            prefs(c).edit().remove(KEY).apply()
            return emptyList()
        }
        if (keep.size != all.size) save(c, keep)
        return keep
    }

    fun add(c: Context, records: List<TransferRecord>) {
        // Sending is not history here (see [TransferRecord]); filtering at the
        // door means a future call site cannot reintroduce outgoing rows by
        // accident.
        val keep = records.filter { !it.sent }
        if (keep.isEmpty()) return
        val limit = cutoff()
        // Reuse the current list instead of appending blindly: a transfer that
        // happens after a week away must not carry the expired entries forward.
        val cur = list(c).filter { it.t >= limit }
        val next = (keep + cur).sortedByDescending { it.t }.take(MAX)
        save(c, next)
    }

    fun clear(c: Context) {
        prefs(c).edit().remove(KEY).apply()
    }

    private fun save(c: Context, records: List<TransferRecord>) {
        try {
            prefs(c).edit()
                .putString(KEY, Gson().toJson(records))
                .apply()
        } catch (e: Exception) {
        }
    }
}
