package dev.zerotermux.app

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.zerotermux.R
import dev.zerotermux.ai.data.AiBackends
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.data.MockAiAgent
import dev.zerotermux.ai.data.RealAi
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.data.CatalogRepository
import dev.zerotermux.common.MotionScale
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.documentDisplayName
import dev.zerotermux.common.documentSize
import dev.zerotermux.common.supportsSystemColors
import dev.zerotermux.download.DownloadSite
import dev.zerotermux.download.data.NetworkMonitor
import dev.zerotermux.environment.BACKUP_MIME
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ManifestExport
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.backupFilename
import dev.zerotermux.environment.data.BackupImportJobs
import dev.zerotermux.environment.data.BackupProbe
import dev.zerotermux.environment.data.ChrootLeave
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentClones
import dev.zerotermux.environment.data.EnvironmentExports
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.ManifestExportResults
import dev.zerotermux.environment.data.MockData
import dev.zerotermux.environment.data.MockRuntimeProbe
import dev.zerotermux.environment.data.PendingExportDocuments
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.environment.data.RootfsInstalls
import dev.zerotermux.environment.data.RuntimeProbes
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.TermuxInstalls
import dev.zerotermux.environment.data.deleteExportDocument
import dev.zerotermux.environment.data.loginShellSaveFails
import dev.zerotermux.environment.data.safUriInsideEnvironment
import dev.zerotermux.environment.label
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginSecretRow
import dev.zerotermux.plugins.PluginSecretState
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PageContribution
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PanelItem
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginEntry
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageConnection
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.PluginPanelResult
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunProgress
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunStart
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.PluginTerminalApply
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.PluginTerminalContext
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.TerminalPluginStatus
import dev.zerotermux.plugins.components
import dev.zerotermux.plugins.data.AndroidPluginSecrets
import dev.zerotermux.plugins.data.PluginBoot
import dev.zerotermux.plugins.data.PluginEntryHome
import dev.zerotermux.plugins.data.PluginEntryPinResult
import dev.zerotermux.plugins.data.PluginEntryRunner
import dev.zerotermux.plugins.data.PluginEntryShortcuts
import dev.zerotermux.plugins.data.PluginEntryStore
import dev.zerotermux.plugins.data.PluginEntrySupport
import dev.zerotermux.plugins.data.PluginRunRecords
import dev.zerotermux.plugins.data.PluginSecretSealer
import dev.zerotermux.plugins.data.PluginSecrets
import dev.zerotermux.plugins.data.PluginTerminalStatusManager
import dev.zerotermux.plugins.deps.PluginDepNode
import dev.zerotermux.plugins.entry.PluginBootOffer
import dev.zerotermux.plugins.entry.PluginEntryInvalidReason
import dev.zerotermux.plugins.entry.PluginEntryLaunch
import dev.zerotermux.plugins.entry.PluginEntryOffer
import dev.zerotermux.plugins.entry.PluginEntryPlan
import dev.zerotermux.plugins.entry.PluginEntryResolution
import dev.zerotermux.plugins.entry.PluginEntryTarget
import dev.zerotermux.plugins.entry.PluginHomeEntry
import dev.zerotermux.plugins.data.PluginCatalog
import dev.zerotermux.plugins.data.PluginDirs
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginPackageDownloads
import dev.zerotermux.plugins.data.PluginPageFiles
import dev.zerotermux.plugins.data.PluginRuntime
import dev.zerotermux.plugins.data.PluginRuntimeCall
import dev.zerotermux.plugins.data.PluginScriptProtocol
import dev.zerotermux.plugins.data.PluginTasks
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.panelFieldDefault
import dev.zerotermux.plugins.panelFieldValue
import dev.zerotermux.plugins.panelItems
import dev.zerotermux.plugins.panelResponseOptions
import dev.zerotermux.plugins.pluginPageEvent
import dev.zerotermux.plugins.toPluginResponse
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.ProblemReportSession
import dev.zerotermux.report.SendState
import dev.zerotermux.report.data.ProblemReportService
import dev.zerotermux.report.data.SendResult
import dev.zerotermux.report.parseProblemReport
import dev.zerotermux.report.toJson
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.PermissionReminders
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKeyActions
import dev.zerotermux.ssh.data.AndroidKeyStoreSealer
import dev.zerotermux.ssh.data.MockSshAuthenticator
import dev.zerotermux.ssh.data.MockSshBackend
import dev.zerotermux.ssh.data.RealSshBackend
import dev.zerotermux.ssh.data.SshBackends
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.importSshKey
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.sync.data.SyncBaselineStore
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.sync.data.SyncSnapshotStore
import dev.zerotermux.terminal.BuiltInSchemes
import dev.zerotermux.terminal.TerminalTransport
import dev.zerotermux.terminal.TerminalWorkspace
import dev.zerotermux.terminal.data.MockShellTransport
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.TermuxConfigResult
import dev.zerotermux.terminal.data.hasTermuxConfig
import dev.zerotermux.terminal.data.mockShellIdentity
import dev.zerotermux.terminal.data.readTermuxConfig
import dev.zerotermux.terminal.data.termuxConfigDir
import dev.zerotermux.terminal.workspaceSessionKeys
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PrototypeViewModel(application: Application) : AndroidViewModel(application) {
    private val listing = EnvironmentListing.backend(application)
    val backend: EnvironmentBackend = listing

    init {
        // Installs only resume once the app is really in front: the backend may have been
        // built earlier by the documents provider while the process was in the background,
        // where starting a foreground service is not allowed.
        backend.resumeInstalls()
        // Picked backup copies whose import died with the last process are orphans; records
        // still point at the ones an interrupted install has to stage again.
        viewModelScope.launch(Dispatchers.IO) {
            PickedBackups.sweep(application.filesDir, backend.snapshot.value.environments)
            // Export documents a killed process was still writing are partial packages.
            PendingExportDocuments.sweep(application)
        }
    }
    /** The download-site catalog for the creation page; empty-site builds report Unconfigured. */
    val catalogRepository = CatalogRepository(
        cacheDir = CatalogRepository.cacheDir(application),
        scope = viewModelScope,
        sites = DownloadSite.all(application),
    )
    /** Rootfs download/install progress per environment id, shared with the environment backend. */
    val rootfsInstalls = RootfsInstalls.installer(application)
    /** The mock probe's download-interrupt fault; the creation page reads it while mock data is on. */
    val downloadInterrupted: StateFlow<Boolean> = MockRuntimeProbe.downloadInterrupted
    val sshKeys = SshKeyStore(
        application.getSharedPreferences("ssh_keys", Context.MODE_PRIVATE),
        showExamples = backend.snapshot.value.showExamples,
    )
    /** The key screens' actions, wired to the store and the mock authenticator. */
    val keyActions = SshKeyActions(
        generate = sshKeys::generateKey,
        import = { uri, passphrase -> importSshKey(application, sshKeys, uri, passphrase) },
        registerSecurityKey = sshKeys::registerSecurityKey,
        authenticator = MockSshAuthenticator,
        storeUnreadable = sshKeys.storedKeysUnreadable,
    )
    /** Example hosts and sessions go to the mock; hosts the person added connect for real. */
    val ssh = SshBackends(
        mock = MockSshBackend(showExamples = backend.snapshot.value.showExamples, scope = viewModelScope),
        real = RealSshBackend(application, sshKeys, viewModelScope),
        scope = viewModelScope,
    )
    // The process-wide store: the environment backend and the task scheduler read the same
    // instance, so enable/disable/scope changes reach them without a second source of truth.
    val plugins = PluginHosts.store(application)
    private val pluginDownloadMonitor = NetworkMonitor(application)
    /** Catalog plugin package downloads; a verified file waits for the install confirm page. */
    val pluginDownloads = PluginPackageDownloads(
        downloadDir = File(application.filesDir, "plugin-downloads"),
        scope = viewModelScope,
        sites = DownloadSite.all(application),
        networkState = pluginDownloadMonitor.state,
    )
    /** Downloads and installs a confirmed package's declared dependencies ahead of the package itself. */
    private val pluginDependencyInstaller = PluginDependencyInstaller(
        store = plugins,
        downloads = pluginDownloads,
        catalogItems = { catalogPluginItems() },
    )
    /** The dependency pass's live state for the confirm page; null while idle or finished. */
    val pluginDepsProgress = pluginDependencyInstaller.progress
    val pluginRuntime = PluginRuntime(application)
    private val pluginSealer = AndroidKeyStoreSealer(AndroidPluginSecrets.SECRETS_ALIAS)
    val pluginSecrets: PluginSecrets = AndroidPluginSecrets(
        application.getSharedPreferences(AndroidPluginSecrets.PREFERENCES, Context.MODE_PRIVATE),
        object : PluginSecretSealer {
            override fun seal(plain: ByteArray): ByteArray = pluginSealer.seal(plain)
            override fun open(sealed: ByteArray): ByteArray = pluginSealer.open(sealed)
        },
    )
    val pluginRunRecords: PluginRunRecords = PluginHosts.runRecords(application)
    val pluginHostUi = PluginHostUiBridge()
    /** Plugin background-task states by plugin id, for the detail page's task section. */
    val pluginTasks = PluginTasks.states
    /** The built-in example plugins the market merges in while mock data is on. */
    val pluginCatalog = PluginCatalog
    val profiles = RuntimeProfiles.store(
        application,
        showExamples = backend.snapshot.value.showExamples,
    )
    val profileActions = RuntimeProfileActions(
        save = profiles::save,
        delete = { id ->
            profiles.delete(id)
            backend.forgetProfile(id)
        },
        newId = profiles::newId,
    )
    val aiKeys = AiKeyStore(application.getSharedPreferences("ai", Context.MODE_PRIVATE))
    val ai = AiSettingsStore(application.getSharedPreferences("ai", Context.MODE_PRIVATE), aiKeys)
    /** The assistant's backend: real requests, or the mocks while the mock-data switch is on. */
    val aiClient = AiBackends(
        mockData = MockData.settings(application).enabled,
        real = RealAi(aiKeys, ai.settings) { connection, limit ->
            ai.learnContextLength(connection, limit)
        },
    )
    val permissionReminders = PermissionReminders(
        application.getSharedPreferences("permissions", Context.MODE_PRIVATE),
    )
    val sync = LocalSyncSettings(application.getSharedPreferences("sync_config", Context.MODE_PRIVATE))
    /** Sync secrets (WebDAV password, Workers token) sealed like SSH key material, never in config. */
    val syncSecrets = AndroidSyncSecrets(application.getSharedPreferences("sync_secrets", Context.MODE_PRIVATE))
    /** The last exchanged sync content per destination and the pre-overwrite backups. */
    private val syncBaseline = SyncBaselineStore(File(application.filesDir, "sync-baselines"))
    private val syncSnapshots = SyncSnapshotStore(File(application.filesDir, "sync-snapshots"))
    val syncService = SyncService(
        settings = sync,
        secrets = syncSecrets,
        keyStore = sshKeys,
        scope = viewModelScope,
        exportConfig = { exportSyncConfig() },
        importConfig = { applySyncConfig(it) },
        baselineStore = syncBaseline,
        snapshotStore = syncSnapshots,
    )
    /** The process-lived session host the environment backend and the service share. */
    private val sessions = RealSessions.host(application)
    private val terminalStatusManager = PluginTerminalStatusManager(
        runtime = pluginRuntime,
        plugins = plugins.plugins,
        environments = backend.snapshot,
        profiles = profiles.profiles,
        scope = viewModelScope,
    )
    /** Live `terminalStatus` plugin entries per open terminal session id. */
    val terminalPluginStatuses = terminalStatusManager.statuses
    /**
     * User-triggered plugin runs (protocol 2 `run`): background processes and session
     * launches registered app-wide so closing the panel or page does not stop them.
     */
    val pluginRuns = PluginRuns(
        application, viewModelScope, pluginRuntime, backend, sessions,
    ) { session, environment, profile -> terminalTransport(session, environment, profile) }
    /** Each terminal session's command line and AI, kept here so they survive the terminal page. */
    val workspace = TerminalWorkspace(
        viewModelScope,
        screenTextEnabled = { ai.settings.value.ready },
        cursorBlinkEnabled = { plugins.cursorBlink.value },
        scrollbackLines = { plugins.scrollbackLines.value },
        chatOps = aiClient,
    ).also { workspace ->
        // An SSH session only takes the AI's input while its link is up; a dropped link means
        // the remote shell and whatever it ran are gone. Local sessions report through exitStatus.
        workspace.linkAlive = { key ->
            val session = ssh.snapshot.value.sessions.find { it.id == key }
            session == null || session.connection == SshConnection.Connected
        }
    }
    /** Problem reports: crash capture, the pending-report file and the upload (doc/runtime.md). */
    val problemReports = ProblemReportService(application) { reportSensitiveValues() }

    init {
        problemReports.installCrashHandler()
        PluginTasks.start(application)
        // The shared store always builds without examples; the market's example installs
        // follow the mock-data switch exactly as the old per-view-model store did.
        plugins.setExamples(backend.snapshot.value.showExamples)
        // Sessions can leave the lists without the terminal's close action: stopping or
        // deleting an environment, switching example data, an SSH session going away.
        // Whatever they kept goes too; dormant sessions keep theirs.
        viewModelScope.launch {
            combine(
                listing.openSessions,
                ssh.snapshot.map { it.sessions },
            ) { open, sshSessions ->
                workspaceSessionKeys(open.active, open.dormant, sshSessions)
            }.distinctUntilChanged()
                .collect { workspace.retain(it) }
        }
        // The cursor-blink toggle reaches every live emulator at once; sessions opened
        // later pick the preference up when their runtime starts.
        viewModelScope.launch { plugins.cursorBlink.collect { workspace.applyCursorBlink() } }
        plugins.secrets = pluginSecrets
        plugins.runRecords = pluginRunRecords
        plugins.entryCleanup = { id -> PluginEntryStore.dropPlugin(application, id) }
        // The entry-point flows below read the process-wide stores; starting them here
        // keeps them live even before MainActivity's own ensureStarted calls.
        PluginEntryStore.init(application)
        PluginEntryHome.ensureStarted(application)
        PluginHosts.secrets = pluginSecrets
        PluginHosts.hostUi = pluginHostUi
        PluginHosts.profileProvider = { env -> profiles.profiles.value.profileFor(env) }
        pluginRuntime.secrets = pluginSecrets
        pluginRuntime.runRecords = pluginRunRecords
        pluginRuntime.hostUi = pluginHostUi
        pluginRuntime.installedPluginsProvider = { plugins.plugins.value }
        pluginRuntime.profileProvider = { env -> profiles.profiles.value.profileFor(env) }
        sessions.onSessionClosed = { sessionId -> terminalStatusManager.onSessionClosed(sessionId) }
    }

    private val reportSessionState = MutableStateFlow<ProblemReportSession?>(null)
    val reportSession = reportSessionState.asStateFlow()

    private val preferences = application.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val savedMode = preferences.getString("mode", null)
    private val savedColor = preferences.getString("color", null)
    private val appearanceState = MutableStateFlow(
        AppearanceSettings(
            mode = ThemeMode.entries.firstOrNull { it.name == savedMode } ?: ThemeMode.System,
            color = ThemeColor.entries.firstOrNull {
                it.name == savedColor && (it != ThemeColor.System || supportsSystemColors)
            } ?: if (supportsSystemColors) ThemeColor.System else ThemeColor.Blue,
        ),
    )
    val appearance = appearanceState.asStateFlow()

    /** How long transitions run, from the Interface and behavior page; kept on this device. */
    private val motionScaleState = MutableStateFlow(
        preferences.getFloat(KEY_MOTION_SCALE, 1f).takeIf { it in MotionScale.CHOICES } ?: 1f,
    ).also { MotionScale.factor = it.value }
    val motionScale = motionScaleState.asStateFlow()

    /** Whether terminal BEL triggers light haptic feedback; kept on this device. */
    private val bellVibrateState = MutableStateFlow(preferences.getBoolean(KEY_BELL_VIBRATE, true))
    val bellVibrate = bellVibrateState.asStateFlow()

    /** Whether tapping terminal extra keys triggers light haptic feedback; kept on this device. */
    private val keyVibrateState = MutableStateFlow(preferences.getBoolean(KEY_KEY_VIBRATE, true))
    val keyVibrate = keyVibrateState.asStateFlow()

    /** Whether optional terminal gesture mode (swipe up/down for arrows, double-tap for Tab) is enabled. */
    private val gestureModeState = MutableStateFlow(preferences.getBoolean(KEY_GESTURE_MODE, false))
    val gestureMode = gestureModeState.asStateFlow()

    fun setMotionScale(factor: Float) {
        motionScaleState.value = factor
        MotionScale.factor = factor
        preferences.edit { putFloat(KEY_MOTION_SCALE, factor) }
    }

    fun setBellVibrate(enabled: Boolean) {
        bellVibrateState.value = enabled
        preferences.edit { putBoolean(KEY_BELL_VIBRATE, enabled) }
    }

    fun setKeyVibrate(enabled: Boolean) {
        keyVibrateState.value = enabled
        preferences.edit { putBoolean(KEY_KEY_VIBRATE, enabled) }
    }

    fun setGestureMode(enabled: Boolean) {
        gestureModeState.value = enabled
        preferences.edit { putBoolean(KEY_GESTURE_MODE, enabled) }
    }
    private val navigationState = MutableStateFlow(
        NavigationSettings(
            startPage = Destination.entries.firstOrNull {
                it.name == preferences.getString("start_page", null)
            } ?: Destination.Environments,
            home = HomeDisplaySettings(
                // Older saves could hide both groups; one group always stays visible now.
                showLocal = preferences.getBoolean("home_local", true) ||
                    !preferences.getBoolean("home_ssh", true),
                showSsh = preferences.getBoolean("home_ssh", true),
                sshFirst = preferences.getBoolean("home_ssh_first", false),
            ),
        ),
    )
    val navigation = navigationState.asStateFlow()

    // The first run ends once; until then the app opens on it, statement included.
    private val onboardedState = MutableStateFlow(preferences.getBoolean("onboarded", false))
    val onboarded = onboardedState.asStateFlow()

    fun finishOnboarding() {
        onboardedState.value = true
        preferences.edit { putBoolean("onboarded", true) }
    }

    fun setAppearance(settings: AppearanceSettings) {
        appearanceState.value = settings
        preferences.edit {
            putString("mode", settings.mode.name)
            putString("color", settings.color.name)
        }
    }

    fun setNavigation(settings: NavigationSettings) {
        navigationState.value = settings
        preferences.edit {
            putString("start_page", settings.startPage.name)
            putBoolean("home_local", settings.home.showLocal)
            putBoolean("home_ssh", settings.home.showSsh)
            putBoolean("home_ssh_first", settings.home.sshFirst)
        }
    }

    /** The debug-tools switch letting chroot environments move back to PRoot or chroot-ng. */
    private val chrootLeave = ChrootLeave.settings(application)
    val chrootCanLeave: StateFlow<Boolean> = chrootLeave.enabled

    fun setChrootCanLeave(leave: Boolean) = chrootLeave.setEnabled(leave)

    /** One switch for all example data: environments, sessions, SSH hosts and plugins. */
    fun setExamples(show: Boolean) {
        backend.resetExamples(show)
        ssh.setExamples(show)
        plugins.setExamples(show)
        profiles.setExamples(show)
        sshKeys.setExamples(show)
        syncService.setExamples(show)
    }

    /**
     * The debug page's switches for the mock backends, in the order shown. Each lives in its mock
     * so the page always shows what the mock does; they last until the process ends.
     */
    val debugSwitches: List<Pair<Int, MutableStateFlow<Boolean>>> = listOf(
        R.string.debug_key_not_responding to MockSshAuthenticator.keyNotResponding,
        R.string.debug_reject_secrets to MockSshAuthenticator.rejectSecrets,
        R.string.debug_host_key_changed to MockSshAuthenticator.hostKeyChanged,
        R.string.debug_ask_questions to MockSshAuthenticator.askQuestions,
        R.string.debug_network_down to ssh.networkDown,
        R.string.debug_device_no_chroot_ng to MockRuntimeProbe.chrootNgDeviceUnsupported,
        R.string.debug_environment_no_chroot_ng to MockRuntimeProbe.chrootNgEnvironmentUnsupported,
        R.string.debug_rooted to MockRuntimeProbe.rooted,
        R.string.debug_root_manager_needs_grant to MockRuntimeProbe.rootManagerNeedsGrant,
        R.string.debug_device_no_chroot to MockRuntimeProbe.chrootDeviceUnsupported,
        R.string.debug_environment_no_chroot to MockRuntimeProbe.chrootEnvironmentUnsupported,
        R.string.debug_not_responding to MockRuntimeProbe.notResponding,
        R.string.debug_download_interrupted to MockRuntimeProbe.downloadInterrupted,
        R.string.debug_sync_service_error to ReportExamples.syncServiceError,
        R.string.debug_records_unreadable to ReportExamples.recordsUnreadable,
        R.string.debug_login_shell_fails to loginShellSaveFails,
        R.string.debug_ai_unreadable to MockAiAgent.answersUnreadable,
        R.string.debug_ai_no_context_limit to MockAiAgent.hidesContextLimit,
    )

    /** Deleting a key also clears it from the hosts and the SFTP sync that used it. */
    fun deleteKey(id: String) {
        sshKeys.delete(id)
        ssh.forgetKey(id)
        sync.configuration.value?.takeIf { it.authentication.keyId == id }?.let {
            sync.save(it.copy(authentication = it.authentication.copy(keyId = null)))
        }
    }

    /** Everything a sync file's `config.json` carries, gathered from the live stores. */
    private fun exportSyncConfig() = SyncAppConfig(
        sshHostsJson = ssh.exportHosts(),
        runtimeProfilesJson = profiles.exportJson(),
        plugins = plugins.exportSync(),
        appearance = appearance.value,
        navigation = navigation.value,
        language = AppLanguages.current(getApplication()),
    )

    /** Applies a restored `config.json`; sections absent from it stay untouched. */
    private suspend fun applySyncConfig(config: SyncAppConfig) {
        config.sshHostsJson?.let(ssh::importHosts)
        config.runtimeProfilesJson?.let(profiles::importJson)
        config.plugins?.let { plugins.applySynced(it) }
        config.appearance?.let(::setAppearance)
        config.navigation?.let(::setNavigation)
        config.language?.let { AppLanguages.apply(getApplication(), it) }
    }

    /** Values a stack trace must never carry, read live so a crash sees the current stores. */
    private fun reportSensitiveValues(): List<String> = buildList {
        ssh.snapshot.value.hosts.forEach { host ->
            add(host.address)
            add(host.username)
            add(host.name)
        }
        backend.snapshot.value.environments.forEach { environment ->
            environment.customName?.let { add(it) }
        }
        sshKeys.keys.value.forEach { add(it.name) }
        sync.configuration.value?.let { config ->
            add(config.address)
            add(config.username)
            add(config.directory)
        }
    }

    /** Opens a failure surface's report on the preview page; navigation is the caller's. */
    fun openReport(draft: ProblemReportDraft) {
        if (!problemReports.configured) return
        val report = problemReports.assemble(draft)
        reportSessionState.value = ProblemReportSession(report, report.toJson(), SendState.Idle)
    }

    /** The crash report saved at crash time; a stored file that is not a report is dropped. */
    fun openCrashReport(json: String) {
        val report = parseProblemReport(json)
        if (report == null) {
            problemReports.discardPendingCrash()
            return
        }
        reportSessionState.value = ProblemReportSession(report, json, SendState.Idle, pendingCrash = true)
    }

    fun pendingCrashReport(): String? = problemReports.pendingCrashJson()

    fun discardPendingCrashReport() = problemReports.discardPendingCrash()

    fun sendReport() {
        val session = reportSessionState.value ?: return
        if (session.state == SendState.Sending || session.state == SendState.Sent) return
        reportSessionState.value = session.copy(state = SendState.Sending)
        viewModelScope.launch {
            val result = problemReports.send(session.json)
            val current = reportSessionState.value ?: return@launch
            // A newer report may have replaced this one while the send was in flight.
            if (current.json != session.json) return@launch
            reportSessionState.value = when (result) {
                SendResult.Sent -> {
                    if (session.pendingCrash) problemReports.discardPendingCrash()
                    current.copy(state = SendState.Sent)
                }
                SendResult.Failed -> current.copy(state = SendState.Failed)
            }
        }
    }

    fun closeReport() {
        reportSessionState.value = null
    }

    fun start(id: Long) {
        viewModelScope.launch { backend.start(id) }
    }

    /**
     * Leaves repair mode however the repair page was exited — its button, the back
     * gesture, or a shortcut that reset navigation. The plugin store's exit moves both
     * repair flags and rescans; the installs repair deferred resume here. A no-op
     * outside repair mode, so callers need no check of their own.
     */
    fun exitRepairMode() {
        if (!plugins.inRepair) return
        plugins.exitRepair()
        backend.resumeInstalls()
    }

    /**
     * Long operations run on the view model's scope so a rotation cannot cancel them; their
     * results are published as state the pages collect, since composition state dies on rotation.
     */

    fun rollbackPlugin(id: String) {
        viewModelScope.launch { plugins.rollback(id) }
    }

    /**
     * Starts downloading the catalog package for [pluginId]; a verified file goes to the
     * install confirm page with [installScope] — the environments picked on the detail page,
     * or null for every applicable one.
     */
    fun installCatalogPlugin(pluginId: String, installScope: Set<Long>?) {
        val item = catalogPluginItems().firstOrNull { it.id == pluginId } ?: return
        pluginDownloads.start(item.toPackageRequest(installScope))
    }

    /**
     * A market install routes by source: a catalog plugin downloads and verifies its package
     * first — a scope covering every environment the entry applies to means no restriction —
     * while an example plugin installs directly.
     */
    fun installPlugin(entry: PluginEntry, environments: Set<Long>?) {
        val catalogEntry = catalogPluginItems().any { it.id == entry.id }
        if (catalogEntry) {
            val applicable = entry.applicableEnvironmentIds(backend.snapshot.value.environments)
            installCatalogPlugin(entry.id, environments?.takeIf { it != applicable })
        } else {
            PluginCatalog.find { it.id == entry.id }?.let { plugins.install(it, environments) }
        }
    }

    /** True while a picked `.ztplugin` is being installed; the confirm page's buttons wait on it. */
    private val pluginImportBusyState = MutableStateFlow(false)
    val pluginImportBusy = pluginImportBusyState.asStateFlow()

    /** A finished `.ztplugin` install; the page layer routes to the plugin or reports the failure. */
    val pluginImportResult = MutableStateFlow<PluginImportResult?>(null)

    /** A `.ztplugin` copy picked or handed over by another app: ready for the confirm page, or failed. */
    val pluginPickResult = MutableStateFlow<PluginPickResult?>(null)

    /**
     * Copies a picked or externally opened `.ztplugin` into the app's files directory and
     * publishes it for the confirm page. Runs on the view model's scope so a rotation
     * cannot drop the copy.
     */
    fun importPlugin(uri: Uri) {
        viewModelScope.launch {
            pluginPickResult.value = copyPluginPackage(getApplication(), uri)
                ?.let(PluginPickResult::Ready) ?: PluginPickResult.Failed
        }
    }

    /** The download manifest's plugin entries; empty while the catalog is not ready. */
    private fun catalogPluginItems(): List<PluginItem> =
        (catalogRepository.state.value as? CatalogState.Ready)
            ?.catalog?.items?.filterIsInstance<PluginItem>().orEmpty()

    /**
     * Inspects a picked `.ztplugin` for the confirm page. The download manifest's plugin
     * versions go in as the dependency catalog, so the inspection can say which declared
     * dependencies the market could supply alongside the package.
     */
    suspend fun inspectPluginPackage(path: String): PluginInspection {
        val catalog = catalogPluginItems()
            .map { PluginDepNode(it.id, it.version, it.manifest.dependencies) }
        return plugins.inspectPackage(File(path), catalog)
    }

    /**
     * Installs the package at [path] — the staged copy a pick or download produced —
     * together with the dependencies its manifest declares: each catalog-supplied
     * dependency downloads, verifies and installs in dependency order first, and any
     * failure stops the pass with the picked package uninstalled while dependencies
     * already installed stay. [pluginDepsProgress] reports which dependency is
     * downloading or installing and where a failure stopped; the copy is single-use
     * and deleted here however the install ends, and [installScope] applies the
     * environment set picked on the catalog page once the plugin lands. The outcome
     * publishes through [pluginImportResult] so a rotation cannot cancel it.
     */
    fun confirmPluginImport(path: String, installScope: Set<Long>?) {
        pluginImportBusyState.value = true
        viewModelScope.launch {
            val file = File(path)
            val result = try {
                pluginDependencyInstaller.install(file)
            } finally {
                // The staged copy is single-use; the sweep in copyPluginPackage covers crashes.
                file.delete()
            }
            pluginImportBusyState.value = false
            // A null result means a dependency install failed first; pluginDepsProgress
            // carries which one and why, and the confirm page stays on it.
            if (result != null) {
                if (result is PluginImportResult.Installed) {
                    installScope?.let { plugins.setScope(result.pluginId, it) }
                }
                pluginImportResult.value = result
            }
        }
    }

    /** A terminal plugin action's outcome; the terminal page shows it once and clears it. */
    val pluginActionResult = MutableStateFlow<PluginCallResult?>(null)

    /**
     * Runs a terminal action's script contribution: `background` goes through the run
     * registry and this suspends for its outcome; `session` opens a terminal session and
     * returns at once — the session itself is the result the person watches.
     */
    /**
     * Runs a menu action's [script] in [environment] (a terminal or environment action);
     * [run] null is the protocol default, a background run.
     */
    fun runPluginAction(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        actionId: String,
        title: LocalizedText,
        script: String,
        run: PluginRunMode?,
    ) {
        val terminal = currentTerminalContext()
        val session = backend.snapshot.value.terminals
            .firstOrNull { it.environmentId == environment.id }
            ?.let { PluginSessionContext(it.title, environment.id) }
        viewModelScope.launch {
            pluginActionResult.value = when (run ?: PluginRunMode.Background) {
                PluginRunMode.Session -> when (
                    val started = pluginRuns.start(
                        plugin, environment, profile, PluginKind.Action, script,
                        mode = PluginRunMode.Session, title = title, contributionId = actionId,
                        terminal = terminal, session = session,
                    )
                ) {
                    // The session itself is the result the person watches; only a start
                    // that never happened reports back through the dialog.
                    is PluginRunStart.Started -> null
                    is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
                    PluginRunStart.Unsupported -> PluginCallResult.Unsupported
                }
                PluginRunMode.Background -> when (
                    val started = pluginRuns.start(
                        plugin, environment, profile, PluginKind.Action, script,
                        mode = PluginRunMode.Background, title = title, contributionId = actionId,
                        terminal = terminal, session = session,
                    )
                ) {
                    is PluginRunStart.Started ->
                        pluginRuns.awaitResult(started.runId)?.toPluginCallResult()
                    is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
                    PluginRunStart.Unsupported -> PluginCallResult.Unsupported
                }
            }
        }
    }

    /** A panel submit goes through the same run dispatch; a session submit has no reply channel. */
    suspend fun submitPluginPanel(
        plugin: InstalledPlugin,
        panel: PanelContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        values: Map<String, Any?>,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = dispatchPluginRun(
        plugin, environment, profile, PluginKind.PanelSubmit, panel.script, values, panel.run, panel.title, panel.id, onEvent,
    )

    /**
     * Opens [page]: reads its installed file, then starts its `ui.load` call. The call stays
     * resident so the script can keep pushing `{"ui": ...}` updates; the returned connection
     * ends it. A refusal or failure ends it here.
     */
    suspend fun openPluginPage(
        plugin: InstalledPlugin,
        page: PageContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginPageOpen {
        val parsed = PluginPageFiles.read(File(getApplication<Application>().filesDir, PluginDirs.ROOT), plugin, page)
            ?: return PluginPageOpen.Failed(message = null, failure = "page_file")
        val timeout = PluginScriptProtocol.defaultTimeoutMs(PluginKind.UiLoad)
            ?: error("ui.load has no timeout")
        return when (
            val started = pluginRuntime.callPersistent(
                plugin, environment, PluginKind.UiLoad, page.script, timeout, profile = profile, onEvent = onEvent,
            )
        ) {
            PluginRuntimeCall.Unsupported -> PluginPageOpen.Unsupported
            is PluginRuntimeCall.Failed -> PluginPageOpen.Failed(started.message, started.kind.failureId, started.kind)
            is PluginRuntimeCall.Ready -> {
                val response = started.response
                val connection = object : PluginPageConnection {
                    override val updates = started.call.uiEvents
                    override fun close() {
                        viewModelScope.launch {
                            started.call.close()?.let { Log.w(PLUGIN_PAGE_TAG, "plugin=${plugin.id} page=${page.id} cleanup: $it") }
                        }
                    }
                }
                if (!response.ok) {
                    connection.close()
                    PluginPageOpen.Failed(response.error, failure = null)
                } else {
                    PluginPageOpen.Ready(
                        page = parsed,
                        values = response.values.orEmpty(),
                        options = panelResponseOptions(response.options),
                        items = panelItems(response.items),
                        message = response.message,
                        connection = connection,
                    )
                }
            }
        }
    }

    /** Opens a page or a panel for the shared plugin sheet, both as component-model pages. */
    suspend fun openPluginTarget(
        plugin: InstalledPlugin,
        target: PluginUiTarget,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        /** The load's status and progress lines, for the sheet to show while it waits. */
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginPageOpen = when (target) {
        is PluginUiTarget.Page -> openPluginPage(plugin, target.contribution, environment, profile, onEvent)
        is PluginUiTarget.Panel -> when (
            val loaded = pluginRuntime.loadPanel(plugin, target.contribution, environment, profile, onEvent)
        ) {
            PluginPanelResult.Unsupported -> PluginPageOpen.Unsupported
            is PluginPanelResult.Failed -> PluginPageOpen.Failed(loaded.message, loaded.failure, loaded.kind)
            is PluginPanelResult.Ready -> {
                val panel = loaded.panel
                PluginPageOpen.Ready(
                    page = PluginPage(panel.schema.components()),
                    // A choice field without a value starts on its first option, as panels always have.
                    values = panel.schema.fields.associate { field ->
                        field.key to (panelFieldValue(field, panel.values) ?: panelFieldDefault(field))
                    },
                    // The load already folded dynamic options into the schema.
                    options = emptyMap(),
                    items = panel.items,
                    message = null,
                    connection = PanelConnection,
                )
            }
        }
    }

    /**
     * A submit from the shared plugin sheet: a page sends its `ui.event`; a panel sends its
     * form values, or `item` for a tapped list row, as `panel.submit` always has.
     */
    suspend fun sendPluginTarget(
        plugin: InstalledPlugin,
        target: PluginUiTarget,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        component: String,
        values: Map<String, Any?>,
        row: PanelItem?,
        /** The submit's status and progress lines while it runs in the background. */
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = when (target) {
        is PluginUiTarget.Page -> sendPluginPageEvent(
            plugin, target.contribution, environment, profile, pluginPageEvent(component, values, row?.id), onEvent,
        )
        is PluginUiTarget.Panel -> submitPluginPanel(
            plugin, target.contribution, environment, profile, row?.let { mapOf("item" to it.id) } ?: values, onEvent,
        )
    }

    /** A page submit ([pluginPageEvent] as [event]) through the same run dispatch as panels. */
    suspend fun sendPluginPageEvent(
        plugin: InstalledPlugin,
        page: PageContribution,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        event: Map<String, Any?>,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = dispatchPluginRun(
        plugin, environment, profile, PluginKind.UiEvent, page.script, event, page.run, page.title, page.id, onEvent,
    )

    private suspend fun dispatchPluginRun(
        plugin: InstalledPlugin,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        kind: PluginKind,
        script: String,
        values: Map<String, Any?>,
        run: PluginRunMode,
        title: LocalizedText,
        contributionId: String,
        onEvent: (PluginScriptEvent) -> Unit,
    ): PluginCallResult = when (
        val started = pluginRuns.start(
            plugin, environment, profile, kind, script, values,
            mode = run, title = title, contributionId = contributionId,
        )
    ) {
        // A session run has no reply channel; the terminal session is the report.
        is PluginRunStart.Started -> if (run == PluginRunMode.Session) {
            PluginCallResult.Responded(PluginResponse(ok = true))
        } else {
            coroutineScope {
                // The registry keeps the run's latest status and progress; the caller sees
                // them change while it waits for the result.
                val watcher = launch {
                    pluginRuns.runs.mapNotNull { it[started.runId] }
                        .map { it.status to it.progress }
                        .distinctUntilChanged()
                        .collect { (status, progress) ->
                            status?.let { onEvent(PluginScriptEvent.Status(it)) }
                            when (progress) {
                                is PluginRunProgress.Fraction -> onEvent(PluginScriptEvent.Progress(progress.value))
                                PluginRunProgress.Indeterminate -> onEvent(PluginScriptEvent.Progress(null))
                                PluginRunProgress.Unknown -> Unit
                            }
                        }
                }
                val result = pluginRuns.awaitResult(started.runId)?.toPluginCallResult()
                    ?: PluginCallResult.Failed(kind = null, message = null)
                watcher.cancel()
                result
            }
        }
        is PluginRunStart.Failed -> PluginCallResult.Failed(started.kind, started.message)
        PluginRunStart.Unsupported -> PluginCallResult.Unsupported
    }

    /** The registry's terminal state as the call result the existing dialogs understand. */
    private fun PluginRunResult?.toPluginCallResult(): PluginCallResult? = when (this) {
        is PluginRunResult.Succeeded -> PluginCallResult.Responded(toPluginResponse())
        is PluginRunResult.Failed -> PluginCallResult.Failed(kind, message, open)
        PluginRunResult.Cancelled, PluginRunResult.Interrupted, null ->
            PluginCallResult.Failed(kind = null, message = null)
        is PluginRunResult.SessionEnded -> PluginCallResult.Responded(PluginResponse(ok = true))
    }

    /**
     * What a dispatched plugin entry still needs the interface to present; the app
     * layer collects [pluginEntryPresentation], acts on it once and clears it.
     */
    val pluginEntryPresentation = MutableStateFlow<PluginEntryPresentation?>(null)

    /**
     * Runs the entry target a launcher shortcut, pinned shortcut or home row asked for
     * ([PluginEntryRequests]). Resolution is fresh — the stored target may predate the
     * last plugin or environment change — and a stale one reports
     * [PluginEntryPresentation.Invalid] instead of dying silently. Script runs wait
     * for their environment the way boot runs do ([PluginEntryRunner]); panels and
     * session runs hand their presentation back through the flow.
     */
    fun dispatchPluginEntry(target: PluginEntryTarget) {
        when (val resolution = PluginEntrySupport.resolve(getApplication(), target)) {
            is PluginEntryResolution.Invalid ->
                pluginEntryPresentation.value = PluginEntryPresentation.Invalid(resolution.reason)
            is PluginEntryResolution.Ready -> when (val launch = resolution.launch) {
                is PluginEntryLaunch.Action -> runPluginEntryAction(launch)
                is PluginEntryLaunch.Panel ->
                    pluginEntryPresentation.value = PluginEntryPresentation.Panel(launch)
                is PluginEntryLaunch.Boot -> viewModelScope.launch {
                    (target as? PluginEntryTarget.Boot)
                        ?.let { PluginBoot.runEntry(getApplication(), it) }
                }
            }
        }
    }

    /**
     * One entry action end to end: a panel-only action opens the sheet the terminal's
     * More menu uses; a script waits for its environment, then goes through the same
     * run registry terminal actions use, so progress, records and cancellation behave
     * identically. `session` runs report their new session for navigation; `background`
     * runs surface through the registry alone.
     */
    private fun runPluginEntryAction(launch: PluginEntryLaunch.Action) {
        val script = launch.script
        val panel = launch.panel
        when {
            script == null && panel != null ->
                pluginEntryPresentation.value = PluginEntryPresentation.Panel(
                    PluginEntryLaunch.Panel(launch.plugin, launch.environment, panel),
                )
            script != null -> viewModelScope.launch {
                fun failed(result: PluginCallResult) {
                    pluginEntryPresentation.value = PluginEntryPresentation.Failed(
                        result, launch.plugin, launch.actionId, launch.environment,
                    )
                }
                val environment = when (
                    val awaited = PluginEntryRunner.awaitRunning(
                        backend.snapshot, backend::start, launch.environment.id,
                    )
                ) {
                    is PluginEntryRunner.AwaitResult.Running -> awaited.environment
                    PluginEntryRunner.AwaitResult.Missing -> {
                        pluginEntryPresentation.value = PluginEntryPresentation.Invalid(
                            PluginEntryInvalidReason.EnvironmentMissing,
                        )
                        return@launch
                    }
                    is PluginEntryRunner.AwaitResult.StartThrew,
                    is PluginEntryRunner.AwaitResult.StartFailed -> {
                        pluginEntryPresentation.value =
                            PluginEntryPresentation.EnvironmentNotStarted(EntryStartFailure.StartFailed)
                        return@launch
                    }
                    PluginEntryRunner.AwaitResult.Exporting -> {
                        pluginEntryPresentation.value =
                            PluginEntryPresentation.EnvironmentNotStarted(EntryStartFailure.Exporting)
                        return@launch
                    }
                    PluginEntryRunner.AwaitResult.TimedOut -> {
                        pluginEntryPresentation.value =
                            PluginEntryPresentation.EnvironmentNotStarted(EntryStartFailure.TimedOut)
                        return@launch
                    }
                }
                val profile = profiles.profiles.value.profileFor(environment)
                val session = backend.snapshot.value.terminals
                    .firstOrNull { it.environmentId == environment.id }
                    ?.let { PluginSessionContext(it.title, environment.id) }
                when (
                    val started = pluginRuns.start(
                        launch.plugin, environment, profile, PluginKind.Action, script,
                        mode = launch.run, title = launch.title, contributionId = launch.actionId,
                        terminal = currentTerminalContext(), session = session,
                    )
                ) {
                    is PluginRunStart.Started -> {
                        if (launch.run == PluginRunMode.Session) {
                            pluginRuns.run(started.runId)?.sessionId?.let { sessionId ->
                                pluginEntryPresentation.value = PluginEntryPresentation.Session(
                                    environment.id, sessionId,
                                )
                            }
                        }
                    }
                    is PluginRunStart.Failed ->
                        failed(PluginCallResult.Failed(started.kind, started.message))
                    PluginRunStart.Unsupported -> failed(PluginCallResult.Unsupported)
                }
            }
        }
    }


    // -- plugin entry points ---------------------------------------------------

    /**
     * The plugin, environment and profile lists every entry flow resolves against,
     * collected once so the offer lists never disagree about what is installed or
     * runnable. [PluginEntrySupport.environmentFlow] already filters out changes
     * resolution cannot see, like session status flips.
     */
    private val pluginEntryInputs = combine(
        PluginEntrySupport.pluginsFlow(application),
        PluginEntrySupport.environmentFlow(application),
        PluginEntrySupport.profilesFlow(application),
    ) { plugins, environments, profiles -> PluginEntryInputs(plugins, environments, profiles) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            PluginEntryInputs(
                plugins = PluginEntrySupport.plugins(application),
                environments = PluginEntrySupport.environments(application),
                profiles = PluginEntrySupport.profiles(application),
            ),
        )

    /** Runnable entry targets the "add to desktop" and home pickers may offer. */
    val pluginEntryOffers: StateFlow<List<PluginEntryOffer>> = pluginEntryInputs
        .map { pluginEntryOffersOf(it) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            pluginEntryOffersOf(pluginEntryInputs.value),
        )

    /** `onBoot` scripts toggleable per environment; only `background` plugins offer them. */
    val pluginBootOffers: StateFlow<List<PluginBootOffer>> = pluginEntryInputs
        .map { pluginBootOffersOf(it) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            pluginBootOffersOf(pluginEntryInputs.value),
        )

    /** The stored boot-enabled target keys; [setPluginBootEnabled] mutates them. */
    val pluginBootEnabled: StateFlow<Set<String>> = PluginEntryStore.bootEnabled

    /** The target keys behind the confirmed launcher pins. */
    val pluginPinnedKeys: StateFlow<Set<String>> = PluginEntryStore.pins
        .map { pins -> pins.values.mapTo(HashSet()) { it.target.key } }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            PluginEntryStore.pins.value.values.mapTo(HashSet()) { it.target.key },
        )

    /** Whether this device's launcher can pin shortcuts at all. */
    val canPinPluginShortcuts: Boolean = PluginEntryShortcuts.canPin(application)

    /** What the last [pinPluginEntry] produced; the page clears it once shown. */
    val pluginPinResult = MutableStateFlow<PluginEntryPinResult?>(null)

    /** The stored home keys in the user's order. */
    val pluginHomeKeys: StateFlow<List<String>> = PluginEntryStore.home

    /** Home rows resolved against live state; rows that went stale stay listed with their reason. */
    val pluginHomeEntries: StateFlow<List<PluginHomeEntry>> = PluginEntryHome.entries

    /** [PluginEntryPlan.offered] over the shared inputs. */
    private fun pluginEntryOffersOf(inputs: PluginEntryInputs): List<PluginEntryOffer> =
        PluginEntryPlan.offered(
            plugins = inputs.plugins,
            environments = inputs.environments,
            canHostScripts = { PluginEntrySupport.canHostScripts(getApplication(), it) },
            profileFor = { inputs.profiles.profileFor(it) },
        )

    /** [PluginEntryPlan.bootOffers] over the shared inputs. */
    private fun pluginBootOffersOf(inputs: PluginEntryInputs): List<PluginBootOffer> =
        PluginEntryPlan.bootOffers(
            plugins = inputs.plugins,
            environments = inputs.environments,
            canHostScripts = { PluginEntrySupport.canHostScripts(getApplication(), it) },
            profileFor = { inputs.profiles.profileFor(it) },
        )

    /** Toggles [key]'s boot flag; only boot-target keys are stored. */
    fun setPluginBootEnabled(key: String, enabled: Boolean) {
        PluginEntryStore.setBootEnabled(getApplication(), key, enabled)
    }

    /**
     * Asks the launcher to pin [offer]'s target; the outcome lands on
     * [pluginPinResult] for the page to show once.
     */
    fun pinPluginEntry(offer: PluginEntryOffer) {
        viewModelScope.launch {
            pluginPinResult.value = PluginEntryShortcuts.pin(
                getApplication(), offer.target, offer.shortcut,
            )
        }
    }

    /** Adds [key] to the home list's end, or removes it when [shown] is false. */
    fun setPluginEntryOnHome(key: String, shown: Boolean) {
        if (shown) PluginEntryStore.addHome(getApplication(), key)
        else PluginEntryStore.removeHome(getApplication(), key)
    }

    /** The detail page's task switch; the scheduler reads the same process-wide store. */
    fun setPluginTaskStopped(pluginId: String, taskId: String, stopped: Boolean) {
        PluginTasks.setTaskStopped(getApplication(), pluginId, taskId, stopped)
    }

    /** Bumped on every secret write so the detail page re-reads which secrets are set. */
    val pluginSecretsRevision = MutableStateFlow(0)

    /** The installed plugin's declared secrets with the state of each stored value. */
    fun pluginSecretRows(plugin: InstalledPlugin): List<PluginSecretRow> {
        val declared = plugin.manifest.contributions.secrets
        if (declared.isEmpty()) return emptyList()
        val saved = pluginSecrets.names(plugin.id)
        val unreadable = pluginSecrets.unreadable(plugin.id)
        return declared.map { secret ->
            PluginSecretRow(
                name = secret.name,
                description = secret.description,
                state = when (secret.name) {
                    in saved -> PluginSecretState.Saved
                    in unreadable -> PluginSecretState.Unreadable
                    else -> PluginSecretState.NotSet
                },
            )
        }
    }

    fun savePluginSecret(pluginId: String, name: String, value: String) {
        pluginSecrets.write(pluginId, name, value)
        pluginSecretsRevision.value++
    }

    fun clearPluginSecret(pluginId: String, name: String) {
        pluginSecrets.delete(pluginId, name)
        pluginSecretsRevision.value++
    }

    /** A batch export in flight or finished; [BatchExport.exported] stays null while it runs. */
    val batchExport = MutableStateFlow<BatchExport?>(null)

    /** The multi-select bar's clone batch: its sources and, once it ends, each one's result. */
    val batchClone = MutableStateFlow<BatchClone?>(null)

    /** Clone progress per source environment id, for the batch dialog. */
    val cloneJobs = EnvironmentClones.cloner(getApplication()).states

    /** Clones [environments] one after another into new environments next to them. */
    fun cloneEnvironments(environments: List<LinuxEnvironment>) {
        if (batchClone.value?.results == null && batchClone.value != null) return
        batchClone.value = BatchClone(environments.map { it.id })
        viewModelScope.launch {
            val results = EnvironmentClones.cloner(getApplication()).cloneAll(environments)
            batchClone.value = batchClone.value?.copy(results = results)
        }
    }

    fun cancelClones() = EnvironmentClones.cloner(getApplication()).cancelAll()

    /** The details page's export result, keyed by environment id; consumed once shown. */
    val manifestExport = ManifestExportResults()

    /** Export progress per environment id, shared with the details page's inline indicator. */
    val exportJobs = EnvironmentExports.exporter(getApplication()).states
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Cancels [environmentId]'s running export. */
    fun cancelExport(environmentId: Long) {
        EnvironmentExports.exporter(getApplication()).cancel(environmentId)
    }

    /** Environments mid-delete; the home rows and the details page show progress until the backend answers. */
    private val deletingEnvironmentIdsState = MutableStateFlow<Set<Long>>(emptySet())
    val deletingEnvironmentIds = deletingEnvironmentIdsState.asStateFlow()

    /** A finished environment delete the page layer still has to act on; consumed once shown. */
    val environmentDeleteResult = MutableStateFlow<EnvironmentDeleteResult?>(null)

    /**
     * Deletes and install cancels run on the view model's scope so a rotation cannot
     * interrupt them; [deletingEnvironmentIds] carries the in-flight mark and
     * [environmentDeleteResult] the outcome for the page layer to act on once composition
     * is back.
     */
    fun deleteEnvironment(id: Long) {
        viewModelScope.launch {
            deletingEnvironmentIdsState.value += id
            val deleted = try {
                backend.delete(id)
            } finally {
                deletingEnvironmentIdsState.value -= id
            }
            environmentDeleteResult.value = EnvironmentDeleteResult.Single(deleted)
        }
    }

    fun deleteEnvironments(ids: Set<Long>) {
        viewModelScope.launch {
            deletingEnvironmentIdsState.value += ids
            val deleted = try {
                backend.deleteAll(ids)
            } finally {
                deletingEnvironmentIdsState.value -= ids
            }
            environmentDeleteResult.value = EnvironmentDeleteResult.Batch(deleted)
        }
    }

    /** Cancels a running install; the creation page's cancel button calls it. */
    fun cancelInstall(id: Long) {
        viewModelScope.launch { backend.cancelInstall(id) }
    }

    /**
     * Copies the picked backup into the app's own storage and classifies it; the creation
     * page's review prefills from the inspection and the import pipeline reads the same
     * copy. It must not live in cacheDir — installd purges oversized cache files at any
     * time, which is what used to break large imports mid-flight. Copies nothing claims
     * any more are swept here and once at startup.
     */
    suspend fun probeBackup(uri: Uri): ProbedBackup? = withContext(Dispatchers.IO) {
        val context = getApplication<Application>()
        val dir = PickedBackups.dir(context.filesDir)
        dir.mkdirs()
        PickedBackups.sweep(context.filesDir, backend.snapshot.value.environments)
        // A document whose size is known and does not fit is refused before a byte is
        // copied; a provider that reports no size still gets the copy, where a full
        // disk fails the write honestly instead of leaving a truncated pick behind.
        val size = documentSize(context, uri)
        if (size != null && size > dir.usableSpace) {
            return@withContext null
        }
        // createTempFile's unique name keeps two picks in the same millisecond from
        // sharing — and overwriting or deleting — one staged copy.
        val file = File.createTempFile("picked-", ".tar", dir)
        val job = coroutineContext
        val copied = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        if (!job.isActive) throw CancellationException()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            } != null
        } catch (e: CancellationException) {
            // A cancelled pick leaves no partial copy behind either.
            file.delete()
            throw e
        } catch (e: Exception) {
            false
        }
        if (!copied || file.length() == 0L) {
            file.delete()
            return@withContext null
        }
        val compression = BackupProbe.detectCompression(file)
        val inspection = BackupProbe.probe(
            file,
            compression,
            EnvironmentExports.deviceArchProbe(context),
            // The pinned release decides whether a bootstrap-shaped pick imports; without
            // a readable registry such a file simply reads as unsupported.
            bootstrap = TermuxBootstrap.load(context.assets),
        ) {
            if (!job.isActive) throw CancellationException()
        }
        if (inspection is BackupInspection.Unsupported) {
            file.delete()
            null
        } else {
            if (inspection is BackupInspection.ArchMismatch ||
                inspection is BackupInspection.BootstrapMismatch
            ) {
                file.delete()
            }
            ProbedBackup(inspection, file, documentDisplayName(context, uri).ifBlank { file.name })
        }
    }

    /**
     * Restores the already-copied backup [probed] points at into a new Termux environment named [name] —
     * a backup never overwrites an existing one. Its progress shows on the new
     * environment's card. The copy is claimed under the new environment's id before the
     * job queues: a distro install sharing the file may finish staging and release its own
     * claim while this job waits, and the last release is what deletes the file.
     */
    fun importTermuxBackup(probed: ProbedBackup, name: String) {
        val context = getApplication<Application>()
        val file = probed.file
        val id = backend.createEnvironment(
            Distribution.Termux, name, RuntimeKind.Termux, null, null, null,
        )
        PickedBackups.claimTermux(id, file)
        viewModelScope.launch(Dispatchers.IO) {
            val imports = BackupImportJobs.imports(context)
            val compression = BackupProbe.detectCompression(file)
            imports.importTermux(id, file, compression)
        }
    }

    /**
     * Creates a native Termux environment whose bootstrap installs from the already-copied
     * archive [probed] points at — a bootstrap pick verified against the pinned release.
     * The copy is claimed under the new environment's id like a restore's; the installer
     * stages it into the environment's state directory and every retry reads that copy.
     */
    fun installTermuxBootstrap(probed: ProbedBackup, name: String) {
        val context = getApplication<Application>()
        val file = probed.file
        val id = backend.createEnvironment(
            Distribution.Termux, name, RuntimeKind.Termux, null, null, null,
        )
        PickedBackups.claimTermux(id, file)
        TermuxInstalls.installer(context).installFromFile(id, file)
    }

    /**
     * Exports one environment's real backup package into the SAF document [uri] points at.
     * The environment must be stopped — running sessions would make the tar inconsistent.
     */
    fun exportEnvironment(environmentId: Long, uri: Uri, name: String) {
        val environment = backend.snapshot.value.environments.find { it.id == environmentId }
            ?: run {
                manifestExport.publish(environmentId, ManifestExport.Outcome.WriteFailed)
                return
            }
        // A destination inside the environment's own SAF root lands in the rootfs tar is
        // packing: the growing backup would be packed into itself. Refuse before the
        // document is touched; the page reports it like any other failed export. The
        // picker already created the empty document, so it is removed like any other
        // export that never wrote a byte — and like those, a document that cannot be
        // removed is reported as a write failure so the leftover is not silently kept.
        if (safUriInsideEnvironment(getApplication(), uri, environmentId, tree = false)) {
            val removed = deleteExportDocument(getApplication<Application>().contentResolver, uri)
            manifestExport.publish(
                environmentId,
                if (removed) ManifestExport.Outcome.InvalidTarget else ManifestExport.Outcome.WriteFailed,
            )
            return
        }
        viewModelScope.launch {
            val exporter = EnvironmentExports.exporter(getApplication())
            // An environment that cannot be packed at all is refused before the
            // document is touched; the created empty file is removed like any other
            // export that never wrote a byte — and like those, one that cannot be
            // removed is reported as a write failure so the leftover is not silently kept.
            val exportable = try {
                withContext(Dispatchers.IO) {
                    exporter.canExport(environment, name)
                }
            } catch (e: CancellationException) {
                // The picker already created the empty document; a cancelled check must
                // not leave it behind any more than a cancelled pack may.
                deleteExportDocument(getApplication<Application>().contentResolver, uri)
                throw e
            }
            if (!exportable) {
                val removed = deleteExportDocument(getApplication<Application>().contentResolver, uri)
                manifestExport.publish(
                    environmentId,
                    if (removed) ManifestExport.Outcome.Unsupported else ManifestExport.Outcome.WriteFailed,
                )
                return@launch
            }
            val succeeded = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val resolver = app.contentResolver
                PendingExportDocuments.track(app, uri)
                try {
                    exporter.export(
                        environment = environment,
                        displayName = name,
                        openOutput = { runCatching { resolver.openOutputStream(uri, "w") }.getOrNull() },
                        deleteOutput = { deleteExportDocument(resolver, uri) },
                    )
                } finally {
                    PendingExportDocuments.settle(app, uri)
                }
            }
            val failed = exporter.states.value[environmentId] as? ExportJob.Failed
            val outcome = when {
                succeeded -> ManifestExport.Outcome.Exported
                failed?.reason == ExportJob.Reason.Cancelled -> ManifestExport.Outcome.Cancelled
                failed?.reason == ExportJob.Reason.Pack -> ManifestExport.Outcome.PackFailed
                failed?.reason == ExportJob.Reason.Unsupported -> ManifestExport.Outcome.Unsupported
                else -> ManifestExport.Outcome.WriteFailed
            }
            manifestExport.publish(environmentId, outcome)
        }
    }

    /**
     * Exports several environments into the SAF folder [treeUri] points at: each gets its own
     * document created inside it, packed one after another so progress stays readable.
     */
    fun exportEnvironments(treeUri: Uri, environments: List<LinuxEnvironment>, names: Map<Long, String>) {
        batchExport.value = BatchExport(environments.size)
        viewModelScope.launch {
            var written = 0
            withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val resolver = app.contentResolver
                val exporter = EnvironmentExports.exporter(app)
                // createDocument rejects the bare tree URI OpenDocumentTree returns and
                // the plain /document/ form sits outside the tree grant; the folder has
                // to be addressed through the tree, and handing it the tree form is what
                // made every batch export write nothing.
                val folderUri = exportFolderDocumentUri(treeUri.toString())?.let(Uri::parse)
                for (environment in environments) {
                    val displayName = names[environment.id]
                        ?: environment.customName
                        ?: getApplication<Application>().getString(environment.distribution.label)
                    // A live filesystem cannot be packed consistently; running environments
                    // are skipped and the result count tells the user what was written. AVF
                    // has no in-guest tar to pack with, and an environment that cannot be
                    // packed at all (no rootfs yet, no tar inside, no su) is skipped the
                    // same way — before a document is even created for it.
                    if (environment.status == EnvironmentStatus.Running ||
                        environment.status == EnvironmentStatus.Starting ||
                        environment.runtime == RuntimeKind.Avf ||
                        // The picked folder can be one environment's own SAF root; packing
                        // that environment into it would feed the backup into itself. The
                        // rest still export into the folder fine — only this one is skipped.
                        safUriInsideEnvironment(app, treeUri, environment.id, tree = true) ||
                        !exporter.canExport(environment, displayName)
                    ) {
                        continue
                    }
                    val doc = folderUri?.let { dir ->
                        runCatching {
                            DocumentsContract.createDocument(
                                resolver, dir,
                                BACKUP_MIME, backupFilename(displayName),
                            )
                        }.getOrNull()
                    }
                    if (doc == null) break
                    PendingExportDocuments.track(app, doc)
                    val ok = try {
                        exporter.export(
                            environment,
                            displayName,
                            openOutput = { runCatching { resolver.openOutputStream(doc, "w") }.getOrNull() },
                            deleteOutput = { deleteExportDocument(resolver, doc) },
                        )
                    } finally {
                        PendingExportDocuments.settle(app, doc)
                    }
                    if (!ok) {
                        // An environment that cannot be packed at all (no rootfs yet, no tar
                        // inside, no su) is skipped like a running one; a real write failure
                        // stops the batch so the rest is not silently dropped.
                        val failed = exporter.states.value[environment.id] as? ExportJob.Failed
                        if (failed?.reason != ExportJob.Reason.Unsupported) break
                        continue
                    }
                    written++
                }
            }
            batchExport.value = BatchExport(environments.size, written)
        }
    }

    /** The host whose silent connect is in flight; its row shows it and swallows repeat taps. */
    val sshConnectingId = MutableStateFlow<String?>(null)

    /** What a connect attempt produced; the page opens the session or shows the sign-in dialog. */
    val sshConnectResult = MutableStateFlow<SshConnectResult?>(null)

    /**
     * The entry point for connecting from a host row or a shortcut: example hosts and hosts
     * without a trusted key can only end at the sign-in dialog, and a host whose sign-in
     * method is incomplete goes back to the editor first.
     */
    fun connectSsh(hostId: String) {
        val host = ssh.snapshot.value.hosts.find { it.id == hostId } ?: return
        when {
            !host.authentication.isReady ->
                sshConnectResult.value = SshConnectResult.EditHost(hostId)
            ssh.isExampleHost(hostId) || host.hostKey == null ->
                sshConnectResult.value = SshConnectResult.SignIn(hostId)
            else -> openSsh(hostId, fallbackToSignIn = true)
        }
    }

    /**
     * A silent connect on the view model's scope so rotation cannot cancel it; the result
     * arrives through [sshConnectResult]. [fallbackToSignIn] is for first connects and new
     * sessions, where a failed silent connect should surface the dialog; after sign-in it
     * only reports success.
     */
    fun openSsh(hostId: String, fallbackToSignIn: Boolean) {
        if (sshConnectingId.value == hostId) return
        sshConnectingId.value = hostId
        viewModelScope.launch {
            try {
                val sessionId = ssh.open(hostId)
                sshConnectResult.value = when {
                    sessionId != null -> SshConnectResult.Opened(sessionId)
                    fallbackToSignIn -> SshConnectResult.SignIn(hostId)
                    else -> null
                }
            } finally {
                if (sshConnectingId.value == hostId) sshConnectingId.value = null
            }
        }
    }

    /**
     * Deletes the SSH host [hostId]: the backend closes its sessions and drops everything
     * keyed to it — trusted host key, remembered password, pending sign-in. The host, its
     * sessions and the workspace entries they kept leave the lists through the same flows
     * a manual close uses, so the home, sessions and shortcut state need no second step.
     */
    fun deleteSshHost(hostId: String) = ssh.delete(hostId)

    /**
     * The transport [session] attaches: its real pty while the environment's files are on the
     * device, the mock shell while example data is on, and an already-ended transport when
     * neither applies — the boundary is the files on disk, not a flag.
     */
    private fun terminalTransport(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): TerminalTransport =
        sessions.transport(session, environment, profile)
            ?: initialTerminalTransport(session, environment)

    private fun initialTerminalTransport(
        session: TerminalSession,
        environment: LinuxEnvironment,
    ): TerminalTransport = if (backend.snapshot.value.showExamples) {
        val (user, host) = mockShellIdentity(environment)
        MockShellTransport(user, host, session.directory, session.lastCommand)
    } else {
        RealSessions.endedTransport()
    }

    /**
     * Connects [session]'s terminal to its process. Getting the process can spawn it — the
     * launch spec reads the rootfs and writes the session's stand-in files, then the engine
     * forks — so it runs off the main thread: done there it froze the terminal page's
     * entrance on every first start.
     */
    suspend fun attachTerminal(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        colors: PluginTerminalColors,
    ) {
        val key = session.id.toString()
        val transport = withContext(Dispatchers.IO) { sessions.transport(session, environment, profile) }
        if (transport != null) {
            workspace.attachWithRuntime(key, transport, colors)
        } else {
            workspace.attachInitial(key) { initialTerminalTransport(session, environment) }
        }
    }

    /**
     * The transport an SSH session attaches: the session host's wrapper for a real session —
     * which survives reconnects — or the mock shell for example sessions, which have no link.
     */
    fun attachSshTerminal(sessionId: String, host: SshHost) {
        val transport = ssh.transport(sessionId)
        if (transport != null) {
            workspace.attach(sessionId, transport)
        } else {
            workspace.attachInitial(sessionId) {
                MockShellTransport(host.username, host.address.substringBefore('.'), "~", null)
            }
        }
    }

    /** The environment's `.termux` directory on the host; null when the runtime keeps no files here (AVF). */
    fun termuxConfigDir(environment: LinuxEnvironment): File? =
        termuxConfigDir(getApplication<Application>().filesDir, environment, profiles.profiles.value)

    /** Whether the environment's `.termux` holds a terminal config file; cheap enough for the terminal menu. */
    suspend fun hasTermuxConfig(environment: LinuxEnvironment): Boolean = withContext(Dispatchers.IO) {
        termuxConfigDir(environment)?.let { hasTermuxConfig(it) } == true
    }

    /**
     * Reads the environment's `.termux` terminal config and applies what the app supports:
     * the extra-keys layout becomes the selected key layout and the colors the custom scheme.
     * Returns what was read so the caller can show unsupported items and format errors; null
     * when the environment has no config directory, [TermuxConfigResult.NoConfig] when it
     * holds neither file.
     */
    suspend fun loadTermuxConfig(environment: LinuxEnvironment): TermuxConfigResult? {
        val dir = termuxConfigDir(environment) ?: return null
        val result = withContext(Dispatchers.IO) { readTermuxConfig(dir, terminalColors()) }
        if (result is TermuxConfigResult.Loaded) {
            result.config.keyRows?.let(plugins::applyFileKeyLayout)
            result.config.colors?.let { colors ->
                plugins.setCustomColors(colors)
                plugins.selectColorScheme(BuiltInSchemes.CUSTOM_KEY)
            }
        }
        return result
    }

    /**
     * Writes a terminal-settings change a plugin asked for, after the person confirmed it:
     * colors become the custom scheme (and the selected one), extra keys the file layout, the
     * font size the terminal's own setting — the same writes the `.termux` import makes.
     */
    fun applyTerminalChange(change: PluginTerminalApply) {
        change.colorScheme?.let { colors ->
            plugins.setCustomColors(colors)
            plugins.selectColorScheme(BuiltInSchemes.CUSTOM_KEY)
        }
        change.extraKeys?.let(plugins::applyFileKeyLayout)
        change.fontSize?.let(plugins::setFontSize)
    }

    /** The terminal colors in effect right now; gaps in a `.termux` colors file fill from these. */
    private fun terminalColors() = BuiltInSchemes.resolve(
        plugins.colorSelection.value, plugins.colorSchemes.value, plugins.customColors.value,
    )

    private fun currentTerminalContext(): PluginTerminalContext {
        val selection = plugins.keySelection.value
        val layoutRows = plugins.keyLayouts.value
            .firstOrNull { "${it.pluginId}/${it.contributionId}" == selection }
            ?.rows
            ?: emptyList()
        return PluginTerminalContext(
            colorScheme = terminalColors(),
            extraKeys = layoutRows,
            fontSize = plugins.fontSize.value,
            cursorBlink = plugins.cursorBlink.value,
            scrollbackLines = plugins.scrollbackLines.value,
            bellVibrate = bellVibrate.value,
        )
    }

    /** Set from a launcher shortcut's intent; the app performs it once and clears it. */
    val shortcutRequest = MutableStateFlow<ShortcutRequest?>(null)

    /**
     * A `.ztplugin` package an external app asked to open through ACTION_VIEW; the app
     * routes it to the same import confirm page the file picker uses, once and then clears it.
     */
    val pluginOpenRequest = MutableStateFlow<Uri?>(null)

    override fun onCleared() {
        // The workspace's runtimes and agents die with the view model; sessions themselves are
        // process-level and keep running, so their transports are released, not closed.
        workspace.releaseAll()
        // A sign-in that connected but was never opened would leak its connection otherwise.
        ssh.dispose()
        super.onCleared()
    }

    /**
     * The runtime checks the creation and edit screens show: the mock probe's fault switches
     * while example data is on, the real device probe while it is off. The snapshot's
     * showExamples flag is the master switch, so this follows it without a second source.
     */
    val runtimeChecks = backend.snapshot
        .map { it.showExamples }
        .distinctUntilChanged()
        .flatMapLatest { examples ->
            if (examples) {
                combine(
                    listOf(
                        MockRuntimeProbe.chrootNgDeviceUnsupported,
                        MockRuntimeProbe.chrootNgEnvironmentUnsupported,
                        MockRuntimeProbe.rooted,
                        MockRuntimeProbe.chrootDeviceUnsupported,
                        MockRuntimeProbe.chrootEnvironmentUnsupported,
                        MockRuntimeProbe.rootManagerNeedsGrant,
                    ),
                ) { flags ->
                    MockRuntimeProbe.checks(flags[0], flags[1], flags[2], flags[3], flags[4], flags[5])
                }
            } else {
                RuntimeProbes.probe(application).checks
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, RuntimeChecks(chrootNg = RuntimeSupport.Checking, chroot = RuntimeSupport.Checking))

    /**
     * Asks the device for root on behalf of the chroot runtime — the creation and edit screens
     * call it when the option is picked while unasked or refused. Example data never reaches the
     * real probe: its checks come from the mock switches.
     */
    fun requestRoot() {
        if (backend.snapshot.value.showExamples) return
        viewModelScope.launch { RuntimeProbes.probe(getApplication()).requestRoot() }
    }
}

/** A batch export in flight or finished; [exported] stays null while it runs. */
internal data class BatchExport(val requested: Int, val exported: Int? = null)

/**
 * A clone batch: [sourceIds] in selection order, [results] once every clone has ended.
 * [hidden] is the person sending the progress behind the page; the results show regardless.
 */
internal data class BatchClone(
    val sourceIds: List<Long>,
    val results: List<EnvironmentClone>? = null,
    val hidden: Boolean = false,
)

/** What a finished environment delete asks the page layer to do; consumed once shown. */
internal sealed interface EnvironmentDeleteResult {
    /** One environment's delete finished; [deleted] is the backend's answer. */
    data class Single(val deleted: Boolean) : EnvironmentDeleteResult
    /** A batch delete finished; [deleted] says whether every requested id was removed. */
    data class Batch(val deleted: Boolean) : EnvironmentDeleteResult
}

/** A `.ztplugin` copy picked or handed over by another app: ready for the confirm page, or failed. */
internal sealed interface PluginPickResult {
    data class Ready(val file: File) : PluginPickResult
    data object Failed : PluginPickResult
}

/** The plugin, environment and profile snapshot the entry flows resolve against. */
private data class PluginEntryInputs(
    val plugins: List<InstalledPlugin>,
    val environments: List<LinuxEnvironment>,
    val profiles: List<RuntimeProfile>,
)

/**
 * What a dispatched plugin entry still needs the interface to present: the panel
 * sheet to show, the session to navigate to, the failure to explain, or the
 * resolution that went stale. Single-slot like the request it answers.
 */
internal sealed interface PluginEntryPresentation {
    /** Show [launch]'s panel sheet. */
    data class Panel(val launch: PluginEntryLaunch.Panel) : PluginEntryPresentation

    /** Navigate to the terminal session a `session`-mode run opened. */
    data class Session(val environmentId: Long, val sessionId: Long) : PluginEntryPresentation

    /** The run could not start or failed; [result] feeds the same dialog actions use. */
    data class Failed(
        val result: PluginCallResult,
        val plugin: InstalledPlugin? = null,
        val contributionId: String? = null,
        val environment: LinuxEnvironment? = null,
    ) : PluginEntryPresentation

    /** The target no longer resolves; [reason] picks the destination to land on. */
    data class Invalid(val reason: PluginEntryInvalidReason) : PluginEntryPresentation

    /**
     * The entry's environment never got running, so nothing of the plugin ran: said as
     * the environment's problem, not dressed up as a plugin script failure.
     */
    data class EnvironmentNotStarted(val reason: EntryStartFailure) : PluginEntryPresentation
}

/** Why an entry's environment was not running when the entry needed it. */
internal enum class EntryStartFailure { StartFailed, Exporting, TimedOut }

/**
 * The document URI of the folder a picked tree URI points at, expressed through the
 * tree: content://<authority>/tree/<docId>/document/<docId>. DocumentsContract
 * .createDocument needs a document URI — the bare tree form is rejected provider-side
 * with "Invalid URI", which is what made every batch export report "Exported 0 of N" —
 * and the tree grant only covers URIs under /tree/, so the plain
 * /document/<docId> form is denied as well. The tree-document form satisfies both:
 * getDocumentId resolves the folder and the prefix grant reaches it. This builds the
 * same URI DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId) would.
 * Null for anything that is not a content tree URI carrying exactly one encoded
 * docId segment.
 */
internal fun exportFolderDocumentUri(treeUri: String): String? {
    val prefix = "content://"
    if (!treeUri.startsWith(prefix)) return null
    val rest = treeUri.removePrefix(prefix)
    val authority = rest.substringBefore('/')
    if (authority.isEmpty() || authority == rest) return null
    val path = rest.substringAfter('/').substringBefore('?').substringBefore('#')
    if (!path.startsWith("tree/")) return null
    val docId = path.removePrefix("tree/")
    // A real tree URI's docId is one percent-encoded segment; a literal '/' means the
    // path is not the form OpenDocumentTree returns.
    if (docId.isEmpty() || '/' in docId) return null
    return "$prefix$authority/tree/$docId/document/$docId"
}

/** What a connect attempt produced; the page opens the session, signs in, or edits the host. */
internal sealed interface SshConnectResult {
    data class Opened(val sessionId: String) : SshConnectResult
    data class SignIn(val hostId: String) : SshConnectResult
    data class EditHost(val hostId: String) : SshConnectResult
}

private const val KEY_MOTION_SCALE = "motion_scale"
private const val COPY_BUFFER_BYTES = 64 * 1024
private const val KEY_BELL_VIBRATE = "terminal_bell_vibrate"
private const val KEY_KEY_VIBRATE = "terminal_key_vibrate"
private const val KEY_GESTURE_MODE = "terminal_gesture_mode"

private const val PLUGIN_PAGE_TAG = "PluginPage"

/** A panel has no resident process: its load call answers and exits. */
private object PanelConnection : PluginPageConnection {
    override val updates: Flow<PluginUiUpdate> = emptyFlow()
    override fun close() = Unit
}
