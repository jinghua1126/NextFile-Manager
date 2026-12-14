package com.nextfile.manager.net

import com.nextfile.manager.util.MimeUtils

/** Supported remote storage protocols. */
enum class ShareType(val key: String) {
    SMB("smb"), WEBDAV("webdav"), FTP("ftp");

    companion object {
        fun fromKey(k: String): ShareType = entries.firstOrNull { it.key == k } ?: SMB
    }
}

/** A configured remote server (SMB / WebDAV / FTP). */
data class NetShare(
    val id: String,
    val type: ShareType,
    val name: String,
    val host: String,
    val port: Int = 0,
    val path: String = "/",
    val user: String = "",
    /**
     * Plain-text password, **runtime only**.
     *
     * Marked `@Transient` so Gson (which skips transient fields) can never write
     * it to a preferences file, a backup or a log line. Persisted state lives in
     * [passEnc], an AES/GCM ciphertext sealed with a device-bound Keystore key
     * (see SecretBox); [Preferences] decrypts it back into this field on load.
     */
    @Transient val pass: String = "",
    /** Sealed form of [pass] — the only password representation that is stored. */
    val passEnc: String = "",
    /** "http" or "https"; used by WebDAV. Legacy entries default to http. */
    val scheme: String = "http",
) {
    /**
     * The path a listing of this share *starts* at.
     *
     * WebDAV and FTP fold [path] into their request base (see
     * WebDavClient.parts / FtpClient.remotePath), so passing it again would
     * double it — `http://nas/dav` + `/dav/` is a 404. SMB instead uses [path]
     * as the share name and needs it passed through. Every caller that opens a
     * share (browser, album) must start from here, never from [path] directly.
     */
    fun browseRoot(): String =
        if (type == ShareType.SMB) "/" + path.trim().trim('/') else "/"
}

/**
 * Stable identity for a network album.
 *
 * A [NetShare] carries a random UUID because two configurations may point at
 * the same server; for albums the server *is* the identity, and a random id
 * would defeat both de-duplication and every cache keyed on the album (listing
 * cache, thumbnail disk cache). Derived from what identifies the folder.
 */
object AlbumIdentity {
    fun of(share: NetShare): String = buildString {
        append("album|").append(share.type.key)
        append('|').append(share.host.trim().lowercase().trimEnd('/'))
        append('|').append(share.port)
        append('|').append(share.path.trim().trim('/'))
        append('|').append(share.user.trim().lowercase())
    }
}

/** One entry inside a remote directory listing. */data class NetEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
) {
    val mime: String
        get() = if (isDir) "" else MimeUtils.guess(name.substringAfterLast('.', "").lowercase())
}

/**
 * A favorited remote file/folder: a full share snapshot (so it can be re-opened
 * even after the share was removed from the network list) plus the remote path,
 * display name and optional tag captured at favorite time.
 */
data class NetFavorite(
    val share: NetShare,
    val remotePath: String,
    val name: String,
    val isDir: Boolean,
    val tag: String? = null,
) {
    /**
     * Stable identity used for tag maps / dedup / "is this already favorited".
     *
     * Derived from the *server*, not from [NetShare.id]: that id is a random
     * UUID, so deleting a server and adding the same one back produced a
     * different id, and every favorite of it stopped matching — the network
     * list showed "not favorited", tapping again added a duplicate, and the
     * cloud album list duplicated too.
     */
    val key: String get() = AlbumIdentity.of(share) + "|" + remotePath
}

/** A host discovered on the LAN that exposes file-sharing ports. */
data class LanDevice(
    val name: String,
    val host: String,
    val services: List<Pair<Int, ShareType>>,
)
