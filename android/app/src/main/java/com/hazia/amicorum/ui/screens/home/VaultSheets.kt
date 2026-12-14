package com.hazia.amicorum.ui.screens.home

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hazia.amicorum.data.VaultSession
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.PassphraseRules
import com.hazia.amicorum.data.crypto.VaultHeader
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.WrongSecretException
import com.hazia.amicorum.data.logError
import com.hazia.amicorum.ui.sheets.AppSheet
import com.hazia.amicorum.ui.sheets.FocusWhenSettled
import com.hazia.amicorum.ui.sheets.InlineTextButton
import com.hazia.amicorum.ui.sheets.SheetIntro
import com.hazia.amicorum.ui.sheets.SheetSaveButton
import com.hazia.amicorum.ui.sheets.Toaster
import com.hazia.amicorum.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The vault steps of the first run (docs/setup-flow-2026-12-11.md, owner's yes 2026-12-11):
// ask whether another device already uses the folder (and if so, wait for its vault), then
// choose a passphrase, see the recovery key, check it, and only then write the vault. A folder
// that already holds a vault asks for its passphrase or recovery key; a folder that cannot take
// one says why. Every step is a sheet like the other first-run steps, with screenshots blocked.

/** Where the vault steps stand. Null: none showing. */
private sealed interface VaultStep {
    data object Question : VaultStep
    data object Waiting : VaultStep
    data object Passphrase : VaultStep
    class Key(val pending: KeyVault.Pending) : VaultStep
    class Check(val pending: KeyVault.Pending) : VaultStep
    class Unlock(val header: VaultHeader) : VaultStep
    class Info(val state: VaultState) : VaultStep
}

/** The vault states that need the owner before anything is saved. */
fun VaultState.needsOwner(): Boolean = this !is VaultState.Unlocked && this != VaultState.NoFolder

/**
 * The vault steps, shown while [vault]'s state needs the owner and they have not set the steps
 * aside. [open] is the caller's flag: true shows them; every way out of them sets it false
 * through [onClosed] (the home banner can set it true again). [chooseFolder] opens the folder picker.
 */
@Composable
fun VaultSteps(
    vault: VaultSession,
    state: VaultState,
    open: Boolean,
    onClosed: () -> Unit,
    chooseFolder: () -> Unit,
    inSyncFolder: (Uri) -> Boolean = { false },
) {
    val context = LocalContext.current
    // Steps that end, closed or dropped for a new state or a new look at the folder, leave no
    // copy of their key on the clipboard, whether the setup finished or not: a finish cut short
    // (the app lock during "Check and finish", a failed write) skips its own clearing. The data
    // key is zeroed only if the check never accepted it; once accepted it is the vault's.
    fun abandon(s: VaultStep) {
        val pending = (s as? VaultStep.Key)?.pending ?: (s as? VaultStep.Check)?.pending ?: return
        clearIfOurs(context, pending.recoveryKey)
        pending.discard()
    }
    // Held by the session, so the steps outlive home leaving the screen (the app lock).
    val looked by vault.looked.collectAsState()
    var step by remember(state, looked) {
        vault.keepSteps(state, create = { mutableStateOf(firstStep(state)) }, drop = { abandon(it.value) })
    }
    val current = step.takeIf { open && state.needsOwner() } ?: return
    val scope = rememberCoroutineScope()

    fun close() {
        abandon(step)
        step = firstStep(state)
        onClosed()
    }

    /**
     * Setup refuses a folder that gained a vault or data since the steps opened: another device's,
     * brought by the sync. Instead of an error, the steps move on to that vault. Any other refusal
     * (the folder still needs setup) is rethrown.
     */
    suspend fun arrivedInstead(e: IllegalStateException, pending: KeyVault.Pending? = null) {
        val now = vault.retry()
        if (now == VaultState.NeedsSetup) throw e
        pending?.discard()
        // Other states (folder gone, plain data) get their own sheet, which says why.
        if (now is VaultState.NeedsSecret || now is VaultState.Unlocked || now == VaultState.HeaderMissing) Toaster.show(ARRIVED_DURING_SETUP)
    }

    val saveFile = rememberLauncherForActivityResult(remember { CreateKeyFile() }) { uri ->
        val key = (step as? VaultStep.Key)?.pending?.recoveryKey ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        if (inSyncFolder(uri)) {
            // The picker made an empty file there; the key never goes in it.
            try { DocumentsContract.deleteDocument(context.contentResolver, uri) } catch (_: Exception) { /* already gone */ }
            Toaster.show("Not in the sync folder — the key would sync next to your data. Pick another place.")
            return@rememberLauncherForActivityResult
        }
        try {
            context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(recoveryFileText(key).toByteArray(Charsets.UTF_8)) }
            Toaster.show("Recovery key saved")
        } catch (e: Exception) {
            logError("could not save the recovery key file", e)
            Toaster.show("Couldn’t save the file — try another place")
        }
    }

    when (current) {
        VaultStep.Question -> OtherDeviceSheet(
            onDismiss = ::close,
            onFirst = { step = VaultStep.Passphrase },
            onOther = { step = VaultStep.Waiting },
        )
        // The state moving on (a header arrived) resets the step to the unlock, through remember(state).
        VaultStep.Waiting -> WaitingSheet(
            onDismiss = ::close,
            onCheck = { vault.retry() },
            onSetUpNew = { step = VaultStep.Passphrase },
        )
        VaultStep.Passphrase -> PassphraseSheet(
            onDismiss = ::close,
            onContinue = { passphrase ->
                val pending = try { vault.prepare(passphrase) } catch (e: IllegalStateException) { arrivedInstead(e); return@PassphraseSheet } finally { passphrase.fill('\u0000') }
                step = VaultStep.Key(pending)
            },
        )
        is VaultStep.Key -> RecoveryKeySheet(
            recoveryKey = current.pending.recoveryKey,
            onDismiss = ::close,
            onCopy = { copySensitive(context, current.pending.recoveryKey); Toaster.show("Copied — paste it where you keep passwords") },
            onSaveFile = { saveFile.launch("amicorum-recovery-key.txt") },
            onContinue = {
                clearIfOurs(context, current.pending.recoveryKey)
                step = VaultStep.Check(current.pending)
            },
        )
        is VaultStep.Check -> CheckKeySheet(
            onDismiss = ::close,
            onShowAgain = { step = VaultStep.Key(current.pending) },
            onCheck = { entered ->
                try { vault.commit(current.pending, entered) } catch (e: IllegalStateException) { arrivedInstead(e, current.pending); return@CheckKeySheet }
                // "Show the key again" can copy it a second time; nothing clears that copy otherwise.
                clearIfOurs(context, current.pending.recoveryKey)
                Toaster.show("Done — your data in this folder is encrypted")
                onClosed()
            },
        )
        is VaultStep.Unlock -> {
            // This phone's own vault was replaced by one made on another device (SPEC D-R44).
            var replaced by remember(current.header) { mutableStateOf(false) }
            LaunchedEffect(current.header) { replaced = vault.replacedThisPhonesVault(current.header) }
            UnlockSheet(
                intro = if (replaced) REPLACED_INTRO else UNLOCK_INTRO,
                onDismiss = ::close,
                onPassphrase = { passphrase ->
                    val brought = try {
                        vault.unlockWithPassphrase(current.header, passphrase)
                    } catch (e: WrongSecretException) {
                        throw if (vault.opensOldVault(current.header, passphrase)) OldPassphraseException() else e
                    } finally {
                        passphrase.fill('\u0000')
                    }
                    Toaster.show(unlockedToast(brought, "Unlocked — this phone will remember it"))
                    onClosed()
                },
                onRecoveryKey = { key ->
                    val brought = vault.unlockWithRecoveryKey(current.header, key)
                    Toaster.show(unlockedToast(brought, RECOVERY_UNLOCKED))
                    onClosed()
                },
            )
        }
        is VaultStep.Info -> FolderStateSheet(
            state = current.state,
            onDismiss = ::close,
            onRetry = { scope.launch { vault.retry() } },
            onWatch = { vault.retry() },
            onChooseFolder = { close(); chooseFolder() },
        )
    }
}

