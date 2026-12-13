package com.hazia.amicorum.lock

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.hazia.amicorum.ui.screenHeading
import com.hazia.amicorum.ui.theme.AppTheme

const val LOCKED_TITLE = "Amicorum is locked"
const val UNLOCK_BUTTON = "Unlock"
const val LOCK_DROPPED = "This phone has no screen lock now, so the app lock is off"

/**
 * Shows [content] while the app lock is open, and the lock screen instead while it is closed
 * (SPEC R46). The content leaves the composition while locked, so no name is drawn, read out or
 * left in an open sheet's window; its saved state (the screen, a half-filled form) comes back
 * with the unlock.
 */
@Composable
fun AppLockGate(
    locked: Boolean,
    authenticate: ((Boolean) -> Unit) -> Unit,
    onUnlocked: () -> Unit,
    content: @Composable () -> Unit,
) {
    val holder = rememberSaveableStateHolder()
    if (locked) AppLockScreen(authenticate, onUnlocked)
    else holder.SaveableStateProvider("app") { content() }
}

@Composable
fun AppLockScreen(authenticate: ((Boolean) -> Unit) -> Unit, onUnlocked: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    val ask = {
        if (!asking) {
            asking = true
            authenticate { ok ->
                asking = false
                if (ok) onUnlocked()
            }
        }
    }
    // Asked for at once on coming back; after a cancel the button asks again.
    LifecycleEventEffect(Lifecycle.Event.ON_START) { ask() }
    // Back leaves the app as it is rather than finishing it, which on Android 11 would lose
    // the screen and anything typed that the unlock is meant to bring back.
    val activity = LocalActivity.current
    BackHandler { activity?.moveTaskToBack(true) }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).testTag("app-lock"), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Text(LOCKED_TITLE, Modifier.screenHeading(), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Button(onClick = ask, Modifier.heightIn(min = AppTheme.sizes.primary)) { Text(UNLOCK_BUTTON) }
        }
    }
}
