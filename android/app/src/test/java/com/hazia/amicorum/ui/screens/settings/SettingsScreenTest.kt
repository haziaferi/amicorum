package com.hazia.amicorum.ui.screens.settings

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.hazia.amicorum.data.FolderStatus
import com.hazia.amicorum.data.PendingGrant
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.Tag
import com.hazia.amicorum.lock.AppLock
import com.hazia.amicorum.lock.FakeAuthenticator
import com.hazia.amicorum.lock.MemoryAppLockStore
import com.hazia.amicorum.ui.sheets.RecentChanges
import com.hazia.amicorum.ui.sheets.TestEnv
import com.hazia.amicorum.ui.sheets.setThemed
import com.hazia.amicorum.ui.sheets.settle
import com.hazia.amicorum.ui.sheets.toastText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import androidx.compose.ui.test.assertIsFocused

/** Stands in for Android's notification, alarm and battery state; records the screens opened. */
class FakePlatform(
    var notif: NotifStatus = NotifStatus.ON,
    var canAsk: Boolean = false,
    var exact: Boolean = false,
    var battery: Boolean = false,
) : SettingsPlatform {
    val opened = mutableListOf<String>()
    override fun notifications() = notif
    override fun canAskNotifications() = canAsk
    override fun exactAlarmsGranted() = exact
    override fun batteryUnrestricted() = battery
    override fun openNotificationSettings() { opened += "notifications" }
    override fun openExactAlarmSettings() { opened += "exact" }
    override fun openBatterySettings() { opened += "battery" }
    var lockNames = LockScreenNames.SHOWN
    override fun lockScreenNames() = lockNames
    override fun openLockScreenSettings() { opened += "lock screen" }
    override val appVersion = "9.9.9"
}