private fun firstStep(state: VaultState): VaultStep = when (state) {
    VaultState.NeedsSetup -> VaultStep.Question
    is VaultState.NeedsSecret -> VaultStep.Unlock(state.header)
    else -> VaultStep.Info(state)
}

/**
 * After an unlock with the recovery key, often because the passphrase is forgotten. No way to
 * change the passphrase yet (R34), so it promises none; short, as a plain toast stays 2.6 s.
 */
internal const val RECOVERY_UNLOCKED = "Unlocked — this phone will remember it. Keep your recovery key."

// ── another vault in the folder (SPEC D-R44) ─────────────────────────────────

internal const val UNLOCK_INTRO =
    "This folder holds Amicorum data from another device or an earlier install. Unlock it once; this phone keeps its own key after that, so you won’t be asked again."

/** This phone's vault was replaced by one set up on another device before the sync met. */
internal const val REPLACED_INTRO =
    "Another phone or tablet set up its own vault in this folder, and your sync app made it the folder’s. Unlock it with the passphrase chosen there; what this phone saved before moves into it."

internal const val OLD_PASSPHRASE =
    "That’s the passphrase of the vault this phone used before. Use the one chosen on your other device."

internal const val OLD_VAULT_BANNER = "Some of your data is still locked under another device’s vault. Tap to bring it in."

