package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.FolderFs
import com.hazia.amicorum.data.StorageTest

/**
 * Every storage and conflict-scan test again, with the store on an [EncryptingFolder]: files are
 * put on the fake disk encrypted and read back decrypted, so load, adoption, avatar sidecars and
 * each conflict treatment (conflict copies included) are shown to work unchanged on ciphertext.
 */
class EncryptedStorageTest : StorageTest() {
    private val key = Vault.create("pw".toCharArray(), withRecoveryKey = false, kdf = testKdf()).key

    override fun folder(disk: FakeFolder): FolderFs = EncryptingFolder(disk, key)

    override fun stored(path: String, text: String): String = FileCipher.seal(key, path, text)

    override fun readStored(path: String, onDisk: String): String =
        checkNotNull(FileCipher.open(key, path, onDisk)) { "$path on disk is not this key's ciphertext" }

    private val otherKey = Vault.create("other".toCharArray(), withRecoveryKey = false, kdf = testKdf()).key

    override fun sealedByAnotherVault(path: String, text: String): String = FileCipher.seal(otherKey, path, text)
}
