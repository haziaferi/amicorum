package com.hazia.amicorum.ui.screens.settings

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.LocalActivity
import com.hazia.amicorum.lock.AppLock
import com.hazia.amicorum.lock.Authenticator
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.hazia.amicorum.AppContainer
import com.hazia.amicorum.data.Backup
import com.hazia.amicorum.data.FolderStatus
import com.hazia.amicorum.data.PendingGrant
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.data.SyncSession
import com.hazia.amicorum.domain.plural
import com.hazia.amicorum.ui.sheets.AppIcon
import com.hazia.amicorum.ui.sheets.ArchivedSheet
import com.hazia.amicorum.ui.sheets.AskHost
import com.hazia.amicorum.ui.sheets.FieldLabel
import com.hazia.amicorum.ui.sheets.Glyph
import com.hazia.amicorum.ui.sheets.RecentChanges
import com.hazia.amicorum.ui.sheets.RecentChangesSheet
import com.hazia.amicorum.ui.sheets.SupportIconButton
import com.hazia.amicorum.ui.sheets.SyncConflictsSheet
import com.hazia.amicorum.ui.sheets.TagsSheet
import com.hazia.amicorum.ui.sheets.ThemeSheet
import com.hazia.amicorum.ui.sheets.Toaster
import com.hazia.amicorum.ui.sheets.observeRecords
import com.hazia.amicorum.ui.sheets.rememberAskState
import com.hazia.amicorum.ui.sheets.themeLabel
import com.hazia.amicorum.ui.theme.AppTheme
import com.hazia.amicorum.ui.theme.bottomInsetPadding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.hazia.amicorum.ui.screenHeading

// Port of www/js/screens/settings.js and the settings markup (www/index.html:128-219).

/** What the screen works on. [pickFolder]/[takeGrant] are SafFolder's picker contract and grant. */
class SettingsDeps(
    val records: Records,
    val session: SyncSession,
    val backup: Backup,
    val platform: SettingsPlatform,
    val pickFolder: ActivityResultContract<Uri?, Uri?>,
    val takeGrant: (Uri?) -> PendingGrant,
    /** The picked backup file's text and name, or null when it cannot be read. */
    val readText: suspend (Uri) -> PickedFile?,
    val appLock: AppLock,
    val authenticator: Authenticator,
    /** Why the data is shut, if it is (SPEC R45). */
    val closed: () -> com.hazia.amicorum.data.Closed? = { null },
    /** The folder is picked and its vault not yet set up (SPEC R38): nothing can be written to it. */
    val setupPending: () -> Boolean = { false },
)

/** A file the user picked: its [text], and its [name] when the provider gives one. */
class PickedFile(val text: String, val name: String?)