internal fun broughtIn(people: Int) = "Unlocked — " + (if (people == 1) "1 person" else "$people people") + " from your earlier vault moved in"

/** The earlier vault was found but could not all move in; this phone kept that vault's key. */
internal const val BRING_IN_FAILED =
    "Unlocked — your earlier data couldn’t all move in yet. You’ll be asked to unlock again next time, to finish it."

/** The other vault's key was right, but what still waits does not open with it either. */
internal const val NOTHING_LEFT = "That vault’s data is all in. What still waits doesn’t open with it, so it stays as it is."

private fun unlockedToast(brought: Int, plain: String) = when {
    brought == VaultSession.BRING_IN_FAILED -> BRING_IN_FAILED
    brought > 0 -> broughtIn(brought)
    else -> plain
}

/** The passphrase typed opens the folder's other vault, not its current one. */
internal class OldPassphraseException : Exception(OLD_PASSPHRASE)

/** Downloads on the phone's own storage, where Save as file starts. */
internal val DOWNLOADS_DOCUMENT: Uri =
    DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")

/**
 * The picker for the recovery-key file, opened in Downloads. Left to itself the picker reopens
 * the last folder picked, which right after setup is the sync folder, where the key is refused.
 * A picker that does not know the place opens where it would have.
 */
internal class CreateKeyFile : ActivityResultContracts.CreateDocument("text/plain") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(DocumentsContract.EXTRA_INITIAL_URI, DOWNLOADS_DOCUMENT)
}

/** The text of the saved recovery-key file. */
internal fun recoveryFileText(key: String) =
    "Amicorum recovery key\n\n$key\n\nIt opens your Amicorum data if the passphrase is forgotten. Anyone who has it and a copy of your sync folder can read your notes, so keep it as private as a password.\n"

