package com.hazia.amicorum.widget

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import com.hazia.amicorum.AppContainer
import com.hazia.amicorum.WIDGET_PREFS_KEY
import com.hazia.amicorum.data.Closed
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.data.StartResult
import com.hazia.amicorum.domain.addContact
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.isoTimestamp
import com.hazia.amicorum.domain.parseInstant
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant

/** A tap that could not be saved: the folder did not load, or holds data this phone cannot read. */
const val COULD_NOT_SAVE = "Couldn’t save — open Amicorum to check the sync folder"

/** A tap on a phone whose vault needs unlocking (SPEC R45): nothing was saved. */
const val LOCKED_TAP = "Not saved — Amicorum is locked. Open it to unlock, then log it there."

// The id travels as a String: Glance serialises ActionParameters through a Bundle, where a
// Float does not round-trip exactly.
val FriendIdKey = ActionParameters.Key<String>("friendId")

sealed interface TickOutcome {
    data class Logged(val name: String) : TickOutcome
    /** A reach-out within [WidgetTick.DUPLICATE_WINDOW] of this tap is already on the record. */
    data class AlreadyLogged(val name: String) : TickOutcome
    /** The sync folder did not load, or holds data this phone cannot read: nothing may be written (I6). */
    data object ReadOnly : TickOutcome
    /** The vault needs unlocking on this phone; nothing was written (SPEC R45). */
    data object Locked : TickOutcome
    /** The id is no longer an active friend. */
    data object Gone : TickOutcome
    /** The cold-start load did not finish in time; nothing was written. */
    data object TimedOut : TickOutcome
}

/**
 * The widget tick (SPEC §5 "The reverse path"): logs a reach-out without opening the app. The app
 * ships as a fresh install, so there is no queue for the app to drain: the reach-out is written
 * straight to the friend's record, as the app's own Log button would, once the cold-start load
 * ([started]) is done. Runs on the main thread, as every Records call does; the save pushes the
 * widgets and reschedules. Writes are flushed before returning, since the process may end then.
 */
object WidgetTick {
    /**
     * A tap this close to the friend's latest reach-out is the same one again: a cold load takes
     * seconds, and a second tap in that time must not log twice.
     */
    val DUPLICATE_WINDOW: Duration = Duration.ofSeconds(60)

    /**
     * Any reach-out on record within [DUPLICATE_WINDOW] of [now], not only the latest: one dated
     * in the future (another phone's clock) would otherwise stay latest and hide the first tap.
     */
    fun loggedAround(f: Friend, now: Instant): Boolean = f.contacts.any { c ->
        parseInstant(c.date)?.let { Duration.between(it, now).abs() < DUPLICATE_WINDOW } == true
    }

    /** Only the wait for the load is capped; once the save starts, it finishes. */
    const val WAIT_MS = 45_000L

    suspend fun log(
        started: Deferred<StartResult>,
        records: Records,
        id: String,
        now: Instant = Instant.now(),
        waitMs: Long = WAIT_MS,
        closed: () -> Closed? = { null },
    ): TickOutcome {
        val start = withTimeoutOrNull(waitMs) { started.await() } ?: return TickOutcome.TimedOut
        if (start.readOnly || records.store.writesBlocked) return TickOutcome.ReadOnly
        // Before the friend is looked up: with the data shut no one loaded, and the tap would
        // read as someone since deleted.
        when (closed()) {
            Closed.LOCKED -> return TickOutcome.Locked
            Closed.FOLDER -> return TickOutcome.ReadOnly
            null -> {}
        }
        val f = records.getFriend(id)?.takeIf { !it.archived } ?: return TickOutcome.Gone
        if (loggedAround(f, now)) return TickOutcome.AlreadyLogged(f.name)
        records.saveFriend(addContact(f, isoTimestamp(now)).first)
        records.store.flushWrites()
        return TickOutcome.Logged(f.name)
    }
}

/** That friend repainted as just contacted: what the save will push, shown before it lands. */
fun markToday(list: List<FriendSummary>, id: String): List<FriendSummary> =
    list.map { if (it.id == id) it.copy(code = "today", weight = 0.0) else it }

/** What [markTappedToday] replaced, to put back if the tap could not be saved. */
class TapMark(private val before: String?, private val marked: String) {
    /** Puts the old summary back, unless a real push has replaced the marked one since. */
    fun restore(context: Context) = synchronized(widgetPrefsLock) {
        val prefs = widgetPrefs(context)
        if (prefs.getString(WIDGET_PREFS_KEY, null) == marked) prefs.edit().putString(WIDGET_PREFS_KEY, before).commit()
    }
}

/**
 * The tap's own repaint, before the cold-start load: without it a widget tapped in a cold process
 * showed nothing for seconds. The save's push overwrites it with the real summary.
 */
fun markTappedToday(context: Context, id: String): TapMark = synchronized(widgetPrefsLock) {
    val prefs = widgetPrefs(context)
    val before = prefs.getString(WIDGET_PREFS_KEY, null)
    val marked = encodeSummaries(markToday(decodeSummaries(before), id))
    prefs.edit().putString(WIDGET_PREFS_KEY, marked).commit()
    TapMark(before, marked)
}

class LogReachOutAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val id = parameters[FriendIdKey] ?: return
        val app = context.applicationContext
        val container = AppContainer.from(app)
        // The date is stamped at the tap, not when the load finishes.
        val now = Instant.now()
        val mark = markTappedToday(app, id)
        container.appScope.launch { updateAllWidgets(app) }
        withContext(Dispatchers.Main) {
            val out = try {
                WidgetTick.log(container.started, container.records, id, now, closed = { container.vault.closed })
            } catch (e: Exception) {
                Log.e("amicorum", "widget reach-out failed", e)
                null
            }
            when (out) {
                is TickOutcome.Logged -> toast(app, "Logged — nice.")
                is TickOutcome.AlreadyLogged -> toast(app, "Already logged — nice.")
                TickOutcome.ReadOnly -> {
                    undo(app, mark)
                    container.records.pushWidgets() // with the data shut the widgets now say why; read-only, a no-op
                    toast(app, COULD_NOT_SAVE, long = true)
                }
                TickOutcome.Locked -> {
                    undo(app, mark)
                    container.records.pushWidgets()
                    toast(app, LOCKED_TAP, long = true)
                }
                // The summary named someone since archived or deleted: repaint without them.
                TickOutcome.Gone -> { undo(app, mark); container.records.pushWidgets() }
                TickOutcome.TimedOut, null -> {
                    undo(app, mark)
                    toast(app, "Couldn’t save — try again from the app")
                }
            }
        }
    }

    private suspend fun undo(context: Context, mark: TapMark) {
        mark.restore(context)
        updateAllWidgets(context)
    }

    /** A refusal is long: it says why and what to do, and a short toast is gone before it is read. */
    private fun toast(context: Context, message: String, long: Boolean = false) =
        Toast.makeText(context, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
}
