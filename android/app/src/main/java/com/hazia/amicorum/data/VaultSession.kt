package com.hazia.amicorum.data

import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.VaultFolder
import com.hazia.amicorum.data.crypto.VaultHeader
import com.hazia.amicorum.data.crypto.VaultState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * The vault in the picked folder, for the screens: its [state], and the setup and unlock steps.
 * Keeps [folder] (the data store's folder) open exactly while the vault is unlocked. Once a step
 * opens it, the folder is adopted as a fresh pick is, so its data is loaded and anything made
 * before (the starter tags, people added before setup) is written into it, encrypted.
 */
class VaultSession(
    private val folder: VaultFolder,
    private val vault: KeyVault,
    private val records: Records,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow<VaultState>(VaultState.NoFolder)
    val state: StateFlow<VaultState> = _state.asStateFlow()

    /**
     * True while the picked folder holds data this phone cannot open yet (locked, unavailable,
     * header missing or unknown, plain data). The store then sees an empty folder, so cold start
     * and pull-to-refresh must not rebuild reminders or widgets from it: that would cancel every
     * alarm and blank every widget until the vault opens.
     */
    val holdsUnopenedData: Boolean
        get() = when (_state.value) {
            is VaultState.Unlocked, VaultState.NoFolder, VaultState.NeedsSetup -> false
            else -> true
        }

    /**
     * Reads the folder again, as cold start and a new pick do; they load the data themselves.
     * Only opens or closes [folder] to match.
     */
    suspend fun refresh(): VaultState {
        val s = withContext(io) { vault.open() }
        if (s is VaultState.Unlocked) folder.openWith(s.key) else folder.close()
        _state.value = s
        return s
    }

    /**
     * "Try again" on a folder that could not be read: as [refresh], and when that opens a vault
     * that was closed, its data is loaded as an unlock does. Without it the store kept the empty
     * cache of the failed start and its next save wrote that over the folder's real index.
     */
    suspend fun retry(): VaultState = withContext(NonCancellable) {
        val wasOpen = folder.isOpen
        val s = withContext(io) { vault.open() }
        if (s is VaultState.Unlocked && !wasOpen) opened(s)
        else {
            if (s is VaultState.Unlocked) folder.openWith(s.key) else folder.close()
            _state.value = s
        }
        s
    }

    /** Runs Argon2id; nothing is written. */
    suspend fun prepare(passphrase: CharArray): KeyVault.Pending = withContext(io) { vault.prepare(passphrase) }

    /**
     * Throws WrongSecretException (nothing written) when [enteredKey] is not the pending vault's
     * key. Not cancellable, from the key check to the state change: a sheet closed during
     * "Check and finish" must not leave a header written and the folder closed.
     */
    suspend fun commit(pending: KeyVault.Pending, enteredKey: String) =
        withContext(NonCancellable) { opened(withContext(io) { vault.commit(pending, enteredKey) }) }

    /** Throws WrongSecretException. Not cancellable, as [commit]. */
    suspend fun unlockWithPassphrase(header: VaultHeader, passphrase: CharArray) =
        withContext(NonCancellable) { opened(withContext(io) { vault.unlockWithPassphrase(header, passphrase) }) }

    /** Throws WrongSecretException. Not cancellable, as [commit]. */
    suspend fun unlockWithRecoveryKey(header: VaultHeader, recoveryKey: String) =
        withContext(NonCancellable) { opened(withContext(io) { vault.unlockWithRecoveryKey(header, recoveryKey) }) }

    /**
     * Opens the folder and adopts it as a fresh pick. The callers are sheets that leave the
     * screen as soon as the state reads Unlocked, so the work runs outside their cancellation,
     * and the state changes last, once the data is in. When the adoption fails the store is made
     * read-only (home shows its banner): its cache is what was in memory before the unlock, and
     * the next save would write that over the folder's real index.
     */
    private suspend fun opened(s: VaultState.Unlocked) = withContext(NonCancellable) {
        folder.openWith(s.key)
        try {
            records.adoptPickedFolder()
            records.pushWidgets()
            records.rescheduleReminders()
        } catch (e: Exception) {
            logError("could not adopt the unlocked folder", e)
            records.store.blockWrites()
        }
        _state.value = s
    }
}
