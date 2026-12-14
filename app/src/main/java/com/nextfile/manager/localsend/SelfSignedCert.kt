package com.nextfile.manager.localsend

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Minimal DER encoder able to mint a self-signed X.509 v3 certificate.
 *
 * LocalSend's mutual-TLS handshake only needs *a* client certificate, and the
 * certificate is always one we sign ourselves — there is no CA and no chain.
 * Pulling in BouncyCastle's PKIX package just for that grew the APK by 2.2 MB
 * (bcprov-jdk18on + bcutil + bcpkix supersede the smaller legacy bcprov that
 * jcifs-ng already ships). The structures a self-signed certificate needs are
 * few enough to encode by hand:
 *
 *   Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }
 *   TBSCertificate ::= SEQUENCE { version [0] 2, serial, sigAlg, issuer,
 *                                 validity, subject, subjectPublicKeyInfo }
 *
 * The output is a standard certificate: `CertificateFactory` parses it and
 * `cert.verify(publicKey)` accepts the self-signature.
 */
internal object SelfSignedCert {

    /** Not a real DN parser — LocalSend identifies peers by fingerprint only. */
    fun create(
        commonName: String,
        keyPair: KeyPair,
        notBefore: Long,
        notAfter: Long,
    ): X509Certificate {
        // ecdsa-with-SHA256 (1.2.840.10045.4.3.2); parameters MUST be absent.
        val algorithm = sequence(oid(1, 2, 840, 10045, 4, 3, 2))
        val name = sequence(set(sequence(oid(2, 5, 4, 3), utf8(commonName))))
        val validity = sequence(time(Date(notBefore)), time(Date(notAfter)))
        // 63 random bits keep it positive and non-zero after the +1.
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)

        val tbs = sequence(
            explicit(0, integer(BigInteger.valueOf(2))), // v3
            integer(serial),
            algorithm,
            name,
            validity,
            name,
            keyPair.public.encoded, // SubjectPublicKeyInfo, already DER
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(tbs)
        val signature = signer.sign()

        val der = sequence(tbs, algorithm, bitString(signature))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        // Fail fast (and never persist a broken identity) if the encoding is
        // off: the self-signature must verify against our own public key.
        cert.verify(keyPair.public)
        cert.checkValidity()
        return cert
    }

    // ---------------- DER primitives ----------------

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(value.size + 6)
        out.write(tag)
        val len = value.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81); out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82); out.write(len ushr 8 and 0xFF); out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write(len ushr 16 and 0xFF)
                out.write(len ushr 8 and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(value, 0, value.size)
        return out.toByteArray()
    }

    private fun cat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun sequence(vararg parts: ByteArray) = tlv(0x30, cat(*parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, cat(*parts))
    private fun explicit(n: Int, inner: ByteArray) = tlv(0xA0 + n, inner)
    private fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))
    private fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())
    private fun bitString(bytes: ByteArray) = tlv(0x03, cat(byteArrayOf(0), bytes))

    private fun oid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream(arcs.size + 1)
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            if (v < 0x80) {
                out.write(v)
                continue
            }
            val buf = IntArray(5)
            var n = 0
            while (v > 0) {
                buf[n++] = v and 0x7F
                v = v shr 7
            }
            for (j in n - 1 downTo 0) {
                out.write(buf[j] or if (j == 0) 0 else 0x80)
            }
        }
        return tlv(0x06, out.toByteArray())
    }

    /** UTCTime until 2049, GeneralizedTime from 2050 on (RFC 5280). */
    private fun time(d: Date): ByteArray {
        val utc = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        utc.timeZone = TimeZone.getTimeZone("UTC")
        val year = SimpleDateFormat("yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(d).toInt()
        return if (year >= 2050) {
            val gen = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US)
            gen.timeZone = TimeZone.getTimeZone("UTC")
            tlv(0x18, gen.format(d).toByteArray(Charsets.US_ASCII))
        } else {
            tlv(0x17, utc.format(d).toByteArray(Charsets.US_ASCII))
        }
    }
}
