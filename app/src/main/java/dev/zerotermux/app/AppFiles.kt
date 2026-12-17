package dev.zerotermux.app

import android.app.Application
import android.os.Build
import android.os.Environment
import dev.zerotermux.environment.CloneJob
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.environmentHomeDir
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.RootAccess
import dev.zerotermux.environment.data.RuntimeProbes
import dev.zerotermux.environment.profileFor
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileJobKind
import dev.zerotermux.files.FileLocation
import dev.zerotermux.files.PaneSide
import dev.zerotermux.files.SharedFiles
import dev.zerotermux.files.data.SftpFileSystem
import dev.zerotermux.files.data.SuFileSystem
import dev.zerotermux.files.data.phoneStorageFileSystem
import dev.zerotermux.files.data.rootfsFileSystem
import dev.zerotermux.files.data.sendSharedFiles
import dev.zerotermux.files.data.termuxFileSystem
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.userSelectable
import dev.zerotermux.files.RootAnswer
import dev.zerotermux.ssh.SshAuthFlow
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.data.RealSshBackend
import dev.zerotermux.ssh.data.SshClientSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Files page and "Send to" wired to the real trees: the phone's storage (through su once
 * root is granted), each environment's files by runtime, and SSH hosts over SFTP on a sign-in
 * of their own. Holds the open page's [FilesController] and the share destination's.
 */
