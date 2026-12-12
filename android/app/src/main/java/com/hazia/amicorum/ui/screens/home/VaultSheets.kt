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
import com.hazia.amicorum.data.VaultSession
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.PassphraseRules
import com.hazia.amicorum.data.crypto.VaultHeader
import com.hazia.amicorum.data.crypto.VaultState
import com.hazia.amicorum.data.crypto.WrongSecretException
import com.hazia.amicorum.data.logError
import com.hazia.amicorum.ui.sheets.AppSheet
import com.hazia.amicorum.ui.sheets.InlineTextButton
import com.hazia.amicorum.ui.sheets.SheetIntro
import com.hazia.amicorum.ui.sheets.SheetSaveButton
import com.hazia.amicorum.ui.sheets.Toaster
import com.hazia.amicorum.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// The vault steps of the first run (docs/setup-flow-2026-12-11.md, owner's yes 2026-12-11):
// choose a passphrase, see the recovery key, check it, and only then write the vault. A folder
// that already holds a vault asks for its passphrase or recovery key; a folder that cannot take
// one says why. Every step is a sheet like the other first-run steps, with screenshots blocked.

/** Where the vault steps stand. Null: none showing. */
private sealed interface VaultStep {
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
    var step by remember(state) { mutableStateOf(firstStep(state)) }
    val current = step.takeIf { open && state.needsOwner() } ?: return
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun close() {
        (step as? VaultStep.Key)?.pending?.discard()
        (step as? VaultStep.Check)?.pending?.discard()
        step = firstStep(state)
        onClosed()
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
        VaultStep.Passphrase -> PassphraseSheet(
            onDismiss = ::close,
            onContinue = { passphrase ->
                val pending = vault.prepare(passphrase)
                passphrase.fill('\u0000')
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
                vault.commit(current.pending, entered)
                // "Show the key again" can copy it a second time; nothing clears that copy otherwise.
                clearIfOurs(context, current.pending.recoveryKey)
                Toaster.show("Done — your data in this folder is encrypted")
                onClosed()
            },
        )
        is VaultStep.Unlock -> UnlockSheet(
            onDismiss = ::close,
            onPassphrase = { passphrase ->
                try { vault.unlockWithPassphrase(current.header, passphrase) } finally { passphrase.fill('\u0000') }
                Toaster.show("Unlocked — this phone will remember it")
                onClosed()
            },
            onRecoveryKey = { key ->
                vault.unlockWithRecoveryKey(current.header, key)
                Toaster.show(RECOVERY_UNLOCKED)
                onClosed()
            },
        )
        is VaultStep.Info -> FolderStateSheet(
            state = current.state,
            onDismiss = ::close,
            onRetry = { scope.launch { vault.retry() } },
            onChooseFolder = { close(); chooseFolder() },
        )
    }
}

private fun firstStep(state: VaultState): VaultStep = when (state) {
    VaultState.NeedsSetup -> VaultStep.Passphrase
    is VaultState.NeedsSecret -> VaultStep.Unlock(state.header)
    else -> VaultStep.Info(state)
}

/**
 * After an unlock with the recovery key, often because the passphrase is forgotten. The app has
 * no way to change the passphrase yet (R34), so the toast promises none.
 */
internal const val RECOVERY_UNLOCKED = "Unlocked — this phone will remember it. Keep the recovery key: a new phone will need it or the passphrase."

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
    } catch (e: Exception) {
        logError("vault step failed", e)
        onError("Something went wrong reading the folder. Try again in a moment.")
    }
}

@Composable
private fun PassphraseSheet(onDismiss: () -> Unit, onContinue: suspend (CharArray) -> Unit) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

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
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val submit = {
        if (entered.isNotBlank() && !busy) scope.launch {
            busy = true; error = null
            guarded({ onCheck(entered) }, wrong = "That isn’t the key shown on the last step. Check your saved copy, or go back and copy it again.", onError = { error = it })
            busy = false
        }
    }
    AppSheet("Check your saved key", onDismiss, focusTitle = false, secure = true) {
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
private fun UnlockSheet(onDismiss: () -> Unit, onPassphrase: suspend (CharArray) -> Unit, onRecoveryKey: suspend (String) -> Unit) {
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
        SheetIntro("This folder holds Amicorum data from another device or an earlier install. Unlock it once; this phone keeps its own key after that, so you won’t be asked again.")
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

@Composable
private fun FolderStateSheet(state: VaultState, onDismiss: () -> Unit, onRetry: () -> Unit, onChooseFolder: () -> Unit) {
    val (title, body, retry) = when (state) {
        VaultState.PlainData -> Triple(
            "This folder isn’t encrypted",
            "It holds data that isn’t encrypted, probably from forgetmenot. Amicorum keeps everything encrypted; bringing that data in comes in a later version. For now, choose an empty folder.",
            false,
        )
        VaultState.HeaderMissing -> Triple(
            "The vault file is missing",
            "This folder has encrypted Amicorum data but not its amicorum-vault.json, which is needed to open it. If your sync app is still copying files, wait and try again.",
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

/** Blocks screenshots of the activity while [active] (the Recents thumbnail included). */
@Composable
fun SecureWhile(active: Boolean) {
    val activity = androidx.activity.compose.LocalActivity.current ?: return
    DisposableEffect(active) {
        if (active) activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (active) activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
