package com.hazia.amicorum

import android.content.Context
import com.hazia.amicorum.data.Backup
import com.hazia.amicorum.data.CachedStore
import com.hazia.amicorum.data.Conflicts
import com.hazia.amicorum.data.InstallTag
import com.hazia.amicorum.data.Records
import com.hazia.amicorum.data.SafFolder
import com.hazia.amicorum.data.StartResult
import com.hazia.amicorum.data.SyncSession
import com.hazia.amicorum.data.VaultSession
import com.hazia.amicorum.data.crypto.AndroidKeystoreWrap
import com.hazia.amicorum.data.crypto.DeviceKeyFile
import com.hazia.amicorum.data.crypto.KeyVault
import com.hazia.amicorum.data.crypto.VaultFolder
import java.io.File
import com.hazia.amicorum.reminders.CombinedEffects
import com.hazia.amicorum.reminders.ReminderScheduler
import com.hazia.amicorum.widget.WidgetPusher
import com.hazia.amicorum.widget.pushOnThemeChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * Manual dependency injection: one instance per process, holding the app-wide objects that
 * screens, receivers and widgets share. Later phases add their own lazily built members here
 * ([reminders], P3, and [widgets], P6, which [records]' effects drive).
 *
 * Reached through [from] rather than a custom Application class, so broadcast receivers and
 * Glance widgets, which can run without MainActivity, get the same instance.
 */
class AppContainer private constructor(val appContext: Context) {
    /** Process-long work: the cold-start load outlives any one activity. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val syncFolder: SafFolder by lazy { SafFolder(appContext) }
    /** What the store reads and writes: [syncFolder] encrypted, and closed until the vault is open. */
    val vaultFolder: VaultFolder by lazy { VaultFolder(syncFolder) }
    val store: CachedStore by lazy { CachedStore(vaultFolder) }
    val keyVault: KeyVault by lazy {
        KeyVault(syncFolder, DeviceKeyFile(File(appContext.noBackupFilesDir, DEVICE_KEY_FILE), AndroidKeystoreWrap()))
    }
    val vault: VaultSession by lazy { VaultSession(vaultFolder, keyVault, records) }
    val records: Records by lazy { Records(store).also { it.effects = CombinedEffects(reminders, widgets) } }
    /** Takes [records] as a function: the two lazies refer to each other. */
    val reminders: ReminderScheduler by lazy { ReminderScheduler(appContext, { records }) }
    /** The widget summary and theme (SPEC §5); same shape as [reminders]. */
    val widgets: WidgetPusher by lazy { WidgetPusher(appContext, { records }, appScope, closed = { vault.closed }) }
    val conflicts: Conflicts by lazy { Conflicts(store, records) }
    val backup: Backup by lazy { Backup(store, records, vaultFolder::openCopy) { InstallTag.of(appContext) } }
    val session: SyncSession by lazy {
        SyncSession(store, records, conflicts, folderChanged = { vault.refresh() }, holdsUnopenedData = { vault.holdsUnopenedData })
    }

    /**
     * The cold-start load, once per process (an activity recreated later finds it done). Await it
     * before the first render; a failed load leaves the session read-only (I6). Widgets write
     * their reach-outs through [records] after awaiting this, so there is no widget queue to
     * drain here. The conflict scan follows in the background, so the first frame does not wait
     * for its directory listings; a skin or mode change re-pushes the widgets from then on.
     */
    val started: Deferred<StartResult> by lazy {
        appScope.async {
            // The vault first: with no key the store loads nothing, and nothing is written.
            try { vault.refresh() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                com.hazia.amicorum.data.logError("could not read the vault", e)
            }
            session.start().also {
                pushOnThemeChange(appScope, store, records)
                if (!it.readOnly) appScope.launch { session.runScan() }
            }
        }
    }

    companion object {
        /** The one file of the app's own in no-backup storage (R12's table): the phone's sealed data key. */
        const val DEVICE_KEY_FILE = "amicorum-device-key.json"

        @Volatile private var instance: AppContainer? = null

        fun from(context: Context): AppContainer =
            instance ?: synchronized(this) {
                instance ?: AppContainer(context.applicationContext).also { instance = it }
            }
    }
}
