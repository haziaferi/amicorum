# Fresh-eyes audit of main, 2026-12-14

Scope: `main` at `0a35bb6`, after PR #9. Five reviewers, each new to the repository, read one area apiece:

- reminders, dates and widgets;
- data, sync conflicts and backup;
- the vault and the app lock;
- the home, detail and settings screens;
- sheets, groups, the add form and the theme.

They used the fresh-eyes-audit reviewer prompt (`reviewer-v2`). Its verifier rules were applied by hand. Every finding kept here was read in the code at the cited line. A finding that says something is missing was searched for first, so no grep finds it elsewhere.

The prompts ran unmeasured on this repository: there was no `claude` CLI, so no seeded corpus was scored, and fresh subagents ran in place of `audit_run.py`.

Fixes land in commit `1fc05c4`, through the PR from branch `main-gaps`. Every fix has a test. Every fix except the Back guard was reverted once to see its test fail (see "Controls").

## Fixed

| # | Gap | Where | Test |
|---|---|---|---|
| 1 | Opening the app after 09:00 rebuilds the plan, which cancels today's inexact alarm if it has not fired yet. The new plan starts from now, so that day's nudge never came. A rebuild now also plans from midnight and shows, late, whatever fell due earlier today, has not been shown, and is still due by the current records. | `ReminderScheduler.missedToday` | `aRebuildAfterNineShowsTodaysNudgeThatHadNotFiredYet`, `aCheckInAnsweredSinceItWasDueIsNotShownLate` |
| 2 | A nudge was marked as shown by its instant. After a flight west, 09:00 local is another instant, so the same day's birthday came twice. It is now marked by local day. | `ReminderScheduler.deliveredKey` | `aNudgeThatFiredIsNotShownAgainByALaterRebuildOrAfterAFlight` |
| 3 | A first reach-out whose date did not parse (another writer, an old backup) stayed "latest" for ever, and every real log behind it was hidden. | `Classify.kt latestContact` | `anUnreadableFirstReachOutDoesNotHideTheRealOnes` |
| 4 | The person page promised "Next nudge around …" in quiet mode and for an archived friend, where the scheduler plans none. | `DetailScreen.kt RemindersCard` | `noNudgeIsPromisedInQuietModeOrForAnArchivedFriend`, `anArchivedFriendIsPromisedNoNudge` |
| 5 | A cadence under a day (`0.5`) was read as 0 and written back as 0. An unreadable one (`"abc"`) was kept on every save. Either way, the app's own next backup was refused at import. Such a cadence now reads as none and is left out on save. | `JsNumberIntSerializer`, `Records.mergeOver` | `aCadenceUnderADayIsReadAsNoneAndTheBackupStillImports` |
| 6 | The vault steps, once set aside, came back every time home did: after any screen, and after the app lock. They now come back only when the vault's state changes, or from the banner (D-R40). | `HomeScreen.kt` | `aVaultSheetSetAsideStaysAsideWhenHomeComesBack` |
| 7 | The notification's "Logged it" logged twice on a second press during a cold start, and acted on a friend archived since. It now has the widget tick's 60 s guard and archived check; "Next week" skips archived friends too. | `ReminderActions.kt` | `aSecondPressWithinAMinuteDoesNotLogTwice`, `aNudgeForAFriendArchivedSinceDoesNothing` |
| 8 | A sheet's action ran again when tapped while the sheet slid away. "Import 12 selected" imported 24, with no undo, and log and note sheets saved twice. While closing, `AppSheet` now takes no taps and offers no TalkBack actions. | `SheetCore.kt AppSheet` | `aSecondTapOnImportWhileTheSheetSlidesAwayImportsNothingMore` |
| 9 | The conflict scan read a failed read as "absent". A conflict copy could then be adopted over a record it could not read, or an index copy deleted unmerged. A failed read is now left for the next scan. | `Conflicts.readSettled` | `conflictAFailedReadLeavesTheCopyForTheNextScan` |
| 10 | With the data shut (R45), an import toasted "Backup imported" but reached memory only, and the unlock reloaded the folder over it. Export said "Choose a sync folder first" for a folder that was chosen. Both now say to open the data first, and change nothing. | `SettingsActions.kt` | `withTheDataShutBackupSaysToOpenItFirstAndChangesNothing` |
| 11 | A recovery key copied in the vault steps stayed on the clipboard when the steps were closed before the check. | `VaultSheets.kt close()` | `closingTheStepsTakesACopiedKeyOffTheClipboard` |
| 12 | Two quick taps on Back on Groups or Settings popped home too and left an empty screen. Both now pop only while on top, as Add, Friend and Group detail already did. | `GroupsDestinations.kt`, `AppNavHost.kt` | none: there is no nav harness, and the guard is the one the other three use |
| 13 | "a Amicorum backup" | `SettingsActions.kt`, `Backup.kt` | `importRefusesWhatItCannotUse` |

## Controls

Each fix above, except 12 and 13, was reverted in place while its test ran (`_axis-harvest-2026-12-11/main-gaps/control.py`), then put back. Round 1 reverted fixes 1 and 3-11; round 2 reverted fix 2 alone.

With its fix reverted, every test in the table failed, 15 in all (`conflictAFailedReadLeavesTheCopyForTheNextScan` in both `StorageTest` and `EncryptedStorageTest`). Three of them needed a change first:

- `withTheDataShutBackupSaysToOpenItFirstAndChangesNothing` hung instead of failing: without the guard the import asks "Replace this device’s data?", and nothing answered. It now answers "no" if asked, and fails on the question.
- `anArchivedFriendIsPromisedNoNudge` passed with the fix reverted: an archived friend's page leaves at once unless it is opened from a group, so the line was never there to find. It now opens the page as a group member does, and checks the page is showing.
- `aNudgeThatFiredIsNotShownAgainByALaterRebuildOrAfterAFlight` passed with the fix reverted: posting the same notification id again only replaces the one showing, so the count stayed 1. The nudge is now swiped away first, so a second post shows.

