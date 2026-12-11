package com.hazia.amicorum.data.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.GeneralSecurityException

/** Cheap Argon2id settings so the suite stays fast; the defaults are only checked for their values. */
internal fun testKdf() = Kdf.newParams(memoryKiB = 256, iterations = 1, parallelism = 1)

private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

class CryptoTest {
    // ── AES-GCM ──────────────────────────────────────────────────────────────

    @Test fun aeadRoundTripsAndEverySealUsesANewNonce() {
        val key = Aead.randomBytes(32)
        val a = Aead.seal(key, "hello".toByteArray(), "ad".toByteArray())
        val b = Aead.seal(key, "hello".toByteArray(), "ad".toByteArray())
        assertFalse(a.contentEquals(b))
        assertEquals("hello", String(Aead.open(key, a, "ad".toByteArray())))
    }

    @Test fun aeadRefusesAWrongKeyWrongAssociatedDataOrOneFlippedBit() {
        val key = Aead.randomBytes(32)
        val sealed = Aead.seal(key, "hello".toByteArray(), "ad".toByteArray())
        fun refuses(block: () -> Unit) = try { block(); fail("opened") } catch (_: GeneralSecurityException) {}
        refuses { Aead.open(Aead.randomBytes(32), sealed, "ad".toByteArray()) }
        refuses { Aead.open(key, sealed, "other".toByteArray()) }
        refuses { Aead.open(key, sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }, "ad".toByteArray()) }
        refuses { Aead.open(key, ByteArray(5), "ad".toByteArray()) }
    }

    @Test fun hkdfMatchesRfc5869TestCase1() {
        val okm = hkdfSha256(
            ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            salt = hex("000102030405060708090a0b0c"),
            info = hex("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
        )
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm)
    }

    // ── Argon2id ─────────────────────────────────────────────────────────────

    @Test fun kdfIsDeterministicForOneSaltAndDiffersAcrossSaltsAndPassphrases() {
        val p = testKdf()
        val k1 = Kdf.derive("correct horse".toCharArray(), p)
        assertEquals(32, k1.size)
        assertArrayEquals(k1, Kdf.derive("correct horse".toCharArray(), p))
        assertFalse(k1.contentEquals(Kdf.derive("correct horse".toCharArray(), testKdf())))
        assertFalse(k1.contentEquals(Kdf.derive("correct horsf".toCharArray(), p)))
        assertFalse(k1.contentEquals(Kdf.derive("correct horse".toCharArray(), p.copy(iterations = 2))))
    }

    @Test fun kdfTreatsComposedAndDecomposedAccentsAsTheSamePassphrase() {
        val p = testKdf()
        assertArrayEquals(Kdf.derive("café".toCharArray(), p), Kdf.derive("café".toCharArray(), p))
    }

    @Test fun kdfDefaultsAreRfc9106SecondRecommendation() {
        val p = Kdf.newParams()
        assertEquals("argon2id", p.alg)
        assertEquals(65536, p.memoryKiB)
        assertEquals(3, p.iterations)
        assertEquals(16, unb64(p.salt)!!.size)
    }

    // ── recovery key ─────────────────────────────────────────────────────────

    @Test fun recoveryKeyFormatsAsEightGroupsOfFourAndParsesBack() {
        val k = RecoveryKey.generate()
        val text = RecoveryKey.format(k)
        assertTrue(text, Regex("([0-9A-HJKMNP-TV-Z]{4}-){7}[0-9A-HJKMNP-TV-Z]{4}").matches(text))
        assertArrayEquals(k, RecoveryKey.parse(text))
    }

    @Test fun recoveryKeyParsingForgivesCaseSpacingAndLookAlikes() {
        val k = ByteArray(20) { it.toByte() }
        val text = RecoveryKey.format(k)
        assertArrayEquals(k, RecoveryKey.parse(text.lowercase().replace("-", " ")))
        assertArrayEquals(k, RecoveryKey.parse(text.replace('0', 'O').replace('1', 'l')))
    }

    @Test fun recoveryKeyParsingRefusesWrongLengthsAndForeignCharacters() {
        val text = RecoveryKey.format(ByteArray(20))
        assertNull(RecoveryKey.parse(text.dropLast(1)))
        assertNull(RecoveryKey.parse(text + "0"))
        assertNull(RecoveryKey.parse("U" + text.drop(1)))
        assertNull(RecoveryKey.parse(""))
    }

    // ── vault ────────────────────────────────────────────────────────────────

    private fun sameKey(a: DataKey, b: DataKey) = assertArrayEquals(a.bytes(), b.bytes())

    @Test fun vaultOpensWithItsPassphraseAndItsRecoveryKeyToTheSameDataKey() {
        val c = Vault.create("my passphrase".toCharArray(), kdf = testKdf())
        sameKey(c.key, Vault.unlockWithPassphrase(c.header, "my passphrase".toCharArray()))
        sameKey(c.key, Vault.unlockWithRecoveryKey(c.header, c.recoveryKey!!))
    }

    @Test fun vaultRefusesAWrongPassphraseOrRecoveryKey() {
        val c = Vault.create("my passphrase".toCharArray(), kdf = testKdf())
        try { Vault.unlockWithPassphrase(c.header, "My passphrase".toCharArray()); fail() } catch (_: WrongSecretException) {}
        try { Vault.unlockWithRecoveryKey(c.header, RecoveryKey.format(RecoveryKey.generate())); fail() } catch (_: WrongSecretException) {}
        try { Vault.unlockWithRecoveryKey(c.header, "not a key"); fail() } catch (_: WrongSecretException) {}
    }

    @Test fun vaultWithoutARecoveryKeyHasNoRecoveryWrap() {
        val c = Vault.create("pw".toCharArray(), withRecoveryKey = false, kdf = testKdf())
        assertNull(c.recoveryKey)
        assertNull(c.header.recoveryWrap)
        try { Vault.unlockWithRecoveryKey(c.header, RecoveryKey.format(RecoveryKey.generate())); fail() } catch (_: WrongSecretException) {}
    }

    @Test fun changingThePassphraseKeepsTheDataKeyAndTheRecoveryKey() {
        val c = Vault.create("old".toCharArray(), kdf = testKdf())
        val h2 = Vault.changePassphrase(c.header, c.key, "new".toCharArray(), testKdf())
        assertNotEquals(c.header.kdf.salt, h2.kdf.salt)
        try { Vault.unlockWithPassphrase(h2, "old".toCharArray()); fail() } catch (_: WrongSecretException) {}
        sameKey(c.key, Vault.unlockWithPassphrase(h2, "new".toCharArray()))
        sameKey(c.key, Vault.unlockWithRecoveryKey(h2, c.recoveryKey!!))
    }

    @Test fun aWrapIsBoundToItsVault() {
        val c = Vault.create("pw".toCharArray(), kdf = testKdf())
        val moved = c.header.copy(vaultId = b64(Aead.randomBytes(16)))
        try { Vault.unlockWithPassphrase(moved, "pw".toCharArray()); fail() } catch (_: WrongSecretException) {}
        try { Vault.unlockWithRecoveryKey(moved, c.recoveryKey!!); fail() } catch (_: WrongSecretException) {}
    }

    @Test fun headerRoundTripsAndForeignTextIsNotAHeader() {
        val c = Vault.create("pw".toCharArray(), kdf = testKdf())
        val text = Vault.encode(c.header)
        assertEquals(c.header, Vault.decode(text))
        assertFalse("the header holds no key", text.contains(b64(c.key.bytes())))
        assertNull(Vault.decode("{}"))
        assertNull(Vault.decode("not json"))
        assertNull(Vault.decode(text.replace("amicorum-vault", "other-vault")))
    }

    @Test fun aDestroyedKeyCannotBeUsed() {
        val k = Vault.create("pw".toCharArray(), kdf = testKdf()).key
        k.destroy()
        try { k.bytes(); fail() } catch (_: IllegalStateException) {}
    }

    // ── file cipher ──────────────────────────────────────────────────────────

    @Test fun canonicalPathStripsSyncthingConflictInfixesOnly() {
        assertEquals("friends/ab12.json", FileCipher.canonicalPath("friends/ab12.sync-conflict-20261012-101500-ABCDEFG.json"))
        assertEquals("friend_index.json", FileCipher.canonicalPath("friend_index.sync-conflict-20261012-101500-ABCDEFG.json"))
        assertEquals("avatars/x.b64", FileCipher.canonicalPath("avatars/x.sync-conflict-20261012-101500.b64"))
        assertEquals("friends/ab12.json", FileCipher.canonicalPath("friends/ab12.json"))
    }

    @Test fun aFileOpensAtItsPathAndItsConflictCopiesButNotElsewhere() {
        val key = Vault.create("pw".toCharArray(), withRecoveryKey = false, kdf = testKdf()).key
        val stored = FileCipher.seal(key, "friends/a.json", """{"name":"Ada"}""")
        assertTrue(stored.startsWith(FileCipher.MAGIC))
        assertFalse(stored.contains("Ada"))
        assertEquals("""{"name":"Ada"}""", FileCipher.open(key, "friends/a.json", stored))
        assertEquals("""{"name":"Ada"}""", FileCipher.open(key, "friends/a.sync-conflict-20261012-101500-ABCDEFG.json", stored))
        assertEquals("""{"name":"Ada"}""", FileCipher.open(key, "friends/a.json", stored + "\n"))
        assertNull(FileCipher.open(key, "friends/b.json", stored))
        assertNull(FileCipher.open(key, "friends/a.json", """{"name":"Ada"}"""))
        assertNull(FileCipher.open(key, "friends/a.json", FileCipher.MAGIC + "%%%"))
        val other = Vault.create("pw".toCharArray(), withRecoveryKey = false, kdf = testKdf()).key
        assertNull(FileCipher.open(other, "friends/a.json", stored))
    }
}
