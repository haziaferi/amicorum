package com.hazia.amicorum

/**
 * Every SharedPreferences file the app opens. Records never go here (SPEC R12); each name is a
 * row of R12's "Kept on the device" table, and DeviceStateTest holds the code and that table to
 * this list. Renaming one strands what a device already stored under the old name.
 */
object DevicePrefs {
    const val SYNC_FOLDER = "sync_folder"
    const val INSTALL = "install"
    const val ONBOARDING = "amicorum_onboarding"
    const val WIDGET = "amicorum_widget_data"
    const val REMINDERS = "reminders"
    const val APP_LOCK = "amicorum_app_lock"
}
