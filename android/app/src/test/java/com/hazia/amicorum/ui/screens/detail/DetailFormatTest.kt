package com.hazia.amicorum.ui.screens.detail

import com.hazia.amicorum.domain.Contact
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.FriendDate
import com.hazia.amicorum.domain.Note
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

// The formatting and selection rules behind renderDetail() (www/js/screens/detail.js): the
// pure parts, so the screen test can stay about what is drawn and what a tap does.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DetailFormatTest {
    private val zone: ZoneId = ZoneId.systemDefault()
    private val now = ZonedDateTime.of(2026, 10, 19, 10, 0, 0, 0, zone)

    @Test fun shortDateDropsTheYearOnlyInsideTheCurrentYear() {
        assertEquals("Oct 12", shortDate("2026-10-12T12:00:00.000Z", now, Locale.US))
        assertEquals("Oct 12, 2024", shortDate("2024-10-12T12:00:00.000Z", now, Locale.US))
        assertEquals("12 Oct", shortDate("2026-10-12T12:00:00.000Z", now, Locale.UK))
        // A plain local timestamp (the snooze row's "<day>T12:00:00") reads as local time.
        assertEquals("Oct 26", shortDate("2026-10-26T12:00:00", now, Locale.US))
        assertEquals("", shortDate("not a date", now, Locale.US))
    }

    @Test fun lastInTouchNamesTheKindOfTheNewestReachOut() {
        assertEquals("No reach-outs logged yet", lastInTouchLine(Friend(id = "a"), now))
        val f = Friend(id = "a", contacts = listOf(
            Contact("c1", "2026-10-01T10:00:00.000Z", "call"),
            Contact("c2", "2026-10-17T10:00:00.000Z", "meet"),
        ))
        assertEquals("Last in touch 2 days ago, in person", lastInTouchLine(f, now))
        val plain = Friend(id = "a", contacts = listOf(Contact("c1", "2026-10-17T10:00:00.000Z")))
        assertEquals("Last in touch 2 days ago", lastInTouchLine(plain, now))
    }

    @Test fun dueStatusSaysWhereTheFriendStandsAgainstTheirCadence() {
        fun f(date: String, cadence: Int = 14, paused: Boolean = false) =
            Friend(id = "a", cadenceDays = cadence, paused = paused, contacts = listOf(Contact("c", date)))
        assertEquals(DueStatus("Due 9 days ago", true), dueStatus(f("2026-09-26T12:00:00.000Z"), now))
        assertEquals(DueStatus("Due today", true), dueStatus(f("2026-10-05T12:00:00.000Z"), now))
        assertEquals(DueStatus("Due in 9 days", false), dueStatus(f("2026-10-14T12:00:00.000Z"), now))
        assertEquals(DueStatus("Due in 5 months", false), dueStatus(f("2026-10-01T12:00:00.000Z", cadence = 182), now))
        assertNull("nothing logged: the line above says so", dueStatus(Friend(id = "a"), now))
        assertNull("paused: the pause row says so", dueStatus(f("2026-09-26T12:00:00.000Z", paused = true), now))
    }

    @Test fun birthdayTodayMatchesMonthAndDayAndKeepsLeapDayOnThe28th() {
        assertTrue(birthdayIsToday("1990-10-19", LocalDate.of(2026, 10, 19)))
        assertFalse(birthdayIsToday("1990-10-20", LocalDate.of(2026, 10, 19)))
        assertFalse(birthdayIsToday(null, LocalDate.of(2026, 10, 19)))
        assertTrue(birthdayIsToday("2000-02-29", LocalDate.of(2027, 2, 28)))
        assertFalse(birthdayIsToday("2000-02-29", LocalDate.of(2028, 2, 28)))
        assertTrue(birthdayIsToday("2000-02-29", LocalDate.of(2028, 2, 29)))
    }

    @Test fun datesSortSoonestFirstAndAOneOffKeepsItsPastDay() {
        val f = Friend(id = "a", dates = listOf(
            FriendDate("d1", "Move", "2026-12-01", yearly = false),
            FriendDate("d2", "Interview", "2026-10-01", yearly = false),
            FriendDate("d3", "Name day", "2000-11-02", yearly = true),
            FriendDate("d4", "Broken", "nope", yearly = false),
        ))
        val sorted = sortedDates(f, now)
        assertEquals(listOf("d2", "d3", "d1", "d4"), sorted.map { it.first.id })
        assertEquals(LocalDate.of(2026, 10, 1), sorted[0].second!!.toLocalDate())
        assertEquals(LocalDate.of(2026, 11, 2), sorted[1].second!!.toLocalDate())
        assertNull(sorted[3].second)
    }

    private fun ids(entries: List<TimelineEntry>) = entries.map {
        when (it) {
            is TimelineEntry.ReachOut -> it.contact.id
            is TimelineEntry.NoteEntry -> it.note.id
            is TimelineEntry.Event -> it.date.id
        }
    }

    private val lived = Friend(
        id = "a",
        contacts = listOf(Contact("c1", "2026-10-10T10:00:00.000Z"), Contact("c2", "2025-06-01T10:00:00.000Z", "call")),
        notes = listOf(Note("n1", "2026-10-12T10:00:00.000Z", "Started at the bakery"), Note("n2", "2026-03-02T10:00:00.000Z", "x"), Note("bad", "nope", "y")),
        dates = listOf(
            FriendDate("d1", "Moved to Porto", "2026-10-05"),
            FriendDate("d2", "Interview", "2026-12-01"), // still to come: the dates card's
            FriendDate("d3", "Today", "2026-10-19"), // today: still the dates card's
            FriendDate("d4", "Name day", "2000-01-20", yearly = true), // yearly: never history
        ),
    )

    @Test fun theTimelineMergesReachOutsNotesAndPastOneOffsNewestFirst() {
        assertEquals(listOf("n1", "c1", "d1", "n2", "c2", "bad"), ids(timelineOf(lived, now)))
    }

    @Test fun theTimelineNarrowsByKindAndByRange() {
        assertEquals(listOf("c1", "c2"), ids(timelineOf(lived, now, TimelineKind.REACH_OUTS)))
        assertEquals(listOf("n1", "n2", "bad"), ids(timelineOf(lived, now, TimelineKind.NOTES)))
        assertEquals(listOf("d1"), ids(timelineOf(lived, now, TimelineKind.EVENTS)))
        assertEquals(listOf("n1", "c1", "d1"), ids(timelineOf(lived, now, range = TimeRange.MONTH)))
        assertEquals(listOf("n1", "c1", "d1", "n2"), ids(timelineOf(lived, now, range = TimeRange.YEAR)))
        assertEquals(listOf("c1"), ids(timelineOf(lived, now, TimelineKind.REACH_OUTS, TimeRange.MONTH)))
    }

    @Test fun aOneOffIsPastOnlyFromTheDayAfter() {
        val today = now.toLocalDate()
        assertTrue(isPastEvent(FriendDate("d", "", "2026-10-18"), today))
        assertFalse(isPastEvent(FriendDate("d", "", "2026-10-19"), today))
        assertFalse(isPastEvent(FriendDate("d", "", "2026-10-18", yearly = true), today))
        assertFalse(isPastEvent(FriendDate("d", "", "nope"), today))
    }

    @Test fun firstNameIsTheNameUpToTheFirstSpace() {
        assertEquals("Ana", firstName("Ana María López"))
        assertEquals("Bo", firstName("Bo"))
    }
}
