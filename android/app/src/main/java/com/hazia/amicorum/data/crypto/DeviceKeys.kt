package com.hazia.amicorum.data.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.hazia.amicorum.data.logError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals small secrets with a key that never leaves this phone. */
interface DeviceWrap {
    fun wrap(plain: ByteArray): ByteArray
    /** Throws GeneralSecurityException when [blob] was not made by this phone's key. */
    fun unwrap(blob: ByteArray): ByteArray
}

/**
 * The phone's own AES-256-GCM key in the Android Keystore, in StrongBox where the phone has one.
 *
 * No fingerprint or screen lock is needed to use it (owner decision 2026-12-11: the fingerprint
 * is optional and never needed for normal function), so reminders rescheduled at boot,
 * notification actions and widgets can open the data in the background. The key cannot be
 * exported or copied off the phone; uninstalling the app or clearing its data deletes it, after
 * which the passphrase or the recovery key opens the vault again.
 */
class AndroidKeystoreWrap(private val alias: String = ALIAS) : DeviceWrap {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return try {
            generate(strongBox = true)
        } catch (_: StrongBoxUnavailableException) {
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .setIsStrongBoxBacked(strongBox)
                .build(),
        )
        return gen.generateKey()
    }

    override fun wrap(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key()) // the Keystore picks the nonce
        cipher.updateAAD(AAD)
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun unwrap(blob: ByteArray): ByteArray {
        if (blob.size < NONCE + 16) throw javax.crypto.AEADBadTagException("too short")
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, NONCE))
        cipher.updateAAD(AAD)
        return cipher.doFinal(blob, NONCE, blob.size - NONCE)
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "amicorum-device-wrap"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val NONCE = 12
        val AAD = "amicorum/v1/device-wrap".toByteArray(Charsets.UTF_8)
    }
}

/**
 * The data key, sealed by [wrap], in one file in the app's no-backup storage, together with the
 * id of the vault it opens. Never in the sync folder and never in a device backup.
 */
class DeviceKeyFile(private val file: File, private val wrap: DeviceWrap) {
    @Serializable
    private data class Stored(val vaultId: String, val wrapped: String)

    private val json = Json { ignoreUnknownKeys = true }

    fun save(vaultId: String, key: DataKey) {
        val text = json.encodeToString(Stored.serializer(), Stored(vaultId, b64(wrap.wrap(key.bytes()))))
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "could not store the device key" }
        }
    }

    /** The id of the vault whose key is kept, whether or not the key still opens. */
    fun vaultId(): String? {
        if (!file.isFile) return null
        return try {
            json.decodeFromString(Stored.serializer(), file.readText()).vaultId
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: java.io.IOException) {
            null
        }
    }

    /** The key for [vaultId], or null when none is kept for that vault or it no longer opens. */
    fun load(vaultId: String): DataKey? {
        if (!file.isFile) return null
        val stored = try {
            json.decodeFromString(Stored.serializer(), file.readText())
        } catch (e: IllegalArgumentException) {
            logError("device key file unreadable", e)
            return null
        } catch (e: java.io.IOException) { // a damaged or unreadable file asks again, as R39 says
            logError("device key file unreadable", e)
            return null
        }
        if (stored.vaultId != vaultId) return null
        val blob = unb64(stored.wrapped) ?: return null
        val raw = try {
            wrap.unwrap(blob)
        } catch (e: GeneralSecurityException) {
            logError("device key no longer opens", e)
            return null
        } catch (e: java.security.ProviderException) { // the Keystore's own failures are unchecked
            logError("device key no longer opens", e)
            return null
        }
        try {
            return if (raw.size == Aead.KEY_BYTES) DataKey(raw) else null
        } finally {
            raw.fill(0)
        }
    }

    fun clear() {
        file.delete()
        File(file.path + ".tmp").delete()
    }
}
