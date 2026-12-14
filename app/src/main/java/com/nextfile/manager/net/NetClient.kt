package com.nextfile.manager.net

import java.io.File

/** Facade dispatching list/download/test to the right protocol client. */
object NetClient {

    /** Suffix of the entry a transfer is still writing. */
    const val TMP_SUFFIX = ".nftmp"

    fun list(share: NetShare, path: String): List<NetEntry> = when (share.type) {
        ShareType.SMB -> SmbClient.list(share, path)
        ShareType.WEBDAV -> WebDavClient.list(share, path)
        ShareType.FTP -> FtpClient.list(share, path)
    }

    /**
     * Downloads [path] to [dest].
     *
     * The bytes go to a temporary sibling first and are renamed onto [dest]
     * only when the transfer completed and, if [expectedSize] is known, the
     * length matches. Three bugs came from writing straight into [dest]:
     * an overwrite truncated the existing file before the first byte of the new
     * one arrived, a failed transfer then deleted the (now truncated) target,
     * and a dropped connection left a short file that looked like the original.
     * None of those can happen now: a failed download leaves [dest] untouched.
     */
    fun download(
        share: NetShare,
        path: String,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
        expectedSize: Long? = null,
    ): Boolean {
        dest.parentFile?.mkdirs()
        val parent = dest.parentFile ?: return transferTo(share, path, dest, isCancelled, onProgress, expectedSize)
        val tmp = File(parent, ".nfd-" + System.nanoTime().toString(16) + "-" + dest.name)
        try { tmp.delete() } catch (_: Exception) {}
        val ok = transferTo(share, path, tmp, isCancelled, onProgress, expectedSize)
        if (!ok) {
            try { tmp.delete() } catch (_: Exception) {}
            return false
        }
        if (!replaceLocal(tmp, dest)) {
            try { tmp.delete() } catch (_: Exception) {}
            return false
        }
        return true
    }

    private fun replaceLocal(tmp: File, dest: File): Boolean {
        if (!tmp.exists()) return false
        if (!dest.exists()) return tmp.renameTo(dest)
        // Keep the old file until the new one is in place: a rename that fails
        // half way must not cost the user the copy that was already there.
        val backup = File(dest.parentFile, ".nfbak-" + System.nanoTime().toString(16))
        if (!dest.renameTo(backup)) return false
        if (!tmp.renameTo(dest)) {
            backup.renameTo(dest)
            return false
        }
        try { backup.delete() } catch (_: Exception) {}
        return true
    }

    private fun transferTo(
        share: NetShare,
        path: String,
        dest: File,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
        expectedSize: Long?,
    ): Boolean {
        val ok = try {
            when (share.type) {
                ShareType.SMB -> SmbClient.download(share, path, dest, isCancelled, onProgress)
                ShareType.WEBDAV -> WebDavClient.download(share, path, dest, isCancelled, onProgress)
                ShareType.FTP -> FtpClient.download(share, path, dest, isCancelled, onProgress)
            }
        } catch (e: Exception) {
            false
        }
        if (!ok) return false
        // Size check against the target we just wrote, before it is allowed to
        // take the real name. A server that answers 200 with a short body (or a
        // resume that went wrong) is caught here rather than after the swap.
        if (expectedSize != null && expectedSize >= 0 && dest.length() != expectedSize) {
            android.util.Log.w("NextFileTX", "download size mismatch $path want=$expectedSize got=${dest.length()}")
            return false
        }
        return true
    }

    /**
     * Uploads [file] to [path] atomically: the body goes to `path.nftmp`, its
     * remote size is verified, and only then is it moved onto [path]. An
     * interrupted or short upload therefore never replaces a good remote file.
     */
    fun upload(
        share: NetShare,
        path: String,
        file: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
        expectedSize: Long? = null,
    ): Boolean {
        val want = expectedSize ?: file.length()
        val key = "${share.type}|${share.host}|${share.port}|${share.user}"
        // A server that refused a rename once will refuse it for every file of
        // the batch; remembering that keeps the fallback from costing a second
        // full upload per file.
        if (key in noRename) return putDirect(share, path, file, isCancelled, onProgress)
        val tmpPath = tmpNameFor(path)
        val sent = try {
            when (share.type) {
                ShareType.SMB -> SmbClient.upload(share, tmpPath, file, isCancelled, onProgress)
                ShareType.WEBDAV -> WebDavClient.upload(share, tmpPath, file, isCancelled, onProgress)
                ShareType.FTP -> FtpClient.upload(share, tmpPath, file, isCancelled, onProgress)
            }
        } catch (e: Exception) {
            false
        }
        if (!sent) {
            delete(share, tmpPath)
            return false
        }
        val rs = size(share, tmpPath)
        if (rs != null && rs >= 0 && rs != want) {
            android.util.Log.w("NextFileTX", "upload size mismatch $path want=$want got=$rs")
            delete(share, tmpPath)
            return false
        }
        if (moveReplace(share, tmpPath, path)) return true
        // Servers that refuse to rename (some FTP drop boxes) would otherwise
        // strand the transfer under the temp name. Fall back to a direct upload
        // so the file still arrives; the trade-off is that this server keeps the
        // pre-atomic overwrite behaviour.
        android.util.Log.w("NextFileTX", "rename refused, direct upload $path")
        noRename.add(key)
        delete(share, tmpPath)
        return putDirect(share, path, file, isCancelled, onProgress)
    }

