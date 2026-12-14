package com.nextfile.manager.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Small AES/GCM wrapper with two independent modes:
 *
 *  1. **At rest** ([seal] / [open]) — a 256-bit AES key that lives in the
 *     Android Keystore and never leaves it. Used for network-share passwords,
 *     so the preferences XML only ever contains ciphertext. The key is bound to
 *     the device/keystore, which is exactly what we want: a copied config file
 *     is useless on another device.
 *
 *  2. **With a user passphrase** ([sealWithPassphrase] / [openWithPassphrase]) —
 *     PBKDF2 derived key, used by the config export so a backup can carry the
 *     passwords *sealed by a passphrase the user chose* instead of in the clear.
 *     The salt and IV travel with the ciphertext, the passphrase never does.
 *
 * Every method fails soft (returns null) instead of throwing: a broken keystore
 * must never crash the app, it only means "this secret could not be read".
 */
object SecretBox {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "nextfile.secret.v1"
    private const val AT_REST_PREFIX = "v1:"
    private const val PASSPHRASE_PREFIX = "p1:"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val SALT_BYTES = 16
    private const val PBKDF2_ITERATIONS = 20000
    private const val KEY_BITS = 256

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

    private fun atRestKey(): SecretKey? = try {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        existing ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_BITS)
                    .build()
            )
            gen.generateKey()
        }
    } catch (e: Throwable) {
        null
    }

    /** Encrypts [plain] with the device-bound Keystore key. */
    fun seal(plain: String): String? {
        if (plain.isEmpty()) return null
        return try {
            val key = atRestKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            AT_REST_PREFIX + b64(cipher.iv + ct)
        } catch (e: Throwable) {
            null
        }
    }

    /** Decrypts a value produced by [seal]; null when it is not ours / unreadable. */
    fun open(sealed: String?): String? {
        if (sealed.isNullOrEmpty() || !sealed.startsWith(AT_REST_PREFIX)) return null
        return try {
            val raw = unb64(sealed.substring(AT_REST_PREFIX.length))
            if (raw.size <= IV_BYTES) return null
            val key = atRestKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(GCM_TAG_BITS, raw.copyOfRange(0, IV_BYTES)),
            )
            String(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Throwable) {
            null
        }
    }

    private fun derive(passphrase: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        val bytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(bytes, "AES")
    }

    /** Encrypts [plain] with a key derived from [passphrase] (portable across devices). */
    fun sealWithPassphrase(plain: String, passphrase: String): String? {
        if (plain.isEmpty() || passphrase.isEmpty()) return null
        return try {
            val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
            val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, derive(passphrase, salt), GCMParameterSpec(GCM_TAG_BITS, iv))
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PASSPHRASE_PREFIX + b64(salt + iv + ct)
        } catch (e: Throwable) {
            null
        }
    }

    /** Reverses [sealWithPassphrase]; null when the passphrase is wrong or data is corrupt. */
    fun openWithPassphrase(sealed: String?, passphrase: String): String? {
        if (sealed.isNullOrEmpty() || !sealed.startsWith(PASSPHRASE_PREFIX)) return null
        return try {
            val raw = unb64(sealed.substring(PASSPHRASE_PREFIX.length))
            if (raw.size <= SALT_BYTES + IV_BYTES) return null
            val salt = raw.copyOfRange(0, SALT_BYTES)
            val iv = raw.copyOfRange(SALT_BYTES, SALT_BYTES + IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                derive(passphrase, salt),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            String(cipher.doFinal(raw, SALT_BYTES + IV_BYTES, raw.size - SALT_BYTES - IV_BYTES), Charsets.UTF_8)
        } catch (e: Throwable) {
            null
        }
    }
}
