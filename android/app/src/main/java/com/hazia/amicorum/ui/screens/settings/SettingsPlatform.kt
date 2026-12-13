package com.hazia.amicorum.ui.screens.settings

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hazia.amicorum.reminders.ExactAlarms

/** The Notifications row: "On", "Blocked", or "Not enabled" (never asked, on Android 13+). */
enum class NotifStatus(val label: String) { ON("On"), BLOCKED("Blocked"), NOT_ENABLED("Not enabled") }

/**
 * Whether a locked phone shows a nudge's names (R46). The app marks each nudge private, but the
 * phone's own lock-screen setting decides whether that counts.
 */
enum class LockScreenNames(val label: String, val warn: Boolean) {
    HIDDEN("Hidden", false),
    SHOWN("Shown — tap to hide", true),
    /** Without a screen lock the lock screen hides nothing, whatever the setting. */
    NO_LOCK("Shown — no screen lock", true),
    /** The setting could not be read. */
    UNKNOWN("Tap to check", false),
}

/**
 * What the REMINDERS rows read from the system and the screens their taps open. An interface so
 * the UI tests can stand in for Android; [AndroidSettingsPlatform] is the real one. Ports the
 * status/request halves of www/js/features/notifications.js and ExactAlarmPlugin.kt.
 */
interface SettingsPlatform {
    fun notifications(): NotifStatus
    /** True when the POST_NOTIFICATIONS runtime dialog can still be asked for. */
    fun canAskNotifications(): Boolean
    /** `SDK_INT < S || canScheduleExactAlarms()`: the appop, not the permission list (SPEC §4). */
    fun exactAlarmsGranted(): Boolean
    fun batteryUnrestricted(): Boolean
    fun openNotificationSettings()
    fun openExactAlarmSettings()
    fun openBatterySettings()
    fun lockScreenNames(): LockScreenNames
    fun openLockScreenSettings()
    val appVersion: String
}

class AndroidSettingsPlatform(private val context: Context) : SettingsPlatform {

    override fun notifications(): NotifStatus = when {
        NotificationManagerCompat.from(context).areNotificationsEnabled() -> NotifStatus.ON
        canAskNotifications() -> NotifStatus.NOT_ENABLED
        else -> NotifStatus.BLOCKED
    }

    override fun canAskNotifications(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    // The scheduler's own check, so the row and the alarms never disagree.
    override fun exactAlarmsGranted(): Boolean = ExactAlarms.granted(context)

    override fun batteryUnrestricted(): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    override fun openNotificationSettings() {
        start(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    }

    // Deep-links to "Alarms & reminders"; some OEM builds omit that screen or hide it after a
    // first denial, so a failure to start it is swallowed.
    override fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            start(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + context.packageName)))
        }
    }

    // Android's own "let it run in the background?" dialog, which REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
    // allows (Play restricts it; sideloaded, SPEC §6). For an app already exempt that dialog closes at
    // once, so the system list opens instead, where it can be undone, as it does on OEM builds without one.
    override fun openBatterySettings() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.packageName))
        if (batteryUnrestricted() || !start(direct)) start(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    // Two hidden Secure keys that Android still lets apps read; both default to showing.
    override fun lockScreenNames(): LockScreenNames = try {
        val cr = context.contentResolver
        when {
            !context.getSystemService(KeyguardManager::class.java).isDeviceSecure -> LockScreenNames.NO_LOCK
            Settings.Secure.getInt(cr, "lock_screen_show_notifications", 1) == 0 -> LockScreenNames.HIDDEN
            Settings.Secure.getInt(cr, "lock_screen_allow_private_notifications", 1) == 0 -> LockScreenNames.HIDDEN
            else -> LockScreenNames.SHOWN
        }
    } catch (e: Exception) { LockScreenNames.UNKNOWN }

    // Android's notification settings, where every phone seen keeps its lock-screen options; no
    // public action opens those options directly.
    override fun openLockScreenSettings() {
        if (!start(Intent("android.settings.NOTIFICATION_SETTINGS"))) start(Intent(Settings.ACTION_SETTINGS))
    }

    override val appVersion: String
        get() = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (e: PackageManager.NameNotFoundException) { "?" }

    /** False when this build has no such screen. */
    private fun start(intent: Intent): Boolean =
        try { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: Exception) { false }
}
