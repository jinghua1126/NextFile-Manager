package com.nextfile.manager.net

import android.util.Base64
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Minimal local HTTP streaming proxy so the built-in player / image viewer can
 * play remote files (SMB / WebDAV / FTP) without downloading them first.
 *
 * A media file is registered with a token; the app then opens
 * http://127.0.0.1:<port>/play/<token> which streams bytes from the remote
 * server, honouring Range requests so seeking works. Basic Auth for WebDAV is
 * injected server-side by the proxy.
 *
 * Robustness notes (video streaming focus):
 *  - Tokens stay alive while they are being used; the cleanup thread only
 *    removes jobs idle for more than 30 minutes, so long videos keep seeking.
 *  - No read timeout on the client socket: slow WebDAV/SMB sources must never
 *    be cut mid-stream (30s used to kill slow remote reads).
 *  - When the remote size is unknown, the proxy answers 200 without
 *    Content-Length and streams until EOF, which ExoPlayer handles fine.
 */
object NetStream {

    private data class Job(
        val share: NetShare,
        val path: String,
        val mime: String,
        val size: Long,
        /**
         * Stable identity of the streamed file, independent of the play token
         * (a fresh random token is minted for every [playUrl], so the URL can
         * never serve as a key for remembering anything about the file).
         */
        val key: String,
        @Volatile var lastAccess: Long = System.currentTimeMillis(),
    )

    /** How long a client gets to send its request line before it is dropped. */
    private const val HANDSHAKE_TIMEOUT_MS = 10_000

    private val jobs = ConcurrentHashMap<String, Job>()
    private val exec: ExecutorService = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private var port = 0

    /** Currently open remote streams, keyed by play token. Lets the player
     *  tear down its remote connection immediately on exit (closePlayback),
     *  instead of relying on the implicit socket-EOF chain that may never
     *  fire and leaves SMB/FTP sessions piling up on the NAS. */
    private val activeStreams = ConcurrentHashMap<String, InputStream>()

    /** Last reason a remote stream could not be opened (HTTP status, auth,
     *  Range problem, FTP/SMB error...). Surfaced on the player error screen
     *  so "Source error" stops being a mystery. */
    @Volatile
    var lastOpenError: String? = null

    /** Human-readable proxy health, shown next to player errors so a
     *  NETWORK_CONNECTION_FAILED can be told apart from a proxy that never
     *  bound ("port is not listening") vs an environment that blocks the
     *  loopback connection (VPN/global proxy). isClosed catches a ServerSocket
     *  that was silently closed after binding (isBound alone stays true). */
    val proxyStatus: String
        get() = server?.let { "proxy port=$port bound=${it.isBound} closed=${it.isClosed}" } ?: "proxy NOT STARTED"

