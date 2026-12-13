package com.hazia.amicorum.lock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.hazia.amicorum.AppContainer
import com.hazia.amicorum.widget.updateAllWidgets
import kotlinx.coroutines.launch

/**
 * The grace alarm: 5 minutes after the app was left, the lock closes and the widgets stop naming
 * anyone (SPEC R46). A process started for it is locked already, and only repaints them.
 */
class AppLockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = AppContainer.from(context)
        container.appLock.graceOver()
        if (!container.appLock.hidesWidgets) return
        // The repaint is awaited: a process started for this alarm may end as soon as it returns.
        val pending = goAsync()
        container.appScope.launch {
            try {
                // Not through Records, whose I6 gate would leave the names up in a read-only session.
                container.widgets.pushWidgets()
                updateAllWidgets(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /**
         * Within a minute of the 5, not waking the phone: a phone asleep shows no widget anyway.
         * A window, unlike set(), may not be pushed back by most of the interval, and needs no
         * exact-alarm permission.
         */
        fun schedule(context: Context) {
            context.getSystemService(AlarmManager::class.java)?.setWindow(
                AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + AppLock.GRACE_MS, WINDOW_MS, pending(context),
            )
        }

        private const val WINDOW_MS = 60_000L

        fun cancel(context: Context) {
            context.getSystemService(AlarmManager::class.java)?.cancel(pending(context))
        }

        private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 0, Intent(context, AppLockReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
