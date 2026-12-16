package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.AppSettings
import dev.zerotermux.ssh.data.SshHostStore
import dev.zerotermux.ssh.data.SshHostSync
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.ssh.hasSameEndpointAs
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.sync.data.SyncBaselineStore
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.sync.data.SyncSnapshotStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The process-wide [SyncService]: the settings page's view model and the MCP sync
 * operations share the one instance, so a run either side starts is the run both
 * observe — there is no second engine whose status would disagree or whose lock would
 * not see the other's pass in flight.
 *
 * Its scope outlives the view model on purpose: a sync pass keeps running when the
 * activity is destroyed, the same as the process-level session hosts do. The
 * `config.json` sections gather from and apply to the same process-wide stores the
 * interface edits ([RuntimeProfiles], [PluginHosts], [AppSettings], the shared SSH
 * stores), so a restored section lands where the person would see it.
 */
internal object SyncServices {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val localWriteLock = Mutex()

    @Volatile
    private var service: SyncService? = null

    /** Serializes local store writes against sync/restore application across process stores. */
    suspend fun <T> withLocalWriteLock(block: suspend () -> T): T = localWriteLock.withLock { block() }

    fun service(context: Context): SyncService {
        val app = context.applicationContext
        return service ?: synchronized(this) {
            service ?: SyncService(
                settings = LocalSyncSettings.shared(app),
                secrets = AndroidSyncSecrets.shared(app),
                keyStore = SshKeyStore.shared(app),
                scope = scope,
                exportConfig = { exportSyncConfig(app) },
                importConfig = { applySyncConfig(app, it) },
                baselineStore = SyncBaselineStore(File(app.filesDir, "sync-baselines")),
                snapshotStore = SyncSnapshotStore(File(app.filesDir, "sync-snapshots")),
                withLocalWriteLock = { block -> withLocalWriteLock { block() } },
            ).also { service = it }
        }
    }

    /** Everything a sync file's `config.json` carries, gathered from the live stores. */
    private fun exportSyncConfig(app: Context) = SyncAppConfig(
        sshHostsJson = SshHostSync.export(
            SshHostStore.shared(app).hosts.value,
            SshHostStore.shared(app).storedHostsUnreadable.value,
        ),
        runtimeProfilesJson = RuntimeProfiles.store(app).exportJson(),
        plugins = PluginHosts.store(app).exportSync(),
        appearance = AppSettings.store(app).appearance.value,
        navigation = AppSettings.store(app).navigation.value,
        language = AppLanguages.current(app),
    )

    /** Applies a restored `config.json`; sections absent from it stay untouched. */
    private suspend fun applySyncConfig(app: Context, config: SyncAppConfig) {
        config.sshHostsJson?.let { json ->
            val hostStore = SshHostStore.shared(app)
            val (previousHosts, imported) =
                SshHostSync.import(hostStore, SshKeyStore.shared(app), json)
            val importedById = imported.associateBy { it.id }
            val sessions = SshSessions.host(app)
            previousHosts
                .filter { old ->
                    importedById[old.id]?.let { !old.hasSameEndpointAs(it) } != false
                }
                .forEach { sessions.forgetPassword(it.id) }
        }
        config.runtimeProfilesJson?.let { RuntimeProfiles.store(app).importJson(it) }
        config.plugins?.let { PluginHosts.store(app).applySynced(it) }
        config.appearance?.let { AppSettings.store(app).setAppearance(it) }
        config.navigation?.let { AppSettings.store(app).setNavigation(it) }
        config.language?.let { AppLanguages.apply(app, it) }
    }
}