internal class AppFiles(
    private val app: Application,
    private val scope: CoroutineScope,
    private val environments: () -> List<LinuxEnvironment>,
    private val profiles: () -> List<RuntimeProfile>,
    private val ssh: RealSshBackend,
    private val exportJobs: StateFlow<Map<Long, ExportJob>>,
    private val cloneJobs: StateFlow<Map<Long, CloneJob>>,
    /** Clears the view model's share request once "Send to" is over. */
    private val onShareEnded: () -> Unit,
) {
    private val _page = MutableStateFlow<FilesController?>(null)
    val page: StateFlow<FilesController?> = _page.asStateFlow()

    private val _send = MutableStateFlow<FilesController?>(null)
    val send: StateFlow<FilesController?> = _send.asStateFlow()

    private val _authFlow = MutableStateFlow<SshAuthFlow?>(null)
    val authFlow: StateFlow<SshAuthFlow?> = _authFlow.asStateFlow()
    private val _authHost = MutableStateFlow<SshHost?>(null)
    val authHost: StateFlow<SshHost?> = _authHost.asStateFlow()
    /** The controller and pane the running sign-in will give its SFTP tree to. */
    private var authTarget: Pair<FilesController, PaneSide>? = null
    /** Connections the Files page and "Send to" opened, hung up when their pane closes. */
    private val connections = mutableMapOf<FilesController, SshClientSession>()

    private val probe get() = RuntimeProbes.probe(app)

    /** Whether the environment's files are on this device, so the Files page has a tree to show. */
    fun hasFiles(environment: LinuxEnvironment): Boolean {
        if (environment.runtime == RuntimeKind.Avf) return false
        val fakeRoot = profiles().profileFor(environment)?.fakeRoot != false
        return environmentHomeDir(app.filesDir, environment, fakeRoot) != null
    }

    private fun storageGranted(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        app.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** An environment's tree is busy while an export or clone reads it. */
    private fun busy(environmentId: Long): () -> Boolean = {
        exportJobs.value[environmentId] is ExportJob.Running || cloneJobs.value[environmentId] is CloneJob.Running
    }

    private suspend fun openTree(controller: () -> FilesController?, side: PaneSide, location: FileLocation): TreeAccess =
        when (location) {
            FileLocation.Phone -> when {
                probe.rootAccess.value == RootAccess.Allowed -> TreeAccess.Ready(SuFileSystem.phone(app), throughRoot = true)
                !storageGranted() -> TreeAccess.NeedsStoragePermission
                else -> TreeAccess.Ready(
                    phoneStorageFileSystem(Environment.getExternalStorageDirectory()),
                    throughRoot = false,
                    // Above /sdcard needs root; offered wherever chroot could be chosen, the same check.
                    canAskRoot = probe.checks.value.chroot.userSelectable,
                )
            }
            is FileLocation.Environment -> {
                val environment = environments().find { it.id == location.environmentId }
                if (environment == null || !hasFiles(environment)) {
                    TreeAccess.Unavailable(FileFailure.Unavailable)
                } else {
                    val fakeRoot = profiles().profileFor(environment)?.fakeRoot != false
                    val busy = busy(environment.id)
                    when (environment.runtime) {
                        RuntimeKind.Termux -> TreeAccess.Ready(termuxFileSystem(app.filesDir, environment, busy), throughRoot = false)
                        // chroot's first start hands the files to root; the app reaches them through su.
                        RuntimeKind.Chroot -> TreeAccess.Ready(
                            SuFileSystem.chroot(app, environmentRootfsDir(app.filesDir, environment).path, busy),
                            throughRoot = true,
                        )
                        else -> TreeAccess.Ready(rootfsFileSystem(app.filesDir, environment, fakeRoot, busy), throughRoot = false)
                    }
                }
            }
            is FileLocation.SshHost -> {
                val host = ssh.snapshot.value.hosts.find { it.id == location.hostId }
                val target = controller()
                if (host == null || target == null) {
                    TreeAccess.Unavailable(FileFailure.NotFound)
                } else {
                    signIn(host, target, side)
                    TreeAccess.NeedsSignIn
                }
            }
        }

    private fun signIn(host: SshHost, controller: FilesController, side: PaneSide) {
        _authFlow.value?.cancel()
        authTarget = controller to side
        _authHost.value = host
        _authFlow.value = ssh.beginFileAuth(host) { session ->
            scope.launch {
                val store = try {
                    session.openSftp()
                } catch (e: SshConnectException) {
                    withContext(NonCancellable) { session.disconnect() }
                    controller.signInEnded(side, FileFailure.Connection)
                    return@launch
                }
                connections.remove(controller)?.let { old -> withContext(NonCancellable) { old.disconnect() } }
                connections[controller] = session
                val tree = SftpFileSystem(store) { controller.signInEnded(side, FileFailure.Connection) }
                controller.attach(side, TreeAccess.Ready(tree, throughRoot = false))
            }
        }
    }

    /** The dialog reached its end and was closed after a successful sign-in. */
    fun authCompleted() {
        _authFlow.value = null
        _authHost.value = null
        authTarget = null
    }

    /** The dialog was closed without a connection: the pane offers to connect again. */
    fun authEnded() {
        _authFlow.value?.cancel()
        _authFlow.value = null
        _authHost.value = null
        authTarget?.let { (controller, side) -> controller.signInEnded(side, null) }
        authTarget = null
    }

    private fun controller(locations: Map<PaneSide, FileLocation>): FilesController {
        var made: FilesController? = null
        made = FilesController(
            scope = scope,
            locations = locations,
            openTree = { location ->
                val side = locations.entries.first { it.value == location }.key
                openTree({ made }, side, location)
            },
            askRoot = ::askRoot,
        )
        made.start()
        return made
    }

    /** Root for the phone pane, asked only on a tap, never through su when a manager must list the app first. */
    private suspend fun askRoot(): RootAnswer {
        val support = probe.checks.value.chroot
        if (support is RuntimeSupport.RootManagerGrantRequired) return RootAnswer.GrantInManager(support.managerName)
        probe.requestRoot()
        return if (probe.rootAccess.value == RootAccess.Allowed) RootAnswer.Granted else RootAnswer.Refused
    }

    fun openPage(location: FileLocation) {
        closePage()
        _page.value = controller(mapOf(PaneSide.Left to FileLocation.Phone, PaneSide.Right to location))
    }

    fun closePage() {
        _page.value?.let(::release)
        _page.value = null
    }

    private fun release(controller: FilesController) {
        if (authTarget?.first == controller) authEnded()
        controller.close()
        connections.remove(controller)?.let { session -> scope.launch { withContext(NonCancellable) { session.disconnect() } } }
    }

    /** A grant came or went: the phone pane shows the change at once. */
    fun storageChanged() {
        _page.value?.reopen(PaneSide.Left)
    }

    fun pickSendTarget(location: FileLocation) {
        clearSendTarget()
        _send.value = controller(mapOf(PaneSide.Right to location))
    }

    fun clearSendTarget() {
        _send.value?.let(::release)
        _send.value = null
    }

    fun send(files: SharedFiles) {
        val controller = _send.value ?: return
        val (tree, directory) = controller.target(PaneSide.Right) ?: return
        controller.launchJob(FileJobKind.Send, refresh = listOf(PaneSide.Right)) { progress ->
            sendSharedFiles(app, files, tree, directory, controller::askConflict, progress)
        }
    }

    /** "Send to" is over: its destination closes and the shared files are let go. */
    fun endShare() {
        clearSendTarget()
        onShareEnded()
    }
}
