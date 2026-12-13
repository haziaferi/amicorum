package com.hazia.amicorum.lock

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.hazia.amicorum.ui.sheets.setThemed
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** SPEC R46: while the app lock is closed no screen is shown, and the unlock brings it back as it was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppLockGateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val auth = FakeAuthenticator(answer = null)
    private var locked by mutableStateOf(true)

    private fun show() = compose.setThemed {
        AppLockGate(
            locked = locked,
            authenticate = { done -> auth.authenticate(android.app.Activity(), done) },
            onUnlocked = { locked = false },
        ) {
            var taps by rememberSaveable { mutableIntStateOf(0) }
            Column {
                Text("Ana Walkthrough")
                Button(onClick = { taps++ }) { Text("Tapped $taps") }
            }
        }
    }

    @Test fun whileLockedNoOneIsShownAndTheOwnerIsAskedAtOnce() {
        show()
        compose.onNodeWithText("Ana Walkthrough").assertDoesNotExist()
        compose.onNodeWithText(LOCKED_TITLE).assertExists()
        assertEquals("asked on coming back", 1, auth.asked)
        compose.runOnIdle { auth.pending!!(true) }
        compose.onNodeWithText("Ana Walkthrough").assertExists()
        compose.onNodeWithText(LOCKED_TITLE).assertDoesNotExist()
    }

    @Test fun aCancelKeepsItLockedAndTheButtonAsksAgain() {
        show()
        compose.runOnIdle { auth.pending!!(false) }
        compose.onNodeWithText("Ana Walkthrough").assertDoesNotExist()
        compose.onNodeWithText(UNLOCK_BUTTON).performClick()
        assertEquals(2, auth.asked)
        compose.runOnIdle { auth.pending!!(true) }
        compose.onNodeWithText("Ana Walkthrough").assertExists()
    }

    // A second tap while the prompt is up does not stack a second prompt.
    @Test fun oneAskAtATime() {
        show()
        compose.onNodeWithText(UNLOCK_BUTTON).performClick()
        assertEquals(1, auth.asked)
    }

    // On Android 11 Back finishes the root activity, losing what the unlock is meant to bring back.
    @Test fun backOnTheLockLeavesTheAppRatherThanClosingIt() {
        show()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(false, compose.activity.isFinishing) }
    }

    @Test fun whatWasOnScreenComesBackAfterTheUnlock() {
        locked = false
        show()
        compose.onNodeWithText("Tapped 0").performClick()
        compose.onNodeWithText("Tapped 1").assertExists()
        compose.runOnIdle { locked = true }
        compose.onNodeWithText("Tapped 1").assertDoesNotExist()
        compose.runOnIdle { auth.pending!!(true) }
        compose.onNodeWithText("Tapped 1").assertExists()
    }
}
