package com.hazia.amicorum.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetDefaults
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.ui.sheetHeading
import com.hazia.amicorum.ui.theme.AppTheme
import com.hazia.amicorum.ui.theme.RowHitArea
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

// The parts every sheet shares: the sheet itself (www/js/ui/overlays.js and the .sheet markup),
// its title row, and the controls at their SPEC §7 size tiers. Public, so the screens that
// build their own sheets (groups) look the same.

/**
 * The open sheets, bottom to top, by token. Only the topmost draws the toast; 0 is the screen.
 * Sheets normally close top first, but a list keeps the answer right if one under closes first.
 */
object SheetStack {
    private val open = MutableStateFlow<List<Long>>(emptyList())
    private var seq = 0L
    val top: StateFlow<Long> get() = _top
    private val _top = MutableStateFlow(0L)

    internal fun push(): Long = (++seq).also { t -> open.update { it + t }; _top.value = open.value.lastOrNull() ?: 0L }
    internal fun pop(token: Long) { open.update { it - token }; _top.value = open.value.lastOrNull() ?: 0L }
}

/** The sheet (token) a composable is drawn in; 0 on a screen. */
val LocalSheetLevel = compositionLocalOf { 0L }

/** Whether the sheet a composable is drawn in has finished sliding in; true on a screen. */
val LocalSheetSettled = compositionLocalOf<State<Boolean>> { mutableStateOf(true) }

/**
 * Focuses [focus] once the sheet has settled. A field focused while the sheet is still sliding up
 * gets its autofill popup placed where the field was: on Android 11 with a password manager on,
 * off the bottom of the screen, where it holds the window focus, so Back freezes the app.
 */
@Composable
fun FocusWhenSettled(focus: FocusRequester) {
    val settled = LocalSheetSettled.current
    LaunchedEffect(focus) {
        snapshotFlow { settled.value }.first { it }
        runCatching { focus.requestFocus() }
    }
}

/**
 * A modal bottom sheet with a heading and a Close button. Every way it closes (Close, back,
 * scrim tap, swipe, or [content]'s own `close()`) ends in [onDismiss], once, which is where the
 * per-sheet hooks of closeOverlay() go. From the moment it starts to slide away, however that
 * began, it takes no taps, keys or TalkBack actions, so an action can run only once. The sheet's pane is named from the live [title], as
 * openOverlay() copied the live heading into aria-label; the title is announced and takes focus
 * as it opens, and [focusTitle] false leaves focus to the content (a prompt's text field).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    focusTitle: Boolean = true,
    /** FLAG_SECURE on the sheet's own window: no screenshots, blank in Recents (the vault steps). */
    secure: Boolean = false,
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val reduced = AppTheme.reducedMotion
    var closing by remember { mutableStateOf(false) }
    val close: () -> Unit = {
        if (!closing) {
            closing = true
            if (reduced) onDismiss()
            else scope.launch { state.hide() }.invokeOnCompletion { onDismiss() }
        }
    }
    val token = remember { SheetStack.push() }
    DisposableEffect(token) { onDispose { SheetStack.pop(token) } }
    val settled = remember { derivedStateOf { state.currentValue == SheetValue.Expanded && state.targetValue == SheetValue.Expanded } }
    // Back, a scrim tap and a swipe report the dismissal only once the slide has ended; from its
    // start, heading for Hidden from an open sheet is closing too.
    val leaving by remember { derivedStateOf { closing || (state.currentValue != SheetValue.Hidden && state.targetValue == SheetValue.Hidden) } }

    ModalBottomSheet(
        onDismissRequest = { if (!closing) { closing = true; onDismiss() } },
        sheetState = state,
        modifier = modifier.then(SheetBeforeScrim),
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = null,
        properties = if (secure) ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn) else ModalBottomSheetDefaults.properties,
    ) {
        SheetHandle()
        AnnounceSheet(title)
        androidx.compose.runtime.CompositionLocalProvider(LocalSheetLevel provides token, LocalSheetSettled provides settled) {
            Box {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 16.dp)
                        .navigationBarsPadding()
                        .semantics { paneTitle = title }
                        // Closing, the sheet takes no more actions: it still shows for the slide,
                        // and a second tap on "Import 12 selected" would import 24 (TalkBack's
                        // double tap goes through the actions, and Enter through the keys, so
                        // those go too).
                        .onPreviewKeyEvent { leaving }
                        .then(if (leaving) Modifier.clearAndSetSemantics { } else Modifier),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SheetTitle(title, close, focus = focusTitle)
                    content(close)
                }
                if (leaving) Box(Modifier.matchParentSize().pointerInput(Unit) {
                    awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                })
                ToastHost(Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

/**
 * Orders the sheet before the scrim behind it for TalkBack. Without it TalkBack could start a
 * new sheet's window on the scrim ("Close sheet"), outside the sheet.
 */
val SheetBeforeScrim: Modifier = Modifier.semantics { isTraversalGroup = true; traversalIndex = -1f }

/**
 * The sheet's drag handle, drawn as Material's is (32 × 4 dp, 22 dp above and below) but as
 * decoration only. Material's own is a TalkBack stop ("Drag handle") and was where TalkBack
 * started some sheets. Swiping the sheet down still closes it, and Close is the button.
 */
@Composable
fun ColumnScope.SheetHandle() {
    Box(
        Modifier
            .align(Alignment.CenterHorizontally)
            .padding(vertical = 22.dp)
            .size(width = 32.dp, height = 4.dp)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), MaterialTheme.shapes.extraLarge),
    )
}

