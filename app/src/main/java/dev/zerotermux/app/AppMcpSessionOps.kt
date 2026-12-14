package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.profileFor
import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSessionKind
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSessionOps
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionObserver
import dev.zerotermux.terminal.TerminalScreenText
import dev.zerotermux.terminal.data.RealSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The session operations MCP exposes, over the same session records the interface lists
 * and the same transports the terminal surface attaches. Local sessions come from the
 * shared [EnvironmentBackend] snapshot and their processes from [RealSessions]; SSH
 * sessions come from the process-wide [SshSessions] host, so a session the app opened
 * answers MCP calls even while no terminal page is on screen.
 *
 * Screen text is not borrowed from the view model's workspace: each call attaches a
 * [SessionObserver] to the session's transport — the same fan-out the web terminal uses —
 * replays its retained output into a [TerminalScreenText], and reads the model back. A
 * session with no real process (files not on the device, a spawn that failed)
 * has no transport to observe and answers [McpFailReason.Unavailable] rather than an
 * invented screen.
 */
internal class AppMcpSessionOps(
    private val backend: EnvironmentBackend,
    /**
     * The session's observable transport. With [spawn] false only an already-running
     * process answers — the read-only path must not start shells; with true the session
     * host may spawn the process the record was waiting for, like the terminal page's
     * first attach does.
     */
    private val transportFor: suspend (TerminalSession, LinuxEnvironment, Boolean) -> ObservableTransport?,
    /** The live SSH session records, as `SshSessionHost.records` publishes them. */
    private val sshSessions: () -> List<SshPreviewSession>,
    private val sshTransportFor: (String) -> ObservableTransport?,
    private val closeSshSession: (String) -> Unit,
    private val scope: CoroutineScope,
    /** How long [screen] waits for output still in flight before reading the model. */
    private val screenSettleMs: Long = SCREEN_SETTLE_MS,
) : McpSessionOps {

    override suspend fun list(): McpOpResult<List<McpSession>> = McpOpResult.Ok(sessions())

    override suspend fun screen(sessionKey: String): McpOpResult<String> {
        val found = resolve(sessionKey) ?: return notFound(sessionKey)
        val transport = transport(found, spawn = false) ?: return noProcess(sessionKey)
        val screen = SessionScreen(transport.attachObserver(), scope)
        try {
            if (screenSettleMs > 0) delay(screenSettleMs)
            return McpOpResult.Ok(screen.screen())
        } finally {
            screen.close()
        }
    }

    override suspend fun open(environmentId: Long, title: String?) =
        AppMcpUnsupportedOps.sessions.open(environmentId, title)

    override suspend fun close(sessionKey: String) =
        AppMcpUnsupportedOps.sessions.close(sessionKey)

    override suspend fun sendKeys(sessionKey: String, strokes: List<McpKeyStroke>) =
        AppMcpUnsupportedOps.sessions.sendKeys(sessionKey, strokes)

    override suspend fun runCommand(
        sessionKey: String,
        command: String,
        timeoutMs: Long,
        source: McpCommandSource,
        progress: McpProgressSink?,
    ) = AppMcpUnsupportedOps.sessions.runCommand(sessionKey, command, timeoutMs, source, progress)

    // -- shared resolution -------------------------------------------------------

    /** Every open session MCP lists: local environment sessions, then SSH sessions. */
    private fun sessions(): List<McpSession> {
        val snapshot = backend.snapshot.value
        return snapshot.terminals.map { it.toMcp() } + sshSessions().map { it.toMcp() }
    }

    /**
     * The session [key] names, with the record object-bound calls need. Local keys are the
     * session record's numeric id as text; SSH keys are the session host's own ids, so the
     * two spaces cannot collide.
     */
    private fun resolve(key: String): Found? {
        val snapshot = backend.snapshot.value
        snapshot.terminals.firstOrNull { it.id.toString() == key }?.let { record ->
            val environment = snapshot.environments.firstOrNull { it.id == record.environmentId }
            return Found(key, record, environment, null)
        }
        sshSessions().firstOrNull { it.id == key }?.let { record ->
            return Found(key, null, null, record)
        }
        return null
    }

    /**
     * The transport [found]'s screen and input go through. Local sessions may spawn their
     * process on demand when [spawn] is set; SSH transports already exist for every listed
     * record. Null means no real process can carry the session.
     */
    private suspend fun transport(found: Found, spawn: Boolean): ObservableTransport? =
        when {
            found.local != null -> {
                val environment = found.environment ?: return null
                transportFor(found.local, environment, spawn)
            }
            else -> sshTransportFor(found.key)
        }

    private fun <T> notFound(key: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.NotFound("session $key"))

    private fun <T> noProcess(key: String): McpOpResult<T> =
        McpOpResult.Failed(
            McpToolError.Failed(McpFailReason.Unavailable, "session $key has no running process"),
        )

    // -- mapping -----------------------------------------------------------------

    private fun TerminalSession.toMcp(): McpSession = McpSession(
        id = id.toString(),
        kind = McpSessionKind.Environment,
        environmentId = environmentId,
        sshHostId = null,
        number = number,
        directory = directory,
        title = title,
        lastCommand = lastCommand,
        runningProgram = runningProgram,
        exitCode = exitCode,
        connection = null,
        openedAt = null,
        lastActiveAt = lastActiveAt,
    )

    private fun SshPreviewSession.toMcp(): McpSession = McpSession(
        id = id,
        kind = McpSessionKind.Ssh,
        environmentId = null,
        sshHostId = hostId,
        number = number,
        directory = null,
        title = null,
        lastCommand = null,
        runningProgram = null,
        exitCode = null,
        connection = connection.wireName,
        openedAt = openedAt,
        lastActiveAt = null,
    )

    private val SshConnection.wireName: String
        get() = when (this) {
            SshConnection.Connected -> "connected"
            is SshConnection.Reconnecting -> "reconnecting"
            SshConnection.Disconnected -> "disconnected"
            SshConnection.Ended -> "ended"
        }

    /** A resolved session: its key plus whichever record object-bound calls need. */
    private class Found(
        val key: String,
        val local: TerminalSession?,
        val environment: LinuxEnvironment?,
        val ssh: SshPreviewSession?,
    )

    /**
     * One session's screen model, fed by an attached [SessionObserver]: the snapshot
     * replays the retained output, the live stream keeps it current, and the size reports
     * keep wrapping honest. Reads and feeds share [lock] — the collector and the caller
     * run on different threads.
     */
    private class SessionScreen(
        private val observer: SessionObserver,
        scope: CoroutineScope,
    ) {
        private val lock = Any()
        private val model = TerminalScreenText()
        private val job: Job

        init {
            observer.sessionSize.value?.let { size ->
                synchronized(lock) { model.resize(size.columns, size.rows) }
            }
            synchronized(lock) { model.feed(observer.snapshot) }
            job = scope.launch {
                val sizeJob = launch {
                    observer.sessionSize.collect { size ->
                        if (size != null) synchronized(lock) { model.resize(size.columns, size.rows) }
                    }
                }
                try {
                    observer.output.collect { chunk -> synchronized(lock) { model.feed(chunk) } }
                } finally {
                    sizeJob.cancel()
                }
            }
        }

        fun screen(): String = synchronized(lock) { model.text() }

        fun close() {
            job.cancel()
            observer.close()
        }
    }

    companion object {
        /** Long enough for in-flight output to land, short enough to stay interactive. */
        private const val SCREEN_SETTLE_MS = 250L

        /** The process-wide implementation over the app's shared session hosts. */
        fun create(context: Context): AppMcpSessionOps {
            val app = context.applicationContext
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val localHost = RealSessions.host(app)
            val sshHost = SshSessions.host(app)
            return AppMcpSessionOps(
                backend = EnvironmentListing.backend(app),
                transportFor = { session, environment, spawn ->
                    if (spawn) {
                        val profile = RuntimeProfiles.store(app).profiles.value
                            .profileFor(environment)
                        (withContext(Dispatchers.IO) {
                            localHost.transport(session, environment, profile)
                        }) as? ObservableTransport
                    } else {
                        localHost.transport(session.id)
                    }
                },
                sshSessions = { sshHost.records.value },
                sshTransportFor = { id -> sshHost.transport(id) as? ObservableTransport },
                closeSshSession = { id -> sshHost.close(id) },
                scope = scope,
            )
        }
    }
}