/** Copies [text] marked sensitive: Android 13 and later hide it from the clipboard preview. */
private fun copySensitive(context: Context, text: String) {
    val clip = ClipData.newPlainText("Amicorum recovery key", text)
    clip.description.extras = PersistableBundle().apply { putBoolean(EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

/**
 * Empties the clipboard if it still holds [text], so the check step proves a copy kept elsewhere
 * (a password manager, the saved file) rather than what is still on the clipboard.
 */
private fun clearIfOurs(context: Context, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val held = try { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() } catch (_: SecurityException) { null }
    if (held == text) cm.clearPrimaryClip()
}

/** ClipDescription.EXTRA_IS_SENSITIVE, a constant from API 33; the key is read by older versions too. */
private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

// ── the sheets ───────────────────────────────────────────────────────────────

/** A secret field with Show / Hide; no autocorrect, no suggestions, paste allowed. */
@Composable
private fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    isError: Boolean = false,
    imeAction: ImeAction = ImeAction.Next,
    onDone: () -> Unit = {},
) {
    var shown by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().testTag(tag),
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = imeAction),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        supportingText = supporting?.let { { Text(it) } },
        trailingIcon = {
            InlineTextButton(if (shown) "Hide" else "Show", Modifier.semantics { contentDescription = if (shown) "Hide $label" else "Show $label" }) { shown = !shown }
        },
    )
}

/** Runs [action] with the button busy; a wrong secret or a failure becomes [onError]'s message. */
private suspend fun guarded(action: suspend () -> Unit, wrong: String, onError: (String) -> Unit) {
    try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: WrongSecretException) {
        onError(wrong)
    } catch (_: OldPassphraseException) {
        onError(OLD_PASSPHRASE)
    } catch (e: Exception) {
        logError("vault step failed", e)
        onError("Something went wrong reading the folder. Try again in a moment.")
    }
}

/**
 * Asked before a new vault is made in an empty folder. A second phone whose sync app has not
 * copied the folder yet also sees it empty; a vault made there would hide the first phone's
 * data behind a header of its own (SPEC D-R44).
 */
@Composable
private fun OtherDeviceSheet(onDismiss: () -> Unit, onFirst: () -> Unit, onOther: () -> Unit) {
    AppSheet("Is Amicorum on another device?", onDismiss) {
        SheetIntro(OTHER_DEVICE_BODY)
        InlineTextButton("Yes, on another phone or tablet", Modifier.testTag("vault-other-device")) { onOther() }
        SheetSaveButton("No, this is the first", Modifier.testTag("vault-first-device")) { onFirst() }
    }
}

internal const val OTHER_DEVICE_BODY =
    "If another phone or tablet already keeps its Amicorum data in this folder, this phone should open that data, not start a separate vault beside it."

/** Shown when another device's vault reached the folder while this phone was setting up one. */
internal const val ARRIVED_DURING_SETUP = "Your other device’s data just arrived — unlock it instead"

/** How often the waiting sheet looks at the folder again. */
internal const val WAIT_CHECK_MS = 3_000L

/**
 * Waits for the other device's vault to arrive through the sync, looking at the folder every
 * [WAIT_CHECK_MS]. [onCheck] reads it again; once a header is there the state moves on and the
 * steps switch to the unlock by themselves.
 */
@Composable
private fun WaitingSheet(onDismiss: () -> Unit, onCheck: suspend () -> Unit, onSetUpNew: () -> Unit) {
    val scope = rememberCoroutineScope()
    WatchFolder(onCheck)
    AppSheet("Waiting for your other device", onDismiss) {
        SheetIntro(WAITING_BODY)
        Text("Nothing has arrived yet.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("vault-waiting"))
        InlineTextButton("Set up a new vault instead", Modifier.testTag("vault-set-up-new"), color = AppTheme.colors.textMuted) { onSetUpNew() }
        SheetSaveButton("Check now", Modifier.testTag("vault-check-now")) { scope.launch { checkQuietly(onCheck) } }
    }
}

private suspend fun checkQuietly(onCheck: suspend () -> Unit) {
    try { onCheck() } catch (e: CancellationException) { throw e } catch (e: Exception) { logError("folder check failed", e) }
}

/**
 * Runs [onCheck] every [WAIT_CHECK_MS] while the app is in front. A backgrounded app stops
 * reading the folder; coming back starts again.
 */
@Composable
private fun WatchFolder(onCheck: suspend () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(WAIT_CHECK_MS)
                checkQuietly(onCheck)
            }
        }
    }
}

