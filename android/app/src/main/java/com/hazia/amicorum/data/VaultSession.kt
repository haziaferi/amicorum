package com.hazia.amicorum.data

import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.VaultFolder
import com.hazia.amicorum.data.crypto.VaultHeader
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.WrongSecretException
import com.hazia.amicorum.domain.Keys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * The vault in the picked folder, for the screens: its [state], and the setup and unlock steps.
 * Keeps [folder] (the data store's folder) open exactly while the vault is unlocked. Once a step
 * opens it, the folder is adopted as a fresh pick is, so its data is loaded and anything made
 * before (the starter tags, people added before setup) is written into it, encrypted.
 */
/**
 * Why the data is shut (SPEC R45): [LOCKED], the vault needs its passphrase or recovery key on
 * this phone; [FOLDER], the folder holds data this phone cannot read as it stands (unreadable,
 * a header it does not know or is missing, data not yet encrypted), which the app's home explains.
 */
enum class Closed { LOCKED, FOLDER }

class VaultSession(
    private val folder: VaultFolder,
    private val vault: KeyVault,
    private val records: Records,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow<VaultState>(VaultState.NoFolder)
    val state: StateFlow<VaultState> = _state.asStateFlow()

    /**
     * Changes on every [refresh] (cold start, a folder picked), even when the state it finds is
     * the same as before, and differs from one run of the app to the next: home shows the vault
     * steps again for each, and keeps a sheet set aside closed otherwise (SPEC D-R40).
     */
    private val run = java.util.UUID.randomUUID().toString().take(8)
    private val _looked = MutableStateFlow("$run-0")
    val looked: StateFlow<String> = _looked.asStateFlow()
    @Volatile private var looks = 0

    private var keptFor: Pair<VaultState, Int>? = null
    private var kept: Any? = null

    /**
     * Where the vault steps stand, setup made in memory and not yet checked included (R38). Kept
     * here, not in the screen: the app lock takes home off the screen, and a setup lost there
     * would leave the owner a saved recovery key that opens nothing. The steps last for one
     * [state] and one look at the folder; those of an earlier one go to [drop], and [create]
     * makes new ones.
     */
    @Suppress("UNCHECKED_CAST")
    @Synchronized fun <T : Any> keepSteps(state: VaultState, create: () -> T, drop: (T) -> Unit): T {
        val key = state to looks
        if (keptFor == key) return kept as T
        (kept as T?)?.let(drop)
        return create().also { kept = it; keptFor = key }
    }

    /**
     * True while the picked folder holds data this phone cannot open yet (locked, unavailable,
     * header missing or unknown, plain data). The store then sees an empty folder, so cold start
     * and pull-to-refresh do not rebuild the reminders from it, and the widgets say why they
     * name no one (SPEC R41, R45).
     */
    val holdsUnopenedData: Boolean
        get() = closed != null

    /** Why the folder's data is shut on this phone, or null when it is open or there is none. */
    val closed: Closed?
        get() = when (_state.value) {
            is VaultState.Unlocked, VaultState.NoFolder, VaultState.NeedsSetup -> null
            is VaultState.NeedsSecret -> Closed.LOCKED
            else -> Closed.FOLDER
        }

    /**
     * Reads the folder again, as cold start and a new pick do; they load the data themselves.
     * Only opens or closes [folder] to match.
     */
    suspend fun refresh(): VaultState {
        val s = look()
        if (s is VaultState.Unlocked) folder.openWith(s.key) else folder.close()
        show(s)
        _looked.value = "$run-${++looks}"
        return s
    }

    /**
     * The vault's state as the folder and this phone's key show it. A failure that is neither the
     * folder's (vault.open() reports those as states) reads as an unreadable folder, never as no
     * folder: with no folder a press on a widget or a nudge would find no one and be lost unsaid.
     */
    private suspend fun look(): VaultState = try {
        records.store.onFolderThread { vault.open() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logError("could not read the vault", e)
        VaultState.Unavailable(com.hazia.amicorum.data.FolderError.READ_FAILED)
    }

    /**
     * Another vault's files are looked for only while one is open; any other state has none
     * waiting. A state that is not open repaints the widgets now (SPEC R45): an open one does once
     * its data is loaded.
     */
    private fun show(s: VaultState) {
        if (s !is VaultState.Unlocked) _oldVaultWaiting.value = false
        _state.value = s
        if (s !is VaultState.Unlocked) records.pushWidgets()
    }

    /**
     * "Try again" on a folder that could not be read: as [refresh], and when that opens a vault
     * that was closed, its data is loaded as an unlock does. Without it the store kept the empty
     * cache of the failed start and its next save wrote that over the folder's real index.
     */
    suspend fun retry(): VaultState = withContext(NonCancellable) {
        val wasOpen = folder.isOpen
        val s = look()
        if (s is VaultState.Unlocked && !wasOpen) opened(s)
        else {
            if (s is VaultState.Unlocked) folder.openWith(s.key) else folder.close()
            show(s)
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

    /**
     * Throws WrongSecretException. Not cancellable, as [commit]. Another vault's files in the
     * folder that this phone's stored key or [passphrase] opens are brought in on the way
     * (SPEC D-R44); returns how many people came in that way.
     */
    suspend fun unlockWithPassphrase(header: VaultHeader, passphrase: CharArray): Int = withContext(NonCancellable) {
        val o = withContext(io) { vault.openWithPassphrase(header, passphrase) }
        opened(o.state, o.oldKeys)
    }

    /** As [unlockWithPassphrase], with only this phone's stored key to open another vault. */
    suspend fun unlockWithRecoveryKey(header: VaultHeader, recoveryKey: String): Int = withContext(NonCancellable) {
        val o = withContext(io) { vault.openWithRecoveryKey(header, recoveryKey) }
        opened(o.state, o.oldKeys)
    }

    // ── another vault's files in the folder (SPEC D-R44) ─────────────────────

    private val _oldVaultWaiting = MutableStateFlow(false)

    /**
     * True while the open folder holds files of another vault (one set up on a second phone in
     * the same folder) that only that vault's passphrase or recovery key can bring in.
     */
    val oldVaultWaiting: StateFlow<Boolean> = _oldVaultWaiting.asStateFlow()

    // While the vault is open the store writes the same folder, so every look at it from here
    // runs on the store's folder thread (CachedStore.onFolderThread); Argon2 stays off it.

    /**
     * Files still waiting after a key that opened their vault brought nothing in: they open with
     * neither key (damaged, or a vault with no header here). Not asked about again in this run.
     */
    private val settled: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Looks for another vault's files; records the store already loaded are not read again. */
    suspend fun checkOldVaults(): Boolean {
        val s = _state.value as? VaultState.Unlocked
        val waiting = s != null && !records.store.writesBlocked && try {
            records.store.onFolderThread { vault.oldVaults(s.header).isNotEmpty() && waitingNow(s).isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("could not look for another vault's files", e)
            false
        }
        // A look that started before the vault was locked or another folder opened says nothing now.
        if (_state.value === s) _oldVaultWaiting.value = waiting
        return waiting
    }

    /**
     * Brings in the files of every other vault in the folder that [secret] opens. Throws
     * WrongSecretException when it opens none. Returns how many people came in.
     */
    suspend fun bringInOldVault(secret: String, isRecoveryKey: Boolean): Int = withContext(NonCancellable) {
        val s = _state.value as? VaultState.Unlocked
        check(s != null && !records.store.writesBlocked) { "the folder is not open for writing" }
        val listed = records.store.onFolderThread { vault.oldVaults(s.header) }
        val old = withContext(io) { vault.openOld(listed, secret, isRecoveryKey) }
        if (old.isEmpty()) throw WrongSecretException()
        var ids: Map<String, List<String>> = emptyMap()
        val brought = try {
            // The ids go into the cached lists, and out to the folder, before any record moves: a
            // save made meanwhile, or after a failure part way, writes the cached lists, and a
            // moved record they did not name would be lost from view with nothing left waiting.
            ids = records.store.onFolderThread { vault.idsToBringIn(s, old) }
            listInCache(ids)
            records.store.flushWrites()
            records.store.onFolderThread { vault.bringIn(s, old) }
        } catch (e: Exception) {
            old.forEach { it.key.destroy() }
            if (ids.isNotEmpty()) reload(ids) // shows what did move; the rest still waits
            checkOldVaults()
            throw e
        }
        listInCache(brought.ids)
        if (brought.files == 0) {
            // The key opened a vault whose files are all in already. When it opened every vault
            // here, what still waits opens with none of their keys: damaged, or a vault with no header.
            if (old.sumOf { it.vaults.map { v -> v.header.vaultId }.distinct().size } >= listed.map { it.header.vaultId }.distinct().size) {
                settled += records.store.onFolderThread { waitingNow(s) }
            }
            checkOldVaults()
            throw NothingLeftException()
        }
        reload(brought.ids)
        checkOldVaults()
        brought.ids["friends"]?.size ?: 0
    }

    /** Adds [ids] to the store's cached lists; the store writes them out in its queue. */
    private fun listInCache(ids: Map<String, List<String>>) {
        for ((dir, list) in ids) INDEX_KEYS[dir]?.let { k ->
            val now = records.store.ids(k)
            if (!now.containsAll(list)) records.store.write(k, JsonArray((now + list).distinct().map(::JsonPrimitive)))
        }
    }

    /** The key given opened its vault, but nothing of that vault was left to bring in. */
    class NothingLeftException : Exception("nothing of that vault is left to bring in")

    private fun waitingNow(s: VaultState.Unlocked) = vault.waitingFiles(s, ::loaded).filterNot { it in settled }

    /** True when this phone's stored key is for another vault in the folder: its own was replaced. */
    suspend fun replacedThisPhonesVault(header: VaultHeader): Boolean = withContext(io) {
        try { vault.replacedThisPhonesVault(header) } catch (e: Exception) { false }
    }

    /** True when [passphrase] opens another vault in the folder rather than [header]'s. */
    suspend fun opensOldVault(header: VaultHeader, passphrase: CharArray): Boolean = withContext(io) {
        try { vault.opensOldVault(header, passphrase) } catch (e: Exception) { false }
    }

    /** A record or avatar the store holds opened with the folder's key; nothing to look at. */
    private fun loaded(path: String): Boolean {
        val name = path.substringAfter('/')
        return when (path.substringBefore('/', "")) {
            "friends" -> Keys.friend(name.removeSuffix(".json")) in records.store
            "tags" -> Keys.tag(name.removeSuffix(".json")) in records.store
            "groups" -> Keys.group(name.removeSuffix(".json")) in records.store
            "avatars" -> Keys.friend(name.removeSuffix(".b64")) in records.store
            else -> false
        }
    }

    /** After files were brought in: the folder is loaded again, and starter tags made twice go. */
    private suspend fun reload(brought: Map<String, List<String>>) {
        try {
            records.adoptPickedFolder()
            records.dropDuplicateTags(brought["tags"].orEmpty().toSet())
            records.pushWidgets()
            records.rescheduleReminders()
        } catch (e: Exception) {
            logError("could not load the folder after bringing in another vault", e)
            records.store.blockWrites()
        }
    }

    /**
     * Opens the folder and adopts it as a fresh pick. The callers are sheets that leave the
     * screen as soon as the state reads Unlocked, so the work runs outside their cancellation,
     * and the state changes last, once the data is in. When the adoption fails the store is made
     * read-only (home shows its banner): its cache is what was in memory before the unlock, and
     * the next save would write that over the folder's real index.
     */
    private suspend fun opened(s: VaultState.Unlocked, old: List<KeyVault.OldKey> = emptyList()): Int = withContext(NonCancellable) {
        // Before the load, so it sees them. A failure part way leaves the rest waiting, and this
        // phone's stored key as it was, so the next start asks again and carries on.
        var failed = false
        val brought = if (old.isEmpty()) emptyMap() else try { records.store.onFolderThread { vault.bringIn(s, old).ids } } catch (e: Exception) {
            logError("could not bring in another vault's files", e)
            failed = true
            emptyMap()
        }
        folder.openWith(s.key)
        try {
            records.adoptPickedFolder()
            records.dropDuplicateTags(brought["tags"].orEmpty().toSet())
            records.rescheduleReminders()
        } catch (e: Exception) {
            logError("could not adopt the unlocked folder", e)
            records.store.blockWrites()
        }
        _state.value = s
        // After the state: the push reads it, and before it the widgets would stay "locked" (R45).
        records.pushWidgets()
        checkOldVaults()
        if (failed) BRING_IN_FAILED else brought["friends"]?.size ?: 0
    }

    companion object {
        /** What an unlock returns when another vault's files were found and could not all move in. */
        const val BRING_IN_FAILED = -1
        private val INDEX_KEYS = mapOf("friends" to Keys.FRIEND_INDEX, "tags" to Keys.TAG_INDEX, "groups" to Keys.GROUP_INDEX)
    }
}
