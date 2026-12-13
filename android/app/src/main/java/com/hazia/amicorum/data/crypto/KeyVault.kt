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

    // ── other vaults in the folder (SPEC D-R44) ──────────────────────────────

    private val olds = OldVaults(raw)

    /** Another vault's key, for its copies of the header in the folder. */
    class OldKey(val vaults: List<OldVault>, val key: DataKey)

    /** An unlock, with the keys of other vaults in the folder that it found on the way. */
    class Opened(val state: VaultState.Unlocked, val oldKeys: List<OldKey>)

    /**
     * As [unlockWithPassphrase], and collects the keys of the folder's other vaults: the stored
     * key, when it is one of theirs (this phone's own earlier vault), or [passphrase], when the
     * owner used one passphrase on both phones. When it finds any, the stored key is left as it
     * is until [bringIn] has finished: it may be the only key to what has not moved yet.
     */
    fun openWithPassphrase(header: VaultHeader, passphrase: CharArray): Opened {
        val key = Vault.unlockWithPassphrase(header, passphrase)
        return opened(header, key) { oldKeys(header) { h -> deviceKeys.load(h.vaultId) ?: tryOrNull { Vault.unlockWithPassphrase(h, passphrase) } } }
    }

    /** As [openWithPassphrase]; only this phone's stored key can open another vault here. */
    fun openWithRecoveryKey(header: VaultHeader, recoveryKey: String): Opened {
        val key = Vault.unlockWithRecoveryKey(header, recoveryKey)
        return opened(header, key) { oldKeys(header) { h -> deviceKeys.load(h.vaultId) } }
    }

    /**
     * The stored key is kept back whenever it is another vault's, its header found in the folder
     * or not: a sync app's clean-up or the owner can remove the header copy, and the files need
     * only the key. A key that opens nothing here (another folder's vault) is replaced once
     * [bringIn] has found nothing for it.
     */
    private fun opened(header: VaultHeader, key: DataKey, found: () -> List<OldKey>): Opened {
        val old = try { found() } catch (e: Exception) { key.destroy(); throw e }
        val storedId = deviceKeys.vaultId()
        val stored = storedId?.takeIf { id -> id != header.vaultId && old.none { it.vaults.firstOrNull()?.header?.vaultId == id } }
            ?.let { deviceKeys.load(it) }?.let { OldKey(emptyList(), it) }
        val all = old + listOfNotNull(stored)
        return Opened(if (all.isEmpty()) keep(header, key) else VaultState.Unlocked(header, key), all)
    }

    /** The folder's other vaults' headers. */
    fun oldVaults(current: VaultHeader): List<OldVault> = olds.list(current)

    /** Files waiting under another vault's key; [skip] leaves out paths known to open. */
    fun waitingFiles(current: VaultState.Unlocked, skip: (String) -> Boolean): List<String> = olds.waiting(current.key, skip)

    /**
     * Which of [old] (from [oldVaults]) [secret] opens, a passphrase or a recovery key, with their
     * keys. Reads nothing from the folder, so the caller can run its Argon2 anywhere.
     */
    fun openOld(old: List<OldVault>, secret: String, isRecoveryKey: Boolean): List<OldKey> = keysFor(old) { h ->
        tryOrNull {
            if (isRecoveryKey) Vault.unlockWithRecoveryKey(h, secret)
            else secret.toCharArray().let { p -> try { Vault.unlockWithPassphrase(h, p) } finally { p.fill('\u0000') } }
        }
    }

    /** The records [old] would bring in, per directory; reads only. */
    fun idsToBringIn(current: VaultState.Unlocked, old: List<OldKey>): Map<String, List<String>> {
        val ids = LinkedHashMap<String, MutableList<String>>()
        for (o in old) for ((dir, list) in olds.ids(o.key, current.key)) ids.getOrPut(dir) { ArrayList() } += list
        return ids
    }

    /** True when [passphrase] opens another vault in the folder: likely this phone's earlier one. */
    fun opensOldVault(current: VaultHeader, passphrase: CharArray): Boolean =
        oldKeys(current) { h -> tryOrNull { Vault.unlockWithPassphrase(h, passphrase) } }.onEach { it.key.destroy() }.isNotEmpty()

    /** True when this phone's stored key is for another vault in the folder: the vault it used was replaced. */
    fun replacedThisPhonesVault(current: VaultHeader): Boolean =
        oldKeys(current) { h -> deviceKeys.load(h.vaultId) }.onEach { it.key.destroy() }.isNotEmpty()

    /**
     * Re-encrypts the files of each vault in [old] under [current]'s key, keeps their headers under
     * the merged name, then keeps [current]'s key on this phone, and destroys the old keys. Returns
     * the record ids brought in, per directory, and how many files moved. When it throws, the
     * stored key is unchanged, so an unlock that found it asks again on the next start and carries
     * on from where this stopped.
     */
    fun bringIn(current: VaultState.Unlocked, old: List<OldKey>): Brought {
        val ids = LinkedHashMap<String, MutableList<String>>()
        var files = 0
        try {
            for (o in old) {
                val b = olds.bringIn(o.key, current.key)
                for ((dir, list) in b.ids) ids.getOrPut(dir) { ArrayList() } += list
                files += b.files
                olds.markBroughtIn(o.vaults)
            }
            keep(current.header, current.key)
        } finally {
            old.forEach { it.key.destroy() }
        }
        return Brought(ids, files)
    }

    private fun oldKeys(current: VaultHeader, open: (VaultHeader) -> DataKey?): List<OldKey> = keysFor(olds.list(current), open)

    private fun keysFor(old: List<OldVault>, open: (VaultHeader) -> DataKey?): List<OldKey> =
        old.groupBy { it.header.vaultId }.mapNotNull { (_, copies) ->
            open(copies.first().header)?.let { OldKey(copies, it) }
        }

    private inline fun tryOrNull(block: () -> DataKey): DataKey? = try { block() } catch (_: WrongSecretException) { null }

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