/** The Settings destination: wires [SettingsScreen] to the app's container. */
@Composable
fun SettingsDestination(onBack: () -> Unit, onGoHome: () -> Unit) {
    val context = LocalContext.current
    val deps = remember {
        val c = AppContainer.from(context)
        SettingsDeps(
            records = c.records, session = c.session, backup = c.backup,
            platform = AndroidSettingsPlatform(c.appContext),
            pickFolder = c.syncFolder.pickContract(),
            takeGrant = c.syncFolder::takeGrant,
            readText = { uri ->
                withContext(Dispatchers.IO) {
                    val resolver = c.appContext.contentResolver
                    runCatching { resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()?.let { text ->
                        // The name opens an encrypted backup: it is sealed to backups/<name>.
                        val name = runCatching {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                        }.getOrNull()
                        PickedFile(text, name)
                    }
                }
            },
            appLock = c.appLock, authenticator = c.authenticator,
            closed = { c.vault.closed },
            setupPending = { c.vault.state.value == com.hazia.amicorum.data.crypto.VaultState.NeedsSetup },
        )
    }
    SettingsScreen(deps, onBack, onGoHome)
}

private enum class SettingsSheet { THEME, RECENT, ARCHIVED, TAGS, CONFLICTS }

// What the two system screens are for, said before the app hands over to them (SPEC §4).
const val EXACT_TITLE = "Turn on exact reminders?"
const val EXACT_BODY = "Without it, Android may deliver a nudge hours late. On the next screen, switch on " +
    "“Allow setting alarms and reminders” for Amicorum, then come back."
const val BATTERY_TITLE = "Let reminders through on time?"
const val BATTERY_BODY = "Battery optimisation can hold nudges back. Android will ask whether Amicorum may " +
    "run in the background; it only wakes to deliver reminders."
const val LOCK_NAMES_TITLE = "Hide names on the lock screen?"
const val LOCK_NAMES_BODY = "Android decides this for every app. On the next screen, find the lock screen " +
    "options and turn off showing sensitive content when locked (“Sensitive notifications” on some phones). " +
    "Reminders on the lock screen then say only what kind of day it is, such as “A birthday today”."
const val NO_LOCK_TOAST = "Without a screen lock, the lock screen hides nothing"
const val APP_LOCK_ON = "Asks for your fingerprint or screen lock after 5 minutes away, or once the screen turns off. Widgets show no names while it’s locked."
const val APP_LOCK_OFF = "Ask for your fingerprint or screen lock to open Amicorum"
const val APP_LOCK_UNAVAILABLE = "Needs a screen lock on this phone"
const val APP_LOCK_NEEDS_LOCK = "Set a screen lock on this phone first"

@Composable
fun SettingsScreen(deps: SettingsDeps, onBack: () -> Unit, onGoHome: () -> Unit) {
    val records = deps.records
    val actions = remember(deps) { SettingsActions(records, deps.session, deps.backup, deps.closed, deps.setupPending) }
    val ask = rememberAskState()
    val scope = rememberCoroutineScope()
    val rev = observeRecords(records)
    val settings = remember(rev) { records.getSettings() }
    val tagCount = remember(rev) { records.listTags().size }
    val archivedCount = remember(rev) { records.archivedFriends().size }
    val recent by RecentChanges.changes.collectAsStateWithLifecycle()
    val conflicts by deps.session.pendingConflicts.collectAsStateWithLifecycle()
    var sheet by rememberSaveable { mutableStateOf<SettingsSheet?>(null) }

    // System state changes behind the app's back (a grant made in system Settings lands when the
    // user returns), so the status rows re-read on every resume.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val notif = remember(resumes) { deps.platform.notifications() }
    val exact = remember(resumes) { deps.platform.exactAlarmsGranted() }
    val battery = remember(resumes) { deps.platform.batteryUnrestricted() }
    val lockNames = remember(resumes) { deps.platform.lockScreenNames() }
    val canLock = remember(resumes) { deps.authenticator.available() }
    val appLockOn by deps.appLock.on.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    var folder by remember { mutableStateOf<FolderStatus?>(null) }
    LaunchedEffect(rev, resumes) { folder = runCatching { records.store.fsStatus() }.getOrElse { FolderStatus(false, null) } }

    val askNotifications = rememberNotificationAsk(deps.platform) { answer, settingsOpened ->
        resumes++
        Toaster.show(notifToast(answer, settingsOpened))
        if (answer == NotifAnswer.GRANTED) records.rescheduleReminders()
    }
    val folderLauncher = rememberLauncherForActivityResult(deps.pickFolder) { uri ->
        scope.launch { actions.adoptPick { deps.takeGrant(uri) }; folder = records.store.fsStatus() }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val picked = deps.readText(uri)
            if (actions.importText(picked?.text, ask, picked?.name)) onGoHome()
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                SupportIconButton(AppIcon.ARROW_LEFT, "Back", onBack, iconSize = 19.dp)
                Spacer(Modifier.width(8.dp))
                Text("Settings", Modifier.screenHeading(), style = MaterialTheme.typography.headlineSmall)
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).bottomInsetPadding().testTag("settings-list"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Section("Appearance") {
                    NavRow("Theme", themeLabel(settings.skin, settings.mode), dot = true) { sheet = SettingsSheet.THEME }
                }
                Section("Home") {
                    SwitchRow("Smaller home", "Just the three people most worth a hello", settings.smallHome) { actions.toggleSmallHome() }
                }
                Section("Friends") {
                    NavRow("Recent changes", recent.size.toString(), dot = true) { sheet = SettingsSheet.RECENT }
                    Divider()
                    NavRow("Archived friends", archivedCount.toString(), dot = true) { sheet = SettingsSheet.ARCHIVED }
                }
                Section("Reminders") {
                    SwitchRow("Quiet mode", null, settings.quietMode) { actions.toggleQuiet() }
                    Divider()
                    val notifOff = notif != com.hazia.amicorum.ui.screens.settings.NotifStatus.ON
                    ValueRow("Notifications", if (notifOff) "${notif.label} — tap to fix" else notif.label, warn = notifOff) {
                        when {
                            deps.platform.canAskNotifications() -> askNotifications()
                            notif == com.hazia.amicorum.ui.screens.settings.NotifStatus.ON -> { Toaster.show(NOTIF_ON_TOAST); records.rescheduleReminders() }
                            else -> { Toaster.show(NOTIF_BLOCKED_TOAST); deps.platform.openNotificationSettings() }
                        }
                    }
                    Divider()
                    // Each fix leaves the app for a system screen, so a sheet first says what to switch and why.
                    ValueRow("Exact reminders", if (exact) "On" else "Not enabled — tap to fix", warn = !exact) {
                        scope.launch {
                            if (exact || ask.confirm(EXACT_TITLE, EXACT_BODY, "Open settings")) deps.platform.openExactAlarmSettings()
                        }
                    }
                    Divider()
                    // Optimised means the system may hold reminders back; Android's own dialog exempts the app.
                    ValueRow("Battery limits", if (battery) "None" else "May delay — tap to fix", warn = !battery) {
                        scope.launch {
                            if (battery || ask.confirm(BATTERY_TITLE, BATTERY_BODY, "Continue")) deps.platform.openBatterySettings()
                        }
                    }
                    Divider()
                    // The app marks nudges private; the phone's own setting decides whether that counts (R46).
                    ValueRow("Names on lock screen", lockNames.label, warn = lockNames.warn) {
                        scope.launch {
                            when (lockNames) {
                                LockScreenNames.NO_LOCK -> Toaster.show(NO_LOCK_TOAST)
                                LockScreenNames.HIDDEN -> deps.platform.openLockScreenSettings()
                                else -> if (ask.confirm(LOCK_NAMES_TITLE, LOCK_NAMES_BODY, "Open settings")) deps.platform.openLockScreenSettings()
                            }
                        }
                    }
                    Divider()
                    NavRow("Tag check-in defaults", plural(tagCount, " tag", " tags")) { sheet = SettingsSheet.TAGS }
                }
                Section("Privacy") {
                    // R46: turning it on or off asks first, so only the owner changes it.
                    val sub = when { appLockOn -> APP_LOCK_ON; canLock -> APP_LOCK_OFF; else -> APP_LOCK_UNAVAILABLE }
                    SwitchRow("App lock", sub, appLockOn) {
                        when {
                            !appLockOn && !canLock -> Toaster.show(APP_LOCK_NEEDS_LOCK)
                            activity != null -> deps.authenticator.authenticate(activity) { ok ->
                                if (ok) { if (appLockOn) deps.appLock.turnOff() else deps.appLock.turnOn() }
                            }
                        }
                    }
                }
                Section("Sync") {
                    val f = folder
                    NavRow(
                        "Sync folder",
                        when { f == null -> "Checking…"; f.granted -> f.name ?: "Chosen"; else -> "Not set — tap to choose" },
                        icon = AppIcon.FOLDER, chevron = false,
                    ) { folderLauncher.launch(null) }
                    if (conflicts.isNotEmpty()) {
                        Divider()
                        CompositionLocalProvider(LocalContentColor provides AppTheme.colors.warnText) {
                            NavRow("Sync conflicts", conflicts.size.toString(), icon = AppIcon.WARN, background = AppTheme.colors.warnBg) { sheet = SettingsSheet.CONFLICTS }
                        }
                    }
                }
                folder?.let { f ->
                    Text(
                        if (f.granted) "Point Syncthing-fork at this same folder to sync across devices. Tap to change."
                        else "Your data isn’t saved until you pick a folder — ideally one Syncthing-fork already watches.",
                        Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textMuted,
                    )
                }
                Section("About") {
                    NavRow("Export backup", null, icon = AppIcon.DOWNLOAD) { scope.launch { actions.export() } }
                    Divider()
                    NavRow("Import backup", null, icon = AppIcon.UPLOAD) {
                        // Shut, it says so before the picker, not after a file was chosen for nothing.
                        if (actions.importShut()) return@NavRow
                        // application/json, plus what some providers call a .json file.
                        importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                    }
                    Divider()
                    InfoRow("Version", deps.platform.appVersion)
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    val close = { sheet = null }
    when (sheet) {
        SettingsSheet.THEME -> ThemeSheet(records, close)
        SettingsSheet.RECENT -> RecentChangesSheet(close)
        SettingsSheet.ARCHIVED -> ArchivedSheet(records, ask, close)
        SettingsSheet.TAGS -> TagsSheet(records, close)
        SettingsSheet.CONFLICTS -> SyncConflictsSheet(deps.session, ask, close)
        null -> {}
    }
    AskHost(ask)
}

// ── rows ────────────────────────────────────────────────────────────────────

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    FieldLabel(title, Modifier.padding(start = 4.dp, top = 12.dp))
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large) {
        Column(content = content)
    }
}

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = AppTheme.colors.border)

