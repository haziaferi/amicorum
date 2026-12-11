package com.hazia.amicorum.data

import com.hazia.amicorum.data.crypto.DeviceKeyFile
import com.hazia.amicorum.data.crypto.FakeDeviceWrap
import com.hazia.amicorum.data.crypto.FileCipher
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.Vault
import com.hazia.amicorum.data.crypto.VaultFolder
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.testKdf
import com.hazia.amicorum.domain.Friend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The app's storage with the vault in front of it: nothing reaches the folder until setup is checked, and then only ciphertext. */
class VaultSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val disk = FakeFolder()

    /** One install of the app on one phone, as AppContainer wires it. */
    private inner class Install {
        val folder = VaultFolder(disk)
        val store = CachedStore(folder)
        val records = Records(store)
        val session = SyncSession(store, records, Conflicts(store, records), folderChanged = { vault.refresh() })
        val vault = VaultSession(folder, KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap())) { testKdf() }, records, Dispatchers.Unconfined)

        suspend fun coldStart() { vault.refresh(); session.start() }
    }

    private fun plainTextOnDisk(): List<String> = disk.disk.filter { (path, text) -> path != Vault.HEADER_PATH && !text.startsWith(FileCipher.MAGIC) }.keys.toList()

    @Test fun beforeSetupNothingIsWrittenAndAfterItEverythingIsEncrypted() = runBlocking {
        val phone = Install()
        phone.coldStart()
        assertEquals(VaultState.NeedsSetup, phone.vault.state.value)
        phone.records.saveFriend(Friend(id = "ana1", name = "Ana Secret"))
        phone.store.flushWrites()
        assertTrue("written before setup: ${disk.disk.keys}", disk.disk.isEmpty())

        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        assertTrue(disk.disk.isEmpty())
        phone.vault.commit(pending, pending.recoveryKey)
        phone.store.flushWrites()

        assertTrue(phone.vault.state.value is VaultState.Unlocked)
        assertTrue(disk.disk.keys.any { it.startsWith("friends/") })
        assertEquals(emptyList<String>(), plainTextOnDisk())
        assertFalse(disk.disk.values.any { "Ana Secret" in it })
    }

    @Test fun aFreshInstallPicksAFolderThenSetsUpAndTheFolderGetsEverything() = runBlocking {
        disk.picked = false
        val phone = Install()
        phone.coldStart()
        assertEquals(3, phone.records.listTags().size)   // the starter tags, in memory
        disk.picked = true
        phone.session.adoptPick { PendingGrant(FolderStatus(true, "new")) }
        assertEquals(VaultState.NeedsSetup, phone.vault.state.value)
        assertTrue(disk.disk.isEmpty())
        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        phone.vault.commit(pending, pending.recoveryKey)
        phone.store.flushWrites()
        val files = disk.disk.keys
        assertTrue("$files", "tag_index.json" in files && files.count { it.startsWith("tags/") } == 3)
        assertEquals(emptyList<String>(), plainTextOnDisk())
    }

    @Test fun aSecondPhoneUnlocksWithThePassphraseAndSeesTheData() = runBlocking {
        val first = Install()
        first.coldStart()
        first.records.saveFriend(Friend(id = "ana1", name = "Ana"))
        val pending = first.vault.prepare("blue kettle moss river".toCharArray())
        first.vault.commit(pending, pending.recoveryKey)
        first.store.flushWrites()

        val second = Install()
        second.coldStart()
        val locked = second.vault.state.value as VaultState.NeedsSecret
        assertTrue(second.records.activeFriends().isEmpty())
        second.vault.unlockWithPassphrase(locked.header, "blue kettle moss river".toCharArray())
        assertEquals(listOf("Ana"), second.records.activeFriends().map { it.name })
        assertTrue(second.vault.refresh() is VaultState.Unlocked)   // and does not ask again
        assertTrue(Install().vault.refresh() is VaultState.NeedsSecret) // a third phone still has to
    }

    @Test fun pickingAFolderChecksItsVault() = runBlocking {
        val phone = Install()
        phone.coldStart()
        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        phone.vault.commit(pending, pending.recoveryKey)
        assertTrue(phone.folder.isOpen)
        // The same folder picked again keeps its vault open; a folder with plain data closes it.
        phone.session.adoptPick { PendingGrant(FolderStatus(true, "same"), keep = {}, revert = {}) }
        assertTrue(phone.folder.isOpen)
        disk.disk.clear(); disk.disk["friend_index.json"] = "[]"
        phone.session.adoptPick { PendingGrant(FolderStatus(true, "plain"), keep = {}, revert = {}) }
        assertEquals(VaultState.PlainData, phone.vault.state.value)
        assertFalse(phone.folder.isOpen)
        assertEquals("[]", disk.disk["friend_index.json"])   // nothing written over it
    }
}
