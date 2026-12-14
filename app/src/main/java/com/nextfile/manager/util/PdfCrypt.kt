package com.nextfile.manager.util

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Stream decryption for "protected" PDFs, standard security handler only.
 *
 * A large share of PDFs in the wild are encrypted with an **empty user
 * password**: they open and copy without asking for anything, and viewers show
 * them like any other file. Skipping those would silently lose their text, so
 * this opens exactly that case, and nothing else:
 *
 *  * the empty string is tried as the password only — a file index has nobody
 *    to ask;
 *  * the derived key is validated against `/U` *before* anything is decrypted,
 *    so a file that needs a real password returns [Result.Unsupported] and the
 *    caller skips it. A wrong key therefore never produces mojibake;
 *  * revisions 2-4 (RC4 40/128-bit, AES-128) and 5-6 (AES-256) are handled;
 *    anything else is reported as unsupported.
 *
 * No library is involved: MD5/SHA/AES come from the JDK, RC4 is fifteen lines.
 */
internal class PdfCrypt(
    private val key: ByteArray,
    private val mode: Mode,
) {

    enum class Mode {
        /** RC4 with a per-object key (V1/V2, and V4 with a /V2 crypt filter). */
        RC4,

        /** AES-128-CBC with a per-object key (V4, `/CFM /AESV2`). */
        AES_128,

        /** AES-256-CBC, the file key used as-is (V5, `/CFM /AESV3`). */
        AES_256,
    }

    /**
     * Decrypts one object's stream payload. Returns null when the data cannot
     * be decrypted, and the caller then treats that object as absent.
     */
    fun decrypt(num: Int, gen: Int, data: ByteArray): ByteArray? {
        if (data.isEmpty()) return null
        val k = if (mode == Mode.AES_256) key else objectKey(num, gen)
        return when (mode) {
            Mode.RC4 -> rc4(k, data)
            Mode.AES_128, Mode.AES_256 -> aesDecrypt(k, data)
        }
    }

    /**
     * Per-object key: the file key salted with the object and generation
     * numbers (Algorithm 1). Only the first `keyLength + 5` bytes are used.
     */
    private fun objectKey(num: Int, gen: Int): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        md.update(key)
        md.update(
            byteArrayOf(
                num.toByte(),
                (num shr 8).toByte(),
                (num shr 16).toByte(),
                gen.toByte(),
                (gen shr 8).toByte(),
            )
        )
        return md.digest().copyOf(minOf(key.size + 5, 16))
    }

    /** AES payloads carry a 16-byte IV in front of the ciphertext. */
    private fun aesDecrypt(k: ByteArray, data: ByteArray): ByteArray? {
        if (data.size <= 16) return null
        val iv = data.copyOfRange(0, 16)
        var body = data.copyOfRange(16, data.size)
        // The spec pads to a whole block, but damaged files do occur; cutting
        // the tail is better than dropping the whole stream.
        if (body.size % 16 != 0) body = body.copyOf(body.size / 16 * 16)
        if (body.isEmpty()) return null
        return try {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv))
            c.doFinal(body)
        } catch (e: Exception) {
            // Bad padding: take the raw decryption and trim trailing zeros.
            try {
                val c = Cipher.getInstance("AES/CBC/NoPadding")
                c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv))
                val raw = c.doFinal(body)
                var end = raw.size
                while (end > 0 && raw[end - 1] == 0.toByte()) end--
                raw.copyOf(end)
            } catch (e2: Exception) {
                null
            }
        }
    }

    /** What [open] made of the file's `/Encrypt` dictionary. */
    sealed class Result {
        /** The file is not encrypted (or is encrypted with /Identity). */
        object None : Result()

        /** Empty user password accepted: streams can be decrypted. */
        class Ok(val crypt: PdfCrypt) : Result()

        /** Encrypted in a way that needs a password we do not have. */
        object Unsupported : Result()
    }

    companion object {

        private val PAD = intArrayOf(
            0x28, 0xBF, 0x4E, 0x5E, 0x4E, 0x75, 0x8A, 0x41,
            0x64, 0x00, 0x4E, 0x56, 0xFF, 0xFA, 0x01, 0x08,
            0x2E, 0x2E, 0x00, 0xB6, 0xD0, 0x68, 0x3E, 0x80,
            0x2F, 0x0C, 0xA9, 0xFE, 0x64, 0x53, 0x69, 0x7A,
        ).map { it.toByte() }.toByteArray()

        private val ZERO_IV = ByteArray(16)
        private val NO_BYTES = ByteArray(0)

        /**
         * Reads `/Encrypt` and tries the empty user password.
         *
         * [topDict] must resolve a **top-level** object only: the encryption
         * dictionary is never packed into an object stream, and going through
         * the stream reader here would need the very key being computed.
         */
        fun open(pdf: String, topDict: (Int) -> String?): Result {
            // Cheap guard first: the regex below would scan the whole file for
            // the 99% of files that carry no /Encrypt at all.
            if (!pdf.contains("/Encrypt")) return Result.None
            val dict = encryptDict(pdf, topDict) ?: return Result.None
            val filter = nameOf(dict, "Filter")
            // No /Filter at all means the "/Encrypt" hit was just text inside
            // some other object (a manual, a script sample) — not encryption.
            if (filter == null) return Result.None
            if (filter != "Standard") return Result.Unsupported
            if (dict.contains("/SubFilter")) return Result.Unsupported
            // A file encrypted with the identity crypt filter is plain text.
            if (nameOf(dict, "StmF") == "Identity") return Result.None

            val r = intOf(dict, "R") ?: return Result.Unsupported
            val v = intOf(dict, "V") ?: 0
            // `/Length` is the key size in **bits** for V1/V2, but the crypt
            // filter dictionaries of V4 write it in **bytes** (16, not 128).
            // A real 128-bit key never arrives as "16", so the split is safe.
            val rawLength = intOf(dict, "Length") ?: 128
            val bits = if (rawLength in 1..32) rawLength * 8 else rawLength
            val id0 = firstId(pdf)
            val o = stringOf(dict, "O")
            val u = stringOf(dict, "U")

            return try {
                if (v >= 5 || r >= 5) {
                    openAes256(dict, r, o, u)
                } else if (r in 2..4 && o != null && u != null) {
                    openLegacy(dict, r, bits, o, u, id0)
                } else {
                    Result.Unsupported
                }
            } catch (e: Throwable) {
                // Missing digest, unparsable dictionary, hostile values: the
                // file is simply not searchable.
                Result.Unsupported
            }
        }

        // ---- revisions 2-4 (RC4 / AES-128) ---------------------------------

        private fun openLegacy(
            dict: String,
            r: Int,
            bits: Int,
            o: ByteArray,
            u: ByteArray,
            id0: ByteArray,
        ): Result {
            val encryptMetadata = !ENCRYPT_META_FALSE.containsMatchIn(dict)
            val n = if (r == 2) 5 else (bits / 8).coerceIn(5, 16)
            val key = fileKey(o, intOf(dict, "P") ?: 0, id0, r, n, encryptMetadata)
            if (!checkUserKey(key, u, id0, r)) return Result.Unsupported
            val mode = when (cryptFilterMethod(dict)) {
                "AESV2" -> Mode.AES_128
                "AESV3" -> Mode.AES_256
                else -> Mode.RC4
            }
            return Result.Ok(PdfCrypt(key, mode))
        }

        /**
         * Algorithm 2: the file key, derived from the user password (empty),
         * the owner entry `/O`, the permissions and the first file id.
         */
        private fun fileKey(
            o: ByteArray,
            p: Int,
            id0: ByteArray,
            r: Int,
            n: Int,
            encryptMetadata: Boolean,
        ): ByteArray {
            val md = MessageDigest.getInstance("MD5")
            md.update(padPassword(NO_BYTES))
            md.update(o, 0, minOf(32, o.size))
            md.update(
                byteArrayOf(p.toByte(), (p shr 8).toByte(), (p shr 16).toByte(), (p shr 24).toByte())
            )
            md.update(id0)
            if (r >= 4 && !encryptMetadata) md.update(byteArrayOf(-1, -1, -1, -1))
            var key = md.digest()
            if (r >= 3) {
                repeat(50) { key = MessageDigest.getInstance("MD5").digest(key.copyOf(n)) }
            }
            return key.copyOf(n)
        }

        /** Algorithm 6: does this key really open the document? */
        private fun checkUserKey(key: ByteArray, u: ByteArray, id0: ByteArray, r: Int): Boolean {
            if (r == 2) {
                if (u.size < 32) return false
                return rc4(key, PAD).contentEquals(u.copyOf(32))
            }
            if (u.size < 16) return false
            val md = MessageDigest.getInstance("MD5")
            md.update(PAD)
            md.update(id0)
            var x = rc4(key, md.digest())
            for (i in 1..19) x = rc4(xorKey(key, i), x)
            return x.copyOf(16).contentEquals(u.copyOf(16))
        }

        private fun padPassword(pwd: ByteArray): ByteArray {
            val out = ByteArray(32)
            val n = minOf(pwd.size, 32)
            pwd.copyInto(out, 0, 0, n)
            PAD.copyInto(out, n, 0, 32 - n)
            return out
        }

        private fun xorKey(key: ByteArray, i: Int): ByteArray =
            ByteArray(key.size) { (key[it].toInt() xor i).toByte() }

        // ---- revision 5-6 (AES-256) ----------------------------------------

        private fun openAes256(dict: String, r: Int, o: ByteArray?, u: ByteArray?): Result {
            val ue = stringOf(dict, "UE")
            val oe = stringOf(dict, "OE")
            // User password first, then the owner password: both produce the
            // same file key, and some files are only openable via /OE.
            aes256Key(NO_BYTES, u, ue, NO_BYTES, r)?.let { return Result.Ok(PdfCrypt(it, Mode.AES_256)) }
            if (u != null && u.size >= 48) {
                aes256Key(NO_BYTES, o, oe, u.copyOf(48), r)
                    ?.let { return Result.Ok(PdfCrypt(it, Mode.AES_256)) }
            }
            return Result.Unsupported
        }

        /**
         * Validates [entry] (`/U` or `/O`) against the empty password and
         * unwraps the matching `/UE` or `/OE` into the 32-byte file key.
         */
        private fun aes256Key(
            pwd: ByteArray,
            entry: ByteArray?,
            wrapped: ByteArray?,
            udata: ByteArray,
            r: Int,
        ): ByteArray? {
            if (entry == null || wrapped == null) return null
            if (entry.size < 48 || wrapped.size < 32) return null
            val validationSalt = entry.copyOfRange(32, 40)
            val keySalt = entry.copyOfRange(40, 48)
            val hash = hash2B(pwd, validationSalt, udata, r)
            if (hash.size < 32) return null
            if (!hash.copyOf(32).contentEquals(entry.copyOf(32))) return null
            val ik = hash2B(pwd, keySalt, udata, r)
            val key = aesNoPadding(ik.copyOf(32), ZERO_IV, wrapped.copyOf(32), decrypt = true) ?: return null
            return if (key.size == 32) key else null
        }

        /**
         * Algorithm 2.B: R5 is a single SHA-256; R6 repeats an AES-128 round
         * until the last output byte says to stop.
         */
        private fun hash2B(pwd: ByteArray, salt: ByteArray, udata: ByteArray, r: Int): ByteArray {
            var k = digest("SHA-256", pwd, salt, udata)
            if (r < 6) return k
            var round = 0
            while (true) {
                val unit = pwd.size + k.size + udata.size
                val block = ByteArray(unit * 64)
                var pos = 0
                for (i in 0 until 64) {
                    pwd.copyInto(block, pos); pos += pwd.size
                    k.copyInto(block, pos); pos += k.size
                    udata.copyInto(block, pos); pos += udata.size
                }
                val e = aesNoPadding(k.copyOf(16), k.copyOfRange(16, 32), block, decrypt = false)
                    ?: return k
                if (e.isEmpty()) return k
                var sum = 0
                for (i in 0 until minOf(16, e.size)) sum += e[i].toInt() and 0xFF
                k = when (sum % 3) {
                    0 -> digest("SHA-256", e)
                    1 -> digest("SHA-384", e)
                    else -> digest("SHA-512", e)
                }
                round++
                if (round >= 64 && (e[e.size - 1].toInt() and 0xFF) <= round - 32) break
                if (round > 1000) break
            }
            return k
        }

        private fun aesNoPadding(
            key: ByteArray,
            iv: ByteArray,
            data: ByteArray,
            decrypt: Boolean,
        ): ByteArray? = try {
            val c = Cipher.getInstance("AES/CBC/NoPadding")
            c.init(
                if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(iv)
            )
            c.doFinal(data)
        } catch (e: Exception) {
            null
        }

        // ---- dictionary helpers --------------------------------------------

        /** `/Encrypt N 0 R`, or an inline `/Encrypt << ... >>`. */
        private fun encryptDict(pdf: String, topDict: (Int) -> String?): String? {
            val ref = ENCRYPT_REF.find(pdf)
            if (ref != null) {
                val num = ref.groupValues[1].toIntOrNull() ?: return null
                return topDict(num)
            }
            val at = pdf.indexOf("/Encrypt")
            if (at < 0) return null
            var i = at + 8
            while (i < pdf.length && pdf[i].isWhitespace()) i++
            if (!pdf.startsWith("<<", i)) return null
            return balanced(pdf, i)
        }

        private fun balanced(s: String, start: Int): String? {
            var depth = 0
            var i = start
            while (i < s.length - 1) {
                if (s.startsWith("<<", i)) {
                    depth++
                    i += 2
                } else if (s.startsWith(">>", i)) {
                    depth--
                    i += 2
                    if (depth == 0) return s.substring(start, i)
                } else {
                    i++
                }
            }
            return null
        }

        /** First element of the file's `/ID` array; empty when there is none. */
        private fun firstId(pdf: String): ByteArray {
            val at = pdf.lastIndexOf("/ID")
            if (at < 0) return NO_BYTES
            val open = pdf.indexOf('[', at)
            if (open < 0) return NO_BYTES
            return readStringAt(pdf, open + 1) ?: NO_BYTES
        }

        /** Reads a `(...)` or `<...>` string starting at or after [from]. */
        private fun readStringAt(s: String, from: Int): ByteArray? {
            var i = from
            while (i < s.length && s[i].isWhitespace()) i++
            if (i >= s.length) return null
            if (s[i] == '<') {
                val end = s.indexOf('>', i)
                if (end < 0) return null
                return hexToBytes(s.substring(i + 1, end))
            }
            if (s[i] == '(') return literal(s, i)
            return null
        }

        /** Binary-safe `(...)` reader: escapes, octal codes, balanced parens. */
        private fun literal(s: String, start: Int): ByteArray {
            val out = ArrayList<Byte>(64)
            var i = start + 1
            var depth = 1
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '\\' && i + 1 < s.length -> {
                        when (val e = s[i + 1]) {
                            'n' -> { out.add(0x0A); i += 2 }
                            'r' -> { out.add(0x0D); i += 2 }
                            't' -> { out.add(0x09); i += 2 }
                            'b' -> { out.add(0x08); i += 2 }
                            'f' -> { out.add(0x0C); i += 2 }
                            '\n' -> i += 2
                            '\r' -> i += if (i + 2 < s.length && s[i + 2] == '\n') 3 else 2
                            in '0'..'7' -> {
                                var v = 0
                                var k = 0
                                while (k < 3 && i + 1 + k < s.length && s[i + 1 + k] in '0'..'7') {
                                    v = v * 8 + (s[i + 1 + k] - '0')
                                    k++
                                }
                                out.add((v and 0xFF).toByte())
                                i += 1 + k
                            }
                            else -> { out.add(e.code.toByte()); i += 2 }
                        }
                    }
                    c == '(' -> { depth++; out.add(0x28); i++ }
                    c == ')' -> {
                        depth--
                        if (depth == 0) return out.toByteArray()
                        out.add(0x29)
                        i++
                    }
                    else -> { out.add((c.code and 0xFF).toByte()); i++ }
                }
            }
            return out.toByteArray()
        }

        private fun hexToBytes(hex: String): ByteArray {
            val clean = StringBuilder(hex.length)
            for (c in hex) if (c.isLetterOrDigit()) clean.append(c)
            val n = clean.length / 2
            val out = ByteArray(n)
            for (i in 0 until n) {
                out[i] = ((hexVal(clean[i * 2]) shl 4) or hexVal(clean[i * 2 + 1])).toByte()
            }
            return out
        }

        private fun hexVal(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> 0
        }

        /** Value of `/Key` as a string (literal or hex), on token boundaries. */
        private fun stringOf(dict: String, key: String): ByteArray? {
            val at = valueIndex(dict, key) ?: return null
            return readStringAt(dict, at)
        }

        private fun valueIndex(dict: String, key: String): Int? {
            val token = "/$key"
            var from = 0
            while (true) {
                val i = dict.indexOf(token, from)
                if (i < 0) return null
                val after = i + token.length
                val okAfter = after < dict.length &&
                    (dict[after].isWhitespace() || dict[after] == '(' || dict[after] == '<')
                val okBefore = i == 0 || dict[i - 1].isWhitespace() ||
                    dict[i - 1] == '<' || dict[i - 1] == '>' || dict[i - 1] == '[' ||
                    dict[i - 1] == '/'
                if (okAfter && okBefore) return after
                from = i + 1
            }
        }

        private fun intOf(dict: String, key: String): Int? =
            intPattern(key).find(dict)?.groupValues?.get(1)?.toIntOrNull()

        private fun intPattern(key: String): Regex = when (key) {
            "P" -> Regex("/P\\s+(-?\\d+)")
            else -> Regex("/$key\\s+(\\d+)")
        }

        private fun nameOf(dict: String, key: String): String? =
            Regex("/$key\\s*/([A-Za-z0-9]+)").find(dict)?.groupValues?.get(1)

        private fun cryptFilterMethod(dict: String): String? =
            CFM.find(dict)?.groupValues?.get(1)?.uppercase()

        private fun digest(alg: String, vararg parts: ByteArray): ByteArray {
            val md = MessageDigest.getInstance(alg)
            for (p in parts) md.update(p)
            return md.digest()
        }

        private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
            if (key.isEmpty()) return data
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0 until 256) {
                j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
                val t = s[i]; s[i] = s[j]; s[j] = t
            }
            val out = ByteArray(data.size)
            var a = 0
            var b = 0
            for (k in data.indices) {
                a = (a + 1) and 0xFF
                b = (b + s[a]) and 0xFF
                val t = s[a]; s[a] = s[b]; s[b] = t
                out[k] = (data[k].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
            }
            return out
        }

        private val ENCRYPT_REF = Regex("/Encrypt\\s+(\\d+)\\s+\\d+\\s+R")
        private val CFM = Regex("/CFM\\s*/([A-Za-z0-9]+)")
        private val ENCRYPT_META_FALSE = Regex("/EncryptMetadata\\s+false")
    }
}
