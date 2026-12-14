package com.hazia.amicorum.lock

import android.content.Context
import com.hazia.amicorum.DevicePrefs
import com.hazia.amicorum.data.Closed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the app lock is on, kept on this phone only: one phone may have no screen lock. */
interface AppLockStore {
    var on: Boolean
}

class PrefsAppLockStore(context: Context) : AppLockStore {
    private val prefs = context.getSharedPreferences(DevicePrefs.APP_LOCK, Context.MODE_PRIVATE)
    override var on: Boolean
        get() = prefs.getBoolean(ON_KEY, false)
        set(value) { prefs.edit().putBoolean(ON_KEY, value).commit() }

    private companion object { const val ON_KEY = "on" }
}

/**
 * The optional app lock (SPEC R46). It guards the screens only: reminders, nudge buttons and the
 * widget tick work as before, since the data key needs no fingerprint. While it is on and locked,
 * the widgets name no one.
 *
 * It locks 5 minutes after the app was left, or at once when the screen turns off. A process
 * starts locked when the lock is on: how long ago the app was left is not known then.
 *
 * [now] is a monotonic clock (elapsedRealtime); [changed] runs on every lock and unlock.
 */
class AppLock(
    private val store: AppLockStore,
    private val now: () -> Long,
    private val changed: (locked: Boolean) -> Unit = {},
    /** Time the CPU was awake (uptimeMillis); it stops while the phone sleeps, [now] does not. */
    private val awake: () -> Long = now,
) {
    private val _on = MutableStateFlow(store.on)
    val on: StateFlow<Boolean> = _on.asStateFlow()

    private val _locked = MutableStateFlow(store.on)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    /** When the app was last left, while it is away; null while it is in front. */
    private var leftAt: Long? = null
    private var leftAwake = 0L

    /** The widgets name no one while this holds. */
    val hidesWidgets: Boolean get() = _on.value && _locked.value

    /** What the widgets are told: a shut vault's own reason (R45), else locked while this is. */
    fun widgetFace(vaultClosed: Closed?): Closed? = vaultClosed ?: if (hidesWidgets) Closed.LOCKED else null

    /** The app went to the background. */
    fun left() {
        leftAt = now()
        leftAwake = awake()
    }

    /**
     * The app came back: locked if it was away for [GRACE_MS] or more, or if the phone slept
     * meanwhile. A phone sleeps only with its screen off, and from Android 14 the screen-off
     * broadcast waits while the app is cached, so it may arrive after the first frame.
     */
    fun returned() {
        val t = leftAt ?: return
        leftAt = null
        val away = now() - t
        val slept = away - (awake() - leftAwake)
        if (away >= GRACE_MS || slept >= SLEPT_MS) lock()
    }

    /**
     * The activity came to the front. True when the lock was turned off because the phone has
     * no screen lock left to open it with (removing one takes the app lock with it).
     */
    fun appStarted(canAuthenticate: Boolean): Boolean {
        returned()
        if (!_on.value || canAuthenticate) return false
        turnOff()
        return true
    }

    /**
     * The activity left the front, [interactive] false when the screen turning off sent it
     * there. True when the grace alarm is needed.
     */
    fun appStopped(interactive: Boolean): Boolean {
        left()
        if (!interactive) lock()
        return _on.value && !_locked.value
    }

    /** The grace alarm: locks only if the app is still away and the time is up. */
    fun graceOver() {
        val t = leftAt ?: return
        if (now() - t >= GRACE_MS) lock()
    }

    fun screenOff() = lock()

    /** After the fingerprint or screen lock was given. */
    fun unlocked() {
        if (!_locked.value) return
        _locked.value = false
        changed(false)
    }

    /** Both are called after the owner proved it is them, so neither locks the open app. */
    fun turnOn() {
        store.on = true
        _on.value = true
        _locked.value = false
    }

    fun turnOff() {
        store.on = false
        _on.value = false
        leftAt = null
        unlocked()
    }

    private fun lock() {
        if (!_on.value || _locked.value) return
        _locked.value = true
        changed(true)
    }

    companion object {
        /** The owner's choice: 5 minutes away, or the screen turning off, whichever comes first. */
        const val GRACE_MS = 5 * 60_000L

        /** Asleep this long while away means the screen was off. */
        const val SLEPT_MS = 2_000L
    }
}
