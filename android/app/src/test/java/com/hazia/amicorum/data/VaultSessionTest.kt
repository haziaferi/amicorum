package com.hazia.amicorum.data

import com.hazia.amicorum.data.crypto.DeviceKeyFile
import com.hazia.amicorum.data.crypto.FakeDeviceWrap
import com.hazia.amicorum.data.crypto.FileCipher
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.Vault
import com.hazia.amicorum.data.crypto.VaultFolder
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.testKdf
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.Keys
import com.hazia.amicorum.domain.Tag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The app's storage with the vault in front of it: nothing reaches the folder until setup is checked, and then only ciphertext. */
class VaultSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val disk = FakeFolder()

    /** A phone: its device-key file and its Keystore. Pass the same one to start that phone again. */
    private inner class Phone(val keyFile: java.io.File = tmp.newFolder().resolve("k.json"), val wrap: FakeDeviceWrap = FakeDeviceWrap())

    /** One start of the app on [phone], as AppContainer wires it. */
    private inner class Install(
        val phone: Phone = Phone(),
        io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
        raw: FolderFs = disk,
    ) {
        val folder = VaultFolder(raw)
        val store = CachedStore(folder)
        val records = Records(store).also { it.effects = effects }
        val session = SyncSession(store, records, Conflicts(store, records), folderChanged = { vault.refresh() }, holdsUnopenedData = { vault.holdsUnopenedData })
        val vault = VaultSession(folder, KeyVault(raw, DeviceKeyFile(phone.keyFile, phone.wrap)) { testKdf() }, records, io)
        val backup = Backup(store, records, folder::openCopy) { "t1" }

        suspend fun coldStart() { vault.refresh(); session.start() }

        suspend fun setUp(): String {
            val pending = vault.prepare("blue kettle moss river".toCharArray())
            vault.commit(pending, pending.recoveryKey)
            store.flushWrites()
            return pending.recoveryKey
        }
    }

    /** How many times reminders were rebuilt; a rebuild from an empty cache cancels every alarm. */
    private var reschedules = 0
    private var pushes = 0
    /** What the widgets were told at each push, read as WidgetPusher reads it, once [watch] is set. */
    private val seen = ArrayList<Closed?>()
    private var watch: (() -> Closed?)? = null
    private val effects = object : DataEffects {
        override fun pushWidgets() { pushes++; watch?.let { seen += it() } }
        override fun rescheduleReminders() { reschedules++ }
    }

    private fun plainTextOnDisk(): List<String> = disk.disk.filter { (path, text) -> path != Vault.HEADER_PATH && !text.startsWith(FileCipher.MAGIC) }.keys.toList()

    /**
     * Counts calls that overlap. On a real folder an overlap is a listing in the middle of a
     * write's swap, which takes the write's ".bak" for a crashed one (SafFolder.recoverInterrupted).
     */
    private class OneAtATime(private val inner: FolderFs) : FolderFs by inner {
        private val busy = java.util.concurrent.atomic.AtomicInteger()
        val overlaps = java.util.concurrent.atomic.AtomicInteger()
        private fun <T> one(block: () -> T): T {
            if (busy.incrementAndGet() > 1) overlaps.incrementAndGet()
            try { Thread.sleep(2); return block() } finally { busy.decrementAndGet() }
        }
        override fun writeFile(path: String, data: String) = one { inner.writeFile(path, data) }
        override fun readFile(path: String) = one { inner.readFile(path) }
        override fun readFiles(paths: List<String>) = one { inner.readFiles(paths) }
        override fun deleteFile(path: String) = one { inner.deleteFile(path) }
        override fun readdir(path: String) = one { inner.readdir(path) }
    }

    @Test fun lookingForAnotherVaultNeverOverlapsTheStoresOwnWrites() = runBlocking {
        val raw = OneAtATime(disk)
        val phone = Install(io = Dispatchers.IO, raw = raw)
        phone.coldStart()
        phone.setUp()
        // Another vault's header, so each look lists every directory.
        disk.disk["amicorum-vault.sync-conflict-20261213-120000-Q7NWPH2.json"] =
            Vault.encode(Vault.create("other phone".toCharArray(), withRecoveryKey = false, kdf = testKdf()).header)
        raw.overlaps.set(0)
        val looks = launch(Dispatchers.IO) { repeat(20) { phone.vault.checkOldVaults() } }
        repeat(30) { phone.records.saveFriend(Friend(id = "f$it", name = "F $it")) }
        looks.join()
        phone.store.flushWrites()
        assertEquals("folder calls that overlapped", 0, raw.overlaps.get())
    }

    /** Runs [then] once, right after the first write of [path]. */
    private class AfterWriteOf(private val inner: FolderFs, private val path: String) : FolderFs by inner {
        var then: (() -> Unit)? = null
        override fun writeFile(path: String, data: String) {
            inner.writeFile(path, data)
            if (path == this.path) then?.also { then = null }?.invoke()
        }
    }

    @Test fun aSaveDuringABringInKeepsTheBroughtPeopleListed() = runBlocking {
        val raw = AfterWriteOf(disk, "friend_index.json")
        val phone = Install(raw = raw)
        phone.coldStart()
        phone.setUp()
        val other = Vault.create("other phone".toCharArray(), withRecoveryKey = false, kdf = testKdf())
        disk.disk["amicorum-vault.sync-conflict-20261213-120000-Q7NWPH2.json"] = Vault.encode(other.header)
        disk.disk["friends/ana.json"] = FileCipher.seal(other.key, "friends/ana.json", """{"id":"ana","name":"Ana"}""")
        assertTrue(phone.vault.checkOldVaults())
        // The owner saves someone just as the bring-in has written the list: that save queues the
        // cached list, which does not have Ana yet.
        raw.then = { phone.records.saveFriend(Friend(id = "cara", name = "Cara")) }
        assertEquals(1, phone.vault.bringInOldVault("other phone", isRecoveryKey = false))
        phone.store.flushWrites()
        assertEquals(setOf("Ana", "Cara"), phone.records.listFriends().map { it.name }.toSet())
        // And on disk, as the next start reads it.
        val again = Install(phone.phone)
        again.coldStart()
        assertEquals(setOf("Ana", "Cara"), again.records.listFriends().map { it.name }.toSet())
    }

    /** Fails every write of [path] while [failing]. */
    private class FailingWritesOf(private val inner: FolderFs, private val path: String) : FolderFs by inner {
        var failing = false
        override fun writeFile(path: String, data: String) {
            if (failing && path == this.path) throw FolderException(FolderError.WRITE_FAILED)
            inner.writeFile(path, data)
        }
    }

    @Test fun aBringInFromTheBannerThatStopsPartWayKeepsWhatMovedListed() = runBlocking {
        val raw = FailingWritesOf(disk, "friends/bo.json")
        val phone = Install(raw = raw)
        phone.coldStart()
        phone.setUp()
        val other = Vault.create("other phone".toCharArray(), withRecoveryKey = false, kdf = testKdf())
        disk.disk["amicorum-vault.sync-conflict-20261213-120000-Q7NWPH2.json"] = Vault.encode(other.header)
        for (id in listOf("ana", "bo")) disk.disk["friends/$id.json"] = FileCipher.seal(other.key, "friends/$id.json", """{"id":"$id","name":"${id.replaceFirstChar(Char::uppercase)}"}""")
        assertTrue(phone.vault.checkOldVaults())
        raw.failing = true
        assertThrows(FolderException::class.java) { runBlocking { phone.vault.bringInOldVault("other phone", isRecoveryKey = false) } }
        raw.failing = false
        // Ana moved before the failure and shows; the owner's next save writes the cached list.
        assertEquals(setOf("Ana"), phone.records.listFriends().map { it.name }.toSet())
        phone.records.saveFriend(Friend(id = "cara", name = "Cara"))
        phone.store.flushWrites()

        val again = Install(phone.phone)
        again.coldStart()
        assertEquals(setOf("Ana", "Cara"), again.records.listFriends().map { it.name }.toSet())
        assertTrue("Bo still waits", again.vault.checkOldVaults())
        assertEquals(1, again.vault.bringInOldVault("other phone", isRecoveryKey = false))
        assertEquals(setOf("Ana", "Bo", "Cara"), again.records.listFriends().map { it.name }.toSet())
    }

    @Test fun startersMadeTwiceStayWhileAListedPersonDoesNotOpen() = runBlocking {
        val phone = Install()
        phone.coldStart()
        phone.setUp()
        phone.records.saveTag(Tag(id = "famnew", name = "Family"))
        phone.records.saveTag(Tag(id = "famold", name = "Family"))
        // Zed is listed and his file does not open yet: he may be the one using either tag.
        phone.store.write(Keys.FRIEND_INDEX, JsonArray(listOf(JsonPrimitive("zed"))))
        val family = phone.records.listTags().count { it.name == "Family" } // setup's own starter too
        assertEquals(0, phone.records.dropDuplicateTags(setOf("famold")))
        assertEquals(family, phone.records.listTags().count { it.name == "Family" })
    }

    @Test fun beforeSetupNothingIsWrittenAndAfterItEverythingIsEncrypted() = runBlocking {
        val phone = Install()
        phone.coldStart()
        assertEquals(VaultState.NeedsSetup, phone.vault.state.value)
        phone.records.saveFriend(Friend(id = "ana1", name = "Ana Secret"))
        phone.store.flushWrites()
        assertTrue("written before setup: ${disk.disk.keys}", disk.disk.isEmpty())

        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        assertTrue(disk.disk.isEmpty())
        phone.vault.commit(pending, pending.recoveryKey)
        phone.store.flushWrites()

        assertTrue(phone.vault.state.value is VaultState.Unlocked)
        assertTrue(disk.disk.keys.any { it.startsWith("friends/") })
        assertEquals(emptyList<String>(), plainTextOnDisk())
        assertFalse(disk.disk.values.any { "Ana Secret" in it })
    }

    @Test fun aFreshInstallPicksAFolderThenSetsUpAndTheFolderGetsEverything() = runBlocking {
        disk.picked = false
        val phone = Install()
        phone.coldStart()
        assertEquals(3, phone.records.listTags().size)   // the starter tags, in memory
        disk.picked = true
        phone.session.adoptPick { PendingGrant(FolderStatus(true, "new")) }
        assertEquals(VaultState.NeedsSetup, phone.vault.state.value)
        assertTrue(disk.disk.isEmpty())
        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        phone.vault.commit(pending, pending.recoveryKey)
        phone.store.flushWrites()
        val files = disk.disk.keys
        assertTrue("$files", "tag_index.json" in files && files.count { it.startsWith("tags/") } == 3)
        assertEquals(emptyList<String>(), plainTextOnDisk())
    }

    @Test fun aSecondPhoneUnlocksWithThePassphraseAndSeesTheData() = runBlocking {
        val first = Install()
        first.coldStart()
        first.records.saveFriend(Friend(id = "ana1", name = "Ana"))
        val pending = first.vault.prepare("blue kettle moss river".toCharArray())
        first.vault.commit(pending, pending.recoveryKey)
        first.store.flushWrites()

        val second = Install()
        second.coldStart()
        val locked = second.vault.state.value as VaultState.NeedsSecret
        assertTrue(second.records.activeFriends().isEmpty())
        second.vault.unlockWithPassphrase(locked.header, "blue kettle moss river".toCharArray())
        assertEquals(listOf("Ana"), second.records.activeFriends().map { it.name })
        assertTrue(second.vault.refresh() is VaultState.Unlocked)   // and does not ask again
        assertTrue(Install().vault.refresh() is VaultState.NeedsSecret) // a third phone still has to
    }

    @Test fun pickingAFolderChecksItsVault() = runBlocking {
        val phone = Install()
        phone.coldStart()
        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        phone.vault.commit(pending, pending.recoveryKey)
        assertTrue(phone.folder.isOpen)
        // The same folder picked again keeps its vault open; a folder with plain data closes it.
        phone.session.adoptPick { PendingGrant(FolderStatus(true, "same"), keep = {}, revert = {}) }
        assertTrue(phone.folder.isOpen)
        disk.disk.clear(); disk.disk["friend_index.json"] = "[]"
        phone.session.adoptPick { PendingGrant(FolderStatus(true, "plain"), keep = {}, revert = {}) }
        assertEquals(VaultState.PlainData, phone.vault.state.value)
        assertFalse(phone.folder.isOpen)
        assertEquals("[]", disk.disk["friend_index.json"])   // nothing written over it
    }

    // ── gaps found in review ────────────────────────────────────

    @Test fun tryAgainAfterAnUnreadableStartLoadsTheFolderBeforeAnythingIsSaved() = runBlocking {
        val phone = Install()
        phone.coldStart()
        phone.records.saveFriend(Friend(id = "ana1", name = "Ana"))
        phone.records.saveFriend(Friend(id = "ben1", name = "Ben"))
        phone.setUp()

        // The same phone starts while the folder cannot be read, then it comes back.
        disk.rootGone = true
        val again = Install(phone.phone)
        again.coldStart()
        assertTrue(again.vault.state.value is VaultState.Unavailable)
        disk.rootGone = false
        assertTrue(again.vault.retry() is VaultState.Unlocked)
        assertEquals(setOf("Ana", "Ben"), again.records.activeFriends().map { it.name }.toSet())

        again.records.saveFriend(Friend(id = "cy1", name = "Cy"))
        again.store.flushWrites()
        val later = Install(phone.phone)
        later.coldStart()
        assertEquals(setOf("Ana", "Ben", "Cy"), later.records.activeFriends().map { it.name }.toSet())
    }

    @Test fun aVaultThisPhoneHasNotOpenedLeavesRemindersAndTheCacheAlone() = runBlocking {
        Install().apply { coldStart(); records.saveFriend(Friend(id = "ana1", name = "Ana")); setUp() }
        val other = Install()
        reschedules = 0
        other.coldStart()
        assertTrue(other.vault.state.value is VaultState.NeedsSecret)
        assertEquals("cold start rebuilt reminders from an empty folder", 0, reschedules)
        assertEquals(RefreshResult.Skipped, other.session.refreshFromDisk())
        assertEquals(0, reschedules)
        other.session.resumed() // opening the app to unlock it resumes it first
        assertEquals("a resume rebuilt reminders from an empty folder", 0, reschedules)
    }

    // SPEC R45: a phone that cannot open the folder's data repaints the widgets (to say why) at
    // cold start, and leaves the reminders as they were.
    @Test fun aClosedVaultSaysWhyOnTheWidgetsAtColdStart() = runBlocking {
        Install().apply { coldStart(); records.saveFriend(Friend(id = "ana1", name = "Ana")); setUp() }
        val other = Install()
        reschedules = 0; pushes = 0
        watch = { other.vault.closed }
        other.coldStart()
        assertEquals(Closed.LOCKED, other.vault.closed)
        assertEquals("widgets told it is locked", Closed.LOCKED, seen.last())
        assertEquals(0, reschedules)

        disk.disk[Vault.HEADER_PATH] = "{}" // a header this version does not know
        val third = Install()
        watch = { third.vault.closed }
        third.coldStart()
        assertEquals(Closed.FOLDER, third.vault.closed)
        assertEquals(Closed.FOLDER, seen.last())
    }

    // R45: the unlock's own push must read the vault as open, or the widgets stay "locked".
    @Test fun theWidgetsNameEveryoneOnceTheVaultIsUnlocked() = runBlocking {
        Install().apply { coldStart(); records.saveFriend(Friend(id = "ana1", name = "Ana")); setUp() }
        val other = Install()
        other.coldStart()
        val header = (other.vault.state.value as VaultState.NeedsSecret).header
        watch = { other.vault.closed }
        other.vault.unlockWithPassphrase(header, "blue kettle moss river".toCharArray())
        assertEquals(null, seen.last())
        assertEquals(setOf("Ana"), other.records.listFriends().map { it.name }.toSet())
    }

    // R45: a look at the folder that finds the vault shut repaints the widgets, not only cold start.
    @Test fun aRefreshThatFindsTheVaultShutRepaintsTheWidgets() = runBlocking {
        Install().apply { coldStart(); setUp() }
        val other = Install()
        watch = { other.vault.closed }
        other.vault.refresh()
        assertEquals(listOf(Closed.LOCKED), seen)
    }

    // R45: a failure reading the vault reads as a folder problem, never as no folder, where a
    // press would find no one and be lost without a word.
    @Test fun aVaultThatCannotBeReadIsShutNotAbsent() = runBlocking {
        Install().apply { coldStart(); setUp() }
        val failing = object : FolderFs by disk {
            override fun readFile(path: String): String =
                if (path == Vault.HEADER_PATH) throw IllegalStateException("provider fault") else disk.readFile(path)
        }
        val other = Install(raw = failing)
        other.coldStart()
        assertTrue(other.vault.state.value is VaultState.Unavailable)
        assertEquals(Closed.FOLDER, other.vault.closed)
    }

    @Test fun aFailedLoadAfterUnlockLeavesTheStoreReadOnly() = runBlocking {
        Install().apply { coldStart(); records.saveFriend(Friend(id = "ana1", name = "Ana")); setUp() }
        val other = Install()
        other.coldStart()
        val header = (other.vault.state.value as VaultState.NeedsSecret).header
        disk.readFileFaults["friend_index.json"] = FolderError.READ_FAILED
        other.vault.unlockWithPassphrase(header, "blue kettle moss river".toCharArray())
        assertTrue(other.vault.state.value is VaultState.Unlocked)
        assertTrue("its pre-unlock cache could be written over the index", other.store.writesBlocked)
    }

    @Test fun closingTheSheetDuringCheckAndFinishStillOpensTheVault() = runBlocking {
        val phone = Install(io = Dispatchers.IO)
        phone.coldStart()
        val pending = phone.vault.prepare("blue kettle moss river".toCharArray())
        val writing = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        disk.beforeWrite = { path -> if (path == Vault.HEADER_PATH) { writing.countDown(); release.await() } }
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { phone.vault.commit(pending, pending.recoveryKey) }
        assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()          // the sheet leaves the screen
        pending.discard()     // and its close() discards the setup
        release.countDown()
        job.join()
        disk.beforeWrite = {}
        phone.store.flushWrites()

        assertTrue(phone.vault.state.value is VaultState.Unlocked)
        assertEquals(3, disk.disk.keys.count { it.startsWith("tags/") })
        assertEquals(emptyList<String>(), plainTextOnDisk())
        assertTrue(Install(phone.phone).vault.refresh() is VaultState.Unlocked)
    }

    @Test fun anEncryptedBackupImportsUnderItsNameOrACopySuffix() = runBlocking {
        val phone = Install()
        phone.coldStart()
        phone.records.saveFriend(Friend(id = "ana1", name = "Ana"))
        phone.setUp()
        val saved = phone.backup.export() as ExportResult.Saved
        val stored = disk.disk.getValue("backups/${saved.fileName}")
        assertTrue(stored.startsWith(FileCipher.MAGIC))

        assertTrue(phone.backup.parse(stored, saved.fileName) is ImportCheck.Ready)
        assertTrue(phone.backup.parse(stored, saved.fileName.replace(".json", " (1).json")) is ImportCheck.Ready)
        assertEquals(ImportCheck.Encrypted, phone.backup.parse(stored, "other.json"))
        assertEquals(ImportCheck.Encrypted, phone.backup.parse(stored, null))
        assertEquals(ImportCheck.Encrypted, Install().backup.parse(stored, saved.fileName))   // locked
    }

    /** R49: the way in for forgetmenot's people is its plain backup, imported into a set-up vault. */
    @Test fun aForgetmenotBackupImportsIntoTheVaultEncrypted() = runBlocking {
        val phone = Install()
        phone.coldStart()
        phone.setUp()
        val ana = """{"id":"ana1","name":"Ana","tags":[],"cadenceDays":30,"contacts":[{"id":"c1","date":"2026-11-02T12:00:00.000Z","kind":"call"}],""" +
            """"notes":[{"id":"n1","date":"2026-11-03T09:00:00.000Z","text":"Moved to Porto"}],"dates":[],"gifts":[],"updatedAt":1}"""
        val plain = kotlinx.serialization.json.JsonObject(mapOf(
            "version" to JsonPrimitive(1),
            Keys.FRIEND_INDEX to JsonPrimitive("""["ana1"]"""),
            Keys.FRIEND_PREFIX + "ana1" to JsonPrimitive(ana),
        )).toString()

        val check = phone.backup.parse(plain, "forgetmenot-backup-2026-12-14-a1b2.json")
        assertTrue(check is ImportCheck.Ready)
        phone.backup.apply((check as ImportCheck.Ready).data)
        phone.store.flushWrites()

        val f = phone.records.getFriend("ana1")!!
        assertEquals("Ana", f.name)
        assertEquals(listOf("Moved to Porto"), f.notes.map { it.text })
        assertEquals("call", f.contacts.single().kind)
        assertEquals("nothing of the backup is left in plain text", emptyList<String>(), plainTextOnDisk())
    }
}
