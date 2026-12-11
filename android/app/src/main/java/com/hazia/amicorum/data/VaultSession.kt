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

    /** Reads the folder again (cold start, a new pick, "Try again"). */
    suspend fun refresh(): VaultState {
        val s = withContext(io) { vault.open() }
        if (s is VaultState.Unlocked) folder.openWith(s.key) else folder.close()
        _state.value = s
        return s
    }

    /** Runs Argon2id; nothing is written. */
    suspend fun prepare(passphrase: CharArray): KeyVault.Pending = withContext(io) { vault.prepare(passphrase) }

    /** Throws WrongSecretException (nothing written) when [enteredKey] is not the pending vault's key. */
    suspend fun commit(pending: KeyVault.Pending, enteredKey: String) =
        opened(withContext(io) { vault.commit(pending, enteredKey) })

    /** Throws WrongSecretException. */
    suspend fun unlockWithPassphrase(header: VaultHeader, passphrase: CharArray) =
        opened(withContext(io) { vault.unlockWithPassphrase(header, passphrase) })

    /** Throws WrongSecretException. */
    suspend fun unlockWithRecoveryKey(header: VaultHeader, recoveryKey: String) =
        opened(withContext(io) { vault.unlockWithRecoveryKey(header, recoveryKey) })

    /**
     * Not cancellable: the caller is a sheet that leaves the screen as soon as the state reads
     * Unlocked, and cancelling the adoption there would leave the starter tags and anything made
     * before setup out of the folder. The state changes last, once the data is in. A failed load
     * is not this step's error: it leaves the store read-only, which home shows as its banner.
     */
    private suspend fun opened(s: VaultState.Unlocked) = withContext(NonCancellable) {
        folder.openWith(s.key)
        try {
            records.adoptPickedFolder()
            records.pushWidgets()
            records.rescheduleReminders()
        } catch (e: Exception) {
            logError("could not adopt the unlocked folder", e)
        }
        _state.value = s
    }
}
