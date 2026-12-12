package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import com.hazia.amicorum.data.FolderFs
import com.hazia.amicorum.data.StoragePaths

/** Where the picked folder stands with respect to encryption, as [KeyVault.open] finds it. */
sealed interface VaultState {
    /** No folder picked, or its grant is gone. */
    data object NoFolder : VaultState

    /** The folder is there but could not be read (moved, unmounted, a read error): try again later. */
    data class Unavailable(val code: String) : VaultState

    /** No vault and no app data: a new vault can be made here. */
    data object NeedsSetup : VaultState

    /** A vault this phone has no key for (a second device, or after reinstalling): passphrase or recovery key. */
    data class NeedsSecret(val header: VaultHeader) : VaultState

    data class Unlocked(val header: VaultHeader, val key: DataKey) : VaultState

    /** App data in plain text and no vault: a forgetmenot folder. Moving it in is the import (P3). */
    data object PlainData : VaultState

    /** Encrypted files but no header (deleted, or not synced yet): nothing can open them without it. */
    data object HeaderMissing : VaultState

    /** A header this build does not understand (damaged, or from a newer Amicorum). */
    data object UnknownHeader : VaultState
}

/**
 * Setup, unlock and passphrase changes for the vault in the picked folder. [raw] is the folder
 * itself (the vault header is plain text); data goes through an [EncryptingFolder] made with the
 * key this hands out. Every call blocks, and the ones that take a passphrase run Argon2id, so
 * callers keep them off the main thread.
 */
