package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.CachedStore
import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import com.hazia.amicorum.data.FolderFs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Another vault's files in the folder (SPEC D-R44), as the sync leaves two phones' setups. */
class OldVaultsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val disk = FakeFolder()
    private val first = Vault.create("blue kettle moss river".toCharArray(), kdf = testKdf())   // the phone with the data
    private val second = Vault.create("green ladder salt wind".toCharArray(), kdf = testKdf())  // set up later, elsewhere
    private val conflictHeader = "amicorum-vault.sync-conflict-20261213-120000-Q7NWPH2.json"

    private fun put(path: String, key: DataKey, text: String) { disk.disk[path] = FileCipher.seal(key, path, text) }
    private fun opens(path: String, key: DataKey) = FileCipher.open(key, path, disk.disk.getValue(path))

    /** The folder as Syncthing leaves it: the second vault's header won, the first's is a conflict copy. */
    private fun afterTheSync() {
        disk.disk[Vault.HEADER_PATH] = Vault.encode(second.header)
        disk.disk[conflictHeader] = Vault.encode(first.header)
        put("friends/ana.json", first.key, """{"id":"ana","name":"Ana"}""")
        put("tags/famold.json", first.key, """{"id":"famold","name":"Family"}""")
        put("avatars/ana.b64", first.key, "QUJD")
        put("settings.json", first.key, """{"skin":"cyanotype"}""")
        put("tags/famnew.json", second.key, """{"id":"famnew","name":"Family"}""")
        put("tag_index.json", second.key, """["famnew"]""")
    }

    @Test fun bringingInReencryptsTheOtherVaultsFilesAndListsItsRecords() {
        afterTheSync()
        val olds = OldVaults(disk)
        assertEquals(listOf(first.header.vaultId), olds.list(second.header).map { it.header.vaultId })
        assertEquals(setOf("friends/ana.json", "tags/famold.json", "avatars/ana.b64", "settings.json"), olds.waiting(second.key).toSet())

        val brought = olds.bringIn(first.key, second.key)

        assertEquals(mapOf("friends" to listOf("ana"), "tags" to listOf("famold")), brought.ids)
        assertEquals(4, brought.files)
        for (p in listOf("friends/ana.json", "tags/famold.json", "avatars/ana.b64", "settings.json")) assertNotNull(p, opens(p, second.key))
        assertEquals("""["ana"]""", opens("friend_index.json", second.key))
        assertEquals("""["famnew","famold"]""", opens("tag_index.json", second.key))
        assertTrue(olds.waiting(second.key).isEmpty())
    }

    @Test fun aFileNeitherKeyOpensIsLeftAsItWas() {
        afterTheSync()
        val third = Vault.create("third vault passphrase".toCharArray(), kdf = testKdf())
        put("friends/zed.json", third.key, """{"id":"zed"}""")
        val before = disk.disk.getValue("friends/zed.json")
        OldVaults(disk).bringIn(first.key, second.key)
        assertEquals(before, disk.disk["friends/zed.json"])
        assertEquals("""["ana"]""", opens("friend_index.json", second.key))
    }

    @Test fun theOldHeaderIsKeptUnderTheMergedNameAndStillFound() {
        afterTheSync()
        val olds = OldVaults(disk)
        olds.bringIn(first.key, second.key)
        olds.markBroughtIn(olds.list(second.header))
        assertFalse(conflictHeader in disk.disk)
        val kept = olds.list(second.header).single()
        assertTrue(kept.path.startsWith("amicorum-vault.merged-"))
        // A file of the old vault arriving late is still found, and the kept header still opens it.
        put("friends/late.json", first.key, """{"id":"late"}""")
        assertEquals(listOf("friends/late.json"), olds.waiting(second.key))
        assertNotNull(Vault.unlockWithPassphrase(kept.header, "blue kettle moss river".toCharArray()))
    }

    @Test fun waitingSkipsWhatTheStoreAlreadyLoaded() {
        afterTheSync()
        assertEquals(listOf("avatars/ana.b64", "settings.json").sorted(), OldVaults(disk).waiting(second.key) { it.startsWith("friends/") || it.startsWith("tags/") }.sorted())
    }

    private fun phoneKeys() = DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap()).also { it.save(first.header.vaultId, first.key) }
    private fun ids(index: String) = Json.parseToJsonElement(opens(index, second.key)!!).jsonArray.map { it.jsonPrimitive.content }.toSet()

    @Test fun theUnlockKeepsThisPhonesOldKeyUntilItsFilesAreIn() {
        val keys = phoneKeys()
        afterTheSync()
        val vault = KeyVault(disk, keys) { testKdf() }
        val opened = vault.openWithPassphrase(second.header, "green ladder salt wind".toCharArray())
        assertEquals(listOf(first.header.vaultId), opened.oldKeys.map { it.vaults.first().header.vaultId })
        // Until the files are in, the stored key is the only one to them.
        assertNotNull(keys.load(first.header.vaultId))
        vault.bringIn(opened.state, opened.oldKeys)
        assertNotNull(keys.load(second.header.vaultId))
        assertNull(keys.load(first.header.vaultId))
    }

    @Test fun aRecoveryKeyUnlockBringsInWithThisPhonesOldKeyToo() {
        val keys = phoneKeys()
        afterTheSync()
        val vault = KeyVault(disk, keys) { testKdf() }
        val opened = vault.openWithRecoveryKey(second.header, second.recoveryKey!!)
        assertEquals(1, opened.oldKeys.size)
        vault.bringIn(opened.state, opened.oldKeys)
        assertNotNull(opens("friends/ana.json", second.key))
        assertNotNull(keys.load(second.header.vaultId))
    }

    /** The folder failing every write after the first [allowed]. */
    private class FailingAfter(private val inner: FolderFs, private var allowed: Int) : FolderFs by inner {
        override fun writeFile(path: String, data: String) {
            if (allowed-- <= 0) throw FolderException(FolderError.WRITE_FAILED)
            inner.writeFile(path, data)
        }
    }

    @Test fun aBringInThatStopsPartWayLosesNothingAndFinishesNextTime() {
        val keys = phoneKeys()
        afterTheSync()
        put("friends/bo.json", first.key, """{"id":"bo","name":"Bo"}""")
        // settings.json, then the two lists, then the first record fails.
        val stopping = KeyVault(FailingAfter(disk, 3), keys) { testKdf() }
        val opened = stopping.openWithPassphrase(second.header, "green ladder salt wind".toCharArray())
        assertThrows(FolderException::class.java) { stopping.bringIn(opened.state, opened.oldKeys) }
        // Every record is listed before any moved, and the phone still holds the key to the rest.
        assertEquals(setOf("ana", "bo"), ids("friend_index.json"))
        assertNotNull(opens("friends/ana.json", first.key))
        assertNotNull(keys.load(first.header.vaultId))

        val vault = KeyVault(disk, keys) { testKdf() }
        val again = vault.openWithPassphrase(second.header, "green ladder salt wind".toCharArray())
        vault.bringIn(again.state, again.oldKeys)
        assertTrue(OldVaults(disk).waiting(second.key).isEmpty())
        assertEquals(setOf("ana", "bo"), ids("friend_index.json"))
        assertNotNull(keys.load(second.header.vaultId))
    }

    @Test fun aLargeDirectoryIsReadInBatches() {
        afterTheSync()
        for (i in 1..(CachedStore.READ_BATCH * 2 + 5)) put("avatars/f$i.b64", first.key, "QUJD")
        var largest = 0
        val counting = object : FolderFs by disk {
            override fun readFiles(paths: List<String>): Map<String, String> { largest = maxOf(largest, paths.size); return disk.readFiles(paths) }
        }
        OldVaults(counting).bringIn(first.key, second.key)
        assertTrue("largest read: $largest", largest <= CachedStore.READ_BATCH)
        assertTrue(OldVaults(disk).waiting(second.key).isEmpty())
    }

    @Test fun theStoredKeyIsKeptAndUsedWhenItsVaultsHeaderIsGone() {
        val keys = phoneKeys()
        afterTheSync()
        disk.disk.remove(conflictHeader) // the sync app's clean-up, or the owner
        val vault = KeyVault(disk, keys) { testKdf() }
        val opened = vault.openWithPassphrase(second.header, "green ladder salt wind".toCharArray())
        assertEquals(1, opened.oldKeys.size)
        assertNotNull(keys.load(first.header.vaultId))
        assertEquals(mapOf("friends" to listOf("ana"), "tags" to listOf("famold")), vault.bringIn(opened.state, opened.oldKeys).ids)
        assertNotNull(opens("friends/ana.json", second.key))
        assertNotNull(keys.load(second.header.vaultId))
    }

    @Test fun aStoredKeyThatOpensNothingHereIsReplacedAfterTheUnlock() {
        val keys = phoneKeys()
        disk.disk[Vault.HEADER_PATH] = Vault.encode(second.header)
        put("tags/famnew.json", second.key, """{"id":"famnew","name":"Family"}""")
        val vault = KeyVault(disk, keys) { testKdf() }
        val opened = vault.openWithRecoveryKey(second.header, second.recoveryKey!!)
        assertEquals(0, vault.bringIn(opened.state, opened.oldKeys).files)
        assertNotNull(keys.load(second.header.vaultId))
    }

    @Test fun aCopyUnderAnotherNameIsNotWaitingForAKey() {
        afterTheSync()
        OldVaults(disk).bringIn(first.key, second.key)
        // A file manager's copy keeps the original's path binding, so no key opens it at its new name.
        disk.disk["friends/ana - Copy.json"] = disk.disk.getValue("friends/ana.json")
        disk.disk["notes.json"] = FileCipher.seal(first.key, "notes.json", "{}")
        assertTrue(OldVaults(disk).waiting(second.key).isEmpty())
    }

    @Test fun theSamePassphraseOnBothPhonesOpensTheOldVaultToo() {
        val same = Vault.create("green ladder salt wind".toCharArray(), kdf = testKdf())
        disk.disk[Vault.HEADER_PATH] = Vault.encode(second.header)
        disk.disk[conflictHeader] = Vault.encode(same.header)
        val vault = KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap())) { testKdf() }
        val opened = vault.openWithPassphrase(second.header, "green ladder salt wind".toCharArray())
        assertEquals(1, opened.oldKeys.size)
        assertTrue(vault.opensOldVault(second.header, "green ladder salt wind".toCharArray()))
        assertFalse(vault.opensOldVault(second.header, "blue kettle moss river".toCharArray()))
    }
}
