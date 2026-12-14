package com.nextfile.manager.localsend

import android.util.Log
import com.nextfile.manager.data.FileIndexDb
import com.nextfile.manager.util.AppCtx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * LocalSend-compatible peer (official v2.2 protocol over plain HTTP) for in-app
 * file sending and receiving.
 *
 * API surface (matching the official LocalSend v2.2 paths):
 *   POST /api/localsend/v2/register       device discovery handshake
 *   GET  /api/localsend/v2/info           device info
 *   POST /api/localsend/v2/prepare-upload {info, files:{id: FileDto}} -> {sessionId, files:{id: token}}
 *   POST /api/localsend/v2/upload?sessionId=..&fileId=..&token=..  raw file bytes
 *   POST /api/localsend/v2/cancel?sessionId=..     aborts a pending session
 *
 * Device discovery uses the official LocalSend mechanism: UDP multicast on
 * 224.0.0.167:53317 with an HTTP register handshake (see LocalSendMulticast.kt),
 * plus a manual-IP fallback.
 */
object LocalSendCore {

    private const val TAG = "LocalSend"
    const val DEFAULT_PORT = 53317
    const val PROTOCOL_VERSION = LocalSendMulticast.PROTOCOL_VERSION

    data class DeviceInfo(
        val name: String,
        val ip: String,
        val port: Int,
        /** What the peer serves: "http" (encryption off) or "https" (default). */
        val protocol: String = "http",
        /**
         * Protocol identity of the peer. It is the only stable key: the IP
         * changes with DHCP and the port changes when 53317 is taken, while
         * the fingerprint survives both. Empty for peers that never sent one.
         */
        val fingerprint: String = "",
    )

    /** HTTP failure carrying the status code so the UI can explain it. */
    class LocalSendHttpException(val code: Int, val stage: String) :
        Exception("HTTP $code ($stage)")

    /** Best-effort local LAN IPv4 (never a loopback / link-local address). */
    fun ownIp(): String = try {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
            ?.filter { it.isUp && !it.isLoopback }
            ?.flatMap { it.inetAddresses.toList() }
            ?.firstOrNull {
                !it.isLoopbackAddress && !it.isLinkLocalAddress &&
                    !it.isAnyLocalAddress && it is java.net.Inet4Address
            }
            ?.hostAddress ?: "127.0.0.1"
    } catch (e: Exception) {
        "127.0.0.1"
    }

    // ---------------- Sending ----------------

