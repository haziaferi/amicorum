package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EncryptingFolderTest {
    private val disk = FakeFolder()
    private val key = Vault.create("pw".toCharArray(), withRecoveryKey = false, kdf = testKdf()).key
    private val fs = EncryptingFolder(disk, key)

    private fun failsWith(code: String, block: () -> Unit) =
        try { block(); fail("no error") } catch (e: FolderException) { assertEquals(code, e.code) }

    @Test fun writesLandEncryptedAndReadBackPlain() {
        fs.writeFile("friends/a.json", """{"name":"Ada Lovelace"}""")
        val stored = disk.disk.getValue("friends/a.json")
        assertTrue(stored.startsWith(FileCipher.MAGIC))
        assertFalse(stored.contains("Ada"))
        assertEquals("""{"name":"Ada Lovelace"}""", fs.readFile("friends/a.json"))
        assertEquals(mapOf("friends/a.json" to """{"name":"Ada Lovelace"}"""), fs.readFiles(listOf("friends/a.json")))
    }

    @Test fun aPlainFileOrOneMovedFromAnotherPathIsUnreadableNotData() {
        fs.writeFile("friends/a.json", """{"name":"A"}""")
        disk.disk["friends/b.json"] = disk.disk.getValue("friends/a.json")
        disk.disk["friends/c.json"] = """{"name":"planted"}"""
        // Sealed text that does not open here reads as another vault's: the scan keeps it.
        failsWith(FolderError.OTHER_KEY) { fs.readFile("friends/b.json") }
        failsWith(FolderError.READ_FAILED) { fs.readFile("friends/c.json") }
        assertEquals(setOf("friends/a.json"), fs.readFiles(listOf("friends/a.json", "friends/b.json", "friends/c.json")).keys)
    }

    @Test fun aSyncthingConflictCopyOpens() {
        fs.writeFile("friends/a.json", """{"name":"A"}""")
        val copy = "friends/a.sync-conflict-20261012-101500-ABCDEFG.json"
        disk.disk[copy] = disk.disk.getValue("friends/a.json")
        assertEquals("""{"name":"A"}""", fs.readFile(copy))
    }

    @Test fun errorsFromTheFolderPassThrough() {
        failsWith(FolderError.NOT_FOUND) { fs.readFile("friends/none.json") }
        disk.picked = false
        failsWith(FolderError.NO_FOLDER_SELECTED) { fs.writeFile("friends/a.json", "{}") }
        assertFalse(fs.status().granted)
    }

    @Test fun theVaultHeaderIsOutOfReachAndHiddenFromTheRootListing() {
        disk.disk[Vault.HEADER_PATH] = "{}"
        disk.disk["amicorum-vault.sync-conflict-20261012-101500-ABCDEFG.json"] = "{}"
        fs.writeFile("settings.json", "{}")
        assertEquals(listOf("settings.json"), fs.readdir(""))
        failsWith(FolderError.READ_FAILED) { fs.readFile(Vault.HEADER_PATH) }
        failsWith(FolderError.WRITE_FAILED) { fs.writeFile(Vault.HEADER_PATH, "{}") }
        failsWith(FolderError.WRITE_FAILED) { fs.deleteFile(Vault.HEADER_PATH) }
        assertEquals(emptyMap<String, String>(), fs.readFiles(listOf(Vault.HEADER_PATH)))
    }

    @Test fun deletesAndListingsPassThrough() {
        fs.writeFile("friends/a.json", "{}")
        fs.writeFile("friends/b.json", "{}")
        fs.deleteFile("friends/a.json")
        assertEquals(listOf("b.json"), fs.readdir("friends"))
    }
}
