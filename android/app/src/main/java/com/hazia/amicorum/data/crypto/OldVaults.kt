package com.hazia.amicorum.data.crypto

import com.hazia.amicorum.data.CachedStore
import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import com.hazia.amicorum.data.FolderFs
import com.hazia.amicorum.data.logError
import com.hazia.amicorum.domain.isValidId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Another vault's header left in the folder (SPEC D-R44). Two phones that set up a vault in one
 * folder before either saw the other's leave two headers; the sync keeps one as the folder's and
 * the other as a conflict copy at [path]. Once that vault's files are brought in, the copy is
 * kept under a "merged" name: it still opens any file of that vault that arrives later.
 */
data class OldVault(val path: String, val header: VaultHeader)

/** What a bring-in did: the record ids it listed, per directory, and how many files it re-encrypted. */
data class Brought(val ids: Map<String, List<String>>, val files: Int)

/**
 * Finds other vaults' headers and files in the raw folder, and re-encrypts those files under the
 * folder's own key. Works below the encrypting layer, on ciphertext, and never deletes a file of
 * the data: a file it cannot open with either key is left as it was.
 */
internal class OldVaults(private val raw: FolderFs) {

    /** Other vaults' headers: conflict copies of the header and earlier merged copies. */
    fun list(current: VaultHeader): List<OldVault> {
        val names = try { raw.readdir("") } catch (e: FolderException) { return emptyList() }
        return names.filter(::isOldHeaderName).mapNotNull { name ->
            val header = try { Vault.decode(raw.readFile(name)) } catch (e: FolderException) { null }
            header?.takeIf { it.vaultId != current.vaultId }?.let { OldVault(name, it) }
        }
    }

    /**
     * Paths of files that are encrypted but do not open with [current]: another vault's, waiting
     * to be brought in. [skip] leaves out paths already known to open (the store's loaded records),
     * so a folder with nothing waiting costs a listing per directory.
     */
    fun waiting(current: DataKey, skip: (String) -> Boolean = { false }): List<String> {
        val out = ArrayList<String>()
        eachFile(DIRS, { !isAppFile(it) || skip(it) }) { path, stored -> if (FileCipher.isSealed(stored) && FileCipher.open(current, path, stored) == null) out += path }
        return out
    }

    /** The records that [old] opens and [current] does not, per directory: what [bringIn] would list. Reads only. */
    fun ids(old: DataKey, current: DataKey): Map<String, List<String>> {
        val ids = LinkedHashMap<String, MutableList<String>>()
        eachFile(INDEXES.keys.toList(), { false }) { path, stored ->
            val id = path.substringAfter('/').removeSuffix(".json")
            if (path.endsWith(".json") && isValidId(id) && FileCipher.isSealed(stored) &&
                FileCipher.open(current, path, stored) == null && FileCipher.open(old, path, stored) != null
            ) ids.getOrPut(path.substringBefore('/')) { ArrayList() } += id
        }
        return ids
    }

    /**
     * Re-encrypts under [current] every file that opens with [old] and not with [current], in
     * place: the path binding is the canonical path, so a conflict copy stays a conflict copy for
     * the scan to settle.
     *
     * Safe to stop at any point and run again, since a file already re-encrypted no longer opens
     * with [old]. The root's lists and settings go first; then the records' ids are added to the
     * lists, before any record is re-encrypted: a listed record that does not open yet is left out
     * of the load and still waits, where a re-encrypted one missing from its list would be lost
     * from view with nothing left waiting.
     */
    fun bringIn(old: DataKey, current: DataKey): Brought {
        var files = 0
        fun reseal(path: String, stored: String) {
            if (!FileCipher.isSealed(stored) || FileCipher.open(current, path, stored) != null) return
            val text = FileCipher.open(old, path, stored) ?: return
            raw.writeFile(path, FileCipher.seal(current, path, text))
            files++
        }
        eachFile(listOf(""), { false }, ::reseal)

        val brought = ids(old, current)
        for ((dir, ids) in brought) addToIndex(INDEXES.getValue(dir), ids, current)

        eachFile(DIRS.filter { it.isNotEmpty() }, { false }, ::reseal)
        return Brought(brought, files)
    }