internal const val WAITING_BODY =
    "Your sync app hasn’t copied Amicorum’s data to this phone yet. Check that it syncs this folder on both devices and that the other one is on. This looks again every few seconds and asks for your passphrase as soon as the data is here."

@Composable
private fun PassphraseSheet(onDismiss: () -> Unit, onContinue: suspend (CharArray) -> Unit) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }

    val firstProblem = PassphraseRules.check(first.toCharArray())
    val problem = PassphraseRules.check(first.toCharArray(), second.toCharArray())
    val submit = {
        if (problem == null && !busy) scope.launch {
            busy = true; failed = null
            guarded({ onContinue(first.toCharArray()) }, wrong = "", onError = { failed = it })
            busy = false
        }
    }
    AppSheet("Choose a passphrase", onDismiss, focusTitle = false, secure = true) {
        FocusWhenSettled(focus)
        SheetIntro("It locks your notes about people in the sync folder, on every device. At least ${PassphraseRules.MIN_LENGTH} characters; spaces are fine. Only you will know it — the next step gives you a recovery key in case it is ever forgotten.")
        SecretField(
            first, { first = it; failed = null }, "Passphrase", "vault-passphrase",
            Modifier.focusRequester(focus),
            supporting = if (first.isEmpty()) "A few words of your own, with spaces, work well." else firstProblem?.message ?: "Long enough.",
            isError = first.isNotEmpty() && firstProblem is PassphraseRules.Problem.Guessable,
        )
        SecretField(
            second, { second = it; failed = null }, "Repeat it", "vault-passphrase-repeat",
            supporting = if (second.isNotEmpty() && problem is PassphraseRules.Problem.Mismatch && second.length >= first.length) problem.message else null,
            isError = second.length >= first.length && second.isNotEmpty() && problem is PassphraseRules.Problem.Mismatch,
            imeAction = ImeAction.Done, onDone = { submit() },
        )
        failed?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        SheetSaveButton(if (busy) "Making your key…" else "Continue", enabled = problem == null && !busy) { submit() }
    }
}

