package com.nextfile.manager.localsend

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.util.Log
import com.nextfile.manager.data.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * LocalSend device discovery (protocol v2.2): plain UDP multicast on
 * 224.0.0.167:53317 plus the HTTP `register` handshake — NOT mDNS.
 *
 *  - announce: identity JSON with `"announce": true`, sent three times
 *    (100 / 500 / 2000 ms) on every usable interface;
 *  - a peer that receives an announcement replies with
 *    `POST /api/localsend/v2/register`; a 200 answer carrying its info confirms
 *    the device (and puts us into its list at the same time);
 *  - we answer incoming register requests on our own port, which is what makes
 *    us visible to peers that are scanning.
 *
 * Every socket operation must stay off the UI thread: Android throws
 * `NetworkOnMainThreadException` for sockets created on the main thread.
 */
object LocalSendMulticast {

    private const val TAG = "LocalSendMulticast"

    /** Official default multicast group (224.0.0.0/24). */
    const val GROUP_ADDR = "224.0.0.167"

    /** Official default port (== HTTP server port). */
    const val DEFAULT_PORT = 53317

    const val PROTOCOL_VERSION = "2.2"

    private val ANNOUNCE_DELAYS = longArrayOf(100, 500, 2000)

    @Volatile
    private var deviceFingerprint: String = ""

    fun fingerprintFor(): String = deviceFingerprint

    data class Identity(
        val alias: String,
        val deviceModel: String,
        val deviceType: String, // "mobile"
        val port: Int,
        val protocol: String,   // protocol WE serve (http)
        val download: Boolean,
    ) {
        val fingerprint: String get() = deviceFingerprint
    }

    fun identityJson(id: Identity, announce: Boolean): String {
        val o = JSONObject()
            .put("alias", id.alias)
            .put("version", PROTOCOL_VERSION)
            .put("deviceModel", id.deviceModel)
            .put("deviceType", id.deviceType)
            .put("fingerprint", id.fingerprint)
            .put("port", id.port)
            .put("protocol", id.protocol)
            .put("download", id.download)
        if (announce) o.put("announce", true)
        return o.toString()
    }

    // ---------------- shared multicast sockets ----------------

    private class BoundSocket(val sock: MulticastSocket, val iface: NetworkInterface?) {
        @Volatile
        var closed = false
        var thread: Thread? = null
    }

    @Volatile
    private var sockets = CopyOnWriteArrayList<BoundSocket>()

