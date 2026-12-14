package com.nextfile.manager.data

import android.content.Context
import android.net.Uri
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nextfile.manager.net.NetFavorite
import com.nextfile.manager.net.NetShare
import com.nextfile.manager.net.ShareType
import com.nextfile.manager.util.AppVersion
import com.nextfile.manager.util.SecretBox

/**
 * Settings backup: export / import of everything the user configured.
 *
 * Two password modes, chosen by whether a passphrase was typed:
 *
 *  * **with passphrase** — every network password is sealed with it
 *    (PBKDF2 + AES/GCM, see [SecretBox]) into `passSealed`; the file carries no
 *    readable password at all, and importing it needs the same passphrase
 *    (a wrong one aborts the whole import).
 *  * **without passphrase** — the passwords travel as plain `pass` fields.
 *    This is what the user asked for: a backup with no passphrase still
 *    restores a working network setup instead of leaving empty credentials.
 *    The export dialog says so before the file is written.
 *
 * On import, an entry with neither form keeps the password already stored on
 * this device (matched by share id), so restoring an old backup never wipes
 * working credentials.
 */
object ConfigBackup {

    const val MIME = "application/json"
    private const val APP_TAG = "NextFile"
    private const val FORMAT = 1

    /** Refuse absurd / crafted files instead of reading them into the heap. */
    private const val MAX_BACKUP_BYTES = 32L * 1024 * 1024

    /** Lightweight header read before importing, to know whether a passphrase is required. */
    data class Peek(
        val exportedAt: Long,
        val versionName: String,
        val prefCount: Int,
        val shareCount: Int,
        val sealedPasswords: Int,
    )

    data class Summary(
        val prefCount: Int,
        val shareCount: Int,
        val favoriteCount: Int,
        /** Passwords that were sealed with the passphrase. */
        val passwords: Int,
        /** Passwords written in the clear because no passphrase was given. */
        val plainPasswords: Int = 0,
    )

    class InvalidBackupException : Exception("Not a NextFile backup")

    /**
     * The backup carries passphrase-sealed passwords and the typed passphrase
     * does not open them.
     *
     * This has to be a hard failure. The decryption step fails soft (returns
     * null), so importing anyway used to write every share with an empty
     * password — or, worse, silently keep an unrelated old password — and then
     * report success. Any passphrase "worked".
     */
    class WrongPassphraseException : Exception("Wrong passphrase")

    // ---------------------------------------------------------------- export

    fun export(context: Context, uri: Uri, passphrase: String): Summary? {
        return try {
            val root = JsonObject()
            root.addProperty("app", APP_TAG)
            root.addProperty("format", FORMAT)
            root.addProperty("exportedAt", System.currentTimeMillis())
            root.addProperty("versionName", AppVersion.name(context))

            val prefs = Preferences.snapshot(context)
            val prefsObj = JsonObject()
            for ((k, v) in prefs) {
                when (v) {
                    is Boolean -> prefsObj.addProperty(k, v)
                    is Int -> prefsObj.addProperty(k, v)
                    is Long -> prefsObj.addProperty(k, v)
                    is Float -> prefsObj.addProperty(k, v)
                    is String -> prefsObj.addProperty(k, v)
                }
            }
            root.add("prefs", prefsObj)

            // Counted by server id: a favorite carries a copy of the same
            // share, so counting occurrences would report it twice.
            val sealedIds = HashSet<String>()
            val plainIds = HashSet<String>()
            val shares = Preferences.netShares(context)
            val sharesArr = JsonArray()
            for (s in shares) {
                val o = shareToJson(s)
                if (s.pass.isNotEmpty()) {
                    val enc = if (passphrase.isNotEmpty()) {
                        SecretBox.sealWithPassphrase(s.pass, passphrase)
                    } else {
                        null
                    }
                    if (enc != null) {
                        o.addProperty("passSealed", enc)
                        sealedIds.add(s.id)
                    } else if (passphrase.isEmpty()) {
                        // No passphrase: the user asked for a usable backup, so
                        // the password goes in readable form. The dialog warns
                        // about exactly this before writing the file.
                        o.addProperty("pass", s.pass)
                        plainIds.add(s.id)
                    }
                }
                sharesArr.add(o)
            }
            root.add("shares", sharesArr)

            val favArr = JsonArray()
            for (f in Preferences.netFavorites(context)) {
                val o = JsonObject()
                val so = shareToJson(f.share)
                if (f.share.pass.isNotEmpty()) {
                    val enc = if (passphrase.isNotEmpty()) {
                        SecretBox.sealWithPassphrase(f.share.pass, passphrase)
                    } else {
                        null
                    }
                    if (enc != null) {
                        so.addProperty("passSealed", enc)
                        sealedIds.add(f.share.id)
                    } else if (passphrase.isEmpty()) {
                        so.addProperty("pass", f.share.pass)
                        plainIds.add(f.share.id)
                    }
                }
                o.add("share", so)
                o.addProperty("remotePath", f.remotePath)
                o.addProperty("name", f.name)
                o.addProperty("isDir", f.isDir)
                f.tag?.let { o.addProperty("tag", it) }
                favArr.add(o)
            }
            root.add("favorites", favArr)

            val out = context.contentResolver.openOutputStream(uri) ?: return null
            out.use {
                it.write(root.toString().toByteArray(Charsets.UTF_8))
                it.flush()
            }

            Summary(prefs.size, shares.size, favArr.size(), sealedIds.size, plainIds.size)
        } catch (e: Throwable) {
            null
        }
    }