/** SPEC:R22, settings: every row, its value, and what a tap does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val env = TestEnv()
    private val r = env.records
    private val platform = FakePlatform()
    private var wentBack = 0
    private var wentHome = 0
    private val lockStore = MemoryAppLockStore()
    private val appLock = AppLock(lockStore, { 0L })
    private val auth = FakeAuthenticator()

    private fun show(fontScale: Float = 1f) {
        val deps = SettingsDeps(
            env.records, env.session, env.backup, platform,
            pickFolder = ActivityResultContracts.OpenDocumentTree(),
            takeGrant = { PendingGrant(FolderStatus(true, "test")) },
            readText = { null },
            appLock = appLock, authenticator = auth,
        )
        compose.setThemed {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                SettingsScreen(deps, onBack = { wentBack++ }, onGoHome = { wentHome++ })
            }
        }
    }

    /** The bounds of the Notifications label and its value, as drawn. */
    private fun notificationsLabelAndValue(): Pair<androidx.compose.ui.geometry.Rect, androidx.compose.ui.geometry.Rect> {
        row("Notifications")
        // Unmerged: the clickable row merges its texts into one node with the row's bounds.
        fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return bounds("Notifications") to bounds("Not enabled — tap to fix")
    }

    // SPEC §7: a word never breaks. At the critique phone's 1.78 the label beside a half-row value
    // broke "Notification / s"; it now goes above its value instead. At 1.0 the two share the row.
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths; the legacy mode measures glyphs as nearly nothing
    @Config(qualifiers = "w360dp-h800dp")
    @Test fun aLabelThatWouldBreakGoesAboveItsValueAtLargeText() {
        platform.notif = NotifStatus.NOT_ENABLED
        platform.exact = true
        show(fontScale = 1.78f)
        val (label, value) = notificationsLabelAndValue()
        assertTrue("value under the label: $label / $value", value.top >= label.bottom - 0.5f)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths; the legacy mode measures glyphs as nearly nothing
    @Config(qualifiers = "w360dp-h800dp")
    @Test fun aLabelThatFitsSitsBesideItsValue() {
        platform.notif = NotifStatus.NOT_ENABLED
        platform.exact = true
        show()
        val (label, value) = notificationsLabelAndValue()
        assertTrue("value beside the label: $label / $value", value.left >= label.right)
    }

    @Test fun aStateThatHoldsRemindersBackSaysTapToFix() {
        platform.notif = NotifStatus.NOT_ENABLED
        platform.exact = true
        platform.battery = true
        show()
        row("Not enabled — tap to fix").assertExists()
        row("On").assertExists()
        row("None").assertExists()
    }

    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo()

    // SPEC R46: the app lock is off by default, and turning it on or off asks for the owner first.
    @Test fun theAppLockAsksFirstThenTurnsOnAndOff() {
        show()
        val sw = compose.onNodeWithTag("switch-App lock").performScrollTo()
        sw.assertIsOff()
        row(APP_LOCK_OFF).assertExists()
        sw.performClick()
        assertEquals(1, auth.asked)
        sw.assertIsOn()
        assertTrue(lockStore.on)
        assertTrue("turning it on locked the open app", !appLock.locked.value)
        row(APP_LOCK_ON).assertExists()
        sw.performClick()
        assertEquals(2, auth.asked)
        sw.assertIsOff()
        assertTrue(!lockStore.on)
    }

    @Test fun aCancelledAskLeavesTheAppLockAsItWas() {
        auth.answer = false
        show()
        compose.onNodeWithTag("switch-App lock").performScrollTo().performClick().assertIsOff()
        assertEquals(1, auth.asked)
        assertTrue(!lockStore.on)
    }

    @Test fun withNoScreenLockTheAppLockSaysSoAndStaysOff() {
        auth.available = false
        show()
        row(APP_LOCK_UNAVAILABLE).assertExists()
        compose.onNodeWithTag("switch-App lock").performScrollTo().performClick().assertIsOff()
        assertEquals(0, auth.asked)
        assertEquals(APP_LOCK_NEEDS_LOCK, toastText())
    }

    @Test fun everyRowShowsItsValue() {
        r.saveTag(Tag(id = "t", name = "Family", cadenceDays = 30))
        r.saveFriend(Friend(id = "a", name = "Ann", archived = true))
        r.saveFriend(Friend(id = "b", name = "Bo", archived = true))
        show()
        compose.onNodeWithText("Settings").assertExists()
        row("Cyanotype, Light").assertExists()
        row("Smaller home").assertExists()
        row("Just the three people most worth a hello").assertExists()
        row("Recent changes").assertExists()
        row("Archived friends").assertExists()
        row("2").assertExists()
        row("Quiet mode").assertExists()
        row("Notifications").assertExists(); row("On").assertExists()
        row("Exact reminders").assertExists(); row("Not enabled — tap to fix").assertExists()
        row("Battery limits").assertExists(); row("May delay — tap to fix").assertExists()
        row("Tag check-in defaults").assertExists(); row("1 tag").assertExists()
        compose.waitUntil(5000) { compose.onAllNodes(androidx.compose.ui.test.hasText("test")).fetchSemanticsNodes().isNotEmpty() }
        row("Sync folder").assertExists()
        row("Point Syncthing-fork at this same folder to sync across devices. Tap to change.").assertExists()
        compose.onNodeWithText("Sync conflicts").assertDoesNotExist()
        row("Export backup").assertExists()
        row("Import backup").assertExists()
        row("Version").assertExists(); row("9.9.9").assertExists()
    }

    @Test fun withoutAFolderTheRowAndNoteSayNothingIsSaved() {
        env.fs.picked = false
        show()
        compose.waitUntil(5000) { compose.onAllNodes(androidx.compose.ui.test.hasText("Not set — tap to choose")).fetchSemanticsNodes().isNotEmpty() }
        row("Your data isn’t saved until you pick a folder — ideally one Syncthing-fork already watches.").assertExists()
    }

    @Test fun theSwitchesSaveAndQuietModeReschedules() {
        show()
        val before = env.reschedules
        compose.onNodeWithTag("switch-Quiet mode").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("switch-Quiet mode").assertIsOn()
        assertTrue(r.getSettings().quietMode)
        assertEquals(before + 1, env.reschedules)
        compose.onNodeWithTag("switch-Smaller home").performScrollTo().performClick()
        compose.onNodeWithTag("switch-Smaller home").assertIsOn()
        assertTrue(r.getSettings().smallHome)
    }

    @Test fun aReadOnlySessionDoesNotReschedule() {
        env.store.blockWrites()
        show()
        compose.onNodeWithTag("switch-Quiet mode").performScrollTo().performClick()
        assertEquals(0, env.reschedules)
    }

    @Test fun theThemeRowOpensThePickerAndFollowsIt() {
        show()
        row("Cyanotype, Light").performClick()
        compose.onNodeWithText("Celadon").performClick()
        compose.onNodeWithText("OLED").performClick()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.settle()
        row("Celadon, OLED").assertExists()
    }

    @Test fun countsFollowRestoreAndUndo() {
        r.saveFriend(Friend(id = "a", name = "Ann", archived = true))
        RecentChanges.record("Note for Bo") {}
        show()
        row("Archived friends").performClick()
        compose.onNodeWithText("Restore").performClick()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.settle()
        assertEquals("Restored Ann", toastText())
        row("Recent changes").performClick()
        compose.onNodeWithText("Undo").performClick()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.settle()
        // Both counts are back to 0: no "1" left on the screen.
        compose.onNodeWithText("1").assertDoesNotExist()
    }

    @Test fun theTagsRowOpensTagDefaults() {
        r.saveTag(Tag(id = "t", name = "Family", cadenceDays = 30))
        show()
        row("Tag check-in defaults").performClick()
        compose.onNodeWithText("Tag defaults").assertExists()
        compose.onNodeWithText("Family").assertExists()
    }

    @Test fun theConflictsRowShowsOnlyWithConflictsAndOpensTheSheet() {
        env.plantFriendConflict("f1", "Ann", "Annie")
        show()
        compose.onNodeWithText("Sync conflicts").assertDoesNotExist()
        runBlocking { env.session.runScan() }
        compose.waitForIdle()
        row("Sync conflicts").performClick()
        compose.onNodeWithText("Keep this version").assertExists()
    }

    @Test fun statusRowsOpenWhereTheyAreFixed() {
        platform.notif = NotifStatus.BLOCKED
        show()
        row("Blocked — tap to fix").performClick()
        assertEquals("Notifications blocked in system settings", toastText())
        row("Exact reminders").performClick()
        compose.onNodeWithText(EXACT_TITLE).assertExists()
        compose.onNodeWithText("Open settings").performClick()
        compose.settle()
        row("Battery limits").performClick()
        compose.onNodeWithText(BATTERY_TITLE).assertExists()
        compose.onNodeWithText("Continue").performClick()
        compose.settle()
        assertEquals(listOf("notifications", "exact", "battery"), platform.opened)
    }

    // PERM-032: a fix that leaves for a system screen says first what to switch; backing out opens nothing.
    @Test fun aSystemScreenIsExplainedFirstAndCancelOpensNothing() {
        show()
        row("Exact reminders").performClick()
        compose.onNodeWithText(EXACT_BODY).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.settle()
        row("Battery limits").performClick()
        compose.onNodeWithText(BATTERY_BODY).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.settle()
        assertEquals(emptyList<String>(), platform.opened)
    }

    // R46: names on a locked phone are the phone's own setting, so the row says how it stands and where to change it.
    @Test fun theLockScreenRowExplainsFirstAndCancelOpensNothing() {
        show()
        row("Names on lock screen").assertExists(); row("Shown — tap to hide").assertExists()
        row("Names on lock screen").performClick()
        compose.onNodeWithText(LOCK_NAMES_BODY).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.settle()
        assertEquals(emptyList<String>(), platform.opened)
        row("Names on lock screen").performClick()
        compose.onNodeWithText("Open settings").performClick()
        compose.settle()
        assertEquals(listOf("lock screen"), platform.opened)
    }

    @Test fun withNoScreenLockTheRowSaysSoAndOpensNothing() {
        platform.lockNames = LockScreenNames.NO_LOCK
        show()
        row("Shown — no screen lock").performClick()
        compose.settle()
        assertEquals(NO_LOCK_TOAST, toastText())
        compose.onNodeWithText(LOCK_NAMES_TITLE).assertDoesNotExist()
        assertEquals(emptyList<String>(), platform.opened)
    }

    @Test fun aGrantedStatusOpensItsScreenWithoutAsking() {
        platform.exact = true
        platform.battery = true
        show()
        row("Exact reminders").performClick()
        compose.settle()
        row("Battery limits").performClick()
        compose.settle()
        compose.onNodeWithText(EXACT_TITLE).assertDoesNotExist()
        assertEquals(listOf("exact", "battery"), platform.opened)
    }

    @Test fun grantedNotificationsReschedule() {
        show()
        val before = env.reschedules
        row("Notifications").performClick()
        assertEquals("Notifications on", toastText())
        assertEquals(before + 1, env.reschedules)
    }

    @Test fun exportWritesToTheFolderAndSaysWhere() {
        show()
        row("Export backup").performClick()
        compose.waitUntil(5000) { toastText() != null }
        assertEquals("Backup saved to test/backups/amicorum-backup-${LocalDate.now()}-test.json", toastText())
        runBlocking { env.store.flushWrites() }
        assertTrue(env.fs.disk.keys.any { it.startsWith("backups/amicorum-backup-") })
    }

    @Test fun backGoesBack() {
        show()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, wentBack)
    }

    // SPEC §7: the screen's title takes focus when the screen comes up.
    @Test fun theHeadingTakesFocus() {
        show()
        compose.onNodeWithText("Settings").assertIsFocused()
    }
}
