package com.hazia.amicorum.ui.screens.detail

import com.hazia.amicorum.data.Records
import com.hazia.amicorum.domain.Gift
import com.hazia.amicorum.domain.addContact
import com.hazia.amicorum.domain.isoTimestamp
import com.hazia.amicorum.domain.localDateISO
import com.hazia.amicorum.domain.uid
import com.hazia.amicorum.domain.withFact
import com.hazia.amicorum.domain.withFactEdited
import com.hazia.amicorum.ui.sheets.EntryList
import com.hazia.amicorum.ui.sheets.RecentChanges
import com.hazia.amicorum.ui.sheets.Toaster
import com.hazia.amicorum.ui.sheets.undoAddedEntry
import com.hazia.amicorum.ui.sheets.undoRemovedContact
import java.time.ZonedDateTime

// What the detail screen's taps write (the handlers in renderDetail(), www/js/screens/detail.js).
// Each re-reads the friend first, so a tap never saves over a change made since the screen drew,
// and each undo does nothing once a later change has already put things back. Saves go through
// Records, which reschedules reminders (P3) and does nothing on disk in a read-only session (I6).

fun setAskNext(records: Records, id: String, text: String) {
    val f = records.getFriend(id) ?: return
    records.saveFriend(f.copy(askNext = text))
}

fun clearAskNext(records: Records, id: String) {
    val f = records.getFriend(id) ?: return
    val before = f.askNext
    records.saveFriend(f.copy(askNext = null))
    RecentChanges.record("Cleared what to ask ${f.name}") {
        val x = records.getFriend(id)
        if (x != null && x.askNext.isNullOrEmpty()) records.saveFriend(x.copy(askNext = before))
    }
    Toaster.showWithUndo("Cleared")
}

fun addGift(records: Records, id: String, text: String, now: ZonedDateTime) {
    val f = records.getFriend(id) ?: return
    val entry = Gift(id = uid(), text = text, addedAt = isoTimestamp(now.toInstant()))
    records.saveFriend(f.copy(gifts = f.gifts + entry))
    RecentChanges.record("Gift idea for ${f.name}") {
        val x = records.getFriend(id)
        if (x != null && x.gifts.any { it.id == entry.id }) records.saveFriend(x.copy(gifts = x.gifts.filter { it.id != entry.id }))
    }
    Toaster.showWithUndo("Gift idea saved")
}

fun removeGift(records: Records, id: String, giftId: String) {
    val f = records.getFriend(id) ?: return
    val entry = f.gifts.firstOrNull { it.id == giftId } ?: return
    records.saveFriend(f.copy(gifts = f.gifts.filter { it.id != giftId }))
    RecentChanges.record("Removed a gift idea for ${f.name}") {
        val x = records.getFriend(id)
        if (x != null && x.gifts.none { it.id == entry.id }) records.saveFriend(x.copy(gifts = x.gifts + entry))
    }
    Toaster.showWithUndo("Removed “${entry.text}”")
}

/** Adds a fact learned [today] (YYYY-MM-DD); blank text adds nothing. Undoable. */
fun addFact(records: Records, id: String, label: String, text: String, today: String) {
    val f = records.getFriend(id) ?: return
    val (updated, fact) = withFact(f, label, text, today) ?: return
    records.saveFriend(updated)
    RecentChanges.record("Added “${fact.label}” for ${f.name}", undoAddedEntry(records, id, EntryList.FACTS, fact.id))
    Toaster.showWithUndo("Added “${fact.label}”")
}

/** Rewrites a fact; Undo puts the old wording back unless it has been changed again since. */
fun editFact(records: Records, id: String, factId: String, label: String, text: String, today: String) {
    val f = records.getFriend(id) ?: return
    val before = f.facts.firstOrNull { it.id == factId } ?: return
    val updated = withFactEdited(f, factId, label, text, today) ?: return
    val after = updated.facts.first { it.id == factId }
    records.saveFriend(updated)
    RecentChanges.record("Changed “${before.label}” for ${f.name}") {
        val x = records.getFriend(id)
        if (x != null && x.facts.any { it == after }) records.saveFriend(x.copy(facts = x.facts.map { if (it.id == factId) before else it }))
    }
    Toaster.showWithUndo("Saved “${after.label}”")
}

fun removeFact(records: Records, id: String, factId: String) {
    val f = records.getFriend(id) ?: return
    val at = f.facts.indexOfFirst { it.id == factId }.takeIf { it >= 0 } ?: return
    val entry = f.facts[at]
    records.saveFriend(f.copy(facts = f.facts.filter { it.id != factId }))
    RecentChanges.record("Removed “${entry.label}” for ${f.name}") {
        val x = records.getFriend(id)
        // Back in its old place, so the list reads as it did.
        if (x != null && x.facts.none { it.id == entry.id }) {
            records.saveFriend(x.copy(facts = x.facts.toMutableList().apply { add(at.coerceAtMost(size), entry) }))
        }
    }
    Toaster.showWithUndo("Removed “${entry.label}”")
}

fun removeDate(records: Records, id: String, dateId: String) {
    val f = records.getFriend(id) ?: return
    val entry = f.dates.firstOrNull { it.id == dateId } ?: return
    val label = entry.label.ifEmpty { "a date" }
    records.saveFriend(f.copy(dates = f.dates.filter { it.id != dateId }))
    RecentChanges.record("Removed “$label” for ${f.name}") {
        val x = records.getFriend(id)
        if (x != null && x.dates.none { it.id == entry.id }) records.saveFriend(x.copy(dates = x.dates + entry))
    }
    Toaster.showWithUndo("Removed “$label”")
}

fun removeContact(records: Records, id: String, contactId: String, now: ZonedDateTime) {
    val f = records.getFriend(id) ?: return
    val entry = f.contacts.firstOrNull { it.id == contactId } ?: return
    records.saveFriend(f.copy(contacts = f.contacts.filter { it.id != contactId }))
    RecentChanges.record("Removed a reach-out with ${f.name}", undoRemovedContact(records, id, entry))
    Toaster.showWithUndo("Removed the reach-out on " + shortDate(entry.date, now))
}

/** The pause switch; the whole row toggles. */
fun togglePause(records: Records, id: String) {
    val f = records.getFriend(id) ?: return
    records.saveFriend(f.copy(paused = !f.paused))
}

/** Pause until [day] (YYYY-MM-DD); a day that is not after today clears it, as the JS did. */
fun setPausedUntil(records: Records, id: String, day: String?, now: ZonedDateTime) {
    val f = records.getFriend(id) ?: return
    val value = day?.takeIf { it.isNotEmpty() && it > localDateISO(now) }
    records.saveFriend(f.copy(pausedUntil = value))
}

fun clearSnooze(records: Records, id: String) {
    val f = records.getFriend(id) ?: return
    records.saveFriend(f.copy(snoozedUntil = null))
}

/**
 * Archive: deletes nothing and can be undone, so it acts at once instead of asking first. The
 * caller goes home; the toast is app-wide, so it outlives this screen.
 */
fun archiveFriend(records: Records, id: String) {
    val f = records.getFriend(id) ?: return
    records.saveFriend(f.copy(archived = true))
    RecentChanges.record("Archived ${f.name}") {
        val x = records.getFriend(id)
        if (x != null && x.archived) records.saveFriend(x.copy(archived = false))
    }
    Toaster.showWithUndo("Archived ${f.name}")
}