    private fun shareToJson(s: NetShare): JsonObject = JsonObject().apply {
        addProperty("id", s.id)
        addProperty("type", s.type.key)
        addProperty("name", s.name)
        addProperty("host", s.host)
        addProperty("port", s.port)
        addProperty("path", s.path)
        addProperty("user", s.user)
        addProperty("scheme", s.scheme)
    }

    // ------------------------------------------------------------------ peek

    fun peek(context: Context, uri: Uri): Peek {
        val root = readRoot(context, uri)
        val shares = root.getAsJsonArray("shares")
        val favs = root.getAsJsonArray("favorites")
        var sealed = 0
        shares?.forEach { if (it.asJsonObject.has("passSealed")) sealed++ }
        favs?.forEach {
            val so = it.asJsonObject.getAsJsonObject("share")
            if (so != null && so.has("passSealed")) sealed++
        }
        return Peek(
            exportedAt = root.longOr("exportedAt", 0L),
            versionName = root.stringOr("versionName", ""),
            prefCount = root.getAsJsonObject("prefs")?.size() ?: 0,
            shareCount = shares?.size() ?: 0,
            sealedPasswords = sealed,
        )
    }

    // ---------------------------------------------------------------- import

    /**
     * Applies a backup. Nothing is written unless the whole file can be
     * applied: preferences, shares and favorites are parsed and verified first,
     * then committed, so a rejected import never leaves the app half restored.
     *
     * @throws InvalidBackupException when the file is not a NextFile backup.
     * @throws WrongPassphraseException when a sealed password cannot be opened
     *         with the given passphrase (nothing is written in that case).
     */
    fun import(context: Context, uri: Uri, passphrase: String): Summary {
        val root = readRoot(context, uri)

        // 1) Plain preferences (theme, layout, toggles, favorites, history...).
        val prefMap = LinkedHashMap<String, Any>()
        root.getAsJsonObject("prefs")?.let { obj ->
            for ((k, v) in obj.entrySet()) {
                if (!v.isJsonPrimitive) continue
                val p = v.asJsonPrimitive
                when {
                    p.isBoolean -> prefMap[k] = p.asBoolean
                    p.isNumber -> {
                        val d = p.asDouble
                        if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 9.2e18) {
                            prefMap[k] = p.asLong
                        } else {
                            prefMap[k] = p.asFloat
                        }
                    }
                    p.isString -> prefMap[k] = p.asString
                }
            }
        }

        // 2) Network shares: keep the local (already sealed) password when the
        //    backup did not carry one, so an import never breaks a working setup.
        val existing = Preferences.netShares(context).associateBy { it.id }
        var undecryptable = 0
        var passwords = 0
        val shares = ArrayList<NetShare>()
        root.getAsJsonArray("shares")?.forEach { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val parsed = shareFromJson(o, passphrase)
            if (parsed.undecryptable) undecryptable++
            val share = parsed.share
            if (share.pass.isNotEmpty()) passwords++
            val old = existing[share.id]
            shares.add(
                if (share.pass.isEmpty() && old != null) {
                    share.copy(pass = old.pass, passEnc = old.passEnc)
                } else {
                    share
                }
            )
        }

