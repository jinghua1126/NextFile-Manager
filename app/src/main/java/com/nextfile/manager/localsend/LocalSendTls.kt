package com.nextfile.manager.localsend

import android.content.Context
import okhttp3.Handshake
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Proxy
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * LocalSend keeps encryption on by default and uses **mutual** TLS: the peer
 * not only presents a self-signed certificate (identified by its SHA-256
 * fingerprint instead of a CA chain), it also *demands* a client certificate.
 * Without one the server answers with `TLSV1_ALERT_CERTIFICATE_REQUIRED` and
 * resets the connection.
 *
 * So this helper does two things:
 *  - generates and persists a device certificate (EC P-256, self-signed,
 *    10 years) and presents it through a fixed [X509ExtendedKeyManager]. The
 *    default JDK key manager picks an alias only when the server's
 *    `certificate_authorities` list matches the cert issuer, and rustls sends
 *    an empty list — hence the explicit key manager;
 *  - trusts any server certificate and pins its SHA-256 per peer address
 *    (TOFU), seeded from the `fingerprint` field of the announcement.
 */
object LocalSendTls {

    private const val STORE_FILE = "localsend-client.p12"
    private const val STORE_PASS = "nextfile"
    private const val ALIAS = "localsend-client"

    /** peer address -> hex SHA-256 of the peer certificate. */
    private val pinned = ConcurrentHashMap<String, String>()

    @Volatile
    private var keyStore: KeyStore? = null

    /** SHA-256 (lower-case hex) of our own certificate == our device identity. */
    @Volatile
    var certFingerprint: String = ""
        private set

    @Volatile
    private var sslContext: SSLContext? = null

    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Always answers with our single alias, whatever the server asks for. */
    private class FixedKeyManager(
        private val alias: String,
        private val key: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
            arrayOf(alias)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = alias

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: javax.net.ssl.SSLEngine?,
        ): String = alias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = null

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: javax.net.ssl.SSLEngine?,
        ): String? = null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) chain else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == this.alias) key else null
    }

    /** Loads or creates the device certificate. Safe to call repeatedly. */
    fun initIdentity(context: Context) {
        if (keyStore != null && certFingerprint.isNotEmpty()) return
        synchronized(this) {
            if (keyStore != null && certFingerprint.isNotEmpty()) return
            val dir = context.applicationContext.filesDir
            val file = File(dir, STORE_FILE)
            var ks = try {
                loadStore(file)
            } catch (e: Exception) {
                LocalSendMulticast.note("client cert load failed: ${e.javaClass.simpleName}")
                null
            }
            if (ks == null) {
                ks = try {
                    createStore(file)
                } catch (e: Exception) {
                    LocalSendMulticast.note(
                        "client cert create failed: ${e.javaClass.simpleName}: ${e.message}"
                    )
                    null
                }
            }
            keyStore = ks
            certFingerprint = try {
                val cert = ks?.getCertificate(ALIAS) as? X509Certificate
                cert?.let { sha256(it) } ?: ""
            } catch (e: Exception) {
                ""
            }
            sslContext = buildContext(ks)
            if (certFingerprint.isNotEmpty()) {
                LocalSendMulticast.note("client cert: ${certFingerprint.take(16)}…")
            }
        }
    }

    /** Shared client: no system proxy (LAN peers must never be proxied). */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .sslSocketFactory(sslContextNow().socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            // LocalSend servers are plain hyper/axum HTTP servers; pinning the
            // client to HTTP/1.1 avoids ALPN/HTTP2 negotiation quirks that
            // surface as "Connection reset by peer" mid-handshake.
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    private fun sslContextNow(): SSLContext =
        sslContext ?: synchronized(this) {
            sslContext ?: buildContext(keyStore).also { sslContext = it }
        }

    private fun buildContext(ks: KeyStore?): SSLContext {
        val ctx = SSLContext.getInstance("TLS")
        val kms: Array<KeyManager> = try {
            val key = ks?.getKey(ALIAS, STORE_PASS.toCharArray()) as? PrivateKey
            val chain = ks?.getCertificateChain(ALIAS)?.mapNotNull { it as? X509Certificate }
            if (key != null && !chain.isNullOrEmpty()) {
                arrayOf<KeyManager>(FixedKeyManager(ALIAS, key, chain.toTypedArray()))
            } else {
                emptyArray()
            }
        } catch (e: Exception) {
            LocalSendMulticast.note("key manager failed: ${e.javaClass.simpleName}")
            emptyArray()
        }
        ctx.init(kms, arrayOf<TrustManager>(trustAll), SecureRandom())
        return ctx
    }

    private fun loadStore(file: File): KeyStore? {
        if (!file.exists()) return null
        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(file).use { ks.load(it, STORE_PASS.toCharArray()) }
        if (!ks.containsAlias(ALIAS)) return null
        if (ks.getKey(ALIAS, STORE_PASS.toCharArray()) == null) return null
        return ks
    }

    private fun createStore(file: File): KeyStore {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val kp = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        // Self-signed with our own DER encoder: no CA, no chain, and no
        // BouncyCastle in the APK (it was 2.2 MB of dex for one certificate).
        val cert = SelfSignedCert.create(
            commonName = "NextFile LocalSend",
            keyPair = kp,
            notBefore = now - 24 * 3600 * 1000L,
            notAfter = now + 10L * 365 * 24 * 3600 * 1000L,
        )
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry(ALIAS, kp.private, STORE_PASS.toCharArray(), arrayOf<X509Certificate>(cert))
        FileOutputStream(file).use { ks.store(it, STORE_PASS.toCharArray()) }
        return ks
    }

    fun sha256(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(b))
        return sb.toString()
    }

    /** Seeds the pin from the `fingerprint` field of an HTTPS announcement. */
    fun seed(ip: String, fingerprint: String?) {
        val raw = fingerprint?.replace(":", "")?.replace(" ", "")?.lowercase() ?: return
        if (raw.length != 64) return
        if (!raw.all { it in '0'..'9' || it in 'a'..'f' }) return
        pinned.putIfAbsent(ip, raw)
    }

    /**
     * Records the certificate seen in [handshake] and rejects the peer when it
     * no longer matches a previously pinned value (possible MITM).
     */
    fun confirm(ip: String, handshake: Handshake?) {
        val cert = handshake?.peerCertificates?.firstOrNull() as? X509Certificate ?: return
        val actual = sha256(cert)
        val known = pinned.putIfAbsent(ip, actual)
        if (known != null && !known.equals(actual, ignoreCase = true)) {
            throw IOException(
                com.nextfile.manager.util.AppCtx.str(
                    com.nextfile.manager.R.string.ls_cert_mismatch, ip,
                ),
            )
        }
    }
}
