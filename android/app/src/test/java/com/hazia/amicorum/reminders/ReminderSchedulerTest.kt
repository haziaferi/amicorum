package com.hazia.amicorum.reminders

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import org.robolectric.RuntimeEnvironment
import com.hazia.amicorum.data.CachedStore
import com.hazia.amicorum.data.FakeFolder
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.domain.Friend
import com.hazia.amicorum.domain.Settings
import com.hazia.amicorum.domain.hashToId
import org.junit.After
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.ZoneId
import java.time.ZonedDateTime

/** scheduleNativeReminders() on AlarmManager: teardown and rebuild, exactness, I6, boot re-arm, delivery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReminderSchedulerTest {
    private val zone = ZoneId.of("Europe/Rome")
    private val now = ZonedDateTime.of(2026, 10, 18, 12, 0, 0, 0, zone)
    private val created = now.minusDays(200).toInstant().toEpochMilli()

    private lateinit var context: Context
    private lateinit var store: CachedStore
    private lateinit var records: Records
    private lateinit var scheduler: ReminderScheduler
    /** The reminders' own alarms, not the nightly heartbeat (ReminderCatchUpTest covers that). */
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        .filter { shadowOf(it.operation).savedIntent.action == ReminderReceiver.ACTION_FIRE }
    private val notifications get() = shadowOf(context.getSystemService(NotificationManager::class.java))

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        store = CachedStore(FakeFolder())
        records = Records(store)
        scheduler = ReminderScheduler(context, { records }, executor = { it.run() }, clock = { now })
        records.effects = CombinedEffects(scheduler)
    }

    @After fun tearDown() = ShadowAlarmManager.reset()

    private fun ana() = Friend(id = "f1", name = "Ana", paused = true, birthday = "1990-03-14", createdAt = created)
    private fun bo() = Friend(id = "f2", name = "Bo", cadenceDays = 30, createdAt = created)

    @Test fun aRebuildArmsOneExactAllowWhileIdleWakeupPerReminder() {
        records.saveFriend(ana()); records.saveFriend(bo())
        val plan = scheduler.currentPlan()
        assertEquals(2, plan.size)
        assertEquals(plan.map { it.atMs }.sorted(), alarms.map { it.triggerAtMs }.sorted())
        assertTrue(alarms.all { it.type == AlarmManager.RTC_WAKEUP && it.allowWhileIdle })
        assertTrue("exact when allowed", alarms.all { it.windowLengthMs == ShadowAlarmManager.WINDOW_EXACT })
    }

    // A receiver awaits this before finish(): rescheduleReminders() only queues the pass, and a
    // background process may be ended as soon as the receiver is done.
    @Test fun awaitQueuedReturnsOnlyOnceTheQueuedPassHasArmed() = runBlocking {
        val queued = ArrayList<Runnable>()
        val held = ReminderScheduler(context, { records }, executor = { queued += it }, clock = { now })
        records.effects = CombinedEffects(held)
        records.saveFriend(bo())
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { held.awaitQueued() }
        assertFalse(waiter.isCompleted)
        assertEquals(0, alarms.size)
        while (queued.isNotEmpty()) queued.removeAt(0).run()
        waiter.join()
        assertEquals(1, alarms.size)
        assertEquals(1, held.currentPlan().size)
    }

    @Test fun withoutTheExactGrantRemindersStillScheduleInexactly() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        records.saveFriend(ana())
        assertEquals(1, alarms.size)
        assertTrue(alarms.single().windowLengthMs != ShadowAlarmManager.WINDOW_EXACT)
        assertTrue(alarms.single().allowWhileIdle)
    }

    @Test fun everyPassCancelsWhatThePreviousOneArmed() {
        records.saveFriend(ana()); records.saveFriend(bo())
        assertEquals(2, alarms.size)
        records.deleteFriend("f2"); records.rescheduleReminders()
        assertEquals(listOf(hashToId("birthday:f1")), scheduler.currentPlan().map { it.id })
        assertEquals(1, alarms.size)
    }

    @Test fun quietModeTearsDownEveryPendingAlarm() {
        records.saveFriend(ana()); records.saveFriend(bo())
        records.saveSettings(Settings(quietMode = true)); records.rescheduleReminders()
        assertEquals(0, alarms.size)
        records.saveSettings(Settings(quietMode = false)); records.rescheduleReminders()
        assertEquals(2, alarms.size)
    }

    @Test fun aReadOnlySessionLeavesTheScheduleAsItWas() {
        records.saveFriend(ana()); records.saveFriend(bo())
        val before = alarms.map { it.triggerAtMs }
        store.blockWrites()
        records.saveSettings(Settings(quietMode = true))
        records.rescheduleReminders()
        scheduler.rescheduleReminders() // a direct call is gated too
        assertEquals(before, alarms.map { it.triggerAtMs })
    }

    // SPEC §9 "Nothing is saved until a folder is picked": no alarms and no saved plan for friends
    // that will not be there after a restart.
    @Test fun withNoFolderNothingIsArmedOrKept() {
        (store.fs as FakeFolder).picked = false
        runBlocking { store.refreshGrant() } // as the cold-start load does
        records.saveFriend(ana()); records.saveFriend(bo())
        assertEquals(0, alarms.size)
        assertEquals(0, scheduler.currentPlan().size)
    }

    // A grant revoked between launches: the old folder's alarms are cancelled, not left to re-arm at boot.
    @Test fun aRevokedGrantCancelsTheOldPlan() {
        records.saveFriend(ana()); records.saveFriend(bo())
        assertTrue(alarms.isNotEmpty())
        (store.fs as FakeFolder).picked = false
        runBlocking { store.refreshGrant() }
        records.rescheduleReminders()
        assertEquals(0, alarms.size)
        assertEquals(0, scheduler.currentPlan().size)
    }

    // SPEC R41/R45: a vault this phone can no longer open reads as no folder, so the next rebuild
    // (the nightly one, or after an update) cancels its nudges; the unlock rebuilds them.
    @Test fun aClosedVaultsNextRebuildCancelsItsNudges() {
        val folder = com.hazia.amicorum.data.crypto.VaultFolder(FakeFolder())
        folder.openWith(com.hazia.amicorum.data.crypto.Vault.create("blue kettle moss river".toCharArray(), withRecoveryKey = false, kdf = com.hazia.amicorum.data.crypto.testKdf()).key)
        store = CachedStore(folder)
        records = Records(store)
        scheduler = ReminderScheduler(context, { records }, executor = { it.run() }, clock = { now })
        records.effects = CombinedEffects(scheduler)
        records.saveFriend(ana()); records.saveFriend(bo())
        runBlocking { store.flushWrites() }
        assertEquals(2, alarms.size)
        folder.close()
        runBlocking { store.refreshGrant() } // as the cold-start load does
        records.rescheduleReminders()
        assertEquals(0, alarms.size)
        assertEquals(0, scheduler.currentPlan().size)
    }

    @Test fun withNotificationsOffNothingIsCancelledOrArmed() {
        records.saveFriend(ana())
        notifications.setNotificationsEnabled(false)
        records.saveFriend(bo())
        assertEquals(1, alarms.size)
    }

    @Test fun afterABootTheSavedPlanIsReArmedFutureOnly() {
        records.saveFriend(ana()); records.saveFriend(bo())
        val plan = scheduler.currentPlan()
        val am = context.getSystemService(AlarmManager::class.java)
        alarms.toList().forEach { am.cancel(it.operation!!) } // a reboot drops every alarm
        assertEquals(0, alarms.size)
        val later = ReminderScheduler(context, { records }, executor = { it.run() },
            clock = { ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(plan.minOf { it.atMs }), zone) })
        later.rearmFromSavedPlan()
        assertEquals(plan.size - 1, alarms.size)
    }

    // An inexact 09:00 alarm that has not run by the time the app is opened at 09:20: the
    // rebuild cancels it and plans next year's, so today's nudge has to be shown now.
    @Test fun aRebuildAfterNineShowsTodaysNudgeThatHadNotFiredYet() {
        var clockNow = ZonedDateTime.of(2027, 3, 14, 8, 0, 0, 0, zone)
        scheduler = ReminderScheduler(context, { records }, executor = { it.run() }, clock = { clockNow })
        records.effects = CombinedEffects(scheduler)
        records.saveFriend(ana()) // paused for check-ins; her birthday is 14 March
        assertEquals(ZonedDateTime.of(2027, 3, 14, 9, 0, 0, 0, zone).toInstant().toEpochMilli(), scheduler.currentPlan().single().atMs)
        assertEquals(0, notifications.allNotifications.size)

        clockNow = ZonedDateTime.of(2027, 3, 14, 9, 20, 0, 0, zone)
        records.rescheduleReminders()
        assertEquals("🎂 Ana’s birthday", notifications.allNotifications.single().extras.getString("android.title"))
        assertEquals(2028, java.time.Instant.ofEpochMilli(scheduler.currentPlan().single().atMs).atZone(zone).year)
        // Once shown, a later rebuild that day does not show it again.
        clockNow = ZonedDateTime.of(2027, 3, 14, 15, 0, 0, 0, zone)
        records.rescheduleReminders()
        assertEquals(1, notifications.allNotifications.size)
    }

    @Test fun aNudgeThatFiredIsNotShownAgainByALaterRebuildOrAfterAFlight() {
        var clockNow = ZonedDateTime.of(2027, 3, 14, 8, 0, 0, 0, zone)
        scheduler = ReminderScheduler(context, { records }, executor = { it.run() }, clock = { clockNow })
        records.effects = CombinedEffects(scheduler)
        records.saveFriend(ana())
        val r = scheduler.currentPlan().single()
        com.hazia.amicorum.reminders.ReminderNotifications.post(context, r)
        ReminderScheduler.markDelivered(context, r, zone) // as the fired alarm does
        // Read and swiped away, so a second post would show (the same id only replaces it).
        context.getSystemService(NotificationManager::class.java).cancelAll()
        clockNow = ZonedDateTime.of(2027, 3, 14, 11, 0, 0, 0, zone)
        records.rescheduleReminders()
        assertEquals(0, notifications.allNotifications.size)
        // Flown to New York: 09:00 there is another instant, but the same day's birthday.
        val ny = ZoneId.of("America/New_York")
        clockNow = ZonedDateTime.of(2027, 3, 14, 10, 0, 0, 0, ny)
        records.rescheduleReminders()
        assertEquals(0, notifications.allNotifications.size)
    }

    @Test fun aCheckInAnsweredSinceItWasDueIsNotShownLate() {
        val due = ZonedDateTime.of(2026, 10, 18, 9, 0, 0, 0, zone)
        // Last logged 30 days before the due day; a cadence of 30 adds a spread of 0-3 days fixed
        // by the id, so take an id whose spread is 0 and lands the nudge on the 18th.
        val f = (0..50).map { Friend(id = "g$it", name = "Cy", cadenceDays = 30, createdAt = created,
            contacts = listOf(com.hazia.amicorum.domain.Contact("c$it", due.minusDays(30).toInstant().toString()))) }
            .first { com.hazia.amicorum.domain.nextCheckIn(it, due.minusHours(1)) == due }
        var clockNow = due.minusHours(1)
        scheduler = ReminderScheduler(context, { records }, executor = { it.run() }, clock = { clockNow })
        records.effects = CombinedEffects(scheduler)
        records.saveFriend(f)
        // At 09:30 the user logs a reach-out first, then the rebuild runs: nothing to show late.
        clockNow = due.plusMinutes(30)
        records.saveFriend(f.copy(contacts = listOf(com.hazia.amicorum.domain.Contact("now", clockNow.toInstant().toString())) + f.contacts))
        assertEquals(0, notifications.allNotifications.size)
    }

    /** [n] friends whose check-in falls at [due]: last logged 30 days before, with ids whose spread is 0. */
    private fun dueFriends(due: ZonedDateTime, n: Int) = (0..400).asSequence()
        .map { Friend(id = "g$it", name = "Cy$it", cadenceDays = 30, createdAt = created,
            contacts = listOf(com.hazia.amicorum.domain.Contact("c$it", due.minusDays(30).toInstant().toString()))) }
        .filter { com.hazia.amicorum.domain.nextCheckIn(it, due.minusHours(1)) == due }.take(n).toList()

    private fun loggedAt(f: Friend, at: ZonedDateTime) =
        f.copy(contacts = listOf(com.hazia.amicorum.domain.Contact("now", at.toInstant().toString())) + f.contacts)

    private val due = ZonedDateTime.of(2026, 10, 18, 9, 0, 0, 0, zone)
    private var clockNow = due.minusHours(1)
    private fun clocked() {
        scheduler = ReminderScheduler(context, { records }, executor = { it.run() }, clock = { clockNow })
        records.effects = CombinedEffects(scheduler)
    }

    @Test fun aCheckInDueThisMorningWhoseAlarmDidNotRunIsShownLate() {
        clocked()
        records.saveFriend(dueFriends(due, 1).single())
        clockNow = due.plusMinutes(30)
        records.rescheduleReminders()
        assertEquals(1, notifications.allNotifications.size)
    }

    // One nudge named both; answering one of them splits the rest into a nudge of its own, with
    // its own id. Shown already as part of the group, it is not shown again.
    @Test fun aGroupedCheckInThatWasShownIsNotShownAgainForTheOneLeft() {
        clocked()
        val (a, b) = dueFriends(due, 2)
        records.saveFriend(a); records.saveFriend(b)
        val group = scheduler.currentPlan().single { it.kind == ReminderKind.CHECKINS }
        ReminderScheduler.showOnce(context, group, zone) // as the fired alarm does
        context.getSystemService(NotificationManager::class.java).cancelAll()
        clockNow = due.plusMinutes(30)
        records.saveFriend(loggedAt(a, clockNow))
        assertEquals(0, notifications.allNotifications.size)
    }

    @Test fun aGroupedCheckInThatDidNotRunShowsOnlyTheOneLeftOnceOneIsAnswered() {
        clocked()
        val (a, b) = dueFriends(due, 2)
        records.saveFriend(a); records.saveFriend(b)
        clockNow = due.plusMinutes(30)
        records.saveFriend(loggedAt(a, clockNow))
        assertEquals("Thinking of ${b.name}?", notifications.allNotifications.single().extras.getString("android.title"))
    }

    // Only what the last plan armed can be late: a birthday added on the day, after 09:00, was
    // never due to be shown.
    @Test fun aBirthdayAddedOnTheDayAfterNineIsNotShownLate() {
        clockNow = ZonedDateTime.of(2027, 3, 14, 10, 0, 0, 0, zone)
        clocked()
        records.saveFriend(ana())
        assertEquals(0, notifications.allNotifications.size)
    }

    @Test fun quietModeTurnedOffLaterInTheDayShowsNothingLate() {
        clockNow = ZonedDateTime.of(2027, 3, 14, 8, 0, 0, 0, zone)
        clocked()
        records.saveSettings(Settings(quietMode = true))
        records.saveFriend(ana())
        clockNow = ZonedDateTime.of(2027, 3, 14, 11, 0, 0, 0, zone)
        records.saveSettings(Settings(quietMode = false)); records.rescheduleReminders()
        assertEquals(0, notifications.allNotifications.size)
        assertEquals(1, scheduler.currentPlan().size)
    }

    // Recorded before an update, as id@millis: it still counts on its day.
    @Test fun aNudgeRecordedInTheEarlierFormIsNotShownAgain() {
        clockNow = ZonedDateTime.of(2027, 3, 14, 8, 0, 0, 0, zone)
        clocked()
        records.saveFriend(ana())
        val r = scheduler.currentPlan().single()
        context.getSharedPreferences(com.hazia.amicorum.DevicePrefs.REMINDERS, Context.MODE_PRIVATE).edit()
            .putStringSet("delivered", setOf("${r.id}@${r.atMs}")).commit()
        clockNow = ZonedDateTime.of(2027, 3, 14, 9, 20, 0, 0, zone)
        records.rescheduleReminders()
        assertEquals(0, notifications.allNotifications.size)
    }

    // A late inexact alarm can reach the receiver after a rebuild showed its nudge: one post.
    @Test fun anAlarmArrivingAfterTheRebuildShowedItsNudgePostsNothing() {
        clockNow = ZonedDateTime.of(2027, 3, 14, 8, 0, 0, 0, zone)
        clocked()
        records.saveFriend(ana())
        val fire = shadowOf(alarms.single().operation).savedIntent
        clockNow = ZonedDateTime.of(2027, 3, 14, 9, 20, 0, 0, zone)
        records.rescheduleReminders()
        assertEquals(1, notifications.allNotifications.size)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        ReminderReceiver().onReceive(context, fire)
        assertEquals(0, notifications.allNotifications.size)
    }

    @Test fun aFiredAlarmPostsTheNudgeWithItsButtonsOnTheRemindersChannel() {
        records.saveFriend(bo())
        val alarm = alarms.single()
        ReminderReceiver().onReceive(context, shadowOf(alarm.operation).savedIntent)
        val n = notifications.allNotifications.single()
        assertEquals("reminders", n.channelId)
        assertEquals(listOf("Logged it", "Next week"), n.actions.map { it.title.toString() })
        assertEquals("Thinking of Bo?", n.extras.getString("android.title"))
        assertEquals(hashToId("checkin:f2"), notifications.activeNotifications.single().id)
    }

    @Test fun aLockedPhoneSeesTheKindOfNudgeButNoNameAndNoButtons() {
        records.saveFriend(bo())
        ReminderReceiver().onReceive(context, shadowOf(alarms.single().operation).savedIntent)
        val n = notifications.allNotifications.single()
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        val shown = n.publicVersion
        assertEquals("Someone you might think of", shown.extras.getString("android.title"))
        assertEquals(LOCK_SCREEN_TEXT, shown.extras.getCharSequence("android.text").toString())
        assertTrue(shown.actions.isNullOrEmpty())
    }

    @Test fun noLockScreenTitleNamesAnyone() {
        records.saveFriend(ana().copy(paused = false, anniversary = "2015-06-01",
            dates = listOf(com.hazia.amicorum.domain.FriendDate(id = "d1", label = "Ana's move", dateISO = "2026-11-02"))))
        records.saveFriend(bo())
        val plan = scheduler.currentPlan()
        assertEquals(setOf(ReminderKind.BIRTHDAY, ReminderKind.ANNIVERSARY, ReminderKind.DATE, ReminderKind.CHECKIN),
            plan.map { it.kind }.toSet())
        for (r in plan) {
            assertTrue("the unlocked title does name them: ${r.title}", listOf("Ana", "Bo").any { r.title.contains(it) })
            assertFalse(r.lockScreenTitle, listOf("Ana", "Bo", "move").any { r.lockScreenTitle.contains(it) })
        }
        for (k in ReminderKind.entries) {
            val t = Reminder(0, k, "", "", 0).lockScreenTitle
            assertFalse(t, t.isBlank() || listOf("Ana", "Bo").any { t.contains(it) })
        }
    }

    @Test fun aBirthdayNudgeHasOnlyWishedThem() {
        records.saveFriend(ana())
        ReminderReceiver().onReceive(context, shadowOf(alarms.single().operation).savedIntent)
        assertEquals(listOf("Wished them"), notifications.allNotifications.single().actions.map { it.title.toString() })
    }
}
