package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.FolderError
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Stands in for the Android Keystore: a key held in memory, lost when the "phone" is replaced. */
internal class FakeDeviceWrap : DeviceWrap {
    private val key = Aead.randomBytes(32)
    override fun wrap(plain: ByteArray) = Aead.seal(key, plain, "device".toByteArray())
    override fun unwrap(blob: ByteArray) = Aead.open(key, blob, "device".toByteArray())
}

class KeyVaultTest {
    @get:Rule val tmp = TemporaryFolder()

    private val folder = FakeFolder()

    /** One phone: its own no-backup key file and its own Keystore key, on the shared sync folder. */
    private inner class Phone(val wrap: DeviceWrap = FakeDeviceWrap(), val dir: java.io.File = tmp.newFolder()) {
        val keyFile = DeviceKeyFile(dir.resolve("vault-key.json"), wrap)
        val vault = KeyVault(folder, keyFile) { testKdf() }
    }

    private fun unlocked(state: VaultState) = state as? VaultState.Unlocked ?: error("expected Unlocked, got $state")
    private fun needsSecret(state: VaultState) = state as? VaultState.NeedsSecret ?: error("expected NeedsSecret, got $state")
    private fun wrongSecret(block: () -> Unit) = try { block(); fail("opened") } catch (_: WrongSecretException) {}

    // ── what open() finds ────────────────────────────────────────────────────

    @Test fun anEmptyFolderNeedsSetupNoFolderAndAGoneFolderSaySo() {
        val phone = Phone()
        assertEquals(VaultState.NeedsSetup, phone.vault.open())
        folder.rootGone = true
        assertEquals(VaultState.Unavailable(FolderError.FOLDER_UNAVAILABLE), phone.vault.open())
        folder.rootGone = false
        folder.picked = false
        assertEquals(VaultState.NoFolder, phone.vault.open())
    }

    @Test fun plainAppDataWithoutAVaultIsPlainData() {
        folder.disk["friend_index.json"] = """["a"]"""
        assertEquals(VaultState.PlainData, Phone().vault.open())
    }

    @Test fun plainRecordsWithoutAnIndexArePlainDataToo() {
        folder.disk["friends/a.json"] = """{"id":"a"}"""
        assertEquals(VaultState.PlainData, Phone().vault.open())
    }

    @Test fun encryptedDataWhoseHeaderIsGoneIsHeaderMissing() {
        val phone = Phone()
        val key = unlocked(phone.vault.setup("pw".toCharArray()).state).key
        EncryptingFolder(folder, key).writeFile("friend_index.json", """["a"]""")
        folder.disk.remove(Vault.HEADER_PATH)
        assertEquals(VaultState.HeaderMissing, phone.vault.open())
    }

    @Test fun encryptedRecordsWithoutIndexOrHeaderAreHeaderMissing() {
        val key = Vault.create("pw".toCharArray(), withRecoveryKey = false, kdf = testKdf()).key
        EncryptingFolder(folder, key).writeFile("friends/a.json", "{}")
        assertEquals(VaultState.HeaderMissing, Phone().vault.open())
    }

    @Test fun anUnreadableIndexIsUnavailableNotPlainData() {
        folder.disk["friend_index.json"] = "[]"
        folder.readFileFaults["friend_index.json"] = FolderError.READ_FAILED
        assertEquals(VaultState.Unavailable(FolderError.READ_FAILED), Phone().vault.open())
    }

    @Test fun aDamagedOrForeignHeaderIsUnknownHeader() {
        folder.disk[Vault.HEADER_PATH] = "not a header"
        assertEquals(VaultState.UnknownHeader, Phone().vault.open())
    }

    // ── setup ────────────────────────────────────────────────────────────────

    @Test fun setupWritesAPlainHeaderGivesTheRecoveryKeyOnceAndStaysUnlocked() {
        val phone = Phone()
        val setup = phone.vault.setup("pw".toCharArray())
        assertNotNull(setup.recoveryKey)
        val header = Vault.decode(folder.disk.getValue(Vault.HEADER_PATH))!!
        assertEquals(setup.state.header, header)
        assertFalse("the recovery key is not stored in the folder", folder.disk.values.any { it.contains(setup.recoveryKey!!) })
        val again = unlocked(phone.vault.open())
        assertArrayEquals(setup.state.key.bytes(), again.key.bytes())
    }

    @Test fun setupWithoutARecoveryKey() {
        val setup = Phone().vault.setup("pw".toCharArray(), withRecoveryKey = false)
        assertNull(setup.recoveryKey)
        assertNull(setup.state.header.recoveryWrap)
    }

