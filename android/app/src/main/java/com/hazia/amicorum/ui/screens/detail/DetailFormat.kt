package com.hazia.amicorum.ui.screens.detail

import android.text.format.DateFormat
import com.hazia.amicorum.domain.CADENCE_PRESETS
import com.hazia.amicorum.domain.CONTACT_KINDS
import com.hazia.amicorum.domain.Contact
import com.hazia.amicorum.domain.FACT_NO_LABEL
import com.hazia.amicorum.domain.Fact
import com.hazia.amicorum.domain.cadenceOf
import com.hazia.amicorum.domain.isPaused
import com.hazia.amicorum.domain.plural
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.FriendDate
import com.hazia.amicorum.domain.Note
import com.hazia.amicorum.domain.daysSince
import com.hazia.amicorum.domain.fmtRelative
import com.hazia.amicorum.domain.latestContact
import com.hazia.amicorum.domain.nextYearlyOccurrence
import com.hazia.amicorum.domain.parseInstant
import java.time.Instant
import java.time.LocalDate
import java.time.Year
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

// The text and selection rules of renderDetail() (www/js/screens/detail.js), kept apart from the
// composables so they can be tested without a layout.

/** Timeline entries drawn before "Show N earlier"; the ring and the sort already use them all. */
const val TIMELINE_SHOWN = 20

/** The timeline's range chips (the JS's NOTE_FILTERS, now over every entry); all time by default. */
enum class TimeRange(val label: String) { MONTH("This month"), YEAR("This year"), ALL("All time") }

/** The timeline's kind chips; everything by default. */
enum class TimelineKind(val label: String) { ALL("Everything"), REACH_OUTS("Reach-outs"), NOTES("Notes"), EVENTS("Events") }

/** A fact's label; one lost on the way in (a broken backup) reads as a note, not a blank line. */
fun factLabel(fact: Fact): String = fact.label.ifBlank { FACT_NO_LABEL }

/**
 * "Pets · 14 Dec": the label and the day the fact was last written, so an old one reads as old.
 * The day is read at local noon, as a past date is on the timeline: a bare date parses as UTC
 * midnight, which west of UTC is the evening before.
 */
fun factHeading(fact: Fact, now: ZonedDateTime): String {
    val day = fact.learned?.let { shortDate("${it}T12:00:00", now) }.orEmpty()
    return if (day.isEmpty()) factLabel(fact) else "${factLabel(fact)} · $day"
}

/**
 * What an empty timeline says, naming whatever emptied it: nothing logged at all, a kind with
 * none ("No notes yet."), or a range with none of that kind ("No notes in this range yet.").
 */
fun timelineEmptyText(f: Friend, now: ZonedDateTime, kind: TimelineKind, range: TimeRange): String {
    if (timelineOf(f, now, TimelineKind.ALL, TimeRange.ALL).isEmpty()) return "Nothing logged yet."
    val what = when (kind) {
        TimelineKind.ALL -> null
        TimelineKind.REACH_OUTS -> "No reach-outs"
        TimelineKind.NOTES -> "No notes"
        TimelineKind.EVENTS -> "No past dates"
    }
    return when {
        range == TimeRange.ALL && what != null -> "$what yet."
        what != null -> "$what in this range yet."
        else -> "Nothing here in this range yet."
    }
}

/** The labels over the two chip rows, so the two choices read as two. */
const val TIMELINE_KIND_LABEL = "Show"
const val TIMELINE_RANGE_LABEL = "When"

/** One row of a person's timeline, with the moment it sorts by (null sorts last). */
sealed interface TimelineEntry {
    val at: Instant?

    data class ReachOut(val contact: Contact, override val at: Instant?) : TimelineEntry
    data class NoteEntry(val note: Note, override val at: Instant?) : TimelineEntry

    /** A one-off date that has passed: a move, a new job, a first day. */
    data class Event(val date: FriendDate, override val at: Instant?) : TimelineEntry
}

/**
 * The person's timeline (SPEC R48): reach-outs, notes and one-off dates already past, newest
 * first, narrowed to [kind] and [range]. Nothing is stored for it; it is read from the lists the
 * record already has. Yearly dates and one-offs from today on stay in the dates card instead.
 */
fun timelineOf(f: Friend, now: ZonedDateTime, kind: TimelineKind = TimelineKind.ALL, range: TimeRange = TimeRange.ALL): List<TimelineEntry> {
    val today = now.toLocalDate()
    val all = buildList {
        if (kind == TimelineKind.ALL || kind == TimelineKind.REACH_OUTS) {
            for (c in f.contacts) add(TimelineEntry.ReachOut(c, parseInstant(c.date, now.zone)))
        }
        if (kind == TimelineKind.ALL || kind == TimelineKind.NOTES) {
            for (n in f.notes) add(TimelineEntry.NoteEntry(n, parseInstant(n.date, now.zone)))
        }
        if (kind == TimelineKind.ALL || kind == TimelineKind.EVENTS) {
            for (d in f.dates) {
                if (d.yearly) continue
                val day = runCatching { LocalDate.parse(d.dateISO) }.getOrNull() ?: continue
                if (day.isBefore(today)) add(TimelineEntry.Event(d, day.atTime(12, 0).atZone(now.zone).toInstant()))
            }
        }
    }
    return all
        .sortedWith(compareByDescending<TimelineEntry, Instant?>(nullsFirst()) { it.at })
        .filter { e ->
            val d = e.at?.atZone(now.zone)
            when (range) {
                TimeRange.ALL -> true
                TimeRange.YEAR -> d != null && d.year == now.year
                TimeRange.MONTH -> d != null && d.year == now.year && d.month == now.month
            }
        }
}