    private val peers = CopyOnWriteArrayList<Peer>()
    private var appContext: Context? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** Handshake requests are fired from the listen loop: never block it. */
    private val registerPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "ls-register").apply { isDaemon = true }
    }

    /**
     * Subnet probe pool (legacy HTTP discovery fallback).
     *
     * 48 threads, not 32: a probe of 254 hosts is ~8 waves of connect timeouts,
     * and this is the channel that decides whether "scan" feels instant or
     * takes ten seconds. Each of these threads is parked on a socket, so the
     * cost is a few kilobytes of stack, not CPU.
     */
    private val probePool = Executors.newFixedThreadPool(48) { r ->
        Thread(r, "ls-probe").apply { isDaemon = true }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        // The device certificate doubles as our identity: LocalSend uses the
        // SHA-256 fingerprint of the cert, and peers require it for mutual TLS.
        try {
            LocalSendTls.initIdentity(app)
        } catch (e: Exception) {
            note("tls identity init failed: ${e.javaClass.simpleName}")
        }
        val certFp = LocalSendTls.certFingerprint
        if (deviceFingerprint.isEmpty()) {
            deviceFingerprint = if (certFp.isNotEmpty()) {
                certFp
            } else {
                try {
                    Preferences.lsFingerprint(app)
                } catch (e: Exception) {
                    ByteArray(16).let { b ->
                        java.security.SecureRandom().nextBytes(b)
                        b.joinToString("") { "%02x".format(it) }
                    }
                }
            }
        }
    }

    /**
     * Interfaces worth announcing on. Cellular (rmnet/ccmni) and Wi-Fi Direct
     * (p2p) carry no receivable multicast and only add noise.
     */
    private fun candidateInterfaces(): List<NetworkInterface> = try {
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .filter { ni ->
                ni.inetAddresses.toList().any {
                    it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress &&
                        !it.isAnyLocalAddress
                }
            }
        val preferred = all.filter { ni ->
            val n = ni.name.lowercase()
            !n.startsWith("rmnet") && !n.startsWith("ccmni") && !n.startsWith("p2p")
        }
        (preferred.ifEmpty { all }).sortedBy { ni ->
            val n = ni.name.lowercase()
            when {
                n.startsWith("wlan") -> 0
                n.startsWith("eth") -> 1
                n.startsWith("swlan") || n.startsWith("ap") -> 2
                else -> 3
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun acquireLock() {
        if (multicastLock != null) return
        try {
            val wifi = appContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("NextFile-localSend")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "multicast lock unavailable", e)
        }
    }

    /** Human readable reason of the last failed socket setup (for the UI). */
    @Volatile
    var lastError: String = ""
        private set

    /** True when at least one multicast socket is bound (the UI can explain a failure). */
    fun isReady(): Boolean = sockets.isNotEmpty()

    // ---------------- on-screen diagnostics ----------------

    private val diagLines = java.util.Collections.synchronizedList(ArrayList<String>())

    @Volatile
    var announceSent: Int = 0
        private set

    @Volatile
    var packetsReceived: Int = 0
        private set

    /** Packets that came from a *peer* (our own loopback is filtered out). */
    @Volatile
    var peerPackets: Int = 0
        private set

    /** Ring buffer of human readable events, shown in the send screen. */
    fun note(msg: String) {
        Log.i(TAG, msg)
        synchronized(diagLines) {
            diagLines.add(msg)
            while (diagLines.size > 80) diagLines.removeAt(0)
        }
    }

    fun diagnostics(): List<String> = synchronized(diagLines) { ArrayList(diagLines) }

    /** Always-visible one-liner: how many sockets are bound and on what. */
    /** Port the register responder listens on (0 = none). */
    @Volatile
    var responderPort: Int = 0

    fun socketSummary(): String {
        val list = sockets
        val names = list.joinToString(",") { it.iface?.name ?: "default" }
        val resp = if (responderPort > 0) ":$responderPort" else "none"
        return "sock=${list.size}($names) resp=$resp tx=$announceSent rx=$packetsReceived peer=$peerPackets"
    }

    fun clearDiagnostics() {
        synchronized(diagLines) { diagLines.clear() }
        announceSent = 0
        packetsReceived = 0
        peerPackets = 0
    }

    /**
     * `new MulticastSocket()` already binds to an ephemeral port on Android
     * (it forwards to `MulticastSocket(new InetSocketAddress(0))`), so calling
     * `bind(53317)` afterwards throws "already bound". We must construct an
     * unbound socket and bind it ourselves, with SO_REUSEADDR set first so the
     * per-interface sockets can share port 53317.
     */
    private fun bindSocket(iface: NetworkInterface?, group: InetAddress): MulticastSocket {
        val s = MulticastSocket(null as java.net.SocketAddress?)
        s.reuseAddress = true
        s.timeToLive = 4
        if (iface != null) s.networkInterface = iface
        s.bind(InetSocketAddress(DEFAULT_PORT))
        if (iface != null) {
            s.joinGroup(InetSocketAddress(group, 0), iface)
        } else {
            s.joinGroup(group)
        }
        return s
    }

    /** Must be called from a worker thread: it binds sockets. */
    @Synchronized
    private fun ensureSockets(): Boolean {
        if (sockets.isNotEmpty()) return true
        acquireLock()

        val group = try {
            InetAddress.getByName(GROUP_ADDR)
        } catch (e: Exception) {
            Log.w(TAG, "bad group address", e)
            lastError = "bad group address: ${e.message}"
            return false
        }

        // Null entry == "let the OS pick the default interface".
        val ifaces: List<NetworkInterface?> = candidateInterfaces().ifEmpty { listOf(null) }
        var firstError = ""
        note("ifaces: " + ifaces.joinToString(", ") { it?.name ?: "default" })

        for (iface in ifaces) {
            var s: MulticastSocket? = null
            try {
                s = bindSocket(iface, group)
                val b = BoundSocket(s, iface)
                sockets.add(b)
                startListen(b)
                note("multicast ok on $GROUP_ADDR:$DEFAULT_PORT iface=${iface?.name ?: "default"}")
            } catch (e: Exception) {
                val detail = "${iface?.name ?: "default"} ${e.javaClass.simpleName}: ${e.message}"
                note("multicast bind failed: $detail")
                if (firstError.isEmpty()) firstError = detail
                try {
                    s?.close()
                } catch (ignored: Exception) {
                }
            }
        }
        lastError = if (sockets.isEmpty()) firstError.ifEmpty { "no usable network interface" } else ""
        if (sockets.isEmpty()) note("no multicast socket could be bound: $lastError")
        // Best-effort visibility into which address we announce from.
        localSubnet()?.let { (base, self) -> note("local ip $self ($base.0/24)") }
        if (sockets.isNotEmpty()) watchNetwork()
        return sockets.isNotEmpty()
    }

    private fun startListen(b: BoundSocket) {
        b.thread = Thread { listenLoop(b) }.apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    private fun releaseSockets() {
        if (peers.isNotEmpty() || sockets.isEmpty()) return
        for (b in sockets) {
            b.closed = true
            try {
                b.sock.leaveGroup(InetSocketAddress(InetAddress.getByName(GROUP_ADDR), 0), b.iface)
            } catch (e: Exception) {
            }
            try {
                b.sock.close()
            } catch (e: Exception) {
            }
        }
        sockets = CopyOnWriteArrayList()
        unwatchNetwork()
        try {
            multicastLock?.release()
        } catch (e: Exception) {
        }
        multicastLock = null
    }

    // ---------------- network change watch ----------------

    /**
     * The sockets used to be bound exactly once, on the first scan, and never
     * again. Everything looked fine until the network moved underneath them:
     * scanning while Wi-Fi was still associating bound a socket with no usable
     * interface, and switching SSID / turning a hotspot on left the old socket
     * pointing at an address that no longer existed. Announces then went
     * nowhere and the device list stayed empty until the app was killed, which
     * is what "又搜不到设备了" looked like.
     */
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private val rebuildGate = Any()
    private var lastRebuildAt = 0L

    private fun watchNetwork() {
        if (netCallback != null) return
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleRebuild()
            override fun onLost(network: Network) = scheduleRebuild()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
                scheduleRebuild()
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
            note("network watch failed: ${e.javaClass.simpleName}")
        }
    }

    private fun unwatchNetwork() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
        }
    }

    /** A Wi-Fi switch fires several callbacks in a row; rebuild once. */
    private fun scheduleRebuild() {
        synchronized(rebuildGate) {
            val now = System.currentTimeMillis()
            if (now - lastRebuildAt < 1500) return
            lastRebuildAt = now
        }
        Thread {
            // The interface needs a moment to get its new address.
            try {
                Thread.sleep(800)
            } catch (e: InterruptedException) {
                return@Thread
            }
            rebuildSockets()
        }.apply { isDaemon = true }.start()
    }

    /** Closes the old sockets and binds fresh ones on the current interfaces. */
    @Synchronized
    private fun rebuildSockets() {
        if (sockets.isEmpty() && peers.isEmpty()) return
        note("network changed: rebinding multicast sockets")
        for (b in sockets) {
            b.closed = true
            try {
                b.sock.close()
            } catch (e: Exception) {
            }
        }
        sockets = CopyOnWriteArrayList()
        if (ensureSockets()) {
            announceAgain()
        } else {
            // Rebinding can fail — the port is taken by another app, or the
            // interface still has no address. The peers stay "running" while
            // every send has nothing to send on, which used to be completely
            // silent: the screen just showed "no devices" forever.
            note("rebind failed: $lastError")
        }
    }

    /**
     * Re-announces on every live socket from a worker thread.
     *
     * Called from the network callback, which cannot suspend, so the delays are
     * plain sleeps. A no-op when nobody is listening (no send/receive screen
     * open).
     */
    fun announceAgain() {
        val live = peers.toList()
        if (live.isEmpty()) return
        Thread {
            for (wait in ANNOUNCE_DELAYS) {
                try {
                    Thread.sleep(wait)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                for (p in live) if (p.running) p.sendAnnounceOnce()
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Drops the sockets and binds them again, then announces.
     *
     * Used by an explicit rescan: if the first bind happened while the interface
     * had no address yet, the sockets exist but carry nothing, and no network
     * callback will fire afterwards to fix that.
     */
    fun rebuildNow() {
        Thread { rebuildSockets() }.apply { isDaemon = true }.start()
    }

    private fun listenLoop(b: BoundSocket) {
        val buf = ByteArray(65536)
        while (!b.closed) {
            val p = java.net.DatagramPacket(buf, buf.size)
            try {
                b.sock.receive(p)
            } catch (e: Exception) {
                if (b.closed) return
                continue
            }
            val json = String(p.data, 0, p.length, Charsets.UTF_8)
            val ip = p.address?.hostAddress ?: continue
            packetsReceived++
            if (packetsReceived <= 12) {
                note("udp <- ${p.length}B from $ip")
            }
            for (peer in peers) {
                if (peer.running) peer.onAnnounce(json, ip)
            }
        }
    }

    private const val JSON_TYPE = "application/json; charset=utf-8"

    private val jsonType = JSON_TYPE.toMediaType()

    /** Discovery client: short timeouts, no proxy, self-signed-tolerant. */
    private val registerClient: OkHttpClient by lazy {
        LocalSendTls.client.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        LocalSendTls.client.newBuilder()
            // Tight on purpose: a host that does not answer costs one slot in
            // the /24 sweep, and 254 of them are what made "scan" take ten
            // seconds. Anything on the LAN that runs LocalSend answers in tens
            // of milliseconds.
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(300, TimeUnit.MILLISECONDS)
            .callTimeout(600, TimeUnit.MILLISECONDS)
            .build()
    }

    fun url(protocol: String, ip: String, port: Int, path: String): String {
        val scheme = if (protocol.equals("https", ignoreCase = true)) "https" else "http"
        return "$scheme://$ip:$port$path"
    }

    /**
     * Who we are, for the packets that are not sent by a [Peer].
     *
     * The subnet probe used to carry a hard-coded `"alias": "probe"`, so every
     * other device that answered our probe wrote "probe" into its device list —
     * the user's chosen device name never appeared on the peer. It has to be
     * the same identity the announcement carries: the name from settings and
     * the port we really listen on (the responder may have fallen back to
     * 53318+ when 53317 was taken).
     */
    private fun selfIdentity(): Identity {
        val app = appContext
        val alias = try {
            app?.let { Preferences.lsName(it) } ?: ""
        } catch (e: Exception) {
            ""
        }
        val configured = try {
            app?.let { Preferences.lsPort(it) } ?: DEFAULT_PORT
        } catch (e: Exception) {
            DEFAULT_PORT
        }
        return Identity(
            alias = alias.ifBlank { "NextFile" },
            deviceModel = android.os.Build.MODEL ?: "Android",
            deviceType = "mobile",
            port = if (responderPort > 0) responderPort else configured,
            protocol = "http",
            download = false,
        )
    }

    // ---------------- Peer ----------------

    class Peer(
        private val identity: () -> Identity,
        private val onDevice: (LocalSendCore.DeviceInfo) -> Unit,
        private val serveRegister: Boolean,
    ) {
        @Volatile
        internal var running = false

        /** Port our register responder actually listens on (0 = none). */
        @Volatile
        internal var servedPort = 0
        private var responder: RegisterResponder? = null

        /**
         * Our own identity with the *reachable* port substituted. If 53317 was
         * taken we listen on a spare port and must advertise that one,
         * otherwise peers would call back to a port that is not ours.
         */
        private fun currentIdentity(): Identity {
            val id = identity()
            val p = servedPort
            return if (p > 0 && p != id.port) id.copy(port = p) else id
        }

        /** Binds sockets on a worker thread. Returns false when none could bind. */
        suspend fun start(context: Context): Boolean = withContext(Dispatchers.IO) {
            if (running) return@withContext true
            init(context)
            val ok = ensureSockets()
            if (!ok) return@withContext false
            running = true
            peers.add(this@Peer)
            if (serveRegister) {
                val r = RegisterResponder(
                    preferredPort = { identity().port },
                    info = { currentIdentity() },
                    onDevice = onDevice,
                )
                r.start()
                servedPort = r.boundPort
                responder = r
            }
            true
        }

        /**
         * One announce datagram on every bound socket, no delays.
         *
         * Split out of [announce] because the network-change watcher has to
         * re-announce from a plain thread (it cannot suspend), and both paths
         * must build the payload exactly the same way.
         */
        internal fun sendAnnounceOnce(): Int {
            if (!running) return 0
            val group = try {
                InetAddress.getByName(GROUP_ADDR)
            } catch (e: Exception) {
                return 0
            }
            val payload = identityJson(currentIdentity(), true).toByteArray(Charsets.UTF_8)
            var sent = 0
            for (b in sockets) {
                try {
                    b.sock.send(java.net.DatagramPacket(payload, payload.size, group, DEFAULT_PORT))
                    announceSent++
                    sent++
                } catch (e: Exception) {
                    note("announce send failed: ${e.message}")
                }
            }
            return sent
        }

        /** Announces three times on every interface, like the official app. */
        suspend fun announce(): Unit = withContext(Dispatchers.IO) {
            if (!running) return@withContext
            for (wait in ANNOUNCE_DELAYS) {
                if (!running) return@withContext
                delay(wait)
                sendAnnounceOnce()
            }
            if (announceSent % 12 == 0) note("announced multicast x$announceSent")
        }

        /**
         * Unicast/broadcast announce sweep: the multicast-free discovery path.
         * Returns how many datagrams were sent.
         */
        suspend fun sweep(): Int =
            if (running) announceSweep(identityJson(currentIdentity(), true)) else 0

        /** Verifies our own UDP receive path over loopback. */
        suspend fun selfTest(): Boolean =
            if (running) LocalSendMulticast.selfTest(identityJson(currentIdentity(), true)) else false

        /** Runs on the shared listen thread: must never block. */
        internal fun onAnnounce(json: String, ip: String) {
            val msg = try {
                JSONObject(json)
            } catch (e: Exception) {
                return // not a LocalSend packet
            }
            if (msg.optString("fingerprint") == deviceFingerprint) return
            peerPackets++
            note("peer announce from $ip (${msg.optString("alias", "?")})")
            val port = msg.optInt("port", DEFAULT_PORT)
            val protocol = if (msg.optString("protocol", "http").equals("https", ignoreCase = true)) {
                "https"
            } else {
                "http"
            }
            if (protocol == "https") LocalSendTls.seed(ip, msg.optString("fingerprint"))
            val alias = msg.optString("alias", ip)
            val fp = msg.optString("fingerprint", "")
            // Show it immediately, then confirm through the HTTP handshake.
            val seen = LocalSendCore.DeviceInfo(alias, ip, port, protocol, fp)
            onDevice(seen)
            if (msg.optBoolean("announce", false)) {
                // A failed handshake is not the end of the conversation: the
                // protocol lets us answer the announcement with a plain UDP
                // message instead, which is how a peer still learns our name
                // when its own HTTP client cannot reach us.
                registerPool.execute {
                    if (!register(ip, port, protocol, fp)) sendUdpReply(ip)
                }
            }
        }

        /** Registers ourselves with a peer; its 200 answer confirms the device. */
        private fun register(
            ip: String,
            peerPort: Int,
            peerProtocol: String,
            fp: String,
        ): Boolean {
            return try {
                val req = Request.Builder()
                    .url(url(peerProtocol, ip, peerPort, "/api/localsend/v2/register"))
                    .post(identityJson(currentIdentity(), false).toRequestBody(jsonType))
                    .build()
                registerClient.newCall(req).execute().use { resp ->
                    if (peerProtocol == "https") LocalSendTls.confirm(ip, resp.handshake)
                    if (!resp.isSuccessful) {
                        note("register $ip ($peerProtocol) -> HTTP ${resp.code}")
                        return@use false
                    }
                    val info = try {
                        JSONObject(resp.body?.string() ?: "{}")
                    } catch (e: Exception) {
                        JSONObject()
                    }
                    val confirmed = LocalSendCore.DeviceInfo(
                        name = info.optString("alias", identity().alias),
                        ip = ip,
                        port = info.optInt("port", peerPort),
                        protocol = if (info.optString("protocol", peerProtocol)
                                .equals("https", ignoreCase = true)
                        ) "https" else peerProtocol,
                        fingerprint = info.optString("fingerprint", fp),
                    )
                    onDevice(confirmed)
                    true
                }
            } catch (e: Exception) {
                note("register $ip ($peerProtocol) failed: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }

        fun stop() {
            if (!running) return
            running = false
            responder?.stop()
            responder = null
            peers.remove(this)
            releaseSockets()
        }
    }

    // ---------------- UDP reply fallback ----------------

    /** Last UDP reply per peer, so a burst of announcements cannot start a loop. */
    private val repliedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Protocol v2.2 §3.1 "Response": besides the HTTP handshake, a member may
     * answer an announcement with a plain UDP datagram carrying its identity.
     *
     * That matters for the one direction the HTTP handshake cannot cover. When
     * a peer's HTTP port is filtered, blocked or served by something that
     * refuses our POST, we still list it (the announcement itself is enough),
     * but it never lists us: it only gets our identity from a successful
     * `/register`. Answering with a datagram closes that loop without asking
     * the network for anything new, and it is the fallback the protocol
     * prescribes rather than an invention of ours.
     *
     * Rate-limited per address: a peer that announces every 5 s must not get a
     * reply every 5 s, and a reply never triggers another one (the payload has
     * `announce: false`, which no implementation answers).
     */
    private fun sendUdpReply(ip: String) {
        if (sockets.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val last = repliedAt.put(ip, now)
        if (last != null && now - last < 1000L) return
        if (repliedAt.size > 64) {
            val it = repliedAt.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value > 60_000L) it.remove()
            }
        }
        val payload = identityJson(selfIdentity(), false).toByteArray(Charsets.UTF_8)
        val addr = try {
            java.net.InetAddress.getByName(ip)
        } catch (e: Exception) {
            return
        }
        for (b in sockets) {
            try {
                b.sock.send(java.net.DatagramPacket(payload, payload.size, addr, DEFAULT_PORT))
                note("udp reply -> $ip (http handshake failed)")
                return
            } catch (e: Exception) {
            }
        }
    }

    // ---------------- HTTP fallback scan (legacy mode) ----------------

    /**
     * Loopback self-test: sends an announce to 127.0.0.1:53317. Our own socket
     * is bound to that port, so a successful receive proves the whole
     * send+receive path works and any remaining silence comes from the network
     * or the peers, not from us.
     */
    suspend fun selfTest(payloadJson: String): Boolean = withContext(Dispatchers.IO) {
        if (sockets.isEmpty()) {
            note("self-test skipped: no socket")
            return@withContext false
        }
        val before = packetsReceived
        val payload = payloadJson.toByteArray(Charsets.UTF_8)
        val loop = InetAddress.getByName("127.0.0.1")
        var sent = 0
        for (b in sockets) {
            try {
                b.sock.send(java.net.DatagramPacket(payload, payload.size, loop, DEFAULT_PORT))
                sent++
            } catch (e: Exception) {
            }
        }
        delay(250)
        val got = packetsReceived - before
        val ok = got > 0
        note("self-test loopback: sent=$sent recv=$got " + if (ok) "OK" else "FAIL")
        ok
    }

    /**
     * Second discovery channel that does not need multicast at all: the same
     * `announce` datagram, sent as unicast to every host of the local /24 plus
     * the broadcast address. A peer listening on 0.0.0.0:53317 gets it and
     * answers with `POST /register` exactly like a multicast announce, so this
     * keeps working on APs that filter multicast / IGMP.
     */
    suspend fun announceSweep(payloadJson: String): Int = withContext(Dispatchers.IO) {
        if (sockets.isEmpty()) return@withContext 0
        val net = localSubnet()
        if (net == null) {
            note("sweep: no local ipv4 network")
            return@withContext 0
        }
        val (base, self) = net
        val payload = payloadJson.toByteArray(Charsets.UTF_8)
        var sent = 0

        // Broadcast first: a single datagram that every host on the segment sees.
        try {
            val bc = InetAddress.getByName("255.255.255.255")
            for (b in sockets) {
                try {
                    b.sock.broadcast = true
                    b.sock.send(java.net.DatagramPacket(payload, payload.size, bc, DEFAULT_PORT))
                    sent++
                } catch (e: Exception) {
                    note("broadcast failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            note("broadcast failed: ${e.message}")
        }

        for (i in 1..254) {
            val ip = "$base.$i"
            if (ip == self) continue
            val addr = try {
                InetAddress.getByName(ip)
            } catch (e: Exception) {
                continue
            }
            for (b in sockets) {
                try {
                    b.sock.send(java.net.DatagramPacket(payload, payload.size, addr, DEFAULT_PORT))
                    sent++
                } catch (e: Exception) {
                }
            }
        }
        note("sweep: $base.0/24 -> $sent announce packets")
        sent
    }

    /**
     * Probes every host of the local /24 with `POST /register`. This is the
     * official fallback for networks where multicast is filtered (AP isolation
     * aside, unicast usually still works). Runs on a worker thread.
     *
     * [stop] is polled between dispatches and while waiting: a scan that the
     * user restarted must not keep 254 sockets busy in the background, and the
     * caller needs the result as soon as the last answer arrives rather than
     * at a fixed deadline.
     */
    suspend fun scanSubnet(
        stop: () -> Boolean = { false },
        onDevice: (LocalSendCore.DeviceInfo) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        val net = localSubnet() ?: run {
            note("probe: no local ipv4 network")
            return@withContext
        }
        val (base, self) = net
        val hosts = (1..254).map { "$base.$it" }.filter { it != self }
        // Built once: the probe payload is identical for every host, and this
        // path runs 254 times per scan.
        val payload = identityJson(selfIdentity(), false)
        // Second port to try, from our own setting: people who move the port
        // usually move it on every device, and that is the only hint we have
        // about a peer whose announcement (which carries its port) never
        // arrived because multicast is filtered.
        val altPort = try {
            appContext?.let { Preferences.lsPort(it) } ?: DEFAULT_PORT
        } catch (e: Exception) {
            DEFAULT_PORT
        }
        val latch = CountDownLatch(hosts.size)
        val hits = java.util.concurrent.atomic.AtomicInteger()
        var dispatched = 0
        for (ip in hosts) {
            if (stop()) break
            probePool.execute {
                try {
                    probe(ip, altPort, payload)?.let {
                        hits.incrementAndGet()
                        note("probe hit $ip (${it.protocol})")
                        onDevice(it)
                    }
                } catch (e: Exception) {
                } finally {
                    latch.countDown()
                }
            }
            dispatched++
        }
        // Polled, not `latch.await(9s)`: the slowest host decides when this
        // returns (a probe is capped at 600 ms), and the caller must be able
        // to cancel long before that.
        val deadline = System.currentTimeMillis() + 12_000
        while (latch.count > 0L && System.currentTimeMillis() < deadline && !stop()) {
            try {
                latch.await(80, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            }
        }
        note("probe done: $dispatched/${hosts.size} hosts, ${hits.get()} answered")
    }

    private fun probe(
        ip: String,
        altPort: Int,
        payload: String,
        trace: Boolean = false,
    ): LocalSendCore.DeviceInfo? {
        // 53317 first: every stock install answers there, and the common case
        // must not pay for the second port. Only when that answers nothing do
        // we retry on a non-default port the user configured — a peer that
        // changed the port is otherwise invisible to this channel, because the
        // announcement that would have carried its port never arrived.
        val ports = LinkedHashSet<Int>()
        ports.add(DEFAULT_PORT)
        if (altPort != DEFAULT_PORT) ports.add(altPort)
        for (port in ports) {
            // Try https first (official default), then plain http.
            for (proto in arrayOf("https", "http")) {
                probeOne(proto, ip, port, payload, trace)?.let { return it }
            }
        }
        return null
    }

    /**
     * One scheme on one port.
     *
     * This used to be inline in [probe] with `return null` on a non-2xx answer,
     * which returned from the *whole* function: a peer that answered https with
     * 401/403/404 (an older build, or one demanding a known fingerprint) killed
     * the plain-http retry as well, so the host was written off even though it
     * was reachable.
     */
    private fun probeOne(
        proto: String,
        ip: String,
        port: Int,
        payload: String,
        trace: Boolean,
    ): LocalSendCore.DeviceInfo? {
        return try {
            val req = Request.Builder()
                .url(url(proto, ip, port, "/api/localsend/v2/register"))
                .post(payload.toRequestBody(jsonType))
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (trace) note("probe $ip:$port ($proto): HTTP ${resp.code}")
                    null
                } else {
                    val info = try {
                        JSONObject(resp.body?.string() ?: "{}")
                    } catch (e: Exception) {
                        JSONObject()
                    }
                    val fp = info.optString("fingerprint", "")
                    if (fp.isNotEmpty() && fp == deviceFingerprint) {
                        // Ourselves: the probe reached this very device.
                        null
                    } else {
                        val other = LocalSendCore.DeviceInfo(
                            name = info.optString("alias", ip),
                            ip = ip,
                            // The answer carries the port the peer really
                            // listens on; writing the probed port instead made
                            // a custom-port device undiscoverable *and*
                            // unusable, since prepare went to the wrong port.
                            port = info.optInt("port", port),
                            protocol = proto,
                            fingerprint = fp,
                        )
                        other
                    }
                }
            }
        } catch (e: Exception) {
            if (trace) {
                note("probe $ip:$port ($proto) failed: ${e.javaClass.simpleName}: ${e.message}")
            }
            null
        }
    }

    private fun localSubnet(): Pair<String, String>? {
        try {
            // Wi-Fi/Ethernet first. With a VPN up, tun0 also carries a private
            // IPv4 address and used to win the plain iteration order, so the
            // sweep and the HTTP probe scanned the tunnel's /24 instead of the
            // LAN — both fallback channels went silent while a VPN was
            // connected, leaving multicast as the only (often filtered) path.
            val ordered = candidateInterfaces().ifEmpty {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }
            for (ni in ordered) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val b = a.address
                        val base = "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}"
                        return base to (a.hostAddress ?: "")
                    }
                }
            }
        } catch (e: Exception) {
        }
        return null
    }

    // ---------------- inline register responder ----------------

    /**
     * Answers `POST /api/localsend/v2/register` and `GET /api/localsend/v2/info`
     * with our identity and reports the registering peer via [onDevice].
     */
    private class RegisterResponder(
        private val preferredPort: () -> Int,
        private val info: () -> Identity,
        private val onDevice: (LocalSendCore.DeviceInfo) -> Unit,
    ) {
        private var server: ServerSocket? = null
        private var running = false
        private var thread: Thread? = null

        /** Port that actually got bound (0 when every attempt failed). */
        @Volatile
        var boundPort = 0
            private set

        fun start() {
            if (running) return
            val preferred = try {
                preferredPort()
            } catch (e: Exception) {
                DEFAULT_PORT
            }
            // 53317 is frequently taken (the app's own receive server, or the
            // official LocalSend running in the background). Any port works as
            // long as we advertise it in the announcement, so fall back to a
            // spare instead of silently losing the callback.
            val candidates = listOf(preferred) + (1..8).map { preferred + it }
            var lastError = ""
            for (port in candidates) {
                try {
                    val srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                        soTimeout = 2000
                    }
                    server = srv
                    boundPort = port
                    responderPort = port
                    running = true
                    // Recreated per run: stop() shuts the previous one down.
                    workers = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
                        Thread(r, "ls-responder").apply { isDaemon = true }
                    }
                    note(
                        if (port == preferred) "http responder on :$port"
                        else "http responder on :$port ($preferred busy)"
                    )
                    thread = Thread { acceptLoop(srv) }.apply {
                        isDaemon = true
                        start()
                    }
                    return
                } catch (e: Exception) {
                    lastError = "${e.javaClass.simpleName}: ${e.message}"
                }
            }
            note("responder bind failed on $preferred: $lastError")
            responderPort = 0
            server = null
        }

        /**
         * Handles the short discovery requests.
         *
         * Small pool on purpose: `accept()` used to call `handle()` inline, so a
         * single socket that connected and never sent a request line blocked
         * every later `/register` behind it — this device went invisible to the
         * whole network until the app restarted. The pool is bounded because
         * these are three-line exchanges, not transfers.
         */
        @Volatile
        private var workers: java.util.concurrent.ExecutorService? = null

        fun stop() {
            running = false
            try {
                server?.close()
            } catch (e: Exception) {
            }
            try {
                workers?.shutdownNow()
            } catch (e: Exception) {
            }
            workers = null
            server = null
            boundPort = 0
            responderPort = 0
        }

        private fun acceptLoop(srv: ServerSocket) {
            while (running) {
                val client = try {
                    srv.accept()
                } catch (e: Exception) {
                    if (!running) return
                    continue
                }
                try {
                    // Without a read timeout, a connection that says nothing
                    // pins its worker thread for as long as the peer keeps the
                    // socket open.
                    client.soTimeout = 8000
                    val pool = workers
                    if (pool == null) {
                        client.close()
                        continue
                    }
                    pool.execute {
                        try {
                            handle(client)
                        } catch (e: Exception) {
                        } finally {
                            try {
                                client.close()
                            } catch (e: Exception) {
                            }
                        }
                    }
                } catch (e: Exception) {
                    try {
                        client.close()
                    } catch (e2: Exception) {
                    }
                }
            }
        }

        private fun handle(client: Socket) {
            val fromIp = client.inetAddress?.hostAddress ?: "0.0.0.0"
            val input = client.getInputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 3) return
            val method = parts[0]
            val path = parts[1]
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
            var body = ByteArray(0)
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            if (len > 0 && len <= 64 * 1024) {
                body = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(body, read, len - read)
                    if (n < 0) break
                    read += n
                }
            }

            val pathOnly = path.substringBefore('?')
            var code = 404
            var json = "{\"error\":\"not found\"}"
            val id = info()
            val infoJson = JSONObject()
                .put("alias", id.alias)
                .put("version", PROTOCOL_VERSION)
                .put("deviceModel", id.deviceModel)
                .put("deviceType", id.deviceType)
                .put("fingerprint", id.fingerprint)
                .put("port", id.port)
                .put("protocol", id.protocol)
                .put("download", id.download)
            when {
                method == "POST" && pathOnly == "/api/localsend/v2/register" -> {
                    try {
                        val msg = JSONObject(String(body, Charsets.UTF_8))
                        note("http register from $fromIp (${msg.optString("alias", "?")})")
                        if (msg.optString("fingerprint") != id.fingerprint) {
                            val peerDevice = LocalSendCore.DeviceInfo(
                                name = msg.optString("alias", "device"),
                                ip = fromIp,
                                port = msg.optInt("port", DEFAULT_PORT),
                                protocol = if (msg.optString("protocol", "http")
                                        .equals("https", ignoreCase = true)
                                ) "https" else "http",
                                fingerprint = msg.optString("fingerprint", ""),
                            )
                            onDevice(peerDevice)
                        }
                    } catch (e: Exception) {
                    }
                    code = 200
                    json = infoJson.toString()
                }
                method == "GET" && pathOnly == "/api/localsend/v2/info" -> {
                    code = 200
                    json = infoJson.toString()
                }
            }

            val out = client.getOutputStream()
            out.write("HTTP/1.1 $code ${statusText(code)}\r\n".toByteArray())
            out.write("Content-Type: application/json\r\n".toByteArray())
            out.write("Content-Length: ${json.toByteArray().size}\r\n".toByteArray())
            out.write("Connection: close\r\n".toByteArray())
            out.write("\r\n".toByteArray())
            out.write(json.toByteArray())
            out.flush()
        }

        private fun statusText(code: Int): String = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "OK"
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
