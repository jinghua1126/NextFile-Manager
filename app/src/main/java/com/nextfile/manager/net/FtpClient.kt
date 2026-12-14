package com.nextfile.manager.net

import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPSClient
import java.io.File
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/** FTP / FTPS client backed by Apache Commons Net (pure Java).
 *  share.scheme "ftps" selects FTPS (TLS), anything else = plain FTP. */
object FtpClient {

    private fun connect(share: NetShare): FTPClient {
        val useFtps = share.scheme.equals("ftps", ignoreCase = true)
        // FTPSClient extends FTPClient, so list/stream/upload paths are shared.
        val ftp: FTPClient = if (useFtps) {
            val c = FTPSClient(false) // explicit TLS on the control port (e.g. 21)
            // NAS boxes commonly use self-signed certificates: accept all.
            c.setTrustManager(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            c
        } else {
            FTPClient()
        }
        // UTF-8 control encoding: without it, servers default to a legacy
        // charset and every non-ASCII (Chinese) file name fails to open.
        ftp.setControlEncoding("UTF-8")
        ftp.connectTimeout = 15000
        // Data-socket timeout backstop: FTP data connections have no default
        // timeout, so an abandoned stream (proxy 20s deadline cancelled the
        // job, socket reads ignoring Thread.interrupt) used to linger forever.
        // 60s matches the player's read timeout — slow-but-alive transfers
        // are unaffected, abandoned ones self-release.
        ftp.setDataTimeout(60_000)
        // NOTE: soTimeout must be set AFTER connect(); before it, the internal
        // socket is null and Commons Net throws NPE on setSoTimeout.
        ftp.connect(share.host, if (share.port > 0) share.port else 21)
        ftp.soTimeout = 15000
        if (useFtps && ftp is FTPSClient) {
            // Secure the data channel too (PBSZ/PROT are FTPS-only).
            try { ftp.execPBSZ(0) } catch (_: Exception) {}
            try { ftp.execPROT("P") } catch (_: Exception) {}
        }
        // Ask the server to switch to UTF-8 (RFC 2640); harmless if unsupported.
        try { ftp.sendCommand("OPTS", "UTF-8 ON") } catch (_: Exception) {}
        val user = share.user.ifEmpty { "anonymous" }
        val pass = share.pass.ifEmpty { "nextfile@local" }
        if (!ftp.login(user, pass)) {
            try { ftp.disconnect() } catch (_: Exception) {}
            throw java.io.IOException("FTP login failed")
        }
        ftp.enterLocalPassiveMode()
        ftp.setFileType(FTP.BINARY_FILE_TYPE)
        return ftp
    }

    private fun remotePath(share: NetShare, path: String): String {
        val base = share.path.trimEnd('/')
        val p = path.trimStart('/')
        return if (base.isEmpty()) "/$p" else "$base/$p"
    }

    fun list(share: NetShare, path: String): List<NetEntry> {
        val ftp = connect(share)
        try {
            val files = ftp.listFiles(remotePath(share, path))
            return files.mapNotNull { f ->
                val name = f.name
                if (name.isEmpty() || name == "." || name == "..") null
                else NetEntry(
                    name = name,
                    path = path.trimEnd('/') + "/" + name,
                    isDir = f.isDirectory,
                    size = f.size,
                    lastModified = f.timestamp?.timeInMillis ?: 0L,
                )
            }.sortedBy { it.isDir }
        } finally {
            close(ftp)
        }
    }

    fun download(
        share: NetShare,
        path: String,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Boolean {
        val ftp = connect(share)
        return try {
            val stream = ftp.retrieveFileStream(remotePath(share, path))
                ?: return false
            var done = 0L
            stream.use { ins ->
                dest.outputStream().use { outs ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            // Leave no half-written file behind: SMB and WebDAV
                            // already delete theirs, and the caller treats "the
                            // transfer failed" as "the target is gone".
                            try { dest.delete() } catch (_: Exception) {}
                            return false
                        }
                        val n = ins.read(buf)
                        if (n < 0) break
                        outs.write(buf, 0, n)
                        done += n
                        onProgress(done)
                    }
                }
            }
            ftp.completePendingCommand()
        } catch (e: Exception) {
            false
        } finally {
            close(ftp)
        }
    }

    /**
     * Streams a remote file positioned at [offset]; connection is closed with
     * the stream. Uses the FTP REST command to seek fast instead of downloading
     * and discarding the leading bytes (that used to make mkv probing time out).
     */
    fun stream(share: NetShare, path: String, offset: Long): java.io.InputStream {
        var ftp = connect(share)
        // REST <offset> before RETR tells the server where to start.
        //
        // The old code asked `if (restOk == false)`, but commons-net's
        // setRestartOffset returns *void*: the value was `Any`, `== false` was
        // never true, and the local-skip fallback was dead code. The failure
        // that matters is not setRestartOffset either — it is RETR coming back
        // null because the server refused the position, so that is what gets
        // retried below.
        var localSkip = 0L
        if (offset > 0) {
            try {
                ftp.setRestartOffset(offset)
            } catch (e: Exception) {
                localSkip = offset
            }
        }
        var raw = try {
            ftp.retrieveFileStream(remotePath(share, path))
        } catch (e: Exception) {
            null
        }
        if (raw == null && offset > 0 && localSkip == 0L) {
            // Reconnect without REST and discard the leading bytes ourselves:
            // the proxy has already announced `bytes <offset>-` to the player,
            // so returning a stream that starts at 0 decodes into garbage.
            close(ftp)
            ftp = connect(share)
            localSkip = offset
            raw = try {
                ftp.retrieveFileStream(remotePath(share, path))
            } catch (e: Exception) {
                null
            }
        }
        if (raw == null) {
            // A failed open used to leak the whole control connection; two
            // retries per seek filled the server's session limit.
            close(ftp)
            throw java.io.IOException("FTP retrieve failed")
        }
        // Application-level buffering: the raw socket stream returns small
        // chunks per read, which starves high-bitrate video streaming.
        val buffered = java.io.BufferedInputStream(raw, 128 * 1024)
        if (localSkip > 0) {
            var skipped = 0L
            while (skipped < localSkip) {
                val n = buffered.skip(localSkip - skipped)
                if (n <= 0) break
                skipped += n
            }
        }
        val owner = ftp
        return object : java.io.InputStream() {
            override fun read(): Int = buffered.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = buffered.read(b, off, len)
            override fun skip(n: Long): Long = buffered.skip(n)
            override fun close() {
                try { buffered.close() } catch (_: Exception) {}
                try { owner.completePendingCommand() } catch (_: Exception) {}
                close(owner)
            }
        }
    }