        // 3) Network favorites (share snapshots + remote path + tag).
        val favorites = ArrayList<NetFavorite>()
        root.getAsJsonArray("favorites")?.forEach { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val so = o.get("share")?.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val parsed = shareFromJson(so, passphrase)
            if (parsed.undecryptable) undecryptable++
            val share = parsed.share
            val old = existing[share.id]
            favorites.add(
                NetFavorite(
                    share = if (share.pass.isEmpty() && old != null) {
                        share.copy(pass = old.pass, passEnc = old.passEnc)
                    } else share,
                    remotePath = o.stringOr("remotePath", "/"),
                    name = o.stringOr("name", ""),
                    isDir = o.booleanOr("isDir", false),
                    tag = o.get("tag")?.takeIf { !it.isJsonNull }?.asString,
                )
            )
        }

        // A sealed password that will not open means the passphrase is wrong
        // (or the file was edited). Do not write a single byte in that case.
        if (undecryptable > 0) throw WrongPassphraseException()

        // 4) Commit.
        val prefCount = Preferences.restore(context, prefMap)
        Preferences.saveNetShares(context, shares)
        Preferences.saveNetFavorites(context, favorites)
        return Summary(prefCount, shares.size, favorites.size, passwords)
    }

    private class ParsedShare(val share: NetShare, val undecryptable: Boolean)

    private fun shareFromJson(o: JsonObject, passphrase: String): ParsedShare {
        val sealedPass = o.stringOr("passSealed", "")
        var plain = ""
        var undecryptable = false
        if (sealedPass.isNotEmpty()) {
            // No passphrase typed, or the typed one does not fit: both are
            // "cannot restore this password", never "empty password".
            val opened = if (passphrase.isEmpty()) {
                null
            } else {
                SecretBox.openWithPassphrase(sealedPass, passphrase)
            }
            if (opened == null) undecryptable = true else plain = opened
        } else {
            // Backups exported without a passphrase store the password as-is.
            plain = o.stringOr("pass", "")
        }
        return ParsedShare(
            NetShare(
                id = o.stringOr("id", ""),
                type = parseType(o.stringOr("type", "smb")),
                name = o.stringOr("name", ""),
                host = o.stringOr("host", ""),
                port = o.intOr("port", 0),
                path = o.stringOr("path", "/"),
                user = o.stringOr("user", ""),
                pass = plain,
                scheme = o.stringOr("scheme", "http"),
            ),
            undecryptable,
        )
    }

    /** Accepts both the stored key ("webdav") and the enum name ("WEBDAV"). */
    private fun parseType(raw: String): ShareType =
        ShareType.entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: ShareType.SMB

    // ----------------------------------------------------------------- utils

    private fun readRoot(context: Context, uri: Uri): JsonObject {
        val text = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                if (total > MAX_BACKUP_BYTES) throw InvalidBackupException()
                buf.write(chunk, 0, n)
            }
            buf.toByteArray().toString(Charsets.UTF_8)
        } ?: throw InvalidBackupException()
        val parsed = try {
            JsonParser.parseString(text)
        } catch (e: Throwable) {
            throw InvalidBackupException()
        }
        if (!parsed.isJsonObject) throw InvalidBackupException()
        val root = parsed.asJsonObject
        if (root.stringOr("app", "") != APP_TAG) throw InvalidBackupException()
        return root
    }

    private fun JsonObject.stringOr(key: String, def: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString ?: def

    private fun JsonObject.booleanOr(key: String, def: Boolean): Boolean = try {
        get(key)?.asBoolean ?: def
    } catch (e: Throwable) {
        def
    }

    private fun JsonObject.intOr(key: String, def: Int): Int = try {
        get(key)?.asInt ?: def
    } catch (e: Throwable) {
        def
    }

    private fun JsonObject.longOr(key: String, def: Long): Long = try {
        get(key)?.asLong ?: def
    } catch (e: Throwable) {
        def
    }
}