    /** The device's LAN IPv4 (e.g. 192.168.x.x), used as a fallback proxy host
     *  when the loopback path is blocked by the device's network stack. */
    private fun lanIp(): String? {
        try {
            val nifs = java.net.NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in nifs) {
                if (nif.isLoopback || !nif.isUp) continue
                for (addr in nif.inetAddresses) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.contains(":")) continue          // skip IPv6
                    if (ip.startsWith("127.")) continue     // skip loopback
                    return ip
                }
            }
            return null
        } catch (e: Exception) {
            return null
        }
    }

    private var cleanupStarted = false

    // OkHttp client used ONLY to probe which host the player can actually
    // reach. It must behave like the player's data source (which is also
    // OkHttp with NO_PROXY), because a bare Socket probe can succeed while the
    // player's HTTP client is refused on the same loopback address.
    private val probeClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /**
     * Reads a byte range for container inspection ([readRange]). Tighter
     * timeouts than [probeClient]: this sits in front of playback, so a share
     * that cannot answer promptly must be abandoned rather than delaying the
     * first frame — the caller then falls back to its timing-based path.
     */
    private val rangeClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(1200, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /** Full HTTP-level probe through the same client the player uses. Any HTTP
     *  response (404/500 included) proves the loopback connection + request
     *  path both work; only a connection-level failure returns false. */
    private fun httpProbe(host: String, p: Int): Boolean = try {
        val req = okhttp3.Request.Builder()
            .url("http://$host:$p/__nf_probe")
            .header("Connection", "close")
            .get()
            .build()
        probeClient.newCall(req).execute().use { resp -> resp.code in 200..599 }
    } catch (e: Exception) {
        false
    }

    /** Whether the bound socket only answers on 127.0.0.1 (the normal case). */
    private var loopbackOnly = true

    /**
     * Set once loopback was refused, and never cleared.
     *
     * Without it every [proxyHost] call would start by asking for the loopback
     * bind again, find the wildcard socket still there, close it and rebind —
     * two port changes per playUrl, each one invalidating the URLs already
     * handed to the player.
     */
    @Volatile
    private var widened = false

    @Synchronized
    private fun ensureServer(loopbackOnlyWanted: Boolean = true): Int {
        // Existing server: reuse it if it is still open. isClosed catches a
        // ServerSocket that silently died after binding (isBound stays true).
        server?.let { s ->
            if (!s.isClosed && loopbackOnly == loopbackOnlyWanted) return port
            if (!s.isClosed && loopbackOnly != loopbackOnlyWanted) {
                // The device's reachability changed under us (see [proxyHost]):
                // replace the socket. Jobs live in `jobs` keyed by token, so
                // only URLs already handed out point at the retired port, and
                // those were minted before a probe had ever succeeded.
                try { s.close() } catch (_: Exception) {}
            }
            server = null
        }
        // Bind loopback by default, *not* the wildcard address.
        //
        // The wildcard was chosen so playUrl could fall back to the device's
        // LAN IP when the platform blocks loopback — but it also published the
        // proxy, which serves any file the app can reach, to every host on the
        // same network. The token in the path is the only thing guarding it.
        // [proxyHost] now widens the bind only after the loopback probe has
        // actually failed, so the normal case is unreachable from outside.
        // Never throw here: a transient bind failure must not surface as "no
        // app can open this file" in the UI.
        var lastErr: String? = null
        for (attempt in 0..2) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                val addr = if (loopbackOnlyWanted) {
                    java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0)
                } else {
                    java.net.InetSocketAddress(0)
                }
                s.bind(addr, 50)
                server = s
                loopbackOnly = loopbackOnlyWanted
                port = s.localPort
                Thread({ acceptLoop(s) }, "netstream-accept").apply { isDaemon = true; start() }
                if (!cleanupStarted) {
                    cleanupStarted = true
                    Thread({ cleanupLoop() }, "netstream-cleanup").apply { isDaemon = true; start() }
                }
                return port
            } catch (e: Exception) {
                lastErr = e.message
                android.util.Log.e("NextFileNS", "ensureServer attempt=$attempt err=${e.message}")
                try { Thread.sleep(150) } catch (_: InterruptedException) { break }
            }
        }
        lastOpenError = "proxy bind failed: $lastErr"
        return port
    }

    /** Result of the last host probe, valid for [chosenPort] only. A grid of
     *  thumbnails mints one URL per picture, and probing twice per URL put two
     *  synchronous HTTP round trips *per thumbnail* on the composition thread
     *  (a list of 30 pictures blocked the UI for seconds). The host cannot
     *  change while the server socket lives, so one probe per bound port is
     *  enough; [ensureServer] reporting a new port invalidates it. */
    @Volatile
    private var chosenHost: String? = null

    @Volatile
    private var chosenPort = -1

    /** Chooses the proxy host the player should connect to: prefer loopback,
     *  fall back to the LAN IP when the device blocks loopback connections.
     *  The probe uses the same HTTP client (OkHttp) as the player so the
     *  chosen host is one the player is guaranteed to reach.
     *
     *  Only a *successful* probe is remembered: when the device's network is
     *  refusing loopback right now (VPN still starting, Wi-Fi re-associating)
     *  the next call has to probe again instead of pinning the fallback. */
    private fun proxyHost(): String {
        var p = ensureServer(loopbackOnlyWanted = !widened)
        chosenHost?.let { if (chosenPort == p) return it }
        if (httpProbe("127.0.0.1", p)) {
            chosenHost = "127.0.0.1"
            chosenPort = p
            return "127.0.0.1"
        }
        // Loopback is refused (a VPN or a global proxy is the usual reason).
        // Widen the socket so the LAN fallback can reach it at all, then give
        // loopback one more try on the fresh socket before going outside.
        widened = true
        p = ensureServer(loopbackOnlyWanted = false)
        if (httpProbe("127.0.0.1", p)) {
            lastOpenError = null
            chosenHost = "127.0.0.1"
            chosenPort = p
            return "127.0.0.1"
        }
        val lan = lanIp()
        if (lan != null && httpProbe(lan, p)) {
            lastOpenError = null
            chosenHost = lan
            chosenPort = p
            return lan
        }
        lastOpenError = "loopback refused and LAN fallback unavailable"
        return "127.0.0.1"
    }

    /** Drops jobs that have not been touched for > 30 minutes. */
    private fun cleanupLoop() {
        while (true) {
            try {
                Thread.sleep(60_000L)
            } catch (e: InterruptedException) {
                return
            }
            val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
            val now = System.currentTimeMillis()
            jobs.entries.removeIf { (_, job) ->
                // a job still being played should never be evicted; keep it
                // while lastAccess is recent
                job.lastAccess < cutoff && now - job.lastAccess > 0
            }
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            try {
                val sock = s.accept()
                exec.execute { handle(sock) }
            } catch (e: Exception) {
                if (s.isClosed) return
            }
        }
    }

    /** Registers a remote file and returns a playable http URL. The host is
     *  picked by probing: loopback normally, LAN IP when the device's network
     *  stack blocks loopback connections. Never throws for a dead port — the
     *  proxy is (re)started inside proxyHost(); worst case the player error
     *  screen shows the diagnostic via lastOpenError. */
    fun playUrl(share: NetShare, path: String, mime: String, size: Long): String {
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        jobs[token] = Job(share, path, mime, size, identityOf(share, path))
        val host = proxyHost()
        return "http://$host:$port/play/$token"
    }

    /**
     * Drops the job behind a [`/play/`] URL. Callers that mint a batch of URLs
     * for a page (album thumbnails) release them when the page goes away: a
     * browse through several albums would otherwise park hundreds of jobs for
     * the full idle timeout.
     */
    fun releasePlayUrl(url: String?) {
        if (url.isNullOrEmpty()) return
        val token = android.net.Uri.parse(url)
            .path?.substringAfter("/play/", "")?.substringBefore("/")
            ?: return
        jobs.remove(token)
    }

    /** Protocol + server + path: survives app restarts and re-configuration of
     *  the same share, unlike the share id or the play token. */
    private fun identityOf(share: NetShare, path: String): String =
        "net://${share.type.key}/${share.host}:${share.port}$path"

    /**
     * Identity of the remote file behind a `/play/` URL, or null when [uri] is
     * not one of ours (or its job already expired). Callers use it as a
     * persistence key — the URL itself changes on every playback.
     */
    fun stableKey(uri: String?): String? {
        if (uri.isNullOrEmpty()) return null
        val parsed = android.net.Uri.parse(uri)
        if (!isPlayUrl(parsed)) return null
        val token = parsed.path?.substringAfter("/play/", "")?.substringBefore("/") ?: return null
        return jobs[token]?.key
    }

    /**
     * Reads [len] bytes at [offset] from one of our [`/play/`] URLs, via a
     * single Range request through the same NO_PROXY client the player uses.
     * Null means "could not be read" — a caller probing a container must then
     * fall back to its timing-based path instead of guessing.
     */
    fun readRange(url: String, offset: Long, len: Int): ByteArray? {
        if (len <= 0 || offset < 0) return null
        return try {
            val req = okhttp3.Request.Builder()
                .url(url)
                .header("Range", "bytes=$offset-${offset + len - 1}")
                .header("Accept-Encoding", "identity")
                .header("Connection", "close")
                .get()
                .build()
            rangeClient.newCall(req).execute().use { resp ->
                // Only an exact 206 proves the share honoured the offset. A 200
                // would mean the body starts at byte 0, which is useless here.
                if (resp.code != 206) {
                    null
                } else {
                    val body = resp.body
                    if (body == null) {
                        null
                    } else {
                        val out = ByteArray(len)
                        val input = body.byteStream()
                        var total = 0
                        while (total < len) {
                            val n = input.read(out, total, len - total)
                            if (n < 0) break
                            total += n
                        }
                        if (total == len) out else out.copyOf(total)
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** True when [uri] is one of this proxy's `/play/` URLs.
     *
     *  The host cannot be compared because [proxyHost] may fall back to the
     *  device's LAN IP when loopback is blocked; the port is what identifies
     *  the proxy unambiguously. Callers use this to tell "a remote file that is
     *  actually streamed from a LAN share by us" apart from "a plain http URL",
     *  which matters because the former can stall exactly like a local file. */
    fun isPlayUrl(uri: android.net.Uri?): Boolean {
        if (uri == null) return false
        if (!"http".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.port <= 0 || uri.port != port) return false
        return uri.path?.startsWith("/play/") == true
    }

    /** Closes the active remote stream for a play URL immediately. Called by
     *  the player on exit so the SMB/FTP/WebDAV session is torn down right
     *  away — lingering streams previously piled up NAS sessions until the
     *  implicit socket-EOF chain happened to fire. */
    fun closePlayback(uri: String?) {
        if (uri.isNullOrEmpty()) return
        val token = uri.substringAfter("/play/", "").substringBefore("/")
        if (token.isEmpty()) return
        jobs.remove(token)
        try { activeStreams.remove(token)?.close() } catch (_: Exception) {}
    }

    private fun handle(sock: Socket) {
        try {
            // No read timeout: a slow remote source must be allowed to take its
            // time. The OS keeps the socket alive; the player aborts if needed.
            // TCP_NODELAY + larger buffers keep the loopback hop snappy when
            // the remote source trickles small chunks (SMB/FTP low buffer).
            sock.setTcpNoDelay(true)
            try { sock.setReceiveBufferSize(256 * 1024) } catch (_: Exception) {}
            try { sock.setSendBufferSize(256 * 1024) } catch (_: Exception) {}
            // Bound the *handshake* only. There used to be no read timeout at
            // all, which is right for the body (a slow NAS must never be cut
            // mid-stream) but wrong for the request line: a client that
            // connected and then said nothing held a worker thread forever.
            // The timeout is cleared once the headers are in.
            try { sock.soTimeout = HANDSHAKE_TIMEOUT_MS } catch (_: Exception) {}
            val input = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
            val line = input.readLine() ?: return
            val parts = line.split(" ")
            if (parts.size < 2 || parts[0] != "GET") {
                respond(sock, 405, "Method Not Allowed", null, null)
                return
            }
            val path = parts[1]
            val token = path.substringAfter("/play/", "").substringBefore("/")
            val job = jobs[token]
            if (job == null) {
                respond(sock, 404, "Not Found", null, null)
                return
            }
            job.lastAccess = System.currentTimeMillis()

            // Parse headers (only Range matters)
            var rangeStart = -1L
            var rangeEnd = -1L
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", true)) {
                    // Header looks like "Range: bytes=0-1023". Split on the
                    // colon (case-insensitive) then on the "=" so the value
                    // "bytes=0-1023" yields start/end correctly. The old code
                    // took everything after the first "=" which already cut
                    // "bytes=" away, so the prefix check was always false and
                    // every Range request was silently served as a full 200.
                    val spec = h.substringAfter(":", "").trim()
                    if (spec.startsWith("bytes=", ignoreCase = true)) {
                        val r = spec.substringAfter("=").trim().split("-")
                        rangeStart = r.getOrNull(0)?.toLongOrNull() ?: -1
                        rangeEnd = r.getOrNull(1)?.toLongOrNull() ?: -1
                    }
                }
            }

            // Headers are in: from here on the socket must never time out,
            // slow remote sources included.
            try { sock.soTimeout = 0 } catch (_: Exception) {}

            val total = job.size
            val partial = rangeStart >= 0 && total > 0
            val start = if (partial) rangeStart.coerceIn(0, total - 1) else 0L
            val end = if (partial) {
                if (rangeEnd >= 0) rangeEnd.coerceAtMost(total - 1) else total - 1
            } else {
                if (total > 0) total - 1 else -1L
            }

            val stream = openStream(job, start) ?: run {
                val detail = lastOpenError ?: "remote source refused the stream"
                respond(sock, 500, "Stream Open Failed", "text/plain", detail.toByteArray())
                return
            }
            activeStreams[token] = stream
            stream.use { body ->
                val header = StringBuilder()
                header.append("HTTP/1.1 ")
                header.append(
                    when {
                        partial -> "206 Partial Content"
                        total > 0 -> "200 OK"
                        else -> "200 OK"
                    }
                ).append("\r\n")
                header.append("Content-Type: ").append(job.mime.ifEmpty { "application/octet-stream" }).append("\r\n")
                header.append("Accept-Ranges: bytes\r\n")
                if (partial) {
                    header.append("Content-Range: bytes $start-$end/$total\r\n")
                    header.append("Content-Length: ").append(end - start + 1).append("\r\n")
                } else if (total > 0) {
                    header.append("Content-Length: ").append(total).append("\r\n")
                }
                header.append("Connection: close\r\n\r\n")
                sock.getOutputStream().write(header.toString().toByteArray(Charsets.US_ASCII))
                sock.getOutputStream().flush()

                var remaining = if (partial) end - start + 1 else if (total > 0) total else Long.MAX_VALUE
                val buf = ByteArray(128 * 1024)
                while (remaining > 0) {
                    // min(buffer, remaining). The old `coerceAtMost(…
                    // coerceAtLeast(…))` collapsed to always "buffer", so a
                    // seek read 128 KB past the requested range and wrote bytes
                    // beyond the Content-Length it had just announced.
                    val want = if (remaining == Long.MAX_VALUE) buf.size
                    else minOf(buf.size.toLong(), remaining).toInt()
                    val n = body.read(buf, 0, want)
                    if (n < 0) break
                    if (n > 0) {
                        sock.getOutputStream().write(buf, 0, n)
                        if (remaining != Long.MAX_VALUE) remaining -= n
                    }
                }
                sock.getOutputStream().flush()
            }
            activeStreams.remove(token, stream)
        } catch (e: Exception) {
            // connection aborted mid-stream (seek while playing): acceptable
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    /** Opens the remote file as a stream, already positioned at [offset].
     *  Transient negotiation hiccups (SMB first connect, WebDAV auth) get one
     *  quick retry before the proxy answers 500, so the player does not fail
     *  on a momentary source-side stall.
     *
     *  The whole open is bounded by a 20s deadline: a NAS that hangs in
     *  session negotiation / connect used to leave the proxy silent for 60s+,
     *  and the player reported a vague ERROR_CODE_IO_NETWORK_CONNECTION_FAILED.
     *  Now the proxy answers 500 quickly and the error screen shows the real
     *  reason via [lastOpenError] (e.g. "remote open timeout after 20s (SMB)"). */
    private fun openStream(job: Job, offset: Long): InputStream? {
        var last: String? = null
        for (attempt in 0..1) {
            // The worker may finish *after* the deadline and hand back a live
            // stream nobody will read. `cancel(true)` cannot help — the stream
            // is created after the interrupt lands — so the worker itself
            // closes whatever it produced once [abandoned] is set.
            val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
            val future = exec.submit<InputStream?> {
                val opened = when (job.share.type) {
                    ShareType.SMB -> SmbClient.stream(job.share, job.path, offset)
                    ShareType.WEBDAV -> WebDavClient.stream(job.share, job.path, offset)
                    ShareType.FTP -> FtpClient.stream(job.share, job.path, offset)
                }
                if (abandoned.get()) {
                    try { opened?.close() } catch (_: Exception) {}
                    null
                } else {
                    opened
                }
            }
            val s = try {
                future.get(20, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Exception) {
                abandoned.set(true)
                future.cancel(true)
                last = when (e) {
                    is java.util.concurrent.TimeoutException ->
                        "remote open timeout after 20s (${job.share.type})"
                    else -> e.message ?: e.javaClass.simpleName
                }
                android.util.Log.w("NextFileNS", "openStream $offset attempt=$attempt err=$last")
                null
            }
            if (s != null) {
                lastOpenError = null
                return s
            }
            if (last == null) last = "empty stream (${job.share.type})"
            try { Thread.sleep(300) } catch (_: InterruptedException) { break }
        }
        lastOpenError = last
        return null
    }

    @Suppress("unused")
    private fun respond(
        sock: Socket,
        code: Int,
        msg: String,
        contentType: String?,
        body: ByteArray?,
    ) {
        val out = sock.getOutputStream()
        out.write("HTTP/1.1 $code $msg\r\nConnection: close\r\n\r\n".toByteArray())
        if (body != null) out.write(body)
        out.flush()
    }

    internal fun basicAuth(user: String, pass: String): String {
        val raw = "$user:$pass"
        return "Basic " + Base64.encodeToString(raw.toByteArray(), Base64.NO_WRAP)
    }
}
