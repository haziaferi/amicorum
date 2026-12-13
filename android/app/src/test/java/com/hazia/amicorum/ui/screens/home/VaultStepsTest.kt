package com.hazia.amicorum.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.hazia.amicorum.data.CachedStore
import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.data.VaultSession
import com.hazia.amicorum.data.crypto.DeviceKeyFile
import com.hazia.amicorum.data.crypto.FakeDeviceWrap
import com.hazia.amicorum.data.crypto.FileCipher
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.Vault
import com.hazia.amicorum.data.crypto.VaultFolder
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.testKdf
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
        compose.onNodeWithTag("vault-unlock").performClick()
        compose.waitUntil(5000) { vault.state.value is VaultState.Unlocked }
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
        compose.settle()
        assertTrue(disk.disk.isEmpty())
        assertEquals(VaultState.NeedsSetup, vault.state.value)

        // The sync brings the other device's vault; the next look at the folder finds it.
        KeyVault(disk, DeviceKeyFile(tmp.newFolder().resolve("other.json"), FakeDeviceWrap())) { testKdf() }
            .setup("blue kettle moss river".toCharArray())
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS)
        compose.settle()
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
        compose.settle()
        assertEquals(VaultState.NeedsSetup, vault.state.value)

        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(WAIT_CHECK_MS)
        compose.settle()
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
        compose.settle()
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

    @Test fun aPlainFolderSaysWhyAndOffersAnother() {
        disk.disk["friend_index.json"] = "[]"
        show(session())
        compose.onNodeWithText("This folder isn’t encrypted").assertExists()
        compose.onNodeWithText("Choose another folder").assertExists()
    }
}