    /**
     * Keeps [old]'s header under the merged name and removes its conflict copies, so the sync
     * stops offering it as a conflict while the header still opens late arrivals.
     */
    fun markBroughtIn(old: List<OldVault>) {
        for ((vaultId, copies) in old.groupBy { it.header.vaultId }) {
            val keep = mergedName(vaultId)
            if (copies.none { it.path == keep }) raw.writeFile(keep, Vault.encode(copies.first().header))
            for (c in copies) if (c.path != keep) try { raw.deleteFile(c.path) } catch (e: FolderException) { logError("could not remove ${c.path}", e) }
        }
    }

    private fun addToIndex(index: String, ids: List<String>, key: DataKey) {
        val stored = try { raw.readFile(index) } catch (e: FolderException) {
            if (e.code != FolderError.NOT_FOUND) throw e
            null
        }
        val existing = stored?.let { FileCipher.open(key, index, it) }?.let { text ->
            try { Json.parseToJsonElement(text).jsonArray.mapNotNull { e -> e.jsonPrimitive.content.takeIf { e.jsonPrimitive.isString } } } catch (e: Exception) { null }
        }
        // An index that exists but does not read is rebuilt by the next load from its directory.
        if (stored != null && existing == null) return
        val merged = ((existing ?: emptyList()) + ids).distinct()
        raw.writeFile(index, FileCipher.seal(key, index, JsonArray(merged.map(::JsonPrimitive)).toString()))
    }

    /**
     * Hands [action] each data file of [dirs] with its stored text, read in batches as the store
     * reads (avatars make a directory large).
     */
    private fun eachFile(dirs: List<String>, skip: (String) -> Boolean, action: (path: String, stored: String) -> Unit) {
        for (dir in dirs) {
            val names = try { raw.readdir(dir) } catch (e: FolderException) { continue }
            val paths = names.filter { it.endsWith(".json") || it.endsWith(".b64") }
                .filterNot { dir.isEmpty() && (isOldHeaderName(it) || it == Vault.HEADER_PATH) }
                .map { if (dir.isEmpty()) it else "$dir/$it" }
                .filterNot(skip)
            for (chunk in paths.chunked(CachedStore.READ_BATCH)) {
                val texts = try { raw.readFiles(chunk) } catch (e: FolderException) { logError("could not read $dir/", e); continue }
                for (p in chunk) texts[p]?.let { action(p, it) }
            }
        }
    }

    companion object {
        private const val MERGED_PREFIX = "amicorum-vault.merged-"
        private val DIRS = listOf("", "friends", "tags", "groups", "avatars")
        private val INDEXES = mapOf("friends" to "friend_index.json", "tags" to "tag_index.json", "groups" to "group_index.json")

        fun mergedName(vaultId: String) = MERGED_PREFIX + vaultId.filter { it.isLetterOrDigit() }.take(16) + ".json"

        private val ROOT_FILES = INDEXES.values + listOf("settings.json", "fm_group_index.json")

        /**
         * A file the app reads, or a sync-conflict copy of one: a list or settings at the root, or
         * a record or avatar under a valid id. A copy made under another name (".. - Copy.json")
         * opens with no key, its path binding being the original's, so it is not waiting for one.
         */
        fun isAppFile(path: String): Boolean {
            val canonical = FileCipher.canonicalPath(path)
            val dir = canonical.substringBefore('/', "")
            if (dir.isEmpty()) return canonical in ROOT_FILES
            val name = canonical.substringAfter('/')
            val ext = if (dir == "avatars") ".b64" else ".json"
            return name.endsWith(ext) && isValidId(name.removeSuffix(ext))
        }

        fun isOldHeaderName(name: String) =
            (name != Vault.HEADER_PATH && FileCipher.canonicalPath(name) == Vault.HEADER_PATH) ||
                (name.startsWith(MERGED_PREFIX) && name.endsWith(".json"))
    }
}
