package com.hazia.amicorum.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.hazia.amicorum.data.CachedStore
import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.FolderError
import com.hazia.amicorum.data.FolderException
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.data.VaultSession
import com.hazia.amicorum.data.crypto.DataKey
import com.hazia.amicorum.data.crypto.DeviceKeyFile
import com.hazia.amicorum.data.crypto.FakeDeviceWrap
import com.hazia.amicorum.data.crypto.FileCipher
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.Vault
import com.hazia.amicorum.data.crypto.VaultFolder
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.testKdf
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.Tag
import com.hazia.amicorum.lock.AppLockGate
import com.hazia.amicorum.lock.FakeAuthenticator
import com.hazia.amicorum.ui.sheets.Toaster
import com.hazia.amicorum.ui.sheets.setThemed
import com.hazia.amicorum.ui.sheets.settle
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The vault steps driven through their sheets (docs/setup-flow-2026-12-11.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultStepsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val tmp = TemporaryFolder()

    private val disk = FakeFolder()
    private lateinit var records: Records
    private fun session(): VaultSession {
        val folder = VaultFolder(disk)
        records = Records(CachedStore(folder)).also { it.seedIfEmpty() }   // the starter tags, in memory as at cold start
        return VaultSession(folder, KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("k.json"), FakeDeviceWrap())) { testKdf() }, records, Dispatchers.Unconfined)
    }

    /**
     * Settles, then lets a look at the folder that the frame started finish before settling again:
     * the look runs on the store's folder thread, and a flush queues behind it there.
     */
    private fun settleFolder() {
        compose.settle()
        runBlocking { records.store.flushWrites() }
        compose.settle()
    }

    private fun show(vault: VaultSession) {
        runBlocking { vault.refresh() }
        compose.setThemed {
            val state by vault.state.collectAsState()
            var open by remember { mutableStateOf(true) }
            VaultSteps(vault, state, open, onClosed = { open = false }, chooseFolder = {})
        }
        compose.settle()
    }

    private fun shownKey(): String {
        val desc = compose.onNodeWithTag("vault-recovery-key").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        return desc.removePrefix("Recovery key: ").filter { it.isLetterOrDigit() }
    }

    /** Answers the first question: no other device uses this folder. */
    private fun startNew() {
        compose.onNodeWithTag("vault-first-device").performClick()
        compose.settle()
    }

    private fun choosePassphrase(p: String) {
        compose.onNodeWithTag("vault-passphrase").performTextInput(p)
        compose.onNodeWithTag("vault-passphrase-repeat").performTextInput(p)
        compose.onNodeWithText("Continue").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTagExists("vault-recovery-key") }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagExists(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    @Test fun setupWritesTheVaultOnlyWhenTheSavedKeyMatches() {
        val vault = session()
        show(vault)
        startNew()
        compose.onNodeWithTag("vault-passphrase").performTextInput("short one")
        compose.onNodeWithText("Use at least 15 characters — 9 so far. A few words with spaces work well.").assertExists()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithTag("vault-passphrase").performTextClearance()

        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        assertEquals(32, key.length)
        assertTrue(disk.disk.isEmpty())

        compose.onNodeWithTag("vault-key-continue").performClick()
        compose.settle()
        compose.onNodeWithTag("vault-check-field").performTextInput("0000 0000 0000 0000 0000 0000 0000 0000")
        compose.onNodeWithTag("vault-check").performClick()
        compose.settle()
        compose.onNodeWithText("That isn’t the key shown on the last step. Check your saved copy, or go back and copy it again.").assertExists()
        assertTrue(disk.disk.isEmpty())

        compose.onNodeWithTag("vault-check-field").performTextClearance()
        compose.onNodeWithTag("vault-check-field").performTextInput(key.lowercase())
        compose.onNodeWithTag("vault-check").assertIsEnabled().performClick()
        compose.waitUntil(5000) { vault.state.value is VaultState.Unlocked }
        assertTrue(Vault.HEADER_PATH in disk.disk)
        // The sheet leaves the screen at Unlocked; the data made before setup still reaches the folder.
        compose.settle()
        runBlocking { records.store.flushWrites() }
        assertEquals("${disk.disk.keys}", 3, disk.disk.keys.count { it.startsWith("tags/") })
    }

    @Test fun thePassphraseFieldTakesFocusOnlyOnceTheSheetHasSlidIn() {
        // Focused mid-slide, a password manager's popup lands where the field was: off screen.
        val vault = session()
        runBlocking { vault.refresh() }
        compose.mainClock.autoAdvance = false
        compose.setThemed {
            val state by vault.state.collectAsState()
            VaultSteps(vault, state, open = true, onClosed = {}, chooseFolder = {})
        }
        compose.mainClock.advanceTimeBy(1000)
        compose.onNodeWithTag("vault-first-device").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("vault-passphrase").assertIsNotFocused()
        compose.mainClock.advanceTimeBy(1000)
        compose.onNodeWithTag("vault-passphrase").assertIsFocused()
    }

    // A key copied and then abandoned (the sheet closed) opens nothing and is not left on the clipboard.
    @Test fun closingTheStepsTakesACopiedKeyOffTheClipboard() {
        show(session())
        startNew()
        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        compose.onNodeWithTag("vault-copy").performClick()
        val cm = org.robolectric.RuntimeEnvironment.getApplication().getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(key, cm.primaryClip!!.getItemAt(0).text.toString().filter { it.isLetterOrDigit() })
        compose.onNodeWithContentDescription("Close").performClick()
        compose.settle()
        assertTrue(cm.primaryClip == null || cm.primaryClip!!.itemCount == 0 || cm.primaryClip!!.getItemAt(0).text.isNullOrEmpty())
    }

    private fun clipText(): String? = org.robolectric.RuntimeEnvironment.getApplication()
        .getSystemService(android.content.ClipboardManager::class.java).primaryClip
        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.takeIf { it.isNotEmpty() }

    // The app lock takes home, and the steps with it, off the screen, often while the owner is
    // in a password manager pasting the key: the setup and the copy are both still there after,
    // and the saved key finishes it.
    @Test fun aSetupInProgressOutlastsTheStepsLeavingTheScreen() {
        val vault = session()
        runBlocking { vault.refresh() }
        var shown by mutableStateOf(true)
        compose.setThemed {
            val state by vault.state.collectAsState()
            if (shown) VaultSteps(vault, state, true, onClosed = {}, chooseFolder = {})
        }
        compose.settle()
        startNew()
        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        compose.onNodeWithTag("vault-copy").performClick()
        shown = false
        compose.settle()
        assertTrue(clipText() != null)
        shown = true
        compose.settle()
        assertEquals(key, shownKey())
        compose.onNodeWithTag("vault-key-continue").performClick()
        compose.settle()
        compose.onNodeWithTag("vault-check-field").performTextInput(key)
        compose.onNodeWithTag("vault-check").performClick()
        compose.waitUntil(5000) { vault.state.value is VaultState.Unlocked }
        assertTrue(Vault.HEADER_PATH in disk.disk)
    }

    // A new look at the folder (another folder picked) starts the steps over: the key made for
    // the setup it drops opens nothing, so it leaves the clipboard.
    @Test fun aNewLookAtTheFolderDropsTheSetupAndItsCopiedKey() {
        val vault = session()
        show(vault)
        startNew()
        choosePassphrase("blue kettle moss river")
        compose.onNodeWithTag("vault-copy").performClick()
        assertTrue(clipText() != null)
        runBlocking { vault.refresh() }
        compose.settle()
        assertEquals(null, clipText())
        compose.onAllNodesWithTag("vault-recovery-key").assertCountEquals(0)
    }

    // The real lock: the gate takes the steps off the screen, and unlocking brings back the
    // same step with the same key, still on the clipboard. The sheet's flag is saveable, as home's.
    @Test fun aSetupInProgressComesBackOnTheSameStepAfterTheAppLock() {
        val vault = session()
        runBlocking { vault.refresh() }
        val auth = FakeAuthenticator(answer = null)
        var locked by mutableStateOf(false)
        compose.setThemed {
            AppLockGate(locked, authenticate = { done -> auth.authenticate(android.app.Activity(), done) }, onUnlocked = { locked = false }) {
                val state by vault.state.collectAsState()
                var open by rememberSaveable { mutableStateOf(true) }
                VaultSteps(vault, state, open, onClosed = { open = false }, chooseFolder = {})
            }
        }
        compose.settle()
        startNew()
        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        compose.onNodeWithTag("vault-copy").performClick()
        val copied = clipText()
        locked = true
        compose.settle()
        compose.onAllNodesWithTag("vault-recovery-key").assertCountEquals(0)
        compose.runOnIdle { auth.pending!!(true) }
        compose.settle()
        assertEquals(key, shownKey())
        assertEquals(copied, clipText())
    }

    // Another device's vault arriving changes the folder's state: the setup made here is dropped
    // for its unlock, and the key copied for it, which opens nothing, leaves the clipboard.
    @Test fun anotherDevicesVaultArrivingDropsTheSetupAndItsCopiedKey() {
        val vault = session()
        show(vault)
        startNew()
        choosePassphrase("blue kettle moss river")
        compose.onNodeWithTag("vault-copy").performClick()
        assertTrue(clipText() != null)
        KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("other.json"), FakeDeviceWrap())) { testKdf() }
            .setup("green door under the hill".toCharArray())
        runBlocking { vault.retry() }
        compose.settle()
        assertEquals(null, clipText())
        compose.onNodeWithText("Unlock this folder").assertExists()
    }

    // A finish cut short after the key was accepted (here the folder refusing the write; the app
    // lock mid-finish skips the clearing the same way) still leaves no key once the steps close.
    @Test fun aFinishThatFailedLeavesNoKeyOnTheClipboardOnceClosed() {
        val vault = session()
        show(vault)
        startNew()
        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        compose.onNodeWithTag("vault-copy").performClick()
        val copied = clipText()!!
        compose.onNodeWithTag("vault-key-continue").performClick()
        compose.settle()
        // The owner copies the key back from where they saved it, to paste it here.
        org.robolectric.RuntimeEnvironment.getApplication().getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("key", copied))
        disk.beforeWrite = { if (it == Vault.HEADER_PATH) throw FolderException(FolderError.WRITE_FAILED) }
        compose.onNodeWithTag("vault-check-field").performTextInput(key)
        compose.onNodeWithTag("vault-check").performClick()
        compose.settle()
        compose.onNodeWithText("Something went wrong reading the folder. Try again in a moment.").assertExists()
        assertFalse(vault.state.value is VaultState.Unlocked)
        assertEquals(copied, clipText())
        compose.onNodeWithContentDescription("Close").performClick()
        compose.settle()
        assertEquals(null, clipText())
    }

    @Test fun showingTheKeyAgainKeepsTheSameKey() {
        show(session())
        startNew()
        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        compose.onNodeWithTag("vault-key-continue").performClick()
        compose.settle()
        compose.onNodeWithTag("vault-show-again").performClick()
        compose.settle()
        assertEquals(key, shownKey())
    }

    @Test fun closingDuringSetupWritesNothing() {
        val vault = session()
        show(vault)
        startNew()
        choosePassphrase("blue kettle moss river")
        compose.onNodeWithContentDescription("Close").performClick()
        compose.settle()
        assertTrue(disk.disk.isEmpty())
        assertEquals(VaultState.NeedsSetup, runBlocking { vault.refresh() })
    }

    @Test fun aLockedFolderUnlocksWithItsPassphraseOrRecoveryKey() {
        val made = KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("other.json"), FakeDeviceWrap())) { testKdf() }
            .setup("blue kettle moss river".toCharArray())
        val vault = session()
        show(vault)
        compose.onNodeWithText("Unlock this folder").assertExists()
        compose.onNodeWithTag("vault-unlock-passphrase").performTextInput("wrong passphrase here")
        compose.onNodeWithTag("vault-unlock").performClick()
        compose.settle()
        compose.onNodeWithText("That passphrase doesn’t open this folder.").assertExists()
        assertFalse(vault.state.value is VaultState.Unlocked)

        compose.onNodeWithTag("vault-unlock-switch").performClick()
        compose.settle()
        compose.onNodeWithTag("vault-unlock-key").performTextInput(made.recoveryKey!!)
        // No toast host here, so an earlier test's toast is still the current one; and the
        // unlock's own toast follows the state change, so the state alone can be seen first.
        Toaster.reset()
        compose.onNodeWithTag("vault-unlock").performClick()
        compose.waitUntil(5000) { vault.state.value is VaultState.Unlocked && Toaster.current.value != null }
        // The passphrase cannot be changed in the app yet, so the toast must not send anyone to Settings.
        assertEquals(RECOVERY_UNLOCKED, Toaster.current.value?.text)
        assertFalse(RECOVERY_UNLOCKED.contains("Settings"))
    }

    @Test fun saveAsFileOpensThePickerInDownloadsNotTheSyncFolder() {
        val intent = CreateKeyFile().createIntent(compose.activity, "amicorum-recovery-key.txt")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals("amicorum-recovery-key.txt", intent.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals(DOWNLOADS_DOCUMENT, intent.getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java))
        assertEquals("content://com.android.externalstorage.documents/document/primary%3ADownload", DOWNLOADS_DOCUMENT.toString())
    }

    @Test fun anEmptyFolderFirstAsksWhetherAnotherDeviceUsesIt() {
        show(session())
        compose.onNodeWithText("Is Amicorum on another device?").assertExists()
        compose.onNodeWithTag("vault-passphrase").assertDoesNotExist()
        startNew()
        compose.onNodeWithTag("vault-passphrase").assertExists()
    }

    @Test fun waitingForTheOtherDeviceWritesNothingAndUnlocksWhenItsVaultArrives() {
        val vault = session()
        show(vault)
        compose.onNodeWithTag("vault-other-device").performClick()
        compose.settle()
        compose.onNodeWithText("Waiting for your other device").assertExists()
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS * 2)
        settleFolder()
        assertTrue(disk.disk.isEmpty())
        assertEquals(VaultState.NeedsSetup, vault.state.value)

        // The sync brings the other device's vault; the next look at the folder finds it.
        KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("other.json"), FakeDeviceWrap())) { testKdf() }
            .setup("blue kettle moss river".toCharArray())
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS)
        settleFolder()
        assertTrue(vault.state.value is VaultState.NeedsSecret)
        compose.onNodeWithText("Unlock this folder").assertExists()
        assertEquals(setOf(Vault.HEADER_PATH), disk.disk.keys)
    }

    @Test fun waitingCanStillTurnIntoANewVault() {
        show(session())
        compose.onNodeWithTag("vault-other-device").performClick()
        compose.settle()
        compose.onNodeWithTag("vault-set-up-new").performClick()
        compose.settle()
        compose.onNodeWithTag("vault-passphrase").assertExists()
    }

    /** Another device's vault, as the sync would bring it into [disk]. */
    private fun otherDevicesHeader(): String {
        val elsewhere = FakeFolder()
        KeyVault(elsewhere, DeviceKeyFile(tmp.newFolder().resolve("elsewhere.json"), FakeDeviceWrap())) { testKdf() }
            .setup("blue kettle moss river".toCharArray())
        return elsewhere.disk.getValue(Vault.HEADER_PATH)
    }

    @Test fun theWaitStopsLookingWhileTheAppIsInTheBackground() {
        val vault = session()
        show(vault)
        compose.onNodeWithTag("vault-other-device").performClick()
        compose.settle()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        disk.disk[Vault.HEADER_PATH] = otherDevicesHeader()
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS * 3)
        settleFolder()
        assertEquals(VaultState.NeedsSetup, vault.state.value)

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS)
        settleFolder()
        assertTrue(vault.state.value is VaultState.NeedsSecret)
    }

    @Test fun aMissingVaultFileKeepsBeingLookedForUntilItArrives() {
        // The sync brought a record before the vault file.
        disk.disk["friend_index.json"] = FileCipher.MAGIC + "AAAA"
        val vault = session()
        show(vault)
        compose.onNodeWithText("The vault file is missing").assertExists()
        disk.disk[Vault.HEADER_PATH] = otherDevicesHeader()
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS)
        settleFolder()
        compose.onNodeWithText("Unlock this folder").assertExists()
    }

    @Test fun aVaultArrivingDuringSetupMovesToItsUnlockInsteadOfAnError() {
        val vault = session()
        show(vault)
        startNew()
        choosePassphrase("blue kettle moss river")
        val key = shownKey()
        compose.onNodeWithTag("vault-key-continue").performClick()
        compose.settle()
        val arrived = otherDevicesHeader()
        disk.disk[Vault.HEADER_PATH] = arrived

        compose.onNodeWithTag("vault-check-field").performTextInput(key)
        compose.onNodeWithTag("vault-check").performClick()
        compose.waitUntil(5000) { vault.state.value is VaultState.NeedsSecret }
        compose.settle()
        compose.onNodeWithText("Unlock this folder").assertExists()
        assertEquals(ARRIVED_DURING_SETUP, Toaster.current.value?.text)
        // The other device's vault is untouched; this phone's setup wrote nothing.
        assertEquals(mapOf(Vault.HEADER_PATH to arrived), disk.disk.toMap())
    }

    // ── another vault in the folder (SPEC D-R44) ──────────────────────────────

    private val conflictHeader = "amicorum-vault.sync-conflict-20261213-120000-Q7NWPH2.json"

    /** Sets this phone up with its own vault, through the session as the steps do. */
    private fun setUpHere(vault: VaultSession, passphrase: String) = runBlocking {
        vault.refresh()
        val p = vault.prepare(passphrase.toCharArray())
        vault.commit(p, p.recoveryKey)
    }

    /** A vault made on another phone: its header and key. */
    private fun madeElsewhere(passphrase: String): Pair<String, DataKey> {
        val elsewhere = FakeFolder()
        val made = KeyVault(elsewhere, DeviceKeyFile(tmp.newFolder().resolve("elsewhere.json"), FakeDeviceWrap())) { testKdf() }
            .setup(passphrase.toCharArray())
        return elsewhere.disk.getValue(Vault.HEADER_PATH) to made.state.key
    }

    private fun seal(key: DataKey, path: String, text: String) { disk.disk[path] = FileCipher.seal(key, path, text) }

    @Test fun aPhoneWhoseVaultWasReplacedBringsItsPeopleIntoTheOneThatWon() {
        // Case 3: this phone has a vault with Ana in it.
        val vault = session()
        setUpHere(vault, "blue kettle moss river")
        records.saveTag(Tag(id = "famold", name = "Family", cadenceDays = 30))
        records.saveFriend(Friend(id = "ana", name = "Ana", tags = listOf("famold")))
        runBlocking { records.store.flushWrites() }
        // A second phone set up its own vault before the sync met; its header won, with its own starter tag.
        val (header, key) = madeElsewhere("green ladder salt wind")
        disk.disk[conflictHeader] = disk.disk.getValue(Vault.HEADER_PATH)
        disk.disk[Vault.HEADER_PATH] = header
        // Its tag list won too; this phone's is now a conflict copy, as Syncthing leaves it.
        disk.disk["tag_index.sync-conflict-20261213-120000-Q7NWPH2.json"] = disk.disk.getValue("tag_index.json")
        seal(key, "tags/famnew.json", """{"id":"famnew","name":"Family","cadenceDays":30}""")
        // The owner made two "Work" tags there on purpose; nothing brought in shares their name.
        seal(key, "tags/work1.json", """{"id":"work1","name":"Work"}""")
        seal(key, "tags/work2.json", """{"id":"work2","name":"Work"}""")
        seal(key, "tag_index.json", """["famnew","work1","work2"]""")

        show(vault)
        compose.onNodeWithText(REPLACED_INTRO).assertExists()
        compose.onNodeWithTag("vault-unlock-passphrase").performTextInput("blue kettle moss river")
        compose.onNodeWithTag("vault-unlock").performClick()
        compose.settle()
        compose.waitUntil(5000) { compose.onAllNodes(androidx.compose.ui.test.hasText(OLD_PASSPHRASE)).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag("vault-unlock-passphrase").performTextClearance()
        compose.onNodeWithTag("vault-unlock-passphrase").performTextInput("green ladder salt wind")
        compose.onNodeWithTag("vault-unlock").performClick()
        compose.waitUntil(5000) { vault.state.value is VaultState.Unlocked }
        compose.settle()

        assertEquals(broughtIn(1), Toaster.current.value?.text)
        assertEquals(listOf("Ana"), records.listFriends().map { it.name })
        // Both phones had a "Family" tag; the one Ana uses stays, the other phone's unused one goes.
        assertEquals(listOf("famold"), records.listTags().filter { it.name == "Family" }.map { it.id })
        assertEquals(listOf("famold"), records.getFriend("ana")?.tags)
        assertEquals(setOf("work1", "work2"), records.listTags().filter { it.name == "Work" }.map { it.id }.toSet())
        assertFalse(vault.oldVaultWaiting.value)
        assertFalse(conflictHeader in disk.disk)
        assertTrue(disk.disk.keys.any { it.startsWith("amicorum-vault.merged-") })
    }

    @Test fun aKeyWithNothingLeftToBringInSaysSoAndTheBannerGoes() {
        val vault = session()
        setUpHere(vault, "green ladder salt wind")
        val (header, _) = madeElsewhere("blue kettle moss river")
        disk.disk[conflictHeader] = header
        // A file no key here opens: damaged, or a vault whose header never arrived.
        val (_, thirdKey) = madeElsewhere("third vault passphrase")
        seal(thirdKey, "friends/zed.json", """{"id":"zed","name":"Zed"}""")
        val zed = disk.disk.getValue("friends/zed.json")
        assertTrue(runBlocking { vault.checkOldVaults() })

        compose.setThemed { OldVaultSheet(vault, onClosed = {}) }
        compose.settle()
        compose.onNodeWithTag("old-vault-passphrase").performTextInput("blue kettle moss river")
        compose.onNodeWithTag("old-vault-bring-in").performClick()
        compose.waitUntil(5000) { Toaster.current.value?.text == NOTHING_LEFT }
        assertFalse(vault.oldVaultWaiting.value)
        assertEquals(zed, disk.disk["friends/zed.json"])
    }

    @Test fun anotherVaultsFilesWaitForItsPassphraseAndThenComeIn() {
        val vault = session()
        setUpHere(vault, "green ladder salt wind")
        val (header, key) = madeElsewhere("blue kettle moss river")
        disk.disk[conflictHeader] = header
        seal(key, "friends/ana.json", """{"id":"ana","name":"Ana"}""")
        assertTrue(runBlocking { vault.checkOldVaults() })

        compose.setThemed { OldVaultSheet(vault, onClosed = {}) }
        compose.settle()
        compose.onNodeWithTag("old-vault-passphrase").performTextInput("not the right one")
        compose.onNodeWithTag("old-vault-bring-in").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(androidx.compose.ui.test.hasText("That passphrase doesn’t open the other vault.")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(records.listFriends().isEmpty())

        compose.onNodeWithTag("old-vault-passphrase").performTextClearance()
        compose.onNodeWithTag("old-vault-passphrase").performTextInput("blue kettle moss river")
        compose.onNodeWithTag("old-vault-bring-in").performClick()
        compose.waitUntil(5000) { records.getFriend("ana") != null }
        compose.settle()
        assertEquals("1 person brought in", Toaster.current.value?.text)
        assertFalse(vault.oldVaultWaiting.value)
    }

    @Test fun anotherVaultsFilesComeInWithItsRecoveryKeyToo() {
        val vault = session()
        setUpHere(vault, "green ladder salt wind")
        val elsewhere = FakeFolder()
        val made = KeyVault(elsewhere, DeviceKeyFile(tmp.newFolder().resolve("elsewhere.json"), FakeDeviceWrap())) { testKdf() }
            .setup("blue kettle moss river".toCharArray())
        disk.disk[conflictHeader] = elsewhere.disk.getValue(Vault.HEADER_PATH)
        seal(made.state.key, "friends/ana.json", """{"id":"ana","name":"Ana"}""")
        assertTrue(runBlocking { vault.checkOldVaults() })

        compose.setThemed { OldVaultSheet(vault, onClosed = {}) }
        compose.settle()
        compose.onNodeWithTag("old-vault-switch").performClick()
        compose.settle()
        compose.onNodeWithTag("old-vault-key").performTextInput("AAAA-BBBB-CCCC-DDDD")
        compose.onNodeWithTag("old-vault-bring-in").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(androidx.compose.ui.test.hasText("That recovery key doesn’t open the other vault.")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(records.listFriends().isEmpty())

        compose.onNodeWithTag("old-vault-key").performTextClearance()
        compose.onNodeWithTag("old-vault-key").performTextInput(made.recoveryKey!!)
        compose.onNodeWithTag("old-vault-bring-in").performClick()
        compose.waitUntil(5000) { records.getFriend("ana") != null }
        compose.settle()
        assertEquals("1 person brought in", Toaster.current.value?.text)
        assertFalse(vault.oldVaultWaiting.value)
    }

    @Test fun anotherVaultsBannerGoesWhenTheFolderNoLongerOpens() {
        val vault = session()
        setUpHere(vault, "green ladder salt wind")
        val (header, key) = madeElsewhere("blue kettle moss river")
        disk.disk[conflictHeader] = header
        seal(key, "friends/ana.json", """{"id":"ana","name":"Ana"}""")
        assertTrue(runBlocking { vault.checkOldVaults() })

        disk.disk.remove(Vault.HEADER_PATH)
        assertEquals(VaultState.HeaderMissing, runBlocking { vault.refresh() })
        assertFalse(vault.oldVaultWaiting.value)
    }

    @Test fun aPlainFolderSaysWhyAndOffersAnother() {
        disk.disk["friend_index.json"] = "[]"
        show(session())
        compose.onNodeWithText("This folder isn’t encrypted").assertExists()
        // R49: it says how to bring forgetmenot's people in, through a backup.
        compose.onNodeWithText(PLAIN_FOLDER_STEPS).assertExists()
        compose.onNodeWithText("Choose another folder").assertExists()
    }
}
