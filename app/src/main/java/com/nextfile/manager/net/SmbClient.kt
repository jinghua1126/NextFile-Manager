package com.nextfile.manager.net

import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import java.io.File
import java.util.Properties

/** SMB client backed by jcifs-ng. */
object SmbClient {

    /** Shared CIFSContexts keyed by (host|port|user|passHash). Reusing one
     *  context per server lets jcifs-ng pool SMB sessions across operations —
     *  before, every list/stream/download built a fresh BaseContext (a brand
     *  new TCP+SMB session), and frequent playback piled up NAS sessions
     *  until the server rejected them (0xC000009A / insufficient resources). */
    private val contexts = java.util.concurrent.ConcurrentHashMap<String, CIFSContext>()

    private fun context(share: NetShare): CIFSContext {
        val key = "${share.host.trim()}|${share.port}|${share.user}|${share.pass.hashCode()}"
        return contexts.getOrPut(key) {
            val base = BaseContext(PropertyConfiguration(Properties()))
            if (share.user.isEmpty()) base.withAnonymousCredentials()
            else base.withCredentials(NtlmPasswordAuthenticator(share.user, share.pass))
        }
    }

    private fun url(share: NetShare, path: String): String {
        var host = share.host.trim().substringAfter("://", share.host.trim()).trimEnd('/')
        val port = if (share.port > 0 && share.port != 445) ":${share.port}" else ""
        val p = path.trim('/')
        return "smb://$host$port/$p"
    }

    /** Converts a full smb://host/... URL into a server-relative path ("/share/sub"). */
    private fun relativePath(full: String): String {
        val afterScheme = full.substringAfter("://", full)
        val afterHost = afterScheme.substringAfter('/', afterScheme)
        return "/" + afterHost.trim('/')
    }

    fun list(share: NetShare, path: String): List<NetEntry> {
        // Trailing slash is required by jcifs-ng to enumerate a directory.
        val f = SmbFile(url(share, path) + "/", context(share))
        if (!f.exists()) return emptyList()
        return f.listFiles().mapNotNull { sf ->
            val name = sf.name
            if (name.isEmpty() || name == "." || name == "..") null
            else NetEntry(
                name = name,
                path = relativePath(sf.path),
                isDir = sf.isDirectory,
                size = sf.length(),
                lastModified = sf.lastModified,
            )
        }.sortedBy { it.isDir }
    }

    fun download(
        share: NetShare,
        path: String,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Boolean {
        return try {
            dest.parentFile?.mkdirs()
            // Must build a full smb://host/... URL (path alone fails to resolve).
            // No exists() pre-check: jcifs resolves on first IO anyway, and a
            // failed check (negotiation hiccup) used to abort valid downloads.
            val f = SmbFile(url(share, path), context(share))
            var done = 0L
            f.inputStream.use { ins ->
                dest.outputStream().use { outs ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) {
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
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Streams a remote file positioned at [offset] for the local HTTP proxy. */
    fun stream(share: NetShare, path: String, offset: Long): java.io.InputStream {
        val f = SmbFile(url(share, path), context(share))
        // Cap connection/session setup: a dead or very slow NAS must not hang
        // the proxy's openStream forever (jcifs has no default connect
        // timeout). 15s only bounds the OPEN phase — playback reads below
        // stay unthrottled, so slow-but-alive servers are not affected.
        try { f.setConnectTimeout(15_000) } catch (_: Exception) {}
        // Read-timeout backstop: if the proxy's 20s open deadline cancels the
        // job, a jcifs read may ignore the interrupt and leave the session
        // open forever (blocking sockets don't respond to Thread.interrupt).
        // 60s matches the player's read timeout, so slow-but-alive streams
        // are unaffected while abandoned sessions self-release.
        try { f.setReadTimeout(60_000) } catch (_: Exception) {}
        // BufferedInputStream cuts the per-read SMB round trips sharply,
        // which matters for high-bitrate video over slow LAN servers.
        val stream = java.io.BufferedInputStream(f.inputStream, 128 * 1024)
        if (offset > 0) {
            var skipped = 0L
            while (skipped < offset) {
                val n = stream.skip(offset - skipped)
                if (n <= 0) break
                skipped += n
            }
        }
        return stream
    }

    /** Best-effort NetBIOS name lookup for a LAN IP. */
    fun resolveName(host: String): String? = try {
        val ctx = BaseContext(PropertyConfiguration(Properties()))
        val addr = ctx.nameServiceClient.getNbtByName(host)
        addr.hostName.takeIf { it.isNotBlank() && !it.equals(host, ignoreCase = true) }
    } catch (e: Exception) {
        null
    }

    /** Uploads a local file to a remote path. */
    fun upload(
        share: NetShare,
        path: String,
        file: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Boolean = try {
        val f = SmbFile(url(share, path), context(share))
        var done = 0L
        f.outputStream.use { out ->
            file.inputStream().use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (isCancelled()) return false
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    onProgress(done)
                }
            }
        }
        true
    } catch (e: Exception) {
        false
    }

    /** Creates a remote directory (and any missing parents). */
    fun mkdir(share: NetShare, path: String): Boolean = try {
        val f = SmbFile(url(share, path) + "/", context(share))
        if (f.exists()) true else {
            f.mkdirs()
            f.exists()
        }
    } catch (e: Exception) {
        false
    }

    /** Deletes a remote file or directory tree. */
    fun delete(share: NetShare, path: String): Boolean = try {
        val f = SmbFile(url(share, path), context(share))
        if (f.isDirectory) deleteTree(f) else f.delete()
        true
    } catch (e: Exception) {
        false
    }

    private fun deleteTree(f: SmbFile) {
        for (c in f.listFiles()) {
            if (c.isDirectory) deleteTree(c) else c.delete()
        }
        f.delete()
    }

    /** Renames a remote file or directory. */
    fun rename(share: NetShare, path: String, newName: String): Boolean = try {
        val src = url(share, path)
        val parent = src.substringBeforeLast('/')
        val f = SmbFile(src, context(share))
        f.renameTo(SmbFile("$parent/$newName", context(share)))
        true
    } catch (e: Exception) {
        false
    }

    /** Moves [from] onto [to] (server-relative), replacing an existing [to]. */
    fun moveReplace(share: NetShare, from: String, to: String): Boolean {
        return try {
            val src = SmbFile(url(share, from), context(share))
            if (!src.exists()) {
                false
            } else {
                val dst = SmbFile(url(share, to), context(share))
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
                SmbFile(url(share, to), context(share)).exists()
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Returns the remote file size for integrity checks, or null. */
    fun size(share: NetShare, path: String): Long? = try {
        SmbFile(url(share, path), context(share)).length().takeIf { it >= 0 }
    } catch (e: Exception) {
        null
    }

    /** True for a directory, false for a file, null when unknown. */
    fun isDir(share: NetShare, path: String): Boolean? {
        return try {
            if (path.trim('/').isEmpty()) true // share root
            else SmbFile(url(share, path), context(share)).isDirectory
        } catch (e: Exception) {
            null
        }
    }

    /** Whether [path] exists; null when the server could not be asked. */
    fun exists(share: NetShare, path: String): Boolean? = try {
        if (path.trim('/').isEmpty()) true
        else SmbFile(url(share, path), context(share)).exists()
    } catch (e: Exception) {
        null
    }
}
