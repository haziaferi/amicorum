package com.hazia.amicorum.lock

import com.hazia.amicorum.data.Closed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC R46: when the optional app lock closes, and what the widgets are told. */
class AppLockTest {
    private var clock = 1_000_000L
    private var awake = 500_000L
    private val changes = mutableListOf<Boolean>()
    private fun lock(on: Boolean) = AppLock(MemoryAppLockStore(on), { clock }, { changes += it }, { awake })

    // From Android 14 the screen-off broadcast waits while the app is cached; sleep shows it.
    @Test fun aPhoneThatSleptWhileTheAppWasAwayLocksItOnReturn() {
        val l = lock(on = true).apply { unlocked() }
        l.left(); clock += 60_000; awake += 60_000; l.returned()
        assertFalse("locked after a minute awake", l.locked.value)
        l.left(); clock += 60_000; awake += 60_000 - AppLock.SLEPT_MS; l.returned()
        assertTrue(l.locked.value)
    }

    @Test fun theScreenTurningOffWithTheAppInFrontLocksAndNeedsNoAlarm() {
        val l = lock(on = true).apply { unlocked() }
        assertTrue("left with the screen on: the alarm is needed", l.appStopped(interactive = true))
        l.appStarted(canAuthenticate = true)
        assertFalse(l.appStopped(interactive = false))
        assertTrue(l.locked.value)
        assertFalse("off: no alarm", lock(on = false).appStopped(interactive = true))
    }

    @Test fun aScreenLockRemovedSinceTurnsTheAppLockOff() {
        val l = lock(on = true)
        assertFalse(l.appStarted(canAuthenticate = true))
        assertTrue(l.locked.value)
        assertTrue(l.appStarted(canAuthenticate = false))
        assertFalse(l.on.value)
        assertFalse(l.locked.value)
        assertFalse("already off: nothing to drop", l.appStarted(canAuthenticate = false))
    }

    @Test fun offByDefaultItNeverLocks() {
        val l = AppLock(MemoryAppLockStore(), { clock })
        assertFalse(l.on.value)
        l.left(); clock += 60 * 60_000L; l.returned(); l.screenOff(); l.graceOver()
        assertFalse(l.locked.value)
        assertFalse(l.hidesWidgets)
    }

    // How long ago the app was left is not known in a new process, so it starts locked.
    @Test fun aProcessStartsLockedWhileTheLockIsOn() {
        val l = lock(on = true)
        assertTrue(l.locked.value)
        assertTrue(l.hidesWidgets)
    }

    @Test fun fiveMinutesAwayLocksAndLessDoesNot() {
        val l = lock(on = true).apply { unlocked() }
        changes.clear()
        // The phone stays awake throughout, so only the time away counts.
        l.left(); clock += AppLock.GRACE_MS - 1; awake += AppLock.GRACE_MS - 1; l.returned()
        assertFalse("locked before the 5 minutes were up", l.locked.value)
        l.left(); clock += AppLock.GRACE_MS; awake += AppLock.GRACE_MS; l.returned()
        assertTrue(l.locked.value)
        assertEquals(listOf(true), changes)
    }

    @Test fun theScreenTurningOffLocksAtOnce() {
        val l = lock(on = true).apply { unlocked() }
        l.screenOff()
        assertTrue(l.locked.value)
        assertTrue(l.hidesWidgets)
    }

    // The alarm set on leaving: it locks only while the app is still away and the time is up.
    @Test fun theGraceAlarmLocksOnlyWhileTheAppIsStillAway() {
        val l = lock(on = true).apply { unlocked() }
        l.left(); clock += AppLock.GRACE_MS; l.returned(); l.unlocked()
        l.graceOver() // a late alarm with the app back in front
        assertFalse(l.locked.value)
        l.left(); clock += AppLock.GRACE_MS; l.graceOver()
        assertTrue(l.locked.value)
    }

    @Test fun turningItOnLeavesTheAppOpenAndOffUnlocksIt() {
        val store = MemoryAppLockStore()
        val l = AppLock(store, { clock }, changed = { changes += it })
        l.turnOn()
        assertTrue(store.on)
        assertFalse("turning it on locked the open app", l.locked.value)
        l.screenOff()
        assertTrue(l.locked.value)
        l.turnOff()
        assertFalse(store.on)
        assertFalse(l.locked.value)
        assertEquals(listOf(true, false), changes)
        l.screenOff()
        assertFalse("locked after it was turned off", l.locked.value)
    }

    // R45 and R46 share the widget's locked face; a shut vault says its own reason first.
    @Test fun theWidgetsAreToldItIsLockedOnlyWhileItIs() {
        val l = lock(on = true)
        assertEquals(Closed.LOCKED, l.widgetFace(null))
        assertEquals(Closed.FOLDER, l.widgetFace(Closed.FOLDER))
        l.unlocked()
        assertEquals(null, l.widgetFace(null))
        assertEquals(null, lock(on = false).widgetFace(null))
    }
}
