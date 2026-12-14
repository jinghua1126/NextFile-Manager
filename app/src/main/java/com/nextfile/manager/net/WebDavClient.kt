package com.nextfile.manager.net

import okhttp3.CertificatePinner
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * WebDAV client implemented directly on OkHttp (no sardine dependency).
 *
 * Why not sardine: its credentials flow relies on the OkHttp Authenticator reacting
 * to a 401 challenge; many NAS / personal-WebDAV servers answer with a malformed or
 * missing WWW-Authenticate header (or require auth immediately), so sardine reports
 * "connection failed" for both http and https. Here the Authorization header is
 * attached to every request up-front, and http / https / self-signed certs are all
 * accepted, so real-world servers connect consistently.
 */
object WebDavClient {

    private val XML = "application/xml; charset=utf-8".toMediaType()
    private const val PROPFIND_BODY =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<d:propfind xmlns:d=\"DAV:\"><d:allprop/></d:propfind>"

    /** Fully permissive trust manager: accepts self-signed and untrusted certs. */
    private val permissiveClient: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        try {
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            OkHttpClient.Builder()
                .sslSocketFactory(ssl.socketFactory, trustAll)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        } catch (e: Exception) {
            OkHttpClient()
        }
    }

    /**
     * Normalises a user-entered host into (scheme, host[:port], basePath).
     * Accepts bare hosts, "host:port", "http(s)://host[:port]/prefix/..." and the
     * optional NetShare.path root, merging any prefix into a single basePath so
     * that every pasted style connects and stays consistent when navigating.
     */
    private fun parts(share: NetShare): Triple<String, String, String> {
        var h = share.host.trim().trimEnd('/')
        var scheme = share.scheme.ifEmpty { "http" }.lowercase()
        var base = ""
        if (h.contains("://")) {
            val split = h.split("://", limit = 2)
            if (split.size == 2) {
                scheme = split[0].lowercase()
                h = split[1]
            }
        }
        val slash = h.indexOf('/')
        if (slash >= 0) {
            base = h.substring(slash).trim('/')
            h = h.substring(0, slash)
        }
        val sharePath = share.path.trim('/').takeIf { it.isNotEmpty() }
        if (sharePath != null) {
            base = (base + "/" + sharePath).trim('/')
        }
        // If the host already carries an explicit port, do NOT append the port field.
        val port = if (share.port > 0 && !h.contains(':')) ":${share.port}" else ""
        return Triple(scheme, h + port, if (base.isNotEmpty()) "/$base" else "")
    }

    /** Full URL for a server-relative path, e.g. "http://host:8080/dav/sub".
     *  Every path segment is percent-encoded so names containing '#', '?',
     *  '%', spaces or brackets cannot break the request (OkHttp would treat
     *  '#' as a fragment start, '?' as a query start, raw '%' as invalid). */
    private fun url(share: NetShare, path: String): String {
        val (scheme, hostPort, base) = parts(share)
        val p = path.trimEnd('/')
        val encoded = p.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) seg else android.net.Uri.encode(seg)
        }
        val joined = if (encoded.isEmpty()) "/" else encoded
        return "$scheme://$hostPort$base$joined"
    }

    /**
     * Per-host clients.
     *
     * The trust manager below stays permissive on purpose — a self-signed
     * certificate is the normal case for the NAS boxes this feature is for, and
     * refusing them would break every existing share. What makes that safe is
     * the pin: the certificate seen on the first connection is remembered, and a
     * different one for the same host is refused from then on. "Accept anything,
     * every time" is what let a man in the middle read the Basic-auth header on
     * every single request, since that header carries the NAS password.
     */
    private val clientCache = java.util.concurrent.ConcurrentHashMap<String, OkHttpClient>()

    private fun clientForHost(host: String): OkHttpClient = clientCache.getOrPut(host) {
        val builder = permissiveClient.newBuilder()
        val ctx = com.nextfile.manager.util.AppCtx.get()
        val pinned = ctx?.let { com.nextfile.manager.data.Preferences.certPin(it, host) }
        if (!pinned.isNullOrEmpty()) {
            try {
                builder.certificatePinner(CertificatePinner.Builder().add(host, pinned).build())
            } catch (e: Exception) {
                // A malformed stored pin must not brick the share.
            }
        }
        builder.eventListener(object : EventListener() {
            override fun secureConnectEnd(call: okhttp3.Call, handshake: Handshake?) {
                val c = ctx ?: return
                val cert = handshake?.peerCertificates?.firstOrNull() ?: return
                if (!com.nextfile.manager.data.Preferences.certPin(c, host).isNullOrEmpty()) return
                val pin = try {
                    val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    "sha256/" + android.util.Base64.encodeToString(
                        digest, android.util.Base64.NO_WRAP,
                    )
                } catch (e: Exception) {
                    return
                }
                com.nextfile.manager.data.Preferences.setCertPin(c, host, pin)
                // Rebuild next time so the pin is actually enforced.
                clientCache.remove(host)
            }
        })
        builder.build()
    }

    /**
     * The client for [share]'s host.
     *
     * Resolved from the URL the share produces, not from the raw host field: a
     * share may be typed as an IP, a bare hostname, or a whole URL with a path,
     * and the certificate belongs to whatever ends up in the request line.
     */
    private fun clientForShare(share: NetShare): OkHttpClient {
        val host = try {
            url(share, "").toHttpUrlOrNull()?.host
        } catch (e: Exception) {
            null
        } ?: com.nextfile.manager.data.Preferences.pinHost(share.host)
        return clientForHost(host)
    }

    private fun authHeader(share: NetShare): Pair<String, String>? =
        if (share.user.isNotEmpty()) {
            "Authorization" to NetStream.basicAuth(share.user, share.pass)
        } else null

    private fun call(share: NetShare, u: String, method: String, body: String? = null): okhttp3.Response {
        val builder = Request.Builder().url(u).method(method, body?.toRequestBody(XML))
        if (method == "PROPFIND") {
            // Depth: 1 is required for a directory listing; without it most
            // WebDAV servers (e.g. WsgiDAV) only return the collection itself.
            builder.header("Depth", "1")
        }
        authHeader(share)?.let { (k, v) -> builder.header(k, v) }
        return clientForShare(share).newCall(builder.build()).execute()
    }

    /**
     * Converts an absolute resource URL into a path relative to the share base
     * (e.g. base "/dav" + "http://host:8080/dav/sub/f" -> "/sub/f").
     * Accepts both absolute URLs and server-relative hrefs (e.g. "/dav/f"),
     * and decodes the final segment so percent-encoded names display correctly.
     */
    private fun rel(raw: String?, base: String): String? {
        if (raw.isNullOrEmpty()) return null
        val afterProto = if (raw.contains("://")) raw.substringAfter("://") else raw
        val segments = afterProto.substringAfter('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return "/"
        // Decode every segment (not just the last one) so parent directories
        // render their real names in breadcrumbs instead of %XX escapes.
        val dec = segments.map { decodeSegment(it) }
        var p = "/" + dec.dropLast(1).joinToString("/")
        p = if (p == "/") "/${dec.last()}"
        else "$p/${dec.last()}"
        if (base.isNotEmpty()) {
            if (p == base) p = ""
            else if (p.startsWith("$base/")) p = p.removePrefix(base)
        }
        if (p.isEmpty()) p = "/"
        if (!p.startsWith("/")) p = "/$p"
        return p
    }

    private fun decodeSegment(s: String): String = try {
        // URLDecoder would turn a literal '+' in a file name into a space;
        // protect it first, then decode the rest of the escapes.
        java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        s
    }

    fun list(share: NetShare, path: String): List<NetEntry> {
        // Collections are always listed with a trailing slash: some servers
        // (Apache mod_dav, NAS boxes) answer 404 for a PROPFIND on the
        // slash-less collection URL.
        val dirPath = if (path.endsWith("/")) path else "$path/"
        val u = url(share, dirPath)
        val resp = call(share, u, "PROPFIND", PROPFIND_BODY)
        resp.use {
            if (it.code != 207 && it.code !in 200..299) {
                throw java.io.IOException("HTTP ${it.code}")
            }
            val body = it.body?.string() ?: ""
            val base = parts(share).third
            val requested = rel(u, base)
            val r = parseMultiStatus(body, base, requested)
            android.util.Log.d("NextFileWD", "list $u code=${it.code} parsed=${r.size}")
            return r
        }
    }

    private fun parseMultiStatus(xml: String, base: String, requested: String?): List<NetEntry> {
        val out = mutableListOf<NetEntry>()
        try {
            val factory = XmlPullParserFactory.newInstance()
            // Namespace processing must be enabled: without it getName() returns
            // the prefixed "ns0:response" and getNamespace() is empty, so the
            // DAV: matching below fails and listings come back empty.
            factory.setNamespaceAware(true)
            val parser = factory.newPullParser()
            parser.setInput(xml.reader())
            var event = parser.eventType
            var href: String? = null
            var isCollection = false
            var length = 0L
            var modified: Long = 0
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name
                        if (name == "response" && parser.namespace == "DAV:") {
                            href = null; isCollection = false; length = 0L; modified = 0
                        } else if (name == "href") {
                            href = parser.nextText()
                        } else if (name == "collection" && parser.namespace == "DAV:") {
                            isCollection = true
                        } else if (name == "getcontentlength" && parser.namespace == "DAV:") {
                            length = parser.nextText().trim().toLongOrNull() ?: 0L
                        } else if (name == "getlastmodified" && parser.namespace == "DAV:") {
                            modified = parseHttpDate(parser.nextText())
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "response" && parser.namespace == "DAV:") {
                            if (href != null) {
                                val resPath = rel(href, base)
                                val name = resPath?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
                                if (name != null && resPath != "/" && resPath != requested) {
                                    out.add(
                                        NetEntry(
                                            name = name,
                                            path = resPath,
                                            isDir = isCollection,
                                            size = length,
                                            lastModified = modified,
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: Exception) {
            // Fall back to a tolerant href scan if the XML is non-standard.
            return fallbackParse(xml, base, requested)
        }
        return out
    }

    private fun fallbackParse(xml: String, base: String, requested: String?): List<NetEntry> {
        val out = mutableListOf<NetEntry>()
        val hrefRe = Regex("<[^:>]*:?href[^>]*>([^<]*)</[^>]*>")
        // Property values usually follow their href inside the same <response>.
        // Extract real size and last-modified even from non-standard XML so the
        // detail dialogs (and list rows) show real data instead of 0/—.
        val sizeRe = Regex("<(?:[^:>]*:)?getcontentlength>\\s*([0-9]+)\\s*</(?:[^:>]*:)?getcontentlength>")
        val dateRe = Regex("<(?:[^:>]*:)?getlastmodified>\\s*([^<]+)\\s*</(?:[^:>]*:)?getlastmodified>")
        for (m in hrefRe.findAll(xml)) {
            val raw = m.groupValues[1].trim()
            val resPath = rel(raw, base) ?: continue
            val name = resPath.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: continue
            if (resPath == "/" || resPath == requested) continue
            // Look at the ~1 KB after this href for the collection marker and
            // the contentlength / getlastmodified properties.
            val tail = xml.substring(m.range.last + 1, minOf(xml.length, m.range.last + 1024))
            val length = sizeRe.find(tail)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val modified = dateRe.find(tail)?.groupValues?.get(1)?.let { parseHttpDate(it) } ?: 0L
            out.add(
                NetEntry(
                    name = name,
                    path = resPath,
                    isDir = tail.contains("collection"),
                    size = length,
                    lastModified = modified,
                )
            )
        }
        return out
    }

    private fun parseHttpDate(s: String): Long {
        return try {
            java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                .parse(s.trim())?.time ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    fun download(
        share: NetShare,
        path: String,
        dest: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Boolean {
        // One retry: transient 5xx / connection drops on NAS boxes are common.
        for (attempt in 0..1) {
            // A cancelled download must not be retried: the retry re-issued the
            // GET and copied the whole file again, so pressing Cancel on a large
            // file looked like it did nothing (and doubled the transferred bytes).
            if (isCancelled()) return false
            try {
                val resp = call(share, url(share, path), "GET")
                val ok = resp.use {
                    if (!it.isSuccessful) {
                        android.util.Log.w("NextFileWD", "download $path code=${it.code} attempt=$attempt")
                        false
                    } else {
                        val input = it.body?.byteStream() ?: return@use false
                        var streamOk = true
                        var done = 0L
                        input.use { ins ->
                            dest.outputStream().use { outs ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    if (isCancelled()) { streamOk = false; break }
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    outs.write(buf, 0, n)
                                    done += n
                                    onProgress(done)
                                }
                            }
                        }
                        if (!streamOk) {
                            try { dest.delete() } catch (_: Exception) {}
                        }
                        streamOk
                    }
                }
                if (ok) return true
            } catch (e: Exception) {
                android.util.Log.w("NextFileWD", "download $path err=${e.message} attempt=$attempt")
            }
        }
        return false
    }

    /**
     * Streams a remote file positioned at [offset]; Basic Auth + Range handled
     * directly. When the server ignores Range (answers 200 for offset > 0) we
     * throw instead of letting the caller label a from-zero stream as starting
     * at [offset] — that mismatch used to produce garbled video.
     */
    fun stream(share: NetShare, path: String, offset: Long): InputStream {
        val u = url(share, path)
        val builder = Request.Builder().url(u)
        if (offset > 0) builder.header("Range", "bytes=$offset-")
        authHeader(share)?.let { (k, v) -> builder.header(k, v) }
        val resp = clientForShare(share).newCall(builder.build()).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw java.io.IOException("HTTP ${resp.code}")
        }
        if (offset > 0 && resp.code == 200) {
            // Server ignored our Range request: the body starts at 0, not at
            // offset. Streaming it would misalign every byte.
            resp.close()
            throw java.io.IOException("Range not supported")
        }
        if (offset > 0 && resp.code == 206) {
            // Sanity-check the Content-Range start; if the server answered a
            // different position, fail loudly rather than play garbage.
            val cr = resp.header("Content-Range")
            val actual = cr?.let { Regex("""bytes\s+(\d+)-""").find(it)?.groupValues?.get(1)?.toLongOrNull() }
            if (actual != null && actual != offset) {
                resp.close()
                throw java.io.IOException("Range mismatch: want $offset got $actual")
            }
        }
        return resp.body?.byteStream() ?: throw java.io.IOException("empty body")
    }

    /** Uploads a local file to a remote path via PUT (one retry); streams the
     *  body so a cancelled transfer stops mid-file and removes the partial
     *  remote file. */
    fun upload(
        share: NetShare,
        path: String,
        file: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): Boolean {
        for (attempt in 0..1) {
            try {
                val builder = Request.Builder()
                    .url(url(share, path))
                    .method("PUT", cancelableBody(file, isCancelled, onProgress))
                authHeader(share)?.let { (k, v) -> builder.header(k, v) }
                val ok = clientForShare(share).newCall(builder.build()).execute().use { it.isSuccessful }
                if (ok) return true
                android.util.Log.w("NextFileWD", "upload $path failed attempt=$attempt")
            } catch (e: Exception) {
                android.util.Log.w("NextFileWD", "upload $path err=${e.message} attempt=$attempt")
                // Remove the partial remote file left behind by a cancelled PUT.
                // The server may still be unwinding the interrupted request, so
                // retry briefly instead of leaving a half-written file behind.
                if (isCancelled()) {
                    // The server may still be unwinding the interrupted PUT for
                    // a while (wsgidav can keep writing after the client broke
                    // the connection), so retry the cleanup over a longer window.
                    for (i in 0..4) {
                        try {
                            if (delete(share, path)) break
                        } catch (_: Exception) {}
                        try { Thread.sleep(500) } catch (_: Exception) {}
                    }
                    return false
                }
            }
        }
        return false
    }

    private fun cancelableBody(
        file: File,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ): okhttp3.RequestBody =
        object : okhttp3.RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = file.length()
            override fun writeTo(sink: okio.BufferedSink) {
                file.inputStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        if (isCancelled()) throw java.io.IOException("transfer cancelled")
                        val n = ins.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        written += n
                        onProgress(written)
                    }
                }
            }
        }

    /** Creates a remote collection (directory). */
    fun mkdir(share: NetShare, path: String): Boolean = try {
        val builder = Request.Builder().url(url(share, path) + "/").method("MKCOL", null)
        authHeader(share)?.let { (k, v) -> builder.header(k, v) }
        val resp = clientForShare(share).newCall(builder.build()).execute()
        resp.use {
            it.code == 200 || it.code == 201 || it.code == 204 || it.code == 301 || it.code == 405
        }
    } catch (e: Exception) {
        false
    }

    /** Deletes a remote file or directory tree (Depth: infinity). */
    fun delete(share: NetShare, path: String): Boolean = try {
        val builder = Request.Builder().url(url(share, path)).method("DELETE", null)
        builder.header("Depth", "infinity")
        authHeader(share)?.let { (k, v) -> builder.header(k, v) }
        val resp = clientForShare(share).newCall(builder.build()).execute()
        resp.use { it.isSuccessful }
    } catch (e: Exception) {
        false
    }

    /** Renames a remote file or directory via MOVE (no overwrite of an existing target). */
    fun rename(share: NetShare, path: String, newName: String): Boolean = try {
        val src = url(share, path)
        val dest = src.substringBeforeLast('/') + "/" + android.net.Uri.encode(newName)
        val builder = Request.Builder().url(src).method("MOVE", null)
        builder.header("Destination", dest)
        // Fail instead of silently replacing an existing same-named resource.
        builder.header("Overwrite", "F")
        authHeader(share)?.let { (k, v) -> builder.header(k, v) }
        val resp = clientForShare(share).newCall(builder.build()).execute()
        resp.use { it.isSuccessful }
    } catch (e: Exception) {
        false
    }

    /** Moves [from] onto [to], replacing an existing [to] (used by atomic upload). */
    fun moveReplace(share: NetShare, from: String, to: String): Boolean = try {
        val builder = Request.Builder().url(url(share, from)).method("MOVE", null)
        builder.header("Destination", url(share, to))
        builder.header("Overwrite", "T")
        authHeader(share)?.let { (k, v) -> builder.header(k, v) }
        val resp = clientForShare(share).newCall(builder.build()).execute()
        resp.use { it.isSuccessful }
    } catch (e: Exception) {
        false
    }

    /** Returns the remote file size (for transfer integrity checks), or null. */
    fun size(share: NetShare, path: String): Long? {
        // Files answer with no trailing slash; collections may need one. Try
        // both spellings so a wrong guess never surfaces as a spurious 404.
        for (u in listOf(url(share, path), url(share, path.trimEnd('/') + "/"))) {
            try {
                val resp = call(share, u, "PROPFIND", PROPFIND_BODY)
                val xml = resp.use {
                    if (!it.isSuccessful) null else it.body?.string()
                }
                if (xml != null) {
                    val m = Regex("""<[^:>]*:?getcontentlength[^>]*>([^<]*)</[^>]*>""")
                        .find(xml) ?: continue
                    return m.groupValues.getOrNull(1)?.trim()?.toLongOrNull()
                }
            } catch (e: Exception) {
                // fall through to the next spelling
            }
        }
        return null
    }

    /** Whether [path] exists; null when the server could not be asked. */
    fun exists(share: NetShare, path: String): Boolean? {
        // PROPFIND answers 207 for a resource and 404 for nothing. Keeping those
        // apart is the point: 404 is a usable answer, "no reply" is not.
        for (u in listOf(url(share, path), url(share, path.trimEnd('/') + "/"))) {
            try {
                val resp = call(share, u, "PROPFIND", PROPFIND_BODY)
                val code = resp.code
                resp.close()
                when (code) {
                    207, 200 -> return true
                    404, 410 -> return false
                }
            } catch (e: Exception) {
                // try the other spelling
            }
        }
        return null
    }

    /** True for a collection, false for a plain file, null when unknown. */
    fun isDir(share: NetShare, path: String): Boolean? {
        // Try the path as-is first (files), then the trailing-slash spelling
        // (collections), so both kinds of servers answer correctly.
        val candidates = listOf(url(share, path), url(share, path.trimEnd('/') + "/"))
        for (u in candidates) {
            try {
                val resp = call(share, u, "PROPFIND", PROPFIND_BODY)
                val xml = resp.use {
                    if (!it.isSuccessful) null else it.body?.string()
                } ?: continue
                val m = Regex("""<[^:>]*:?href[^>]*>\s*([^<]*)</[^>]*>""").find(xml) ?: continue
                val tail = xml.substring(m.range.last + 1, minOf(xml.length, m.range.last + 401))
                if (tail.contains("collection")) return true
                // A 207 with a plain (non-collection) resource is a file.
                return false
            } catch (e: Exception) {
                // fall through to the next spelling
            }
        }
        return null
    }
}
