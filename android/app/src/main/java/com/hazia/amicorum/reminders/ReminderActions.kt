package com.hazia.amicorum.reminders

import com.hazia.amicorum.data.Closed
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.data.StartResult
import com.hazia.amicorum.domain.SNOOZE_DAYS
import com.hazia.amicorum.domain.addContact
import com.hazia.amicorum.domain.isoTimestamp
import com.hazia.amicorum.domain.latestContact
import com.hazia.amicorum.domain.localDateISO
import com.hazia.amicorum.domain.parseInstant
import com.hazia.amicorum.widget.WidgetTick
import java.time.Duration
import com.hazia.amicorum.ui.sheets.EntryList
import com.hazia.amicorum.ui.sheets.RecentChanges
import com.hazia.amicorum.ui.sheets.undoAddedEntry
import kotlinx.coroutines.Deferred
import java.time.ZonedDateTime

/** A nudge's button pressed on a phone whose vault needs unlocking (SPEC R45): nothing was saved. */
const val LOCKED_NUDGE = "Not saved — Amicorum is locked. Open it to unlock; this reminder stays until then."

sealed interface ActionOutcome {
    /** "Logged — nice." */
    data class Logged(val name: String) : ActionOutcome
    /** "Next nudge for Ana in a week" / "Next nudges in a week". */
    data class Snoozed(val names: List<String>) : ActionOutcome
    /** The sync folder did not load, or holds data this phone cannot read: nothing may be written (I6). */
    data object ReadOnly : ActionOutcome
    /** The vault needs unlocking on this phone; nothing was written, and the nudge stays (SPEC R45). */
    data object Locked : ActionOutcome
    /** The ids are no longer friends. */
    data object NothingToDo : ActionOutcome
}

/**
 * What the nudge's buttons do (SPEC §4 "The nudge's buttons"). The JS app was brought forward and
 * ran logContactQuick() / snoozeFriends(); here the receiver does it in the background, so it
 * first waits for the cold-start load ([started]) and must run on the main thread, as every
 * Records call does. Writes are flushed to the folder before returning, since the process may
 * end once the receiver finishes.
 */
object ReminderActions {
    suspend fun perform(
        started: Deferred<StartResult>,
        records: Records,
        action: ReminderAction,
        ids: List<String>,
        now: ZonedDateTime = ZonedDateTime.now(),
        closed: () -> Closed? = { null },
    ): ActionOutcome {
        if (started.await().readOnly || records.store.writesBlocked) return ActionOutcome.ReadOnly
        // Before the friends are looked up: with the data shut none loaded, and the press would
        // read as nothing to do and dismiss the nudge as if it had worked.
        when (closed()) {
            Closed.LOCKED -> return ActionOutcome.Locked
            Closed.FOLDER -> return ActionOutcome.ReadOnly
            null -> {}
        }
        val out = when (action) {
            ReminderAction.LOGGED, ReminderAction.WISHED -> {
                // A grouped nudge has no one friend to log; it never carries this button.
                // An archived friend is in no reminder (R10): a nudge posted before the archive
                // does nothing, as the widget tick does.
                val f = ids.singleOrNull()?.let(records::getFriend)?.takeIf { !it.archived } ?: return ActionOutcome.NothingToDo
                // A second press while the first waited out the cold load is the same one again.
                val last = parseInstant(latestContact(f)?.date)
                if (last != null && Duration.between(last, now.toInstant()).abs() < WidgetTick.DUPLICATE_WINDOW) {
                    records.store.flushWrites()
                    return ActionOutcome.Logged(f.name)
                }
                val (updated, entry) = addContact(f, isoTimestamp(now.toInstant()))
                records.saveFriend(updated) // saves, reschedules, pushes widgets
                // On Settings → Recent changes, as logContactQuick() put it; the system toast has
                // no button, so that list is where a mistaken press is undone.
                RecentChanges.record("Logged ${f.name}", undoAddedEntry(records, f.id, EntryList.CONTACTS, entry.id))
                ActionOutcome.Logged(f.name)
            }
            ReminderAction.LATER -> {
                // That friend's next nudge waits SNOOZE_DAYS, without touching the cadence.
                val until = localDateISO(now.plusDays(SNOOZE_DAYS.toLong()))
                val friends = ids.mapNotNull(records::getFriend).filter { !it.archived }
                if (friends.isEmpty()) return ActionOutcome.NothingToDo
                for (f in friends) records.saveFriend(f.copy(snoozedUntil = until), skipSync = true)
                records.rescheduleReminders()
                ActionOutcome.Snoozed(friends.map { it.name })
            }
        }
        records.store.flushWrites()
        return out
    }
}
