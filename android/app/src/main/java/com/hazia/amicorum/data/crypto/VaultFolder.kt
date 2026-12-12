package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import com.hazia.amicorum.data.FolderFs
import com.hazia.amicorum.data.FolderStatus

/**
 * The folder the data store works on: [inner] through an [EncryptingFolder] once a key is set,
 * and closed while none is (no vault yet, or one this phone cannot open). Closed, every data call
 * fails as NO_FOLDER_SELECTED, so the app behaves as it does before a folder is picked: nothing
 * of the user's is written, in plain text or at all, until the vault is open (SPEC R12).
 * [status] still describes the picked folder, so Settings can name it.
 */
class VaultFolder(private val inner: FolderFs) : FolderFs {
    @Volatile private var open: EncryptingFolder? = null
    @Volatile private var key: DataKey? = null

    val isOpen: Boolean get() = open != null

    fun openWith(key: DataKey) { this.key = key; open = EncryptingFolder(inner, key) }

    fun close() { open = null; key = null }

    /**
     * The text of a file of this folder's that was copied out of it (a backup picked for import):
     * [stored] opened as the file it was written as, [path]. Null when the vault is closed or the
     * file is not this vault's file at that path.
     */
    fun openCopy(path: String, stored: String): String? = key?.let { FileCipher.open(it, path, stored) }

    private fun data(): FolderFs = open ?: throw FolderException(FolderError.NO_FOLDER_SELECTED, "the vault is not open")

    override fun status(): FolderStatus = inner.status()
    override fun hasGrant(): Boolean = open != null && inner.hasGrant()
    override fun writeFile(path: String, data: String) = data().writeFile(path, data)
    override fun readFile(path: String): String = data().readFile(path)
    override fun readFiles(paths: List<String>): Map<String, String> = data().readFiles(paths)
    override fun deleteFile(path: String) = data().deleteFile(path)
    override fun readdir(path: String): List<String> = data().readdir(path)
}