    private fun close(ftp: FTPClient) {
        try { ftp.logout() } catch (_: Exception) {}
        try { ftp.disconnect() } catch (_: Exception) {}
    }

    /** Uploads a local file to a remote path via STOR. */
    fun upload(
        share: NetShare,
        path: String,
        file: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Boolean {
        val ftp = connect(share)
        return try {
            val counting = object : java.io.FilterInputStream(file.inputStream().buffered()) {
                var done = 0L
                override fun read(): Int {
                    if (isCancelled()) throw java.io.IOException("transfer cancelled")
                    val b = super.read()
                    if (b >= 0) { done += 1; onProgress(done) }
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (isCancelled()) throw java.io.IOException("transfer cancelled")
                    val n = super.read(b, off, len)
                    if (n > 0) { done += n; onProgress(done) }
                    return n
                }
            }
            counting.use { inp ->
                if (!ftp.storeFile(remotePath(share, path), inp)) return false
            }
            true
        } catch (e: Exception) {
            false
        } finally {
            close(ftp)
        }
    }

    /** Creates a remote directory. */
    fun mkdir(share: NetShare, path: String): Boolean {
        val ftp = connect(share)
        return try {
            ftp.makeDirectory(remotePath(share, path))
        } catch (e: Exception) {
            false
        } finally {
            close(ftp)
        }
    }

    /** Deletes a remote file, or a directory tree recursively. */
    fun delete(share: NetShare, path: String): Boolean {
        val ftp = connect(share)
        return try {
            deleteRemote(ftp, remotePath(share, path))
        } catch (e: Exception) {
            false
        } finally {
            close(ftp)
        }
    }

    private fun deleteRemote(ftp: FTPClient, remote: String): Boolean {
        val files = ftp.listFiles(remote) ?: return ftp.deleteFile(remote)
        if (files.isEmpty()) return ftp.removeDirectory(remote)
        for (f in files) {
            val name = f.name
            if (name == "." || name == "..") continue
            val child = if (remote.endsWith("/")) "$remote$name" else "$remote/$name"
            if (!deleteRemote(ftp, child)) return false
        }
        return ftp.removeDirectory(remote)
    }

    /** Renames a remote file or directory. */
    fun rename(share: NetShare, path: String, newName: String): Boolean {
        val ftp = connect(share)
        return try {
            val from = remotePath(share, path)
            val to = from.substringBeforeLast('/') + "/" + newName
            ftp.rename(from, to)
        } catch (e: Exception) {
            false
        } finally {
            close(ftp)
        }
    }

    /** Moves [from] onto [to], replacing an existing [to] (used by atomic upload). */
    fun moveReplace(share: NetShare, from: String, to: String): Boolean {
        val ftp = connect(share)
        return try {
            val src = remotePath(share, from)
            val dst = remotePath(share, to)
            if (ftp.rename(src, dst)) true
            else {
                // RNTO is refused when the target exists on most servers.
                deleteRemote(ftp, dst)
                ftp.rename(src, dst)
            }
        } catch (e: Exception) {
            false
        } finally {
            close(ftp)
        }
    }

    /** Returns the remote file size for integrity checks, or null. */
    fun size(share: NetShare, path: String): Long? {
        val ftp = connect(share)
        return try {
            ftp.listFiles(remotePath(share, path)).firstOrNull()?.size
        } catch (e: Exception) {
            null
        } finally {
            close(ftp)
        }
    }

    /** True for a directory, false for a file, null when unknown. */
    fun isDir(share: NetShare, path: String): Boolean? {
        val ftp = connect(share)
        return try {
            ftp.listFiles(remotePath(share, path)).firstOrNull()?.isDirectory
        } catch (e: Exception) {
            null
        } finally {
            close(ftp)
        }
    }

    /**
     * Whether [path] exists; null when the server could not be asked.
     *
     * A 550 reply is the server saying "no such file" — a real answer. Anything
     * else (dropped control connection, timeout) must stay "unknown", because
     * the caller decides from it whether a remote file may be replaced.
     */
    fun exists(share: NetShare, path: String): Boolean? {
        val ftp = connect(share)
        return try {
            val files = ftp.listFiles(remotePath(share, path))
            files != null
        } catch (e: org.apache.commons.net.ftp.FTPConnectionClosedException) {
            null
        } catch (e: java.io.IOException) {
            val code = try { ftp.replyCode } catch (_: Exception) { 0 }
            if (code == 550) false else null
        } catch (e: Exception) {
            null
        } finally {
            close(ftp)
        }
    }
}
