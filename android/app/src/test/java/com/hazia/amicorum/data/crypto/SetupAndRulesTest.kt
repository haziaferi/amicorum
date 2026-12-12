package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Setup in two steps (nothing written until the recovery key comes back), the passphrase rules, and the lockable folder. */
class SetupAndRulesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val folder = FakeFolder()
    private fun keyFile() = DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap())
    private fun vault(keys: DeviceKeyFile = keyFile()) = KeyVault(folder, keys) { testKdf() }

    // ── prepare / commit ─────────────────────────────────────────────────────

    @Test fun prepareWritesNothingAndADroppedSetupLeavesTheFolderNew() {
        val keys = keyFile()
        val v = vault(keys)
        val pending = v.prepare("a long enough passphrase".toCharArray())
        assertTrue(folder.disk.isEmpty())
        assertNull(keys.load(pending.vaultId))
        pending.discard()
        assertEquals(VaultState.NeedsSetup, v.open())
    }

    @Test fun aWrongKeyCommitsNothingAndTheRightOneInAnyCaseOrSpacingDoes() {
        val keys = keyFile()
        val v = vault(keys)
        val pending = v.prepare("a long enough passphrase".toCharArray())
        val key = pending.recoveryKey
        val typo = key.replaceRange(0, 1, if (key[0] == 'A') "B" else "A")
        try { v.commit(pending, typo); fail("committed with a typo") } catch (_: WrongSecretException) {}
        assertTrue(folder.disk.isEmpty())

        val state = v.commit(pending, "  " + key.lowercase().replace('-', ' ') + " ")
        assertTrue(Vault.HEADER_PATH in folder.disk)
        assertEquals(state.header.vaultId, (v.open() as VaultState.Unlocked).header.vaultId)
        // The passphrase opens what was committed, from a phone with no key of its own.
        val other = vault()
        val header = (other.open() as VaultState.NeedsSecret).header
        other.unlockWithPassphrase(header, "a long enough passphrase".toCharArray())
    }

    @Test fun commitRefusesWhenTheFolderGainedAVaultMeanwhile() {
        val mine = vault()
        val pending = mine.prepare("a long enough passphrase".toCharArray())
        vault().setup("another device's passphrase".toCharArray())
        val before = folder.disk[Vault.HEADER_PATH]
        try { mine.commit(pending, pending.recoveryKey); fail("overwrote") } catch (_: IllegalStateException) {}
        assertEquals(before, folder.disk[Vault.HEADER_PATH])
    }

    @Test fun prepareRefusesAFolderWithData() {
        folder.disk["friend_index.json"] = "[]"
        try { vault().prepare("a long enough passphrase".toCharArray()); fail() } catch (_: IllegalStateException) {}
    }

    @Test fun discardingAfterCommitKeepsTheVaultsKey() {
        val v = vault()
        val pending = v.prepare("a long enough passphrase".toCharArray())
        val state = v.commit(pending, pending.recoveryKey)
        pending.discard()   // a sheet closed while the commit ran
        val vf = VaultFolder(folder).apply { openWith(state.key) }
        vf.writeFile("friends/a.json", "{}")
        assertEquals("{}", vf.readFile("friends/a.json"))
    }

    @Test fun aDiscardedSetupCannotBeCommitted() {
        val v = vault()
        val pending = v.prepare("a long enough passphrase".toCharArray())
        val key = pending.recoveryKey
        pending.discard()
        try { v.commit(pending, key); fail("committed a destroyed key") } catch (_: IllegalStateException) {}
        assertEquals(VaultState.NeedsSetup, v.open())
    }

    @Test fun aHeaderAskingForAnUnboundedKeyDerivationReadsAsUnknown() {
        vault().setup("a long enough passphrase".toCharArray())
        val good = folder.disk.getValue(Vault.HEADER_PATH)
        for ((field, value) in listOf("memoryKiB" to "2000000000", "iterations" to "100000", "parallelism" to "64", "memoryKiB" to "0")) {
            folder.disk[Vault.HEADER_PATH] = good.replace(Regex("\"$field\":\\d+"), "\"$field\":$value")
            assertEquals("$field=$value", VaultState.UnknownHeader, vault().open())
        }
    }

    // ── passphrase rules ─────────────────────────────────────────────────────

    private fun problem(s: String, repeat: String? = null) = PassphraseRules.check(s.toCharArray(), repeat?.toCharArray())

    @Test fun fifteenCharactersAsAPersonCountsThem() {
        assertEquals(PassphraseRules.Problem.TooShort(14), problem("fourteen chars"))
        assertNull(problem("blue kettle moss"))
        // Composed and decomposed "é" are one character each; an emoji is one too.
        assertEquals(15, PassphraseRules.length("café au lait xy".toCharArray()))
        assertEquals(15, PassphraseRules.length("😀".repeat(15).toCharArray()))
    }

    @Test fun guessableOnesAreRefusedWholeNotBySubstring() {
        for (s in listOf("passwordpassword", "Password Password", "aaaaaaaaaaaaaaaa", "abcdefghijklmnopq", "123456789012345",
            "qwertyuiopqwertyuiop", "amicorumamicorum", "Amicorum 2026 2026", "correct horse battery staple")) {
            assertEquals(s, PassphraseRules.Problem.Guessable, problem(s))
        }
        // A listed word inside something longer is fine: NIST compares the whole secret.
        assertNull(problem("my password is a heron"))
        assertNull(problem("amicorum orchard dusk"))
    }

    @Test fun theRepeatMustMatch() {
        assertEquals(PassphraseRules.Problem.Mismatch, problem("blue kettle moss", "blue kettle mos"))
        assertNull(problem("blue kettle moss", "blue kettle moss"))
    }

    // ── the lockable folder ──────────────────────────────────────────────────

    @Test fun closedTheFolderIsNoFolderAndOpenedItEncrypts() {
        val vf = VaultFolder(folder)
        for (call in listOf<() -> Unit>({ vf.writeFile("friends/a.json", "{}") }, { vf.readFile("x") }, { vf.readdir("") }, { vf.readFiles(listOf("x")) })) {
            try { call(); fail() } catch (e: FolderException) { assertEquals(FolderError.NO_FOLDER_SELECTED, e.code) }
        }
        assertFalse(vf.hasGrant())
        assertTrue(vf.status().granted)   // Settings still names the picked folder
        assertTrue(folder.disk.isEmpty())

        val key = vault().setup("a long enough passphrase".toCharArray()).state.key
        vf.openWith(key)
        assertTrue(vf.hasGrant())
        vf.writeFile("friends/a.json", """{"name":"Ana"}""")
        assertTrue(folder.disk["friends/a.json"]!!.startsWith(FileCipher.MAGIC))
        assertEquals("""{"name":"Ana"}""", vf.readFile("friends/a.json"))
        vf.close()
        try { vf.readFile("friends/a.json"); fail() } catch (e: FolderException) { assertEquals(FolderError.NO_FOLDER_SELECTED, e.code) }
    }
}