@Composable
private fun RecoveryKeySheet(recoveryKey: String, onDismiss: () -> Unit, onCopy: () -> Unit, onSaveFile: () -> Unit, onContinue: () -> Unit) {
    AppSheet("Your recovery key", onDismiss, secure = true) {
        SheetIntro("If the passphrase is ever forgotten, this key is the only other way in. Keep it where you keep other passwords: a password manager, or the file below in a safe place. The next step checks your copy.")
        val groups = recoveryKey.split('-')
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.medium)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .semantics { contentDescription = "Recovery key: " + groups.joinToString(", ") { it.toList().joinToString(" ") } }
                .testTag("vault-recovery-key"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (row in groups.chunked(4)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (g in row) Text(g, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            InlineTextButton("Copy", Modifier.testTag("vault-copy")) { onCopy() }
            InlineTextButton("Save as file", Modifier.testTag("vault-save-file")) { onSaveFile() }
        }
        SheetSaveButton("Continue", Modifier.testTag("vault-key-continue")) { onContinue() }
    }
}

@Composable
private fun CheckKeySheet(onDismiss: () -> Unit, onShowAgain: () -> Unit, onCheck: suspend (String) -> Unit) {
    var entered by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val submit = {
        if (entered.isNotBlank() && !busy) scope.launch {
            busy = true; error = null
            guarded({ onCheck(entered) }, wrong = "That isn’t the key shown on the last step. Check your saved copy, or go back and copy it again.", onError = { error = it })
            busy = false
        }
    }
    AppSheet("Check your saved key", onDismiss, focusTitle = false, secure = true) {
        FocusWhenSettled(focus)
        SheetIntro("Enter or paste the key from where you saved it. The app has taken it off the clipboard, so this checks the copy you kept. Nothing is encrypted until it matches.")
        OutlinedTextField(
            value = entered,
            onValueChange = { entered = it; error = null },
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("vault-check-field"),
            label = { Text("Recovery key") },
            singleLine = true,
            isError = error != null,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            supportingText = { Text(error ?: "Spaces, dashes and small letters don’t matter.") },
        )
        InlineTextButton("Show the key again", Modifier.testTag("vault-show-again")) { onShowAgain() }
        SheetSaveButton(if (busy) "Checking…" else "Check and finish", Modifier.testTag("vault-check"), enabled = entered.isNotBlank() && !busy) { submit() }
    }
}

@Composable
private fun UnlockSheet(intro: String, onDismiss: () -> Unit, onPassphrase: suspend (CharArray) -> Unit, onRecoveryKey: suspend (String) -> Unit) {
    var useKey by remember { mutableStateOf(false) }
    var value by remember(useKey) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember(useKey) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val submit = {
        if (value.isNotEmpty() && !busy) scope.launch {
            busy = true; error = null
            if (useKey) guarded({ onRecoveryKey(value) }, "That recovery key doesn’t open this folder.") { error = it }
            else guarded({ onPassphrase(value.toCharArray()) }, "That passphrase doesn’t open this folder.") { error = it }
            busy = false
        }
    }
    AppSheet("Unlock this folder", onDismiss, focusTitle = false, secure = true) {
        SheetIntro(intro)
        if (useKey) {
            OutlinedTextField(
                value = value, onValueChange = { value = it; error = null },
                modifier = Modifier.fillMaxWidth().testTag("vault-unlock-key"),
                label = { Text("Recovery key") }, singleLine = true, isError = error != null,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                supportingText = error?.let { { Text(it) } },
            )
        } else {
            SecretField(value, { value = it; error = null }, "Passphrase", "vault-unlock-passphrase", supporting = error, isError = error != null, imeAction = ImeAction.Done, onDone = { submit() })
        }
        InlineTextButton(if (useKey) "Use the passphrase instead" else "Use the recovery key instead", Modifier.testTag("vault-unlock-switch")) { useKey = !useKey }
        SheetSaveButton(if (busy) "Unlocking…" else "Unlock", Modifier.testTag("vault-unlock"), enabled = value.isNotEmpty() && !busy) { submit() }
    }
}

/**
 * Brings in the files of another vault in the folder (SPEC D-R44) with that vault's passphrase
 * or recovery key, when neither this phone's stored key nor the unlock's passphrase opened it.
 */
@Composable
fun OldVaultSheet(vault: VaultSession, onClosed: () -> Unit) {
    var useKey by remember { mutableStateOf(false) }
    var value by remember(useKey) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember(useKey) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val submit = {
        if (value.isNotEmpty() && !busy) scope.launch {
            busy = true; error = null
            guarded({
                val people = try {
                    vault.bringInOldVault(value, isRecoveryKey = useKey)
                } catch (_: VaultSession.NothingLeftException) {
                    null
                }
                Toaster.show(if (people == null) NOTHING_LEFT else if (people == 1) "1 person brought in" else if (people > 1) "$people people brought in" else "Brought in")
                onClosed()
            }, if (useKey) "That recovery key doesn’t open the other vault." else "That passphrase doesn’t open the other vault.") { error = it }
            busy = false
        }
    }
    AppSheet("Bring in your other data", onClosed, focusTitle = false, secure = true) {
        SheetIntro("This folder also holds data saved under another vault, from a phone or tablet that was set up on its own. Enter that vault’s passphrase or recovery key to move the data into this one. Nothing is deleted either way.")
        if (useKey) {
            OutlinedTextField(
                value = value, onValueChange = { value = it; error = null },
                modifier = Modifier.fillMaxWidth().testTag("old-vault-key"),
                label = { Text("Its recovery key") }, singleLine = true, isError = error != null,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                supportingText = error?.let { { Text(it) } },
            )
        } else {
            SecretField(value, { value = it; error = null }, "Its passphrase", "old-vault-passphrase", supporting = error, isError = error != null, imeAction = ImeAction.Done, onDone = { submit() })
        }
        InlineTextButton(if (useKey) "Use its passphrase instead" else "Use its recovery key instead", Modifier.testTag("old-vault-switch")) { useKey = !useKey }
        SheetSaveButton(if (busy) "Bringing it in…" else "Bring it in", Modifier.testTag("old-vault-bring-in"), enabled = value.isNotEmpty() && !busy) { submit() }
    }
}

/**
 * What a plain folder's sheet says (R49): Amicorum never encrypts a forgetmenot folder in place,
 * and a forgetmenot backup already imports, so the way in is a backup into an empty folder.
 */
internal const val PLAIN_FOLDER_STEPS =
    "It holds data that isn’t encrypted, probably from forgetmenot, and Amicorum leaves it as it is. To bring those people in: " +
        "in forgetmenot, Settings → Export backup; here, choose an empty folder and set it up; then Settings → Import backup " +
        "and pick that backup from the forgetmenot folder’s backups folder. It is encrypted as it comes in."

@Composable
private fun FolderStateSheet(state: VaultState, onDismiss: () -> Unit, onRetry: () -> Unit, onWatch: suspend () -> Unit, onChooseFolder: () -> Unit) {
    // A sync app copies files in any order: records can land before the vault file. Keep looking.
    if (state == VaultState.HeaderMissing) WatchFolder(onWatch)
    val (title, body, retry) = when (state) {
        VaultState.PlainData -> Triple("This folder isn’t encrypted", PLAIN_FOLDER_STEPS, false)
        VaultState.HeaderMissing -> Triple(
            "The vault file is missing",
            "This folder has encrypted Amicorum data but not its amicorum-vault.json, which is needed to open it. If your sync app is still copying files, wait: this looks again every few seconds.",
            true,
        )
        VaultState.UnknownHeader -> Triple(
            "This vault can’t be read",
            "Its amicorum-vault.json is damaged, or comes from a newer Amicorum. Update the app, or let your sync app bring a good copy from another device, then try again.",
            true,
        )
        else -> Triple(
            "Couldn’t read the folder",
            "It may have moved, or its storage isn’t available right now. Try again in a moment, or choose the folder again.",
            true,
        )
    }
    AppSheet(title, onDismiss) {
        SheetIntro(body)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (retry) InlineTextButton("Try again", color = AppTheme.colors.textMuted) { onRetry() }
            SheetSaveButton("Choose another folder", Modifier.weight(1f)) { onChooseFolder() }
        }
    }
}

/**
 * Blocks screenshots of the activity while [active] (the Recents thumbnail included). Counted
 * per window: the app lock (R46) and a vault sheet (R42) may both hold it, and one letting go
 * leaves it set for the other.
 */
@Composable
fun SecureWhile(active: Boolean) {
    val activity = androidx.activity.compose.LocalActivity.current ?: return
    DisposableEffect(active) {
        if (active) SecureHolds.hold(activity.window)
        onDispose { if (active) SecureHolds.release(activity.window) }
    }
}

internal object SecureHolds {
    private val holds = java.util.WeakHashMap<android.view.Window, Int>()

    fun hold(window: android.view.Window) {
        val n = holds[window] ?: 0
        holds[window] = n + 1
        if (n == 0) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(window: android.view.Window) {
        val n = (holds[window] ?: return) - 1
        if (n > 0) holds[window] = n
        else {
            holds.remove(window)
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