    @Test fun setupNeverOverwritesAVaultOrAppData() {
        Phone().vault.setup("pw".toCharArray())
        val before = folder.disk.getValue(Vault.HEADER_PATH)
        try { Phone().vault.setup("other".toCharArray()); fail() } catch (_: IllegalStateException) {}
        assertEquals(before, folder.disk.getValue(Vault.HEADER_PATH))

        val plain = FakeFolder().also { it.disk["friend_index.json"] = "[]" }
        val vault = KeyVault(plain, DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap())) { testKdf() }
        try { vault.setup("pw".toCharArray()); fail() } catch (_: IllegalStateException) {}
        assertFalse(Vault.HEADER_PATH in plain.disk)
    }

    // ── a second phone, a lost phone key ─────────────────────────────────────

    @Test fun aSecondPhoneNeedsThePassphraseOnceThenOpensByItself() {
        val first = Phone()
        val dk = unlocked(first.vault.setup("pw".toCharArray()).state).key
        EncryptingFolder(folder, dk).writeFile("friends/a.json", """{"name":"Ada"}""")

        val second = Phone()
        val header = needsSecret(second.vault.open()).header
        wrongSecret { second.vault.unlockWithPassphrase(header, "PW".toCharArray()) }
        needsSecret(second.vault.open())
        val opened = second.vault.unlockWithPassphrase(header, "pw".toCharArray())
        assertEquals("""{"name":"Ada"}""", EncryptingFolder(folder, opened.key).readFile("friends/a.json"))
        unlocked(second.vault.open())
    }

    @Test fun theRecoveryKeyOpensOnAPhoneThatNeverKnewThePassphrase() {
        val setup = Phone().vault.setup("pw".toCharArray())
        val other = Phone()
        val header = needsSecret(other.vault.open()).header
        wrongSecret { other.vault.unlockWithRecoveryKey(header, RecoveryKey.format(RecoveryKey.generate())) }
        val opened = other.vault.unlockWithRecoveryKey(header, setup.recoveryKey!!.lowercase())
        assertArrayEquals(setup.state.key.bytes(), opened.key.bytes())
    }

    @Test fun whenThePhonesKeyIsGoneThePassphraseIsAskedAgain() {
        val phone = Phone()
        phone.vault.setup("pw".toCharArray())
        // Same key file, but the Keystore key that sealed it is gone (app data cleared, phone reset).
        val reset = Phone(FakeDeviceWrap(), phone.dir)
        needsSecret(reset.vault.open())
        unlocked(phone.vault.open())
    }

    @Test fun forgettingOnThisPhoneAsksForTheSecretAgain() {
        val phone = Phone()
        phone.vault.setup("pw".toCharArray())
        phone.vault.forgetOnThisDevice()
        needsSecret(phone.vault.open())
    }

    @Test fun theKeyFileOpensOnlyTheVaultItWasSavedFor() {
        val phone = Phone()
        val state = unlocked(phone.vault.setup("pw".toCharArray()).state)
        assertNull(phone.keyFile.load("another vault"))
        assertNotNull(phone.keyFile.load(state.header.vaultId))
        phone.keyFile.clear()
        assertNull(phone.keyFile.load(state.header.vaultId))
    }

    @Test fun aDamagedKeyFileMeansAskingAgainNotACrash() {
        val dir = tmp.newFolder()
        val file = dir.resolve("vault-key.json")
        val keys = DeviceKeyFile(file, FakeDeviceWrap())
        val vault = KeyVault(folder, keys) { testKdf() }
        vault.setup("pw".toCharArray())
        file.writeText("{ not json")
        needsSecret(vault.open())
    }

    // ── changing the passphrase ──────────────────────────────────────────────

    @Test fun changingThePassphraseChecksTheOldOneAndOnlyRewritesTheHeader() {
        val first = Phone()
        val setup = first.vault.setup("old".toCharArray())
        EncryptingFolder(folder, setup.state.key).writeFile("friends/a.json", "{}")
        val dataBefore = folder.disk.getValue("friends/a.json")
        val headerBefore = folder.disk.getValue(Vault.HEADER_PATH)

        wrongSecret { first.vault.changePassphrase(setup.state, "wrong".toCharArray(), "new".toCharArray()) }
        assertEquals(headerBefore, folder.disk.getValue(Vault.HEADER_PATH))

        first.vault.changePassphrase(setup.state, "old".toCharArray(), "new".toCharArray())
        assertEquals(dataBefore, folder.disk.getValue("friends/a.json"))
        unlocked(first.vault.open())

        val second = Phone()
        val header = needsSecret(second.vault.open()).header
        wrongSecret { second.vault.unlockWithPassphrase(header, "old".toCharArray()) }
        second.vault.unlockWithPassphrase(header, "new".toCharArray())
        assertTrue(Phone().vault.unlockWithRecoveryKey(header, setup.recoveryKey!!).key.bytes().contentEquals(setup.state.key.bytes()))
    }
}