@Composable
private fun RowLabel(label: String, dot: Boolean, icon: AppIcon?, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (dot) { Box(Modifier.size(8.dp).clip(CircleShape).background(AppTheme.colors.decorative)); Spacer(Modifier.width(10.dp)) }
        if (icon != null) { Glyph(icon, 15.dp); Spacer(Modifier.width(10.dp)) }
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** T1: a row that opens something; its value and a chevron on the right. */
@Composable
private fun NavRow(
    label: String,
    value: String?,
    dot: Boolean = false,
    icon: AppIcon? = null,
    chevron: Boolean = true,
    background: Color = Color.Transparent,
    warn: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(background)
            .heightIn(min = AppTheme.sizes.primary)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LabelValue(
            label = { RowLabel(label, dot, icon) },
            value = {
                if (value != null) Text(
                    value,
                    style = if (warn) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium,
                    color = when {
                        warn -> AppTheme.colors.warnText
                        background == Color.Transparent -> AppTheme.colors.textMuted
                        else -> LocalContentColor.current
                    },
                    textAlign = TextAlign.End,
                )
            },
            modifier = Modifier.weight(1f),
        )
        if (chevron) { Spacer(Modifier.width(6.dp)); Glyph(AppIcon.ARROW_RIGHT, 14.dp) }
    }
}

