package com.hazia.amicorum.lock

import android.app.Activity
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import com.hazia.amicorum.ui.screens.home.SecureHolds
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** SPEC R46 and R42: the app lock and a vault sheet share the screenshot block on one window. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SecureHoldsTest {
    @Test fun oneLettingGoLeavesItSetForTheOther() {
        val window = Robolectric.buildActivity(Activity::class.java).setup().get().window
        fun secure() = window.attributes.flags and FLAG_SECURE != 0
        SecureHolds.hold(window) // the app lock
        SecureHolds.hold(window) // a vault sheet
        SecureHolds.release(window) // the sheet closes
        assertEquals("cleared while the lock still holds it", true, secure())
        SecureHolds.release(window)
        assertEquals(false, secure())
        SecureHolds.release(window) // an extra release does not go negative
        SecureHolds.hold(window)
        assertEquals(true, secure())
        SecureHolds.release(window)
    }
}