With the fixes in place, all three pass.

## SPEC

Sections 2, 3, 4 and 7, D-R40 and D-R43 state the fixed behaviour, and the citations moved with the code. Run against `0a35bb6`, speccheck raises ASK on R12, R15-R17, R37, R42, R45 and R46, and BLOCK on R16 and R47. In each of those rules only citation line numbers changed (`_axis-harvest-2026-12-11/main-gaps/wording_diff.py` lists the blocks whose words changed: none is an owner rule). REPORT findings went from 1259 to 1259.

## Needs a decision

| # | Question | Where | Why it is not a plain fix |
|---|---|---|---|
| D1 | R10 says an archived friend is left out of "every list". The group page lists archived members, marked "(archived)", and a test pins that. "Manage members" lists only active friends, so an archived member cannot be taken out of the group without restoring them first. Hide them, or list them in Manage members too? | `GroupDetailScreen.kt:87`, `:168` | Either answer changes what the owner sees. |
| D2 | A friend never logged stays "New" for good, but is nudged from `createdAt` all the same. Should "New" end after one cadence, or should the nudge wait for a first log? | `Classify.kt classify`, `Reminders.kt nextCheckIn` | SPEC states both halves. |
| D3 | Bringing an old vault into the folder's vault (D-R44) moves the records, but not `backups/`. Its backups then open with neither key. Re-encrypt them, or say so? | `OldVaults.kt:139` | Rewrites files the user may keep elsewhere. |
| D4 | Choosing another folder in Settings does not clear the cache first. The old folder's people are written into the new folder's vault. Was that a merge on purpose, or should the cache be dropped? | `Records.kt:261-273`, `VaultSession.kt` | Data from one folder lands in another. |
| D5 | Editing a friend saves every field of the form. A change made meanwhile (cadence set on the person page, a sync merge) is written back to the form's old value. Save only the fields the form changed? | `AddForm.kt:96-98`, `:191-197` | Needs a field-level merge, plus the draft rules that go with it. |
| D6 | The restore question says "Everything here is replaced". Through sync it replaces the other phones' data too. Reword? | `SettingsActions.kt` | User-facing copy. |
| D7 | No receiver for a time-zone change or a revoked exact-alarm grant. The missed-today pass (fix 1) now shows a nudge lost that way at the next rebuild, not at its time. | `ReminderScheduler.kt` | Adds receivers and manifest entries. |
| D8 | After a reboot with the app lock on, widgets show names until the app is opened: the boot receiver does not paint the locked face, and the grace alarm is lost. | `AppContainer.kt:71-72`, `BootReceiver` | Changes what the home screen shows before any unlock. |
| D9 | The scan's `adopt()` can overwrite a save made while it waited on the folder. Indexes are guarded (`mergeIndex`); records are not. | `Conflicts.kt adopt` | Needs a compare-and-write on records. |
| D10 | Undo of an entry whose friend was deleted since toasts "Undone" and does nothing. | `Feedback.kt:97-99` | Reversers return nothing to check. |
| D11 | Rotation drops the contacts-import ticks. Process death (the photo or contact picker) drops the whole add form. | `AddScreen.kt:127`, `AddDestination.kt:16` | Saved-state design. |
| D12 | `GroupSheet` has no closing guard, and does not push onto the sheet stack, so a toast raised under it is hidden. | `GroupSheets.kt:71` | It is the one sheet not built on `AppSheet`. |
| D13 | A `.lost` copy cannot be recovered by renaming it under encryption, because the name is sealed into the file. | `Conflicts.kt:167`, SPEC §3 | SPEC promises a hand recovery. |
| D14 | The `AfterMessage` pending log is kept in memory only. The vault key is not wiped on close. | `HomeIntegrations.kt:25`, `Aead.kt:91` | Lifecycle and threat-model choices. |

## Left as they are (minor)

- Copy:
  - "Tap to change" on a line that cannot be tapped (`SettingsScreen.kt:289`).
  - "Try again" gives no feedback (`VaultSheets.kt`).
  - The due line has no years branch: "Due in 37 months" (`DetailFormat.kt:159`).
- TalkBack:
  - The search placeholder is a stop of its own (`HomeScreen.kt:485`).
  - The recovery key is read twice (`VaultSheets.kt:461`).
  - "Edit event", "Delete event", "Restore" and "Undo" do not name their item (`GroupDetailScreen.kt:261-263`, `ListSheets.kt:167`, `:203`).
- An empty recovery-key file is left if the process dies during the save (`VaultSheets.kt`).
- SPEC wording that says more than the code:
  - "four times a cadence";
  - "noon absorbs any timezone";
  - gift ideas "oldest first";
  - the resume handler "only re-reads the clock";
  - the route table omits the vault banners and the lock rows;
  - the Authenticator's "forged callback";
  - "open forgetmenot" where the app says "open Amicorum";
  - "All sixteen sheets" (there are 25).
- SPEC citations whose line moved and the checker does not see: about forty, listed per file in the reviewers' reports.

## Withdrawn

- "The toast's Undo can undo another change": `showWithUndo` takes the change's id when it is recorded.
- "Monthly events on the 31st skip short months": they clamp to the month's last day.

## Not reviewed

- The release build under R8 on a device.
- The widgets' Glance layouts on a launcher.
- Anything that needs a second phone: real sync timing and conflict files written by Syncthing itself.