/**
 * A row's label and value side by side, the value taking at most half the row and wrapping there
 * (uncapped, a long one, "May delay — tap to fix", squeezed the label). Once the label's longest
 * word would not fit beside the value, or the value's would not fit its half, the value goes under
 * the label instead: a word never breaks (SPEC §7), "Notification / s" did at large text.
 */
@Composable
private fun LabelValue(label: @Composable () -> Unit, value: @Composable () -> Unit, modifier: Modifier = Modifier) {
    Layout(contents = listOf(label, value), modifier = modifier) { (labels, values), c ->
        val l = labels.first()
        val v = values.firstOrNull()
        val w = c.maxWidth
        if (v == null) {
            val lp = l.measure(Constraints(maxWidth = w))
            return@Layout layout(w, lp.height) { lp.placeRelative(0, 0) }
        }
        val gap = 12.dp.roundToPx()
        val valueW = minOf(v.maxIntrinsicWidth(Constraints.Infinity), w / 2)
        val side = v.minIntrinsicWidth(Constraints.Infinity) <= valueW &&
            l.minIntrinsicWidth(Constraints.Infinity) <= w - gap - valueW
        if (side) {
            val vp = v.measure(Constraints(maxWidth = valueW))
            val lp = l.measure(Constraints(maxWidth = w - gap - vp.width))
            val h = maxOf(lp.height, vp.height)
            layout(w, h) {
                lp.placeRelative(0, (h - lp.height) / 2)
                vp.placeRelative(w - vp.width, (h - vp.height) / 2)
            }
        } else {
            val lp = l.measure(Constraints(maxWidth = w))
            val vp = v.measure(Constraints(maxWidth = w))
            layout(w, lp.height + vp.height) {
                lp.placeRelative(0, 0)
                vp.placeRelative(0, lp.height)
            }
        }
    }
}

/**
 * T1: a status row whose tap fixes it. [warn] draws the value in the warn colour: a state that
 * stops reminders ("Not enabled") must not read like a neutral value such as a theme name.
 */
@Composable
private fun ValueRow(label: String, value: String, warn: Boolean = false, onClick: () -> Unit) =
    NavRow(label, value, chevron = false, warn = warn, onClick = onClick)

@Composable
private fun InfoRow(label: String, value: String) {
    // One stop for TalkBack: "Version, 1.0.0", not the label and the value apart.
    Row(
        Modifier.fillMaxWidth().heightIn(min = AppTheme.sizes.primary).semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textMuted)
    }
}

/** A switch row: the whole row toggles, announced as a switch with its state. */
@Composable
private fun SwitchRow(label: String, sub: String?, on: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AppTheme.sizes.primary)
            .toggleable(on, role = Role.Switch) { onToggle() }
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("switch-$label"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textMuted)
        }
        Switch(checked = on, onCheckedChange = null)
    }
}
