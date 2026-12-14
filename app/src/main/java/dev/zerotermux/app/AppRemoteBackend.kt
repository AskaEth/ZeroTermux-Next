package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.SwitchingEnvironmentBackend
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.label
import dev.zerotermux.environment.profileFor
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEnvironment
import dev.zerotermux.remote.RemoteFailureKind
import dev.zerotermux.remote.RemoteInstall
import dev.zerotermux.remote.RemoteInstallState
import dev.zerotermux.remote.RemoteObserverEnd
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.RemoteTerminalSize
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.SessionObserverEnd
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.data.RealSessions
import dev.zerotermux.terminal.data.SessionHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The app's [RemoteBackend]: the remote request handler's view of environments and
 * sessions, read off the one [SwitchingEnvironmentBackend] snapshot the UI also shows —
 * so mock data and the real backend answer remote requests identically — and terminal
 * observers attached through [SessionHost], the same fan-out the app surface reads.
 *
 * Attaching works like the terminal page's own attach: a session record without a live
 * process — created through the API or never opened — spawns its pty on first attach, and
 * mock sessions or environments that cannot run a real process answer null, which the
 * handler reports as `session.unavailable`.
 */
internal class AppRemoteBackend(
    private val context: Context,
    private val backend: SwitchingEnvironmentBackend,
    private val sessions: SessionHost,
    private val observerScope: CoroutineScope,
) : RemoteBackend {

    private val appContext = context.applicationContext

    override fun environments(): List<RemoteEnvironment> =
        backend.snapshot.value.environments.map { it.toRemote() }

    override fun environment(id: Long): RemoteEnvironment? =
        backend.snapshot.value.environments.firstOrNull { it.id == id }?.toRemote()

    override suspend fun startEnvironment(id: Long) = backend.start(id)

    override fun stopEnvironment(id: Long) = backend.stop(id)

    override fun sessions(): List<RemoteSession> =
        backend.snapshot.value.terminals.map { it.toRemote() }

    override fun openSession(environmentId: Long): RemoteSession? =
        backend.openSession(environmentId)?.let(::sessionById)

    override fun newSession(environmentId: Long): RemoteSession? =
        backend.newSession(environmentId, title = null)?.let(::sessionById)

    override fun attachTerminal(sessionId: Long): RemoteTerminalObserver? {
        sessions.transport(sessionId)?.attachObserver()?.let {
            return RemoteSessionObserver(it, observerScope)
        }
        // No live transport yet: the record exists but its process was never spawned —
        // the API creates records only, and the terminal page spawns on attach too.
        val snapshot = backend.snapshot.value
        val session = snapshot.terminals.firstOrNull { it.id == sessionId } ?: return null
        val environment = snapshot.environments.firstOrNull { it.id == session.environmentId }
            ?: return null
        val profile = RuntimeProfiles.store(appContext, snapshot.showExamples)
            .profiles.value.profileFor(environment)
        val transport = sessions.transport(session, environment, profile) as? ObservableTransport
            ?: return null
        return RemoteSessionObserver(transport.attachObserver(), observerScope)
    }

    private fun sessionById(id: Long): RemoteSession? =
        backend.snapshot.value.terminals.firstOrNull { it.id == id }?.toRemote()

    private fun LinuxEnvironment.toRemote(): RemoteEnvironment = RemoteEnvironment(
        id = id,
        name = customName ?: appContext.getString(distribution.label),
        distribution = distribution.name,
        runtime = runtime.name,
        status = status.name,
        storage = storage,
        startedAt = startedAt,
        lastUsedAt = lastUsedAt,
        failure = failure?.toRemote(),
        install = install?.toRemote(),
        filesReady = environmentFilesPresent(appContext.filesDir, this),
    )

    private fun EnvironmentFailure.toRemote(): RemoteFailureKind = when (this) {
        is EnvironmentFailure.RuntimeCheck -> RemoteFailureKind.RuntimeCheck
        EnvironmentFailure.Install.NoNetwork -> RemoteFailureKind.InstallNoNetwork
        EnvironmentFailure.Install.Download -> RemoteFailureKind.InstallDownload
        EnvironmentFailure.Install.Verify -> RemoteFailureKind.InstallVerify
        EnvironmentFailure.Install.Space -> RemoteFailureKind.InstallSpace
        EnvironmentFailure.Install.Files -> RemoteFailureKind.InstallFiles
        EnvironmentFailure.PluginUnavailable -> RemoteFailureKind.PluginUnavailable
        is EnvironmentFailure.PluginScript -> RemoteFailureKind.PluginScript
        EnvironmentFailure.Storage -> RemoteFailureKind.Storage
        EnvironmentFailure.Delete.Sessions -> RemoteFailureKind.DeleteSessions
        EnvironmentFailure.Delete.Mounts -> RemoteFailureKind.DeleteMounts
        EnvironmentFailure.Delete.Files -> RemoteFailureKind.DeleteFiles
    }

    private fun RootfsInstall.toRemote(): RemoteInstall? = when (this) {
        RootfsInstall.Idle, RootfsInstall.Installed -> null
        is RootfsInstall.Installing -> RemoteInstall(
            RemoteInstallState.Installing,
            phase.name.lowercase(),
        )
        is RootfsInstall.Interrupted -> RemoteInstall(
            RemoteInstallState.Interrupted,
            phase.name.lowercase(),
        )
        is RootfsInstall.Failed -> RemoteInstall(
            RemoteInstallState.Failed,
            phase.name.lowercase(),
        )
    }

    private fun TerminalSession.toRemote(): RemoteSession = RemoteSession(
        id = id,
        environmentId = environmentId,
        number = number,
        directory = directory,
        title = title,
        lastCommand = lastCommand,
        lastActiveAt = lastActiveAt,
        runningProgram = runningProgram,
        exitCode = exitCode,
    )

    /**
     * A [SessionObserver] as the remote package sees it: the enum and size mappings are
     * the only translation — everything else is already the remote shape. The derived
     * flows are `stateIn`'d on the process-wide observer scope so they outlive any one
     * request while the observer lives.
     */
    private class RemoteSessionObserver(
        private val observer: SessionObserver,
        scope: CoroutineScope,
    ) : RemoteTerminalObserver {
        override val snapshot: ByteArray get() = observer.snapshot
        override val snapshotComplete: Boolean get() = observer.snapshotComplete
        override val output get() = observer.output
        override val exitStatus get() = observer.exitStatus

        override val endReason: StateFlow<RemoteObserverEnd?> = observer.endReason
            .map { it?.toRemote() }
            .stateIn(scope, SharingStarted.Eagerly, observer.endReason.value?.toRemote())

        override val sessionSize: StateFlow<RemoteTerminalSize?> = observer.sessionSize
            .map { it?.let { size -> RemoteTerminalSize(size.columns, size.rows) } }
            .stateIn(
                scope,
                SharingStarted.Eagerly,
                observer.sessionSize.value?.let { RemoteTerminalSize(it.columns, it.rows) },
            )

        override suspend fun write(bytes: ByteArray) = observer.write(bytes)

        override fun resize(size: RemoteTerminalSize) =
            observer.resize(TerminalSize(size.columns, size.rows))

        override fun close() = observer.close()

        private fun SessionObserverEnd.toRemote(): RemoteObserverEnd = when (this) {
            SessionObserverEnd.SessionEnded -> RemoteObserverEnd.SessionEnded
            SessionObserverEnd.Overflowed -> RemoteObserverEnd.Overflowed
            SessionObserverEnd.Detached -> RemoteObserverEnd.Detached
        }
    }

    companion object {
        /** The one remote backend of the process, over the app's shared environment backend. */
        fun create(context: Context): AppRemoteBackend {
            val app = context.applicationContext
            return AppRemoteBackend(
                context = app,
                backend = EnvironmentListing.backend(app),
                sessions = RealSessions.host(app),
                observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            )
        }
    }
}