/** Whether a one-off date has passed, so it shows on the timeline and no longer in the dates card. */
fun isPastEvent(d: FriendDate, today: LocalDate): Boolean =
    !d.yearly && runCatching { LocalDate.parse(d.dateISO) }.getOrNull()?.isBefore(today) == true

/**
 * shortDate(): "12 Oct", or "12 Oct 2024" outside the current year, in the locale's order (the
 * best "dMMM" / "dMMMy" pattern, as toLocaleDateString picks one). "" when unparseable.
 */
fun shortDate(iso: String, now: ZonedDateTime, locale: Locale = Locale.getDefault()): String {
    val d = parseInstant(iso, now.zone)?.atZone(now.zone) ?: return ""
    val skeleton = if (d.year == now.year) "dMMM" else "dMMMy"
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(d)
}

/** "Ana" from "Ana María López": the JS's `f.name.split(' ')[0]`. */
fun firstName(name: String): String = name.split(' ')[0]

/** The line under the name: "Last in touch 3 days ago, in person", or that nothing is logged. */
fun lastInTouchLine(f: Friend, now: ZonedDateTime): String {
    val last = latestContact(f) ?: return "No reach-outs logged yet"
    val kind = last.kind?.let { CONTACT_KINDS[it] }
    return "Last in touch " + fmtRelative(daysSince(last.date, now)) + (kind?.let { ", " + it.phrase } ?: "")
}

/**
 * Where the friend stands against their cadence, in the terms Home sorts by: "Due 9 days ago"
 * (Home's "Been a while"), "Due today", "Due in 5 days". Null with nothing logged (the line above
 * says so) or while paused (the pause row says so). [overdue] is true from the due day on.
 */
data class DueStatus(val text: String, val overdue: Boolean)

fun dueStatus(f: Friend, now: ZonedDateTime): DueStatus? {
    val last = latestContact(f) ?: return null
    if (isPaused(f, now)) return null
    val gap = daysSince(last.date, now) - cadenceOf(f)
    return when {
        gap > 0 -> DueStatus("Due " + fmtRelative(gap), true)
        gap == 0 -> DueStatus("Due today", true)
        -gap < 30 -> DueStatus("Due in " + plural(-gap, " day", " days"), false)
        else -> DueStatus("Due in " + plural(Math.round(-gap / 30.0).toInt(), " month", " months"), false)
    }
}

/**
 * Whether today is the birthday, by month and day (nextYearlyOccurrence() has moved on to next
 * year once today's 9am has passed). A 29 February birthday is kept on the 28th in other years,
 * as its reminder is.
 */
fun birthdayIsToday(birthday: String?, today: LocalDate): Boolean {
    if (birthday.isNullOrEmpty() || birthday.length < 10) return false
    val md = birthday.substring(5)
    val todayMd = today.toString().substring(5)
    return md == todayMd || (!Year.isLeap(today.year.toLong()) && md == "02-29" && todayMd == "02-28")
}

/**
 * The friend's own dates, soonest first, each with the day it shows: a yearly one its next
 * occurrence, a one-off its own day. A malformed date sorts last with null. The dates card
 * leaves out one-offs already past, which the timeline shows (isPastEvent()).
 */
fun sortedDates(f: Friend, now: ZonedDateTime): List<Pair<FriendDate, ZonedDateTime?>> =
    f.dates.map { d ->
        d to if (d.yearly) nextYearlyOccurrence(d.dateISO, now)
        else runCatching { LocalDate.parse(d.dateISO).atTime(9, 0).atZone(now.zone) }.getOrNull()
    }.sortedWith(compareBy(nullsLast()) { it.second })

/** The label on the Message button: the friend's preferred channel (MESSAGE_CHANNEL_LABEL). */
fun messageLabel(channel: String?): String = when (channel) {
    "whatsapp" -> "WhatsApp"
    "telegram" -> "Telegram"
    "signal" -> "Signal"
    "email" -> "Email"
    else -> "Message"
}

/** Test tags of the parts the tests read. */
object DetailTags {
    const val NAME = "detail-name"
    const val LAST = "detail-last"
    const val DUE = "detail-due"
    const val AVATAR = "detail-avatar"
    const val TAG = "detail-tag"
    const val ASK_ROW = "detail-ask-row"
    const val DATE_LABEL = "detail-date-label"
    const val CADENCE_ROW = "detail-cadence-row"
    const val PAUSE_ROW = "detail-pause-row"
    const val SNOOZE_CLEAR = "detail-snooze-clear"
    const val HISTORY_DATE = "detail-history-date"
    const val NOTE_TEXT = "detail-note-text"
    const val EVENT_LABEL = "detail-event-label"
    const val FACT_ROW = "detail-fact-row"
    const val TIMELINE_MORE = "detail-timeline-more"
    const val KIND_CHIPS = "detail-kind-chips"
    const val RANGE_CHIPS = "detail-range-chips"
    const val INTEGRATIONS = "detail-integrations"
}
