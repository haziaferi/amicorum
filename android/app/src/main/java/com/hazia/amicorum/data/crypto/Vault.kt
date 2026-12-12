package com.hazia.amicorum.data.crypto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException

/**
 * The one unencrypted file in the sync folder, `amicorum-vault.json`. It says how to rebuild the
 * passphrase key (salt and cost) and holds the data key wrapped twice: once by the passphrase
 * key, once by the recovery key. It reveals neither key and nothing about the people stored.
 */
@Serializable
data class VaultHeader(
    val format: String = FORMAT,
    val version: Int = 1,
    /** Random; bound into both wraps, so a wrap copied from another vault does not open this one. */
    val vaultId: String,
    val kdf: KdfParams,
    /** Base64 Aead.seal(passphrase key, data key). */
    val passphraseWrap: String,
    /** Base64 Aead.seal(recovery wrapping key, data key); null when no recovery key was made. */
    val recoveryWrap: String? = null,
) {
    companion object {
        const val FORMAT = "amicorum-vault"
    }
}

/** The passphrase or recovery key does not open this vault. Deliberately says no more. */
class WrongSecretException : Exception("that does not open this vault")

object Vault {
    const val HEADER_PATH = "amicorum-vault.json"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    class Created(val header: VaultHeader, val key: DataKey, /** Shown once at setup, then forgotten. */ val recoveryKey: String?)

    fun create(passphrase: CharArray, withRecoveryKey: Boolean = true, kdf: KdfParams = Kdf.newParams()): Created {
        val vaultId = b64(Aead.randomBytes(16))
        val dk = Aead.randomBytes(Aead.KEY_BYTES)
        try {
            val passphraseWrap = wrapWithPassphrase(dk, passphrase, kdf, vaultId)
            var recoveryText: String? = null
            var recoveryWrap: String? = null
            if (withRecoveryKey) {
                val rk = RecoveryKey.generate()
                recoveryText = RecoveryKey.format(rk)
                recoveryWrap = wrapWithRecovery(dk, rk, vaultId)
                rk.fill(0)
            }
            val header = VaultHeader(vaultId = vaultId, kdf = kdf, passphraseWrap = passphraseWrap, recoveryWrap = recoveryWrap)
            return Created(header, DataKey(dk), recoveryText)
        } finally {
            dk.fill(0)
        }
    }

    fun unlockWithPassphrase(header: VaultHeader, passphrase: CharArray): DataKey {
        val kek = Kdf.derive(passphrase, header.kdf)
        try {
            return unwrap(kek, header.passphraseWrap, aad(PASSPHRASE, header.vaultId))
        } finally {
            kek.fill(0)
        }
    }

    fun unlockWithRecoveryKey(header: VaultHeader, recoveryKey: String): DataKey {
        val wrap = header.recoveryWrap ?: throw WrongSecretException()
        val rk = RecoveryKey.parse(recoveryKey) ?: throw WrongSecretException()
        val kek = recoveryKek(rk, header.vaultId)
        try {
            return unwrap(kek, wrap, aad(RECOVERY, header.vaultId))
        } finally {
            rk.fill(0)
            kek.fill(0)
        }
    }

    /** A new passphrase (and a new salt) for the same data key; the recovery key keeps working. */
    fun changePassphrase(header: VaultHeader, key: DataKey, newPassphrase: CharArray, kdf: KdfParams = Kdf.newParams()): VaultHeader =
        header.copy(kdf = kdf, passphraseWrap = wrapWithPassphrase(key.bytes(), newPassphrase, kdf, header.vaultId))

    fun encode(header: VaultHeader): String = json.encodeToString(VaultHeader.serializer(), header)

    /** Null for text that is not a vault header this build understands. */
    fun decode(text: String): VaultHeader? =
        try {
            json.decodeFromString(VaultHeader.serializer(), text)
                .takeIf { it.format == VaultHeader.FORMAT && it.version == 1 && Kdf.withinLimits(it.kdf) }
        } catch (_: IllegalArgumentException) {
            null
        }

    private const val PASSPHRASE = "passphrase"
    private const val RECOVERY = "recovery"

    private fun aad(kind: String, vaultId: String) = "amicorum/v1/wrap/$kind/$vaultId".toByteArray(Charsets.UTF_8)

    private fun recoveryKek(rk: ByteArray, vaultId: String) =
        hkdfSha256(rk, vaultId.toByteArray(Charsets.UTF_8), "amicorum/v1/recovery-kek".toByteArray(Charsets.UTF_8))

    private fun wrapWithPassphrase(dk: ByteArray, passphrase: CharArray, kdf: KdfParams, vaultId: String): String {
        val kek = Kdf.derive(passphrase, kdf)
        try {
            return b64(Aead.seal(kek, dk, aad(PASSPHRASE, vaultId)))
        } finally {
            kek.fill(0)
        }
    }

    private fun wrapWithRecovery(dk: ByteArray, rk: ByteArray, vaultId: String): String {
        val kek = recoveryKek(rk, vaultId)
        try {
            return b64(Aead.seal(kek, dk, aad(RECOVERY, vaultId)))
        } finally {
            kek.fill(0)
        }
    }

    private fun unwrap(kek: ByteArray, wrapped: String, aad: ByteArray): DataKey {
        val sealed = unb64(wrapped) ?: throw WrongSecretException()
        val dk = try { Aead.open(kek, sealed, aad) } catch (_: GeneralSecurityException) { throw WrongSecretException() }
        try {
            if (dk.size != Aead.KEY_BYTES) throw WrongSecretException()
            return DataKey(dk)
        } finally {
            dk.fill(0)
        }
    }
}
