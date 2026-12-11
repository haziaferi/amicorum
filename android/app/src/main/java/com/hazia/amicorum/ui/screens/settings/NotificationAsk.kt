package com.hazia.amicorum.ui.screens.settings

import android.Manifest
import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.app.ActivityCompat

/**
 * True when Android refused POST_NOTIFICATIONS with no rationale due before the ask or after it
 * (SPEC §4 "The two Android permissions"): either blocked for good and answered without a dialog,
 * or a first dialog dismissed unanswered. A dialog turned down leaves a rationale on one side.
 */
fun refusedWithoutDialog(granted: Boolean, rationaleBefore: Boolean, rationaleAfter: Boolean): Boolean =
    !granted && !rationaleBefore && !rationaleAfter

/** How an ask ended. NO_ANSWER is [refusedWithoutDialog]: blocked for good, or dismissed. */
enum class NotifAnswer { GRANTED, DECLINED, NO_ANSWER }

fun notifAnswer(granted: Boolean, rationaleBefore: Boolean, rationaleAfter: Boolean): NotifAnswer = when {
    granted -> NotifAnswer.GRANTED
    refusedWithoutDialog(granted, rationaleBefore, rationaleAfter) -> NotifAnswer.NO_ANSWER
    else -> NotifAnswer.DECLINED
}

const val NOTIF_ON_TOAST = "Notifications on"
const val NOTIF_OFF_TOAST = "Notifications off — you can turn them on in Settings"
const val NOTIF_BLOCKED_TOAST = "Notifications blocked in system settings"

/** The toast after an ask; "blocked" only when the notification settings were opened for it. */
fun notifToast(answer: NotifAnswer, settingsOpened: Boolean): String = when {
    answer == NotifAnswer.GRANTED -> NOTIF_ON_TOAST
    settingsOpened -> NOTIF_BLOCKED_TOAST
    else -> NOTIF_OFF_TOAST
}

/**
 * The POST_NOTIFICATIONS ask shared by onboarding, the reminders-off banner and the Settings row.
 * [canAskNotifications] only knows "not granted", so after a permanent denial Android answers the
 * launch at once without a dialog. With [openSettingsOnNoAnswer] (an ask the user started from a
 * "tap to fix") that opens the app's notification settings, the only place the toggle still lives,
 * before [onResult]. The first-run ask passes false: a dismissed dialog reads the same, and Back
 * there means "not now", not "take me to Settings" (PERM-024).
 */
@Composable
fun rememberNotificationAsk(
    platform: SettingsPlatform,
    openSettingsOnNoAnswer: Boolean = true,
    rationale: (Activity?) -> Boolean = { a ->
        a != null && ActivityCompat.shouldShowRequestPermissionRationale(a, Manifest.permission.POST_NOTIFICATIONS)
    },
    onResult: (answer: NotifAnswer, settingsOpened: Boolean) -> Unit,
): () -> Unit {
    val activity = LocalActivity.current
    val before = rememberSaveable { BooleanArray(1) } // survives a recreation while the dialog is up
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val answer = notifAnswer(granted, before[0], rationale(activity))
        val open = answer == NotifAnswer.NO_ANSWER && openSettingsOnNoAnswer
        if (open) platform.openNotificationSettings()
        onResult(answer, open)
    }
    return {
        before[0] = rationale(activity)
        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