class KeyVault(
    private val raw: FolderFs,
    private val deviceKeys: DeviceKeyFile,
    private val newKdf: () -> KdfParams = { Kdf.newParams() },
) {
    class Setup(val state: VaultState.Unlocked, /** Shown once, never stored by the app. */ val recoveryKey: String?)

    /**
     * A vault made in memory and not yet written: [recoveryKey] is shown to the owner, and nothing
     * reaches the folder or this phone's key store until [commit] gets that key back. Dropping it
     * (a dismissed sheet, the app ended while the owner saves the key elsewhere) loses nothing.
     */
    class Pending internal constructor(internal val created: Vault.Created) {
        val recoveryKey: String get() = checkNotNull(created.recoveryKey)
        val vaultId: String get() = created.header.vaultId

        /** Set once [commit] has checked the key: from then on the data key is the vault's. */
        @Volatile internal var committed = false

        /**
         * Zeroes the data key of a setup that will not be committed. Does nothing once [commit]
         * has started writing: a sheet closed during "Check and finish" must not destroy the
         * key the new vault and the open folder use.
         */
        fun discard() { synchronized(this) { if (!committed) created.key.destroy() } }
    }

    fun open(): VaultState {
        val text = try {
            raw.readFile(Vault.HEADER_PATH)
        } catch (e: FolderException) {
            when (e.code) {
                FolderError.NOT_FOUND -> null
                FolderError.NO_FOLDER_SELECTED -> return VaultState.NoFolder
                else -> return VaultState.Unavailable(e.code)
            }
        }
        if (text == null) return dataWithoutHeader()
        val header = Vault.decode(text) ?: return VaultState.UnknownHeader
        val key = deviceKeys.load(header.vaultId) ?: return VaultState.NeedsSecret(header)
        return VaultState.Unlocked(header, key)
    }

    /**
     * A new vault in an empty folder. Refuses (IllegalStateException) when the folder already
     * holds a header or app data, so a vault made on another device is never overwritten.
     */
    fun setup(passphrase: CharArray, withRecoveryKey: Boolean = true): Setup {
        check(open() == VaultState.NeedsSetup) { "the folder already holds a vault or app data" }
        val created = Vault.create(passphrase, withRecoveryKey, newKdf())
        return Setup(write(created), created.recoveryKey)
    }

    /** The first half of setup: Argon2id runs here, nothing is written. Same refusal as [setup]. */
    fun prepare(passphrase: CharArray): Pending {
        check(open() == VaultState.NeedsSetup) { "the folder already holds a vault or app data" }
        return Pending(Vault.create(passphrase, withRecoveryKey = true, kdf = newKdf()))
    }

    /**
     * The second half: [enteredKey] must open the pending vault through its recovery wrap, the same
     * check a recovery unlock makes, so a saved copy with a typo is caught now rather than when it
     * is needed. Throws [WrongSecretException] and writes nothing on a mismatch; throws
     * IllegalStateException if the folder gained a vault or data meanwhile (another device).
     */
    fun commit(pending: Pending, enteredKey: String): VaultState.Unlocked {
        Vault.unlockWithRecoveryKey(pending.created.header, enteredKey).destroy()
        check(open() == VaultState.NeedsSetup) { "the folder already holds a vault or app data" }
        synchronized(pending) {
            check(!pending.created.key.isDestroyed()) { "the setup was closed" }
            pending.committed = true
        }
        return write(pending.created)
    }

    private fun write(created: Vault.Created): VaultState.Unlocked {
        raw.writeFile(Vault.HEADER_PATH, Vault.encode(created.header))
        deviceKeys.save(created.header.vaultId, created.key)
        return VaultState.Unlocked(created.header, created.key)
    }

    /** Throws [WrongSecretException]; on success this phone keeps the key from now on. */
    fun unlockWithPassphrase(header: VaultHeader, passphrase: CharArray): VaultState.Unlocked =
        keep(header, Vault.unlockWithPassphrase(header, passphrase))

    /** Throws [WrongSecretException]; on success this phone keeps the key from now on. */
    fun unlockWithRecoveryKey(header: VaultHeader, recoveryKey: String): VaultState.Unlocked =
        keep(header, Vault.unlockWithRecoveryKey(header, recoveryKey))

    /**
     * A new passphrase, after the current one is checked again. Only the header is rewritten; other
     * devices pick it up through the sync and keep working with the key they already hold.
     */
    fun changePassphrase(current: VaultState.Unlocked, oldPassphrase: CharArray, newPassphrase: CharArray): VaultState.Unlocked {
        Vault.unlockWithPassphrase(current.header, oldPassphrase).destroy()
        val header = Vault.changePassphrase(current.header, current.key, newPassphrase, newKdf())
        raw.writeFile(Vault.HEADER_PATH, Vault.encode(header))
        return VaultState.Unlocked(header, current.key)
    }

    /** Drops this phone's copy of the key; the passphrase or recovery key is needed again. */
    fun forgetOnThisDevice() = deviceKeys.clear()

    private fun keep(header: VaultHeader, key: DataKey): VaultState.Unlocked {
        deviceKeys.save(header.vaultId, key)
        return VaultState.Unlocked(header, key)
    }

    private fun dataWithoutHeader(): VaultState {
        val names = try {
            raw.readdir("")
        } catch (e: FolderException) {
            return if (e.code == FolderError.NO_FOLDER_SELECTED) VaultState.NoFolder else VaultState.Unavailable(e.code)
        }
        val indexes = names.filter { it in StoragePaths.INDEX_FILES.values }
        val dirs = names.filter { it in StoragePaths.RECORD_DIRS.values }
        indexes.firstOrNull()?.let { index ->
            val text = try { raw.readFile(index) } catch (e: FolderException) { return VaultState.Unavailable(e.code) }
            return classify(text)
        }
        // No index: look at one record file to tell plain from encrypted.
        for (dir in dirs) {
            val first = try { raw.readdir(dir).firstOrNull { it.endsWith(".json") } } catch (_: FolderException) { null } ?: continue
            val text = try { raw.readFile("$dir/$first") } catch (e: FolderException) { return VaultState.Unavailable(e.code) }
            return classify(text)
        }
        return VaultState.NeedsSetup
    }

    private fun classify(text: String) =
        if (text.trimStart().startsWith(FileCipher.MAGIC)) VaultState.HeaderMissing else VaultState.PlainData
}
