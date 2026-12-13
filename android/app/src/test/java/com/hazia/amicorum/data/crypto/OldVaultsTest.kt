package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FakeFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

        assertEquals(mapOf("friends" to listOf("ana"), "tags" to listOf("famold")), brought)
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

    @Test fun theUnlockFindsThisPhonesOldKeyBeforeReplacingIt() {
        val keys = DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap())
        keys.save(first.header.vaultId, first.key)
        afterTheSync()
        val opened = KeyVault(disk, keys) { testKdf() }.openWithPassphrase(second.header, "green ladder salt wind".toCharArray())
        assertEquals(listOf(first.header.vaultId), opened.oldKeys.map { it.vaults.first().header.vaultId })
        // The stored key is now the folder's vault's.
        assertNotNull(keys.load(second.header.vaultId))
        assertNull(keys.load(first.header.vaultId))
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