    private val client: OkHttpClient by lazy {
        // Official reqwest client uses no_proxy(): LAN peers must never go
        // through a system proxy / VPN. TLS is handled by LocalSendTls because
        // LocalSend certificates are self-signed and identified by fingerprint.
        LocalSendTls.client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * One outgoing file.
     *
     * [path] is set for real files picked from the browser; [uri] is set for
     * documents returned by the system picker (SAF), which has no filesystem
     * path at all. Keep the two in one type so prepare-upload and the upload
     * itself describe a file the same way.
     */
    data class SendFile(
        val path: String,
        val size: Long,
        val name: String = if (path.isNotEmpty()) File(path).name else "file",
        val mime: String = "",
        val uri: android.net.Uri? = null,
        /**
         * Path of the file *inside* the folder the user picked, e.g.
         * `Holiday/2024/a.jpg`. The v2.2 protocol only knows flat file names, so
         * this rides along as an extra key (`relativePath`): receivers that do
         * not understand it simply ignore it and keep the old flat behaviour,
         * while our own receiver recreates the folder tree.
         */
        val relPath: String = "",
    )

    /** Official v2.2 prepare-upload result: one token per accepted file id. */
    data class PreparedSession(val sessionId: String, val fileTokens: Map<String, String>) {
        val token: String get() = fileTokens.values.firstOrNull() ?: ""
    }

    /** Official v2.2 prepare-upload: {info, files:{id: FileDto}} -> {sessionId, files:{id: token}}. */
    suspend fun prepare(
        peer: DeviceInfo,
        myPort: Int,
        deviceName: String,
        files: List<SendFile>,
    ): PreparedSession = withContext(Dispatchers.IO) {
        val filesJson = JSONObject()
        files.forEachIndexed { i, f ->
            val meta = JSONObject()
                .put("id", i.toString())
                .put("fileName", f.name)
                .put("size", f.size)
                .put("fileType", f.mime.ifEmpty { fileMime(f.path) })
            // Non-standard, additive: a sender-side hint so a receiver that
            // supports it can rebuild the folder structure. Peers that do not
            // know the key ignore it (they sanitise fileName anyway).
            if (f.relPath.isNotEmpty()) meta.put("relativePath", f.relPath)
            filesJson.put(i.toString(), meta)
        }
        val info = JSONObject()
            .put("alias", deviceName)
            .put("version", PROTOCOL_VERSION)
            .put("deviceModel", android.os.Build.MODEL)
            .put("deviceType", "mobile")
            .put("fingerprint", LocalSendMulticast.fingerprintFor())
            // Our own listening port / protocol, as required by the protocol.
            .put("port", myPort)
            .put("protocol", "http")
            .put("download", false)
        val body = JSONObject()
            .put("info", info)
            .put("files", filesJson)

        val url = LocalSendMulticast.url(
            peer.protocol, peer.ip, peer.port, "/api/localsend/v2/prepare-upload",
        )
        val req = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(jsonType))
            .build()
        client.newCall(req).execute().use { resp ->
            if (peer.protocol == "https") LocalSendTls.confirm(peer.ip, resp.handshake)
            if (!resp.isSuccessful) throw LocalSendHttpException(resp.code, "prepare-upload")
            val json = JSONObject(resp.body?.string() ?: "{}")
            val filesResp = json.optJSONObject("files") ?: JSONObject()
            val tokens = HashMap<String, String>()
            val keys = filesResp.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                tokens[k] = filesResp.optString(k)
            }
            PreparedSession(
                sessionId = json.getString("sessionId"),
                fileTokens = tokens,
            )
        }
    }

    /** Official v2.2 upload: raw file bytes to /upload?sessionId=..&fileId=..&token=.. */
    suspend fun uploadFile(
        peer: DeviceInfo,
        sessionId: String,
        fileId: String,
        token: String,
        file: SendFile,
        resolver: android.content.ContentResolver? = null,
        /** Called from the writing thread with (bytesSent, fileSize or -1). */
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        val url = LocalSendMulticast.url(
            peer.protocol,
            peer.ip,
            peer.port,
            "/api/localsend/v2/upload?sessionId=$sessionId&fileId=$fileId&token=$token",
        )
        // One streaming body for both cases: a real path and a SAF document are
        // read the same way, which is also what lets progress be reported while
        // OkHttp writes the request instead of only between files.
        val body = object : RequestBody() {
            override fun contentType() =
                (file.mime.ifEmpty { "application/octet-stream" }).toMediaType()

            // -1 would switch OkHttp to chunked encoding; every receiver this
            // app talks to is happier with an explicit length.
            override fun contentLength(): Long = if (file.size > 0) file.size else -1L

            override fun writeTo(sink: okio.BufferedSink) {
                val stream = if (file.uri != null && resolver != null) {
                    resolver.openInputStream(file.uri)
                        ?: throw java.io.IOException("cannot open ${file.name}")
                } else {
                    File(file.path).inputStream()
                }
                var sent = 0L
                stream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        onProgress(sent, file.size)
                    }
                }
            }
        }
        val req = Request.Builder()
            .url(url)
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            if (peer.protocol == "https") LocalSendTls.confirm(peer.ip, resp.handshake)
            if (!resp.isSuccessful) throw LocalSendHttpException(resp.code, "upload")
        }
    }

    suspend fun cancelRemote(
        peer: DeviceInfo,
        sessionId: String,
    ) = withContext(Dispatchers.IO) {
        try {
            val url = LocalSendMulticast.url(
                peer.protocol, peer.ip, peer.port,
                "/api/localsend/v2/cancel?sessionId=$sessionId",
            )
            val req = Request.Builder()
                .url(url)
                .post(ByteArray(0).toRequestBody(null))
                .build()
            client.newCall(req).execute().close()
        } catch (e: Exception) {
            // best effort
        }
    }

    private fun fileMime(path: String): String =
        java.net.URLConnection.guessContentTypeFromName(File(path).name)
            ?: "application/octet-stream"

    // ---------------- Receiving ----------------

    data class PendingSession(
        val sessionId: String,
        val token: String,
        val sender: String,
        val files: Map<String, PendingFile>,
    ) {
        /** Sum of the declared file sizes; 0 when the sender did not declare any. */
        val totalBytes: Long = files.values.sumOf { if (it.size > 0) it.size else 0L }
    }

    data class PendingFile(
        val id: String,
        val name: String,
        val size: Long,
        val token: String,
        /** Folder the sender announced via `relativePath` ("" = save root). */
        val relPath: String = "",
    )

    interface ReceiveListener {
        fun onRequest(session: PendingSession)
        fun onFileSaved(sessionId: String, filePath: String)
        fun onCancelled(sessionId: String)
        fun onError(message: String)

        /**
         * Byte-level receive progress.
         *
         * Delivered while the request body is still being read (that is the only
         * moment the number moves), at most a few times per second — the caller
         * is a UI state write, not a log sink.
         *
         * [sent] is the current file, [allBytes] the whole session.
         */
        fun onProgress(
            sessionId: String,
            fileName: String,
            sent: Long,
            total: Long,
            doneBytes: Long,
            allBytes: Long,
        ) = Unit
    }

    class Receiver(
        private val port: Int,
        private val deviceName: String,
        private val saveDir: File,
        /** False = "ask before saving": uploads are held until [accept]. */
        private val autoAccept: Boolean,
        private val listener: ReceiveListener,
    ) {
        private var server: MiniHttpServer? = null
        private val sessions = HashMap<String, PendingSession>()
        /** Creation time of each session, guarded by [sessions]. */
        private val sessionTimes = HashMap<String, Long>()
        /**
         * Well past MiniHttpServer.BODY_TIMEOUT_MS (10 min): an upload that is
         * still streaming can never be evicted by a newer prepare request.
         */
        private val SESSION_TTL_MS = 30L * 60 * 1000
        private val tempFiles = HashMap<String, String>() // sessionId -> temp file
        private val savedFiles = HashMap<String, MutableList<String>>() // sessionId -> saved paths
        // Sessions the user declined. Checked again after the bytes are on
        // disk, because the sender starts uploading the moment prepare returns
        // a token — before anyone has a chance to press "reject".
        private val rejected = HashSet<String>()

        /**
         * Manual mode ("ask before saving"): bytes that already arrived but are
         * not allowed into the receive folder until the user accepts. They live
         * in the app cache, so neither MediaStore nor file_index can pick up a
         * transfer nobody has decided on yet.
         */
        private data class Staged(val file: File, val name: String, val relPath: String)

        private val staged = HashMap<String, MutableList<Staged>>()
        /** Guarded by [staged] together with the held list: accept() must mark
         *  the session and drain that list in one step, otherwise a file whose
         *  body is still arriving could be staged just after the drain and
         *  never committed. */
        private val accepted = HashSet<String>()

        /**
         * "Ask before saving" is decided here, on the prepare-upload response,
         * not on the finished file. The official sender does not stream a byte
         * until it has that response's tokens, so holding it is the only gate
         * the user can actually see. [decision] is null while nobody answered.
         */
        private class Gate {
            val latch = java.util.concurrent.CountDownLatch(1)

            @Volatile
            var decision: Boolean? = null

            fun decide(ok: Boolean) {
                decision = ok
                latch.countDown()
            }
        }

        /** Guarded by [gates] itself; one entry per pending manual session. */
        private val gates = HashMap<String, Gate>()

        /** Leak guard only: a real peer has timed out long before this. */
        private val GATE_WAIT_MS = 5L * 60 * 1000

        /** A staging area is mandatory in manual mode. Losing every candidate
         *  must never silently turn into "just save the file" again — that is
         *  precisely the fake switch this gate exists to remove. */
        private fun stageRoot(): File? {
            return try {
                val bases = listOfNotNull(
                    AppCtx.get()?.cacheDir,
                    System.getProperty("java.io.tmpdir")?.let { File(it) },
                )
                var found: File? = null
                for (base in bases) {
                    val d = File(base, "ls-pending")
                    d.mkdirs()
                    if (d.isDirectory) {
                        found = d
                        break
                    }
                }
                found
            } catch (_: Exception) {
                null
            }
        }

        private val random = java.security.SecureRandom()

        /** sessionId -> (fileId -> bytes received so far), for the progress bar. */
        private val sessionProgress = HashMap<String, HashMap<String, Long>>()

        /**
         * Turns an upload's byte count into UI progress.
         *
         * The request body is read before the route handler runs, so this hook
         * is the only place that sees a transfer move; by the time the handler
         * runs the file is already complete.
         */
        private fun reportProgress(path: String, read: Long) {
            val query = path.substringAfter('?', "")
            if (query.isEmpty()) return
            var sessionId: String? = null
            var fileId: String? = null
            for (part in query.split("&")) {
                val i = part.indexOf('=')
                if (i <= 0) continue
                when (part.substring(0, i)) {
                    "sessionId" -> sessionId = part.substring(i + 1)
                    "fileId" -> fileId = part.substring(i + 1)
                }
            }
            val sid = sessionId ?: return
            val fid = fileId ?: return
            val session = synchronized(sessions) { sessions[sid] } ?: return
            val file = session.files[fid]
                ?: session.files.values.firstOrNull { it.id == fid }
                ?: return
            val done = synchronized(sessionProgress) {
                val map = sessionProgress.getOrPut(sid) { HashMap() }
                map[file.id] = read
                var sum = 0L
                for ((id, bytes) in map) {
                    val total = session.files.values.firstOrNull { it.id == id }?.size ?: 0L
                    sum += if (total > 0) bytes.coerceAtMost(total) else bytes
                }
                sum
            }
            listener.onProgress(sid, file.name, read, file.size, done, session.totalBytes)
        }

        /** Binds the listening socket on a worker thread (never the UI thread). */
        suspend fun start(): Boolean = withContext(Dispatchers.IO) {
            try {
                saveDir.mkdirs()
                val srv = MiniHttpServer(
                    port,
                    onBodyProgress = { p, read, _ -> reportProgress(p, read) },
                ) { method, path, headers, body, bodyFile ->
                    route(method, path, headers, body, bodyFile)
                }
                if (!srv.start()) {
                    lastError = com.nextfile.manager.util.AppCtx.str(
                        com.nextfile.manager.R.string.ls_port_bind_failed, port,
                    )
                    false
                } else {
                    server = srv
                    lastError = null
                    true
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
                Log.e(TAG, "server start failed", e)
                false
            }
        }

        /** Human readable reason of the last failed [start]. */
        @Volatile
        var lastError: String? = null
            private set

        fun stop() {
            server?.stop()
            server = null
            synchronized(sessions) {
                sessions.clear()
                sessionTimes.clear()
            }
            synchronized(sessionProgress) {
                sessionProgress.clear()
            }
            // Leaving the receive page means an undecided transfer is given up
            // on: drop the held bytes instead of leaving them in the cache.
            synchronized(staged) {
                staged.values.forEach { list -> list.forEach { it.file.delete() } }
                staged.clear()
                accepted.clear()
            }
            // A prepare-upload held on an HTTP worker must not outlive the
            // receiving page: wake it so it answers 403 instead of hanging.
            synchronized(gates) {
                gates.values.forEach { it.decide(false) }
                gates.clear()
            }
        }

        private fun route(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray,
            bodyFile: File?,
        ): MiniHttpServer.Response = try {
            val pathOnly = path.substringBefore('?')
            when {
                method == "GET" && pathOnly == "/api/localsend/v2/info" ->
                    handleInfo()
                method == "POST" && pathOnly == "/api/localsend/v2/register" ->
                    handleRegister(body)
                method == "POST" && pathOnly == "/api/localsend/v2/prepare-upload" ->
                    handlePrepare(headers, body)
                method == "POST" && pathOnly == "/api/localsend/v2/upload" ->
                    handleUpload(path, headers, body, bodyFile)
                method == "POST" && pathOnly == "/api/localsend/v2/cancel" ->
                    handleCancel(path)
                else -> MiniHttpServer.Response(404, "{\"error\":\"not found\"}".toByteArray())
            }
        } catch (e: Exception) {
            Log.w(TAG, "route err", e)
            MiniHttpServer.Response(500, "{\"error\":\"internal\"}".toByteArray())
        }

        private fun jsonResponse(code: Int, body: String): MiniHttpServer.Response =
            MiniHttpServer.Response(code, body.toByteArray(Charsets.UTF_8))

        private fun token(): String {
            val b = ByteArray(16)
            random.nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        /**
         * Bounds the in-memory tables when a sender is cancelled or abandons a
         * session. Only bookkeeping is dropped — files already written stay on
         * disk. Called at prepare time, so no lock is held while it runs.
         */
        private fun pruneExpiredSessions(now: Long) {
            val expired = ArrayList<String>()
            synchronized(sessions) {
                val it = sessionTimes.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (now - e.value > SESSION_TTL_MS) {
                        expired.add(e.key)
                        it.remove()
                        sessions.remove(e.key)
                    }
                }
            }
            if (expired.isEmpty()) return
            // Keep savedFiles: a session that timed out with files already on
            // disk may still be declined, and reject() needs those paths to
            // remove them. The entries are tiny and die with this Receiver.
            synchronized(sessionProgress) { expired.forEach { sessionProgress.remove(it) } }
            synchronized(tempFiles) {
                expired.forEach { tempFiles.remove(it)?.let { p -> File(p).delete() } }
            }
            // Held (never accepted) bytes are different: nobody is coming back
            // for them, and leaving an 80 MB blob in the cache is pure waste.
            synchronized(staged) {
                expired.forEach {
                    staged.remove(it)?.forEach { s -> s.file.delete() }
                    accepted.remove(it)
                }
            }
            synchronized(rejected) { expired.forEach { rejected.remove(it) } }
            synchronized(gates) {
                expired.forEach { gates.remove(it)?.decide(false) }
            }
        }

        /** Official v2.2 register/info: our identity, plus a download flag. */
        private fun myInfoJson(): JSONObject {
            return JSONObject()
                .put("alias", deviceName)
                .put("version", PROTOCOL_VERSION)
                .put("deviceModel", android.os.Build.MODEL)
                .put("deviceType", "mobile")
                .put("fingerprint", LocalSendMulticast.fingerprintFor())
                .put("download", false)
        }

        private fun handleInfo(): MiniHttpServer.Response =
            jsonResponse(200, myInfoJson().toString())

        private fun handleRegister(body: ByteArray): MiniHttpServer.Response {
            try {
                JSONObject(String(body, Charsets.UTF_8))
            } catch (e: Exception) {
                return jsonResponse(400, "{\"error\":\"bad json\"}")
            }
            return jsonResponse(200, myInfoJson().toString())
        }

        /** Official v2.2 prepare-upload: {info, files:{id: FileDto}} -> {sessionId, files:{id: token}}. */
        private fun handlePrepare(
            headers: Map<String, String>,
            body: ByteArray,
        ): MiniHttpServer.Response {
            val json = JSONObject(body.toString(Charsets.UTF_8))
            val info = json.optJSONObject("info")
            val sender = info?.optString("alias", "device") ?: "device"
            val filesJson = json.optJSONObject("files") ?: JSONObject()
            val files = LinkedHashMap<String, PendingFile>()
            val sessionTokens = JSONObject()
            val keys = filesJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val f = filesJson.optJSONObject(k) ?: continue
                val id = f.optString("id", k)
                val tk = token()
                val pending = PendingFile(
                    id = id,
                    name = f.optString("fileName", "file"),
                    size = f.optLong("size", -1),
                    token = tk,
                    relPath = f.optString("relativePath", ""),
                )
                files[k] = pending
                sessionTokens.put(id, tk)
            }
            val session = PendingSession(token(), token(), sender, files)
            val now = System.currentTimeMillis()
            pruneExpiredSessions(now)
            synchronized(sessions) {
                sessions[session.sessionId] = session
                sessionTimes[session.sessionId] = now
            }
            val gate = if (!autoAccept) {
                Gate().also { synchronized(gates) { gates[session.sessionId] = it } }
            } else {
                null
            }
            listener.onRequest(session)
            if (gate != null) {
                // With auto-accept off the tokens are withheld until the user
                // answers. Nothing is uploaded in the meantime: no progress
                // bar, no "receiving" notification, no finished file sitting
                // in a hidden folder. Should a peer somehow get tokens after
                // the leak guard, handleUpload still holds those bytes staged.
                gate.latch.await(GATE_WAIT_MS, TimeUnit.MILLISECONDS)
                if (gate.decision == false) {
                    return jsonResponse(403, "{\"error\":\"declined\"}")
                }
            }
            return jsonResponse(
                200,
                JSONObject()
                    .put("sessionId", session.sessionId)
                    .put("files", sessionTokens)
                    .toString(),
            )
        }

        private fun handleUpload(
            path: String,
            headers: Map<String, String>,
            body: ByteArray,
            bodyFile: File?,
        ): MiniHttpServer.Response {
            // Official v2.2: ?sessionId=..&fileId=..&token=..
            val query = path.substringAfter('?')
            val params = query.split("&").mapNotNull {
                val kv = it.split("=", limit = 2)
                if (kv.size == 2) kv[0] to kv[1] else null
            }.toMap()
            val sessionId = params["sessionId"] ?: return jsonResponse(400, "{\"error\":\"missing sessionId\"}")
            val fileId = params["fileId"] ?: return jsonResponse(400, "{\"error\":\"missing fileId\"}")
            val token = params["token"] ?: return jsonResponse(400, "{\"error\":\"missing token\"}")

            // reject() removes the session, but a sender with several files may
            // still be streaming. Say "rejected", not "invalid token".
            if (synchronized(rejected) { sessionId in rejected }) {
                return jsonResponse(403, "{\"error\":\"rejected\"}")
            }
            val session = synchronized(sessions) { sessions[sessionId] }
                ?: return jsonResponse(403, "{\"error\":\"invalid token\"}")
            // Desktop senders key the map by index but upload with the DTO id
            // (and vice versa). Fall back to the value id so a mismatch cannot
            // turn into a bogus 403 half-way through a transfer.
            val file = session.files[fileId]
                ?: session.files.values.firstOrNull { it.id == fileId }
                ?: return jsonResponse(403, "{\"error\":\"invalid token\"}")
            if (file.token != token) return jsonResponse(403, "{\"error\":\"invalid token\"}")

            // Never trust the peer's file name: strip any path component so a
            // "../../x" name cannot be written outside the save folder.
            val fileName = File(file.name).name.ifBlank { "file" }
            // Normally the user has already answered before any byte arrives
            // (the prepare-upload response was held). When the answer was
            // "accept" the file goes straight to the receive folder — copying
            // an 80 MB file through the cache for no reason is wasteful.
            // Only an upload that outlived the gate without a decision is held.
            val preAccepted = synchronized(staged) { session.sessionId in accepted }
            val stage = if (!autoAccept && !preAccepted) {
                stageRoot() ?: return jsonResponse(507, "{\"error\":\"no staging space\"}")
            } else {
                null
            }
            val targetDir = stage ?: relDir(safeRel(file.relPath))
            val contentType = headers["content-type"] ?: ""
            val legacy = bodyFile == null &&
                contentType.startsWith("multipart/") && body.size > 0 &&
                body[0] == '-'.code.toByte()

            // Legacy multipart carries its name inside the part; official v2.2
            // uses the prepare-upload field. A held file gets a flat cache name
            // and keeps its real name for the commit in accept().
            var legacyTemp: File? = null
            var commitName = fileName
            if (legacy) {
                val boundary = contentType.substringAfter("boundary=", "")
                val temp = File.createTempFile("ls_upload", ".part", saveDir)
                temp.writeBytes(body)
                synchronized(tempFiles) { tempFiles[session.sessionId] = temp.absolutePath }
                legacyTemp = temp
                // The protocol field above goes through File(file.name).name;
                // this branch did not, so a `filename="../x.xml"` part could
                // otherwise be written outside the receive folder.
                commitName = safeIncomingName(extractFileName(temp, boundary))
            }
            val outName = if (stage != null) {
                // A retry of the same fileId must not overwrite the held copy
                // (two staged entries could then point at one deleted file).
                session.sessionId + "_" +
                    file.id.replace(Regex("[^A-Za-z0-9_-]"), "_") + "_" + System.nanoTime()
            } else {
                commitName
            }
            val out = if (stage != null) File(targetDir, outName) else allocIn(targetDir, outName)
            val saved = out.absolutePath
            try {
                when {
                    bodyFile != null -> bodyFile.copyTo(out, overwrite = true)
                    legacy -> savePart(legacyTemp!!, contentType.substringAfter("boundary=", ""), out)
                    else -> out.writeBytes(body)
                }
            } catch (e: Exception) {
                out.delete()
                throw e
            }

            // The user may have declined while this file was in flight; the
            // upload keeps going because the token is already valid, so the
            // decision has to be honoured here, after the bytes landed.
            if (synchronized(rejected) { session.sessionId in rejected }) {
                out.delete()
                return jsonResponse(403, "{\"error\":\"rejected\"}")
            }
            if (stage != null) {
                val one = Staged(out, commitName, file.relPath)
                // One lock for "is it accepted" and "hold it": accept() drains
                // the list under that same lock, so a body still arriving can
                // never be staged just after the drain and then be forgotten.
                val commitNow = synchronized(staged) {
                    if (session.sessionId in accepted) {
                        true
                    } else {
                        staged.getOrPut(session.sessionId) { mutableListOf() }.add(one)
                        false
                    }
                }
                if (!commitNow) return uploadOk(session.sessionId, fileId)
                val path = commitStaged(one, session.sessionId)
                    ?: return jsonResponse(500, "{\"error\":\"internal\"}")
                listener.onFileSaved(session.sessionId, path)
                indexSaved(path)
                return uploadOk(session.sessionId, fileId)
            }
            synchronized(savedFiles) {
                savedFiles.getOrPut(session.sessionId) { mutableListOf() }.add(saved)
            }
            listener.onFileSaved(session.sessionId, saved)
            indexSaved(saved)
            return uploadOk(session.sessionId, fileId)
        }

        /** Moves one held file into the receive folder; null on a disk error.
         *  Runs on an HTTP worker or accept()'s worker, never the UI thread. */
        private fun commitStaged(s: Staged, sessionId: String): String? {
            val dir = relDir(safeRel(s.relPath))
            var reserved: File? = null
            return try {
                val out = allocIn(dir, s.name)
                reserved = out
                s.file.copyTo(out, overwrite = true)
                s.file.delete()
                synchronized(savedFiles) {
                    savedFiles.getOrPut(sessionId) { mutableListOf() }.add(out.absolutePath)
                }
                out.absolutePath
            } catch (e: Exception) {
                reserved?.delete()
                s.file.delete()
                Log.w(TAG, "commit staged failed", e)
                null
            }
        }

        private fun uploadOk(sessionId: String, fileId: String) = jsonResponse(
            200,
            JSONObject().put("sessionId", sessionId).put("fileId", fileId).toString(),
        )

        /** Receiving is another way this app creates a file: without a row in
         *  file_index it would stay invisible to categories and search until
         *  the next full scan. Never allowed to fail the transfer. */
        private fun indexSaved(path: String) {
            try {
                AppCtx.get()?.let { FileIndexDb.putTree(it, File(path)) }
            } catch (_: Exception) {
            }
        }

        /** User accepted: open the gate and release any held files. */
        fun accept(sessionId: String) {
            synchronized(rejected) { rejected.remove(sessionId) }
            // Mark and drain atomically, so a file whose body is still being
            // read can only land on one side of this decision. This must be
            // done *before* the gate opens: the sender may upload immediately.
            val held = synchronized(staged) {
                accepted.add(sessionId)
                staged.remove(sessionId)
            }
            // Only now may prepare-upload return its tokens.
            val gate = synchronized(gates) { gates.remove(sessionId) }
            gate?.decide(true)
            if (held.isNullOrEmpty()) return
            // A large file must not be copied on the dialog's onClick thread.
            // The listener already posts its callbacks to the main handler, so
            // reporting the results from a worker is safe.
            Thread {
                for (s in held) {
                    val path = commitStaged(s, sessionId) ?: continue
                    listener.onFileSaved(sessionId, path)
                    indexSaved(path)
                }
            }.start()
            // Deliberately keep the session. The official sender starts
            // uploading as soon as prepare-upload returns its tokens, while
            // MiniHttpServer runs handleUpload only *after* the whole body has
            // been read. Dropping the entry when the user taps "accept" made an
            // in-flight upload end in 403 invalid token. Sessions leave only
            // via expiry, cancel, reject or stop.
        }

        /** User declined: delete whatever was already saved or held for this session. */
        fun reject(sessionId: String) {
            // Wakes the held prepare-upload, which answers 403 instead of
            // handing out tokens — no upload is ever started.
            val gate = synchronized(gates) { gates.remove(sessionId) }
            gate?.decide(false)
            synchronized(rejected) {
                // Bounded: this set would otherwise only ever grow.
                if (rejected.size > 64) rejected.clear()
                rejected.add(sessionId)
            }
            synchronized(savedFiles) {
                savedFiles.remove(sessionId)?.forEach { File(it).delete() }
            }
            synchronized(staged) {
                staged.remove(sessionId)?.forEach { it.file.delete() }
                accepted.remove(sessionId)
            }
            synchronized(sessions) {
                sessions.remove(sessionId)
                sessionTimes.remove(sessionId)
            }
            synchronized(tempFiles) {
                tempFiles.remove(sessionId)?.let { File(it).delete() }
            }
        }

        /**
         * Sanitises the sender's `relativePath` into a *directory* under the
         * receive folder. The last segment is dropped (the protocol sends the
         * file name separately) and anything that would escape the receive
         * folder — absolute paths, `..`, links — collapses to "" (flat save).
         */
        private fun safeRel(rel: String): String {
            if (rel.isBlank()) return ""
            val parts = rel.replace('\\', '/').split('/')
                .filter { it.isNotEmpty() && it != "." }
            // ".." walks up, ':' would create a Windows-style drive folder —
            // neither is something a folder send can legitimately produce.
            if (parts.any { it == ".." || it.contains(':') }) return ""
            val dirs = parts.dropLast(1).joinToString("/")
            if (dirs.isEmpty()) return ""
            return try {
                val root = saveDir.canonicalFile
                val target = File(root, dirs).canonicalFile
                if (target.path.startsWith(root.path + File.separator)) dirs else ""
            } catch (_: Exception) {
                ""
            }
        }

        private fun relDir(rel: String): File {
            if (rel.isEmpty()) return saveDir
            val d = File(saveDir, rel)
            try {
                if (!d.isDirectory && !d.mkdirs() && !d.isDirectory) return saveDir
            } catch (_: Exception) {
                return saveDir
            }
            return d
        }

        private fun uniqueName(name: String): String = uniqueIn(saveDir, name)

        /** [uniqueName] for a file that may live in a sub-folder. */
        private fun uniqueIn(dir: File, name: String): String {
            if (!File(dir, name).exists()) return name
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 1
            while (File(dir, "$base ($i)$ext").exists()) i++
            return "$base ($i)$ext"
        }

        /** Atomically reserves a free name. `uniqueIn` + write races when two
         *  uploads with the same name finish together and silently overwrite
         *  each other; createNewFile() is the atomic part. */
        private fun allocIn(dir: File, name: String): File {
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 0
            while (true) {
                val candidate = File(dir, if (i == 0) name else "$base ($i)$ext")
                if (candidate.createNewFile()) return candidate
                i++
            }
        }

        /** Last path segment of a peer-supplied name; never a path itself. */
        private fun safeIncomingName(raw: String): String =
            raw.replace('\\', '/').substringAfterLast('/')
                .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "file"

        /** Reads the first multipart file part's file name from a temp body. */
        private fun extractFileName(temp: File, boundary: String): String {
            return try {
                val text = temp.readBytes().toString(Charsets.ISO_8859_1)
                if (!text.startsWith("--$boundary")) return "file"
                val lines = text.split("\r\n")
                val disp = lines.getOrNull(1) ?: return "file"
                Regex("filename=\"([^\"]*)\"").find(disp)?.groupValues?.get(1)
                    ?: Regex("filename=([^;]*)").find(disp)?.groupValues?.get(1)?.trim() ?: "file"
            } catch (e: Exception) {
                "file"
            }
        }

        /** Copies the first part's payload out of the temp body into [out]. */
        private fun savePart(temp: File, boundary: String, out: File): String {
            val boundaryBytes = ("--$boundary").toByteArray(Charsets.ISO_8859_1)
            val data = temp.readBytes()
            // find part header end (after the blank line)
            val headerEnd = indexOfBytes(data, "\r\n\r\n".toByteArray(Charsets.ISO_8859_1), 0)
            if (headerEnd < 0) {
                temp.delete()
                return out.absolutePath
            }
            val start = headerEnd + 4
            val end = indexOfBytes(data, boundaryBytes, start)
            val len = if (end < 0) data.size - start else (end - 2).coerceAtLeast(start) - start
            out.outputStream().use { it.write(data, start, len) }
            temp.delete()
            return out.absolutePath
        }

        private fun indexOfBytes(data: ByteArray, needle: ByteArray, from: Int): Int {
            if (needle.isEmpty() || from >= data.size) return -1
            outer@ for (i in from..data.size - needle.size) {
                for (j in needle.indices) {
                    if (data[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }

        private fun handleCancel(path: String): MiniHttpServer.Response {
            val sessionId = path.substringAfter("sessionId=", "")
            val gate = synchronized(gates) { gates.remove(sessionId) }
            gate?.decide(false)
            synchronized(sessions) {
                sessions.remove(sessionId)
                sessionTimes.remove(sessionId)
            }
            synchronized(tempFiles) {
                tempFiles.remove(sessionId)?.let { File(it).delete() }
            }
            synchronized(staged) {
                staged.remove(sessionId)?.forEach { it.file.delete() }
                accepted.remove(sessionId)
            }
            listener.onCancelled(sessionId)
            return jsonResponse(200, "{}")
        }
    }

    /**
     * Minimal HTTP/1.1 server (Android has no com.sun.net.httpserver).
     *
     * Two details decide LocalSend interop, and both were wrong before:
     *
     *  1. **Chunked bodies.** Desktop clients (reqwest based) stream the upload
     *     with `Transfer-Encoding: chunked` and no Content-Length. The old code
     *     only understood Content-Length, so it replied 200 *before* the body
     *     arrived and closed the socket while the sender was still writing —
     *     which the sender reports as "远程主机强迫关闭了一个现有的连接
     *     (os error 10054)". Chunked frames are now decoded before routing.
     *  2. **One connection at a time.** A slow upload used to block the accept
     *     thread, stalling discovery/register probes from the same peer. Each
     *     connection now runs on its own worker.
     */
    private class MiniHttpServer(
        private val port: Int,
        /** Called while a request body streams in: (path, bytesSoFar, declaredTotal or -1). */
        private val onBodyProgress: ((path: String, read: Long, total: Long) -> Unit)? = null,
        private val handler: (
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray,
            bodyFile: File?,
        ) -> Response,
    ) {
        class Response(val code: Int, val body: ByteArray)

        private class HttpBody(val bytes: ByteArray, val file: File?)

        private var socket: ServerSocket? = null

        @Volatile
        private var running = false

        private val workers = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "ls-http").apply { isDaemon = true }
        }

        private companion object {
            /** Bodies above this spill to a temp file instead of RAM. */
            const val STREAM_THRESHOLD = 32L * 1024 * 1024
            const val MAX_BODY = 16L * 1024 * 1024 * 1024
            const val HEAD_TIMEOUT_MS = 30_000
            const val BODY_TIMEOUT_MS = 600_000

            val REASONS = mapOf(
                200 to "OK",
                400 to "Bad Request",
                403 to "Forbidden",
                404 to "Not Found",
                405 to "Method Not Allowed",
                413 to "Payload Too Large",
                500 to "Internal Server Error",
                507 to "Insufficient Storage",
            )
        }

        fun start(): Boolean = try {
            socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
                soTimeout = 2000
            }
            running = true
            Thread { acceptLoop() }.apply {
                isDaemon = true
                name = "ls-http-accept"
                start()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "mini server start failed", e)
            false
        }

        fun stop() {
            running = false
            try {
                socket?.close()
            } catch (e: Exception) {
            }
            socket = null
            try {
                workers.shutdownNow()
            } catch (e: Exception) {
            }
        }

        private fun acceptLoop() {
            val srv = socket ?: return
            while (running) {
                val client = try {
                    srv.accept()
                } catch (e: Exception) {
                    if (!running) return
                    continue
                }
                try {
                    workers.execute { serve(client) }
                } catch (e: Exception) {
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        private fun serve(client: Socket) {
            try {
                client.soTimeout = HEAD_TIMEOUT_MS
                val input = java.io.BufferedInputStream(client.getInputStream(), 16 * 1024)
                val output = java.io.BufferedOutputStream(client.getOutputStream(), 16 * 1024)

                // request line
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 3) return
                val method = parts[0]
                val path = parts[1]

                // headers
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }

                // "Expect: 100-continue" must be answered *before* the body is
                // read, otherwise the sender waits forever.
                if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                    output.flush()
                }

                val body = readBody(client, input, headers, path)
                val resp = try {
                    handler(method, path, headers, body.bytes, body.file)
                } finally {
                    body.file?.delete()
                }
                output.write("HTTP/1.1 ${resp.code} ${REASONS[resp.code] ?: "OK"}\r\n".toByteArray())
                output.write("Content-Type: application/json\r\n".toByteArray())
                output.write("Content-Length: ${resp.body.size}\r\n".toByteArray())
                output.write("Cache-Control: no-store\r\n".toByteArray())
                output.write("Connection: close\r\n\r\n".toByteArray())
                output.write(resp.body)
                output.flush()
            } catch (e: Exception) {
                Log.w(TAG, "client err", e)
            } finally {
                try {
                    client.close()
                } catch (e: Exception) {
                }
            }
        }

        /**
         * Reads the whole request body — Content-Length *or* chunked — before
         * the handler runs. Answering early is what caused the resets.
         */
        private fun readBody(
            client: Socket,
            input: java.io.InputStream,
            headers: Map<String, String>,
            path: String,
        ): HttpBody {
            val chunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val len = headers["content-length"]?.toLongOrNull() ?: -1L
            if (!chunked && len <= 0L) return HttpBody(ByteArray(0), null)
            if (!chunked && len > MAX_BODY) throw java.io.IOException("body too large")

            client.soTimeout = BODY_TIMEOUT_MS
            val sink = BodySink()
            val buf = ByteArray(64 * 1024)
            var read = 0L
            var lastTick = 0L
            // Throttled: a 5 GB upload must not post 80 000 UI updates.
            fun report() {
                val cb = onBodyProgress ?: return
                val now = System.nanoTime()
                if (lastTick != 0L && now - lastTick < 120_000_000L) return
                lastTick = now
                cb(path, read, if (chunked) -1L else len)
            }
            try {
                if (chunked) {
                    while (true) {
                        val sizeLine = readLine(input) ?: break
                        val hex = sizeLine.substringBefore(';').trim()
                        val n = hex.toLongOrNull(16) ?: break
                        if (n == 0L) {
                            // trailer section: consume until the empty line
                            while (true) {
                                val l = readLine(input) ?: break
                                if (l.isEmpty()) break
                            }
                            break
                        }
                        var remaining = n
                        while (remaining > 0) {
                            val want = minOf(buf.size.toLong(), remaining).toInt()
                            val r = input.read(buf, 0, want)
                            if (r < 0) throw java.io.EOFException("closed mid-chunk")
                            sink.write(buf, 0, r)
                            read += r
                            report()
                            remaining -= r
                        }
                        readLine(input) // CRLF that terminates the chunk
                    }
                } else {
                    var remaining = len
                    while (remaining > 0) {
                        val want = minOf(buf.size.toLong(), remaining).toInt()
                        val r = input.read(buf, 0, want)
                        if (r < 0) throw java.io.EOFException("closed mid-body")
                        sink.write(buf, 0, r)
                        read += r
                        report()
                        remaining -= r
                    }
                }
            } catch (e: Throwable) {
                // A connection that dies mid-body used to leave the staged
                // ls_body*.bin behind: the sink was only ever closed on the
                // success path, so every interrupted multi-megabyte upload
                // parked its bytes in the cache directory until the system
                // felt like reclaiming them.
                sink.abort()
                throw e
            }
            return sink.finish()
        }

        /** Memory until [STREAM_THRESHOLD], then a temp file (no OOM on big files). */
        private class BodySink {
            private val mem = ByteArrayOutputStream()
            private var out: java.io.OutputStream? = null
            private var tmp: File? = null

            fun write(b: ByteArray, off: Int, len: Int) {
                val o = out
                if (o != null) {
                    o.write(b, off, len)
                    return
                }
                if (mem.size().toLong() + len > STREAM_THRESHOLD) {
                    val f = File.createTempFile("ls_body", ".bin")
                    val fos = java.io.BufferedOutputStream(java.io.FileOutputStream(f))
                    mem.writeTo(fos)
                    mem.reset()
                    fos.write(b, off, len)
                    tmp = f
                    out = fos
                } else {
                    mem.write(b, off, len)
                }
            }

            /** Drops the staged file after a failed read (the caller gets null). */
            fun abort() {
                try { out?.close() } catch (_: Exception) {}
                out = null
                try { tmp?.delete() } catch (_: Exception) {}
                tmp = null
            }

            fun finish(): HttpBody {
                val o = out
                if (o != null) {
                    o.close()
                    return HttpBody(ByteArray(0), tmp)
                }
                return HttpBody(mem.toByteArray(), null)
            }
        }

        private fun readLine(input: java.io.InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
            }
            return buf.toString("ISO-8859-1")
        }
    }
}