/**
 * Says the sheet's title as it opens, and again when it changes (the onboarding steps). TalkBack
 * starts a new sheet's window on a node of its own choosing and reads neither the pane title nor
 * the window's title (both tried on the emulator), so without this every sheet opened in silence
 * (the walk of 2026-11-01). The call is deprecated on API 36 in favour of pane titles, which do
 * not reach TalkBack from a sheet's own window.
 */
@Composable
fun AnnounceSheet(title: String) {
    val view = LocalView.current
    @Suppress("DEPRECATION")
    LaunchedEffect(title) { view.announceForAccessibility(title) }
}

@Composable
fun SheetTitle(title: String, onClose: () -> Unit, focus: Boolean = true) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            Modifier.weight(1f).then(if (focus) Modifier.sheetHeading(title) else Modifier.semantics { heading() }),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SupportIconButton(AppIcon.X, "Close", onClose)
    }
}

/** The muted line under a sheet's title. */
@Composable
fun SheetIntro(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = AppTheme.colors.textMuted)
}

/** An upper-case section label (`.field-label`). */
@Composable
fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        modifier.semantics { heading() },
        style = MaterialTheme.typography.labelSmall,
        color = AppTheme.colors.textMuted,
    )
}

/** T1: a sheet's Save, full width. */
@Composable
fun SheetSaveButton(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().height(AppTheme.sizes.primary),
        shape = MaterialTheme.shapes.medium,
    ) { Text(label, style = MaterialTheme.typography.labelLarge) }
}

/**
 * T3: an inline text button (Restore, Undo, Cancel, Select all). labelSmall and 8/4 padding so it
 * fits its 32 dp; its hit area is capped at a row's 40 dp so it never reaches the next row.
 */
@Composable
fun InlineTextButton(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    RowHitArea {
        TextButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.heightIn(min = AppTheme.sizes.support),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = color),
        ) { Text(label, style = MaterialTheme.typography.labelSmall) }
    }
}

/** T3: an icon button, drawn at 32 dp; [label] is its accessible name. */
@Composable
fun SupportIconButton(icon: AppIcon, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, iconSize: androidx.compose.ui.unit.Dp = 16.dp) {
    RowHitArea {
        IconButton(onClick = onClick, modifier = modifier.size(AppTheme.sizes.support).semantics { contentDescription = label }) {
            Glyph(icon, iconSize)
        }
    }
}

/**
 * T2: a chip that is chosen or not. Material announces a FilterChip as a checkbox, right for
 * tags; [pickOne] chips (cadence presets, kinds, note filters) are one choice of a set, so they
 * are announced as radio buttons instead.
 */
@Composable
fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, pickOne: Boolean = false) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
        // Outside the chip's own selectable, so this role is the one TalkBack hears.
        modifier = modifier.then(if (pickOne) Modifier.semantics { role = Role.RadioButton } else Modifier)
            .heightIn(min = AppTheme.sizes.choice),
        shape = MaterialTheme.shapes.small,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
        ),
    )
}

/** Re-reads whenever the cache changes: `val rev = observeRecords(records)`, then `remember(rev) { … }`. */
@Composable
fun observeRecords(records: Records): Long {
    val rev by records.store.revision.collectAsStateWithLifecycle()
    return rev
}

/**
 * T2: a date shown in the device's format; tapping opens the system-styled date picker. [value]
 * and [onChange] are ISO `yyyy-MM-dd` (what `<input type="date">` held). [max] caps the pick
 * (the log-date sheet's "no later than today").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    max: LocalDate? = null,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val date = runCatching { LocalDate.parse(value) }.getOrNull()
    val shown = date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) ?: "Pick a date"
    OutlinedButton(
        onClick = { open = true },
        modifier = modifier.fillMaxWidth().heightIn(min = AppTheme.sizes.choice).testTag("date-field")
            .semantics { contentDescription = "$label, $shown" },
        shape = MaterialTheme.shapes.small,
    ) {
        // The button's name already says the date; read again it doubled ("Birthday, Pick a date, Pick a date").
        Text(shown, Modifier.fillMaxWidth().clearAndSetSemantics {}, textAlign = TextAlign.Start, color = MaterialTheme.colorScheme.onSurface)
    }

    if (open) {
        val maxMs = max?.toEpochDay()?.times(DAY_MS)
        val picker = rememberDatePickerState(
            initialSelectedDateMillis = date?.toEpochDay()?.times(DAY_MS),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = maxMs == null || utcTimeMillis <= maxMs
            },
        )
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { ms ->
                        onChange(Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).toLocalDate().toString())
                    }
                    open = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } },
        ) { DatePicker(picker) }
    }
}

private const val DAY_MS = 86_400_000L
