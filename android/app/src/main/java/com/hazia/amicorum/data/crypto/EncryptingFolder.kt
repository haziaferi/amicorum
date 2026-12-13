package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import com.hazia.amicorum.data.FolderFs
import com.hazia.amicorum.data.FolderStatus
import com.hazia.amicorum.data.logError
import java.security.GeneralSecurityException

/**
 * How one file's text is stored: "amicorum-enc-1:" + Base64(Aead.seal(data key, UTF-8 text,
 * "amicorum/v1/file/" + canonical path)). Binding the path stops a file's content being moved
 * into another file (one person's record passed off as another's). The binding uses the
 * canonical path, so a Syncthing conflict copy ("x.sync-conflict-<date>-<time>-<device>.json")
 * still opens as the "x.json" it is a copy of.
 */
internal object FileCipher {
    const val MAGIC = "amicorum-enc-1:"

    private val CONFLICT_RE = Regex("(.+)\\.sync-conflict-\\d{8}-\\d{6}(?:-[A-Za-z0-9]+)?\\.([^./]+)", RegexOption.IGNORE_CASE)

    fun canonicalPath(path: String): String {
        val slash = path.lastIndexOf('/')
        val name = path.substring(slash + 1)
        val m = CONFLICT_RE.matchEntire(name) ?: return path
        return path.substring(0, slash + 1) + m.groupValues[1] + "." + m.groupValues[2]
    }

    /** True when [stored] is some key's ciphertext, whichever key. */
    fun isSealed(stored: String): Boolean = stored.trimStart().startsWith(MAGIC)

    private fun aad(path: String) = "amicorum/v1/file/${canonicalPath(path)}".toByteArray(Charsets.UTF_8)

    fun seal(key: DataKey, path: String, text: String): String =
        MAGIC + b64(Aead.seal(key.bytes(), text.toByteArray(Charsets.UTF_8), aad(path)))

    /** The text, or null when [stored] is not this key's ciphertext for this path (plain text included). */
    fun open(key: DataKey, path: String, stored: String): String? {
        val body = stored.trimEnd()
        if (!body.startsWith(MAGIC)) return null
        val sealed = unb64(body.substring(MAGIC.length)) ?: return null
        return try {
            String(Aead.open(key.bytes(), sealed, aad(path)), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        }
    }
}

/**
 * The sync folder with every file encrypted under [key]. Everything above it (the cache, the
 * write queue, the conflict scan, backups) keeps working on plain text; everything below it
 * (SafFolder's atomic replace, Syncthing) only ever sees ciphertext.
 *
 * A file that does not open is treated as unreadable, never as plain data: a plain-text file
 * dropped into the folder by someone else is not taken in. The vault header is the one plain
 * file; it is read and written through [inner] by Vault code only, and hidden from listings.
 */
class EncryptingFolder(private val inner: FolderFs, private val key: DataKey) : FolderFs {
    override fun status(): FolderStatus = inner.status()

    override fun hasGrant(): Boolean = inner.hasGrant()

    override fun writeFile(path: String, data: String) {
        if (isHeader(path)) throw FolderException(FolderError.WRITE_FAILED, "$path is the vault header")
        inner.writeFile(path, FileCipher.seal(key, path, data))
    }

    override fun readFile(path: String): String {
        if (isHeader(path)) throw FolderException(FolderError.READ_FAILED, "$path is the vault header")
        val stored = inner.readFile(path)
        return FileCipher.open(key, path, stored)
            ?: throw FolderException(
                if (FileCipher.isSealed(stored)) FolderError.OTHER_KEY else FolderError.READ_FAILED,
                "$path does not open with this vault's key",
            )
    }

    override fun readFiles(paths: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((path, stored) in inner.readFiles(paths.filterNot(::isHeader))) {
            val text = FileCipher.open(key, path, stored)
            if (text != null) out[path] = text else logError("$path does not open with this vault's key")
        }
        return out
    }

    override fun deleteFile(path: String) {
        if (isHeader(path)) throw FolderException(FolderError.WRITE_FAILED, "$path is the vault header")
        inner.deleteFile(path)
    }

    override fun readdir(path: String): List<String> {
        val names = inner.readdir(path)
        return if (path.isEmpty() || path == "/") names.filterNot(::isHeader) else names
    }

    private fun isHeader(path: String) = FileCipher.canonicalPath(path.removePrefix("/")) == Vault.HEADER_PATH
}