    private fun putDirect(
        share: NetShare,
        path: String,
        file: File,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ): Boolean = try {
        when (share.type) {
            ShareType.SMB -> SmbClient.upload(share, path, file, isCancelled, onProgress)
            ShareType.WEBDAV -> WebDavClient.upload(share, path, file, isCancelled, onProgress)
            ShareType.FTP -> FtpClient.upload(share, path, file, isCancelled, onProgress)
        }
    } catch (e: Exception) {
        false
    }

    /** Servers seen refusing a rename, so the atomic path is skipped there. */
    private val noRename = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Temp sibling path used while a remote upload is in flight. */
    fun tmpNameFor(path: String): String {
        val cut = path.lastIndexOf('/')
        val dir = if (cut >= 0) path.substring(0, cut + 1) else ""
        val name = if (cut >= 0) path.substring(cut + 1) else path
        return dir + "." + name + TMP_SUFFIX
    }

    fun mkdir(share: NetShare, path: String): Boolean = when (share.type) {
        ShareType.SMB -> SmbClient.mkdir(share, path)
        ShareType.WEBDAV -> WebDavClient.mkdir(share, path)
        ShareType.FTP -> FtpClient.mkdir(share, path)
    }

    fun delete(share: NetShare, path: String): Boolean = when (share.type) {
        ShareType.SMB -> SmbClient.delete(share, path)
        ShareType.WEBDAV -> WebDavClient.delete(share, path)
        ShareType.FTP -> FtpClient.delete(share, path)
    }

    fun rename(share: NetShare, path: String, newName: String): Boolean = when (share.type) {
        ShareType.SMB -> SmbClient.rename(share, path, newName)
        ShareType.WEBDAV -> WebDavClient.rename(share, path, newName)
        ShareType.FTP -> FtpClient.rename(share, path, newName)
    }

    /** Moves [from] onto [to] (both server-relative), replacing any existing [to]. */
    fun moveReplace(share: NetShare, from: String, to: String): Boolean = try {
        when (share.type) {
            ShareType.SMB -> SmbClient.moveReplace(share, from, to)
            ShareType.WEBDAV -> WebDavClient.moveReplace(share, from, to)
            ShareType.FTP -> FtpClient.moveReplace(share, from, to)
        }
    } catch (e: Exception) {
        false
    }

    /** Remote size for integrity checks; null when unavailable. */
    fun size(share: NetShare, path: String): Long? = try {
        when (share.type) {
            ShareType.SMB -> SmbClient.size(share, path)
            ShareType.WEBDAV -> WebDavClient.size(share, path)
            ShareType.FTP -> FtpClient.size(share, path)
        }
    } catch (e: Exception) {
        null
    }

    /** Best-effort remote type probe: true=dir, false=file, null=unknown. */
    fun isDir(share: NetShare, path: String): Boolean? = try {
        when (share.type) {
            ShareType.SMB -> SmbClient.isDir(share, path)
            ShareType.WEBDAV -> WebDavClient.isDir(share, path)
            ShareType.FTP -> FtpClient.isDir(share, path)
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Whether [path] exists: true / false / null when the server could not be
     * asked. The three-valued answer matters — "the probe failed" used to be
     * reported as "does not exist", which silently skipped the overwrite prompt
     * and let the cleanup delete a remote file that was perfectly fine.
     */
    fun exists(share: NetShare, path: String): Boolean? {
        // A host that just served a listing sometimes drops the next PROPFIND;
        // retry once before declaring it unknown.
        repeat(2) { attempt ->
            val r = try {
                when (share.type) {
                    ShareType.SMB -> SmbClient.exists(share, path)
                    ShareType.WEBDAV -> WebDavClient.exists(share, path)
                    ShareType.FTP -> FtpClient.exists(share, path)
                }
            } catch (e: Exception) {
                null
            }
            if (r != null) return r
            if (attempt == 0) {
                try { Thread.sleep(250) } catch (_: Exception) {}
            }
        }
        return null
    }

    /** Returns null when the connection works, otherwise an error description. */
    fun test(share: NetShare): String? = try {
        // "/" resolves to the share root for all protocols; WebDAV folds
        // NetShare.path into its base so passing it again would double it.
        list(share, "/")
        null
    } catch (e: Exception) {
        e.message ?: "Connection failed"
    }
}
