package com.hazia.amicorum.data.crypto

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM with a fresh random 96-bit nonce per call. A sealed value is nonce ‖ ciphertext ‖
 * tag. [open] throws a GeneralSecurityException when the key, the associated data or a single
 * byte is wrong; callers turn that into their own error.
 */
internal object Aead {
    const val KEY_BYTES = 32
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val ALG = "AES/GCM/NoPadding"

    private val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun seal(key: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "AES-256 needs a ${KEY_BYTES}-byte key" }
        val nonce = randomBytes(NONCE_BYTES)
        val cipher = Cipher.getInstance(ALG)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plain)
    }

    fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "AES-256 needs a ${KEY_BYTES}-byte key" }
        if (sealed.size < NONCE_BYTES + TAG_BITS / 8) throw javax.crypto.AEADBadTagException("too short")
        val cipher = Cipher.getInstance(ALG)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, sealed, 0, NONCE_BYTES))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES)
    }
}

/** HKDF-SHA256 (RFC 5869), for turning the high-entropy recovery key into a wrapping key. */
internal fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = Aead.KEY_BYTES): ByteArray {
    require(length <= 255 * 32)
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
    val prk = mac.doFinal(ikm)
    mac.init(SecretKeySpec(prk, "HmacSHA256"))
    val out = ByteArray(length)
    var block = ByteArray(0)
    var done = 0
    var counter = 1
    while (done < length) {
        mac.update(block)
        mac.update(info)
        mac.update(counter.toByte())
        block = mac.doFinal()
        val n = minOf(block.size, length - done)
        System.arraycopy(block, 0, out, done, n)
        done += n
        counter++
    }
    prk.fill(0)
    return out
}

internal fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

/** Null for text that is not standard Base64. */
internal fun unb64(text: String): ByteArray? =
    try { Base64.getDecoder().decode(text.trim()) } catch (_: IllegalArgumentException) { null }

/**
 * The key every file in the sync folder is encrypted with. Random, made once per vault; the
 * passphrase and the recovery key only wrap it (Vault.kt), so changing the passphrase rewrites
 * one header file and no data.
 */
class DataKey internal constructor(bytes: ByteArray) {
    private val bytes = bytes.copyOf().also { require(it.size == Aead.KEY_BYTES) }
    @Volatile private var destroyed = false

    internal fun bytes(): ByteArray {
        check(!destroyed) { "data key used after destroy()" }
        return bytes
    }

    internal fun isDestroyed() = destroyed

    /** Overwrites the key in memory, on lock. Best effort: the JVM may have copied it. */
    fun destroy() {
        bytes.fill(0)
        destroyed = true
    }

    override fun toString() = "DataKey(…)"
}
