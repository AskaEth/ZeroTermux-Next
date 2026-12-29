package dev.zerotermux.terminal.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.TerminalSession
import dev.zerotermux.environment.data.ExportGate
import dev.zerotermux.environment.data.ImportSessionGuard
import dev.zerotermux.environment.data.canReadSharedStorage
import dev.zerotermux.environment.data.detectRootManager
import dev.zerotermux.environment.data.environmentFilesPresent
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.environment.SessionStart
import dev.zerotermux.environment.data.sessionStartDefaults
import dev.zerotermux.plugins.PluginSessionContext
import dev.zerotermux.plugins.data.program.PluginPrograms
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginRegionChains
import dev.zerotermux.plugins.data.RegionCall
import dev.zerotermux.plugins.data.RegionCallResult
import dev.zerotermux.plugins.data.RegionImplementationException
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.SessionStreams
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the real [PtyProcess] behind every terminal session whose environment files are on
 * this device (doc/runtime.md, "Runtime engine"). One process-wide instance lives in
 * [RealSessions]; [TerminalSessionService] keeps the process — and with it every child —
 * alive while the count is non-zero.
 *
 * A session gets its process on first [transport] call and keeps it until [close] or
 * [retain] drops it; the process's own exit only marks the transport ended, the record
 * stays so the tab can show it. A close request kills the shell at once, but the process's
 * liveness bookkeeping — and with it the environment's protection against file-replacing
 * jobs — is released only when [TerminalTransport.exitStatus] reports the reap. Environments
 * without real files return null and the caller attaches an already-ended transport — the
 * boundary is the files on disk, not a flag.
 */
internal class SessionHost(
    private val filesDir: File,
    private val filesPresent: (LinuxEnvironment) -> Boolean,
    private val specFor: (TerminalSession, LinuxEnvironment, RuntimeProfile?, SessionStart?) -> LaunchSpec?,
    private val defaultsFor: (LinuxEnvironment, RuntimeProfile?) -> SessionStart?,
    private val spawnProcess: (LaunchSpec, TerminalSize) -> SpawnedProcess,
    private val startService: () -> Unit,
    private val exitWaitMs: Long = EXIT_WAIT_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : ImportSessionGuard {

    private val outputObservers = SessionOutputObservers(this, scope)

    @Volatile
    var onSessionOpened: ((sessionId: Long, environmentId: Long) -> Unit)? = null

    @Volatile
    var onSessionClosed: ((sessionId: Long) -> Unit)? = null

    /**
     * Called, before the first command of a session or background task starts in an environment,
     * with that environment: whatever it needs from the app (the Termux environment's am socket)
     * has to be up by then, because the command may use it at once.
     */
    @Volatile
    var onEnvironmentActive: ((LinuxEnvironment) -> Unit)? = null

    /** A background command is about to start in [environment]; see [onEnvironmentActive]. */
    fun commandStarting(environment: LinuxEnvironment) {
        onEnvironmentActive?.invoke(environment)
    }

    /** A `session.open@1` link chose a new title for the session; the environment backend renames its record. */
    @Volatile
    var onTitleChosen: ((sessionId: Long, title: String?) -> Unit)? = null

    /** The chains `session.open@1` and `session.close@1` run through; null until the environment backend attaches them. */
    @Volatile
    private var regionChains: PluginRegionChains? = null

    /** The schema 3 programs and their stream links; null while no program runs. */
    @Volatile
    private var programs: PluginPrograms? = null

    /**
     * Sessions the person opened, in the app or on the remote web page, with what
     * `session.close@1` tells about them: only these go through the session regions.
     */
    private val personOpened = mutableMapOf<Long, OpenedSession>()

    /** Opens in progress, so a second attach of the same session waits for the first instead of running the chain twice. */
    private val opening = mutableMapOf<Long, Deferred<TerminalTransport?>>()

    /** The stream links of live local sessions, created on first use. */
    private val streamHubs = mutableMapOf<Long, SessionStreams>()
    private val sessions = mutableMapOf<Long, TerminalTransport>()
    /** Sessions whose process is still alive; an exited one keeps its tab but not the service. */
    private val live = mutableMapOf<Long, SpawnedProcess>()
    /**
     * Sessions whose close was requested while their process has not been reaped. Their
     * liveness bookkeeping — [live], [liveEnvironments], the running count — is released
     * only when [TerminalTransport.exitStatus] reports the exit, so a backup, clone or
     * restart still sees the environment as live while the child is dying; a timeout in
     * [closeAndWait] never releases it early.
     */
    private val ending = mutableSetOf<Long>()
    /** The environment each live process belongs to; file-replacing jobs read it first. */
    private val liveEnvironments = mutableMapOf<Long, Long>()
    /** The environment record each live process was launched with, for the stream links' session records. */
    private val liveRecords = mutableMapOf<Long, LinuxEnvironment>()
    /** Environment ids being deleted; no new process may spawn for them mid-delete. */
    private val blockedEnvironments = mutableSetOf<Long>()
    /**
     * Launch specs a caller pinned to a session before its first attach — plugin `run:
     * session` scripts and one-off commands. An override lives until the session's process
     * ends or the session closes, then [SessionOverride.onEnd] runs (deleting the request
     * file a plugin session carried).
     */
    private val overrides = mutableMapOf<Long, SessionOverride>()
    private val _runningCount = MutableStateFlow(0)
    /** Bumped whenever a process starts or exits; the environment backend re-reads run stats on it. */
    private val _changes = MutableStateFlow(0L)

    /** Live pty count; the service turns it into the foreground notification and its lifetime. */
    val runningCount: StateFlow<Int> = _runningCount

    /** Increases on every spawn and exit; collectors re-derive which environments are running. */
    val changes: StateFlow<Long> = _changes

    /** Live process ids by session id, for /proc run stats. */
    @Synchronized
    fun pids(): Map<Long, Int> =
        live.mapValues { it.value.pid }

    /** The exit status the session's process reported, or null while it still runs. */
    @Synchronized
    fun exitCode(sessionId: Long): Int? = sessions[sessionId]?.exitStatus?.value

    /** A retained tab whose shell has stopped, including one stopped before its first attach. */
    @Synchronized
    fun isStopped(sessionId: Long): Boolean =
        sessionId in sessions &&
            (sessionId in ending || sessionId !in live || exitCode(sessionId) != null)

    /**
     * The guest directory a new Termux session opened from [sessionId] starts in: where that
     * session's foreground work is. Null when the session has no live process or its
     * directory is outside the environment's binds.
     */
    @Synchronized
    fun startDirectoryFrom(sessionId: Long): String? = live[sessionId]?.guestWorkingDirectory?.invoke()

    /** Pins [override]'s spec to [sessionId]; it applies to the session's first launch. */
    @Synchronized
    fun setOverride(sessionId: Long, override: SessionOverride) {
        overrides[sessionId] = override
    }

    /**
     * Starts the session's process without handing out the transport — the environment
     * backend's "start" path, which must have a real process before it may say Running.
     * An exited process is replaced by a fresh one — but only once its child has been
     * reaped; a same-id spawn while the old one is still booked as live is refused, so
     * the dying child's bookkeeping is never orphaned. False when the environment has no
     * files, the launch itself failed, or that reap is still pending.
     */
    @Synchronized
    fun ensure(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        onLaunchFailure: (String?, Exception) -> Unit,
    ): Boolean {
        if (environment.id in blockedEnvironments) return false
        // An export is packing the rootfs; spawning now would write into the
        // tree tar is reading — for chroot, mount it mid-pack and leak the
        // mounted content into the package.
        if (ExportGate.exporting(environment.id)) return false
        val existing = sessions[session.id]
        if (existing != null) {
            if (!isStopped(session.id)) return true
            stop(session.id)
        }
        // The session's previous child may still be awaiting reap; a same-id spawn now
        // would overwrite its bookkeeping and free the environment while it lives on.
        // The caller retries once the exit watcher releases it.
        if (session.id in live) return false
        if (!filesPresent(environment)) return false
        // Building the spec writes the session's DNS and /proc stand-ins, so it fails like a
        // spawn — the backend turns false into the environment's failed state, not a crash.
        val spec = try {
            launchSpec(session, environment, profile)
        } catch (e: IOException) {
            Log.w(TAG, "launch spec for session ${session.id} failed", e)
            onLaunchFailure(null, e)
            return false
        } ?: return false
        onEnvironmentActive?.invoke(environment)
        val spawned = try {
            spawnProcess(spec, TerminalSize(INITIAL_COLUMNS, INITIAL_ROWS))
        } catch (e: IOException) {
            onLaunchFailure(spec.executable, e)
            return false
        }
        register(session.id, spawned, environment)
        return true
    }

    /**
     * The session's real transport, created on first call; null when the environment has no
     * files on this device. A launch that fails still returns a transport — one that reports
     * the exit at once, so the tab shows the session ended instead of pretending to run.
     */
    @Synchronized
    fun transport(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
    ): TerminalTransport? {
        if (environment.id in blockedEnvironments) return FailedTransport
        // Same export gate as ensure(): an attach during a pack gets an ended
        // transport rather than a process writing into tar's walk.
        if (ExportGate.exporting(environment.id)) return FailedTransport
        sessions[session.id]?.let { return it }
        return spawnLocked(session, environment, profile, start = null)
    }

    /** Starts the session's process with [start] in place of the usual login shell; the caller holds the lock. */
    private fun spawnLocked(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        start: SessionStart?,
    ): TerminalTransport? {
        // The same reap rule as ensure(): while the session's previous child is still
        // booked as live, a new spawn would orphan its exit bookkeeping.
        if (session.id in live) return FailedTransport
        if (!filesPresent(environment)) return null
        // Building the spec writes the session's DNS and /proc stand-ins, so it fails like a spawn.
        val spawned = try {
            val spec = launchSpec(session, environment, profile, start) ?: return null
            onEnvironmentActive?.invoke(environment)
            spawnProcess(spec, TerminalSize(INITIAL_COLUMNS, INITIAL_ROWS))
        } catch (e: Exception) {
            Log.w(TAG, "session ${session.id} could not start its process", e)
            return FailedTransport
        }
        register(session.id, spawned, environment)
        return spawned.transport
    }

    /**
     * Connects the attaches the person makes, in the app ([RegionCallOrigin.Person]) or on the
     * remote web page ([RegionCallOrigin.Remote]), to their session's process: a session
     * without one is opened through `session.open@1` first, whose links may change its start
     * command, working directory, variables and title, cancel it, or supply its command
     * (protocol 3, 5; `PersonOpenedSessionsOnly`). Sessions the AI, MCP clients or plugin
     * runs open use [transport] and never reach the chain. A cancelled open leaves the
     * session stopped, so no later attach starts it behind the link's back.
     */
    suspend fun open(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        origin: RegionCallOrigin,
    ): TerminalTransport? {
        require(origin == RegionCallOrigin.Person || origin == RegionCallOrigin.Remote) { "only the person opens through session.open: $origin" }
        val chains = regionChains ?: return withContext(Dispatchers.IO) { transport(session, environment, profile) }
        val pending = synchronized(this) {
            if (environment.id in blockedEnvironments || ExportGate.exporting(environment.id)) return FailedTransport
            sessions[session.id]?.let { return it }
            // A plugin's session run pinned its own launch: that is the plugin's session, not the person's.
            if (session.id in overrides) return spawnLocked(session, environment, profile, start = null)
            opening[session.id] ?: scope.async { openThroughChain(chains, session, environment, profile, origin) }
                .also { started ->
                    opening[session.id] = started
                    started.invokeOnCompletion {
                        synchronized(this) { if (opening[session.id] === started) opening.remove(session.id) }
                    }
                }
        }
        return pending.await()
    }

    private suspend fun openThroughChain(
        chains: PluginRegionChains,
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        origin: RegionCallOrigin,
    ): TerminalTransport? {
        try {
            val defaults = withContext(Dispatchers.IO) { defaultsFor(environment, profile) }
                ?: return withContext(Dispatchers.IO) { transport(session, environment, profile) }
            // Programs that rewrite or observe streams come up now, so their links see the first byte.
            programs?.let {
                chains.refresh()
                it.activate(STREAM_REGIONS, environment.id, OPEN_ACTIVATION_MS)
            }
            val args = SessionOpenArgs.encode(environment, profile, defaults, session.title)
            var opened: TerminalTransport? = null
            val result = chains.call(
                RegionCall(
                    RegionContracts.SessionOpen.id, environment, origin, args,
                    sessionId = session.id,
                    session = PluginSessionContext(session.title, environment.id),
                ),
            ) { settled ->
                val start = SessionOpenArgs.start(settled, defaults)
                val title = SessionOpenArgs.title(settled)
                opened = spawnOpened(session, environment, profile, start.takeIf { it != defaults }, origin, title)
                if (title != session.title) onTitleChosen?.invoke(session.id, title)
                JSONObject().put("session", SessionOpenArgs.session(session.id, environment.id, title))
            }
            return when (result) {
                is RegionCallResult.Completed -> {
                    if (result.replacedBy == null) {
                        opened
                    } else {
                        // A replacement supplies the command; the host still opens the session (SessionReplaceSuppliesCommand).
                        val start = SessionOpenArgs.replacement(result.result, result.args, defaults)
                        val title = SessionOpenArgs.title(result.args)
                        if (title != session.title) onTitleChosen?.invoke(session.id, title)
                        spawnOpened(session, environment, profile, start, origin, title)
                    }
                }
                is RegionCallResult.Cancelled -> {
                    synchronized(this) { stop(session.id) }
                    FailedTransport
                }
            }
        } catch (e: RegionImplementationException) {
            Log.w(TAG, "session ${session.id} could not open: ${e.message}")
            synchronized(this) { stop(session.id) }
            return FailedTransport
        }
    }

    /** Spawns the session for an open through the chain, unless another path started it meanwhile. */
    private suspend fun spawnOpened(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        start: SessionStart?,
        origin: RegionCallOrigin,
        title: String?,
    ): TerminalTransport? = withContext(Dispatchers.IO) {
        synchronized(this@SessionHost) {
            sessions[session.id]?.let { return@withContext it }
            if (environment.id in blockedEnvironments || ExportGate.exporting(environment.id)) return@withContext FailedTransport
            val transport = spawnLocked(session, environment, profile, start)
            if (transport != null && transport !== FailedTransport) {
                personOpened[session.id] = OpenedSession(environment, origin, title)
            }
            transport
        }
    }

    /** Hands the host the session region chains and the programs whose links join sessions. */
    fun attachPlugins(chains: PluginRegionChains, programs: PluginPrograms?) {
        regionChains = chains
        this.programs = programs
        if (programs != null) outputObservers.start(programs)
    }

    /**
     * The plugin stream links of [sessionId] while it is a live local session, created on
     * first use and shared by everything that feeds its input or shows its output; null
     * without programs or a live process.
     */
    @Synchronized
    fun streams(sessionId: Long): SessionStreams? {
        val programs = programs ?: return null
        val environment = liveRecords[sessionId] ?: return null
        return streamHubs.getOrPut(sessionId) {
            SessionStreams(LocalStreamLinks(programs.streams, environment, sessionId) { sessionTitle(sessionId) }, scope)
        }
    }

    private fun sessionTitle(sessionId: Long): String? = synchronized(this) { personOpened[sessionId]?.title }

    /** Live local sessions and their environments, for the output observers. */
    @Synchronized
    internal fun liveSessions(): Map<Long, Long> = liveEnvironments.toMap()

    /**
     * The session's transport as the fan-out sees it — the same object the workspace wraps
     * — for attaching observers; null when the session never spawned a real process. An
     * ended session still answers, so a late observer can read its final screen.
     */
    @Synchronized
    fun transport(sessionId: Long): ObservableTransport? = sessions[sessionId] as? ObservableTransport

    /** Books a fresh process as the session's live one and arms its exit watcher. */
    private fun register(sessionId: Long, spawned: SpawnedProcess, environment: LinuxEnvironment) {
        val environmentId = environment.id
        sessions[sessionId] = spawned.transport
        live[sessionId] = spawned
        liveEnvironments[sessionId] = environmentId
        liveRecords[sessionId] = environment
        ending.remove(sessionId)
        _runningCount.value = live.size
        _changes.value++
        // The service exists exactly while a live process does; it stops itself at zero.
        startService()
        scope.launch {
            spawned.transport.exitStatus.first { it != null }
            synchronized(this@SessionHost) {
                if (live[sessionId] === spawned) markStopped(sessionId)
            }
        }
        onSessionOpened?.invoke(sessionId, environmentId)
        outputObservers.refresh()
    }

    /**
     * Lets a session whose open a link cancelled open again: the stopped transport that kept
     * later attaches from starting it behind the link's back goes, so the next attach runs
     * `session.open@1` afresh. False when the session has no such stopped transport.
     */
    @Synchronized
    fun reopen(sessionId: Long): Boolean {
        if (sessions[sessionId] !== FailedTransport) return false
        sessions.remove(sessionId)
        PluginHosts.callMarks.forgetSession(sessionId)
        return true
    }

    /** Ends the shell and keeps its transport so opening the old tab cannot spawn a shell. */
    @Synchronized
    fun stop(sessionId: Long) {
        val transport = sessions.getOrPut(sessionId) { FailedTransport }
        transport.close()
        requestStop(sessionId)
    }

    /** Ends the session's process, if it has one; the tab may already be gone. */
    @Synchronized
    fun close(sessionId: Long) {
        detach(sessionId)?.close()
        PluginHosts.callMarks.forgetSession(sessionId)
        onSessionClosed?.invoke(sessionId)
        val opened = personOpened.remove(sessionId) ?: return
        // Closing always happens; the links are only told afterwards (CloseAlwaysHappens).
        regionChains?.notify(
            RegionCall(
                RegionContracts.SessionClose.id, opened.environment, opened.origin,
                JSONObject().put("session", SessionOpenArgs.session(sessionId, opened.environment.id, opened.title)),
                sessionId = sessionId,
            ),
        )
    }

    /**
     * Ends the session's process and suspends until it has been reaped, so a caller about to
     * delete the environment's files knows nothing still writes into them. False when the
     * process did not exit within [exitWaitMs] — the environment stays protected until the
     * exit watcher sees it go, so a retry or a later natural exit still releases it.
     */
    suspend fun closeAndWait(sessionId: Long): Boolean {
        // The session entry may already be gone — or hold a transport that was never the
        // child, like the FailedTransport stop() plants — while the real process still
        // awaits reaping, so the wait runs on the live process the exit watcher holds.
        // Detach and that read share one lock: a same-id respawn booked between two locks
        // would hand this call the new process to close. The read ignores detach's result,
        // so a concurrent closeAndWait that already detached still waits on the same child.
        val transport = synchronized(this) {
            detach(sessionId)
            live[sessionId]?.transport
        } ?: return true
        transport.close()
        return withTimeoutOrNull(exitWaitMs) {
            transport.exitStatus.first { it != null }
            true
        } ?: false
    }

    /** Marks [ids] as being deleted: transports and ensures refuse them until [unblockEnvironments]. */
    @Synchronized
    override fun blockEnvironments(ids: Set<Long>) {
        blockedEnvironments += ids
    }

    @Synchronized
    override fun unblockEnvironments(ids: Set<Long>) {
        blockedEnvironments -= ids
    }

    /** Environment ids with a live session process; a restore checks it before replacing files. */
    @Synchronized
    override fun liveEnvironmentIds(): Set<Long> = liveEnvironments.values.toSet()

    /** Removes the session's process bookkeeping without closing it; the caller holds the lock. */
    private fun detach(sessionId: Long): TerminalTransport? {
        val process = sessions.remove(sessionId) ?: return null
        requestStop(sessionId)
        return process
    }

    /**
     * The session's close was requested. Its override ends now — a respawn must not inherit
     * the pinned spec — and [ending] marks it stopped while its process is still being
     * reaped; [markStopped] releases the liveness bookkeeping when
     * [TerminalTransport.exitStatus] reports the exit. Only the child booked in [live]
     * holds that protection: the [FailedTransport] stop() plants on an already-detached
     * session reports ended at once and must not free a process that is still dying.
     */
    private fun requestStop(sessionId: Long) {
        overrides.remove(sessionId)?.onEnd?.invoke()
        ending += sessionId
        val process = live[sessionId]
        if (process == null || process.transport.exitStatus.value != null) markStopped(sessionId)
    }

    private fun markStopped(sessionId: Long) {
        ending.remove(sessionId)
        overrides.remove(sessionId)?.onEnd?.invoke()
        liveEnvironments.remove(sessionId)
        liveRecords.remove(sessionId)
        streamHubs.remove(sessionId)?.close()
        programs?.streams?.forget(sessionId)
        outputObservers.refresh()
        if (live.remove(sessionId) != null) {
            _runningCount.value = live.size
            _changes.value++
        }
    }

    /** Keeps only the sessions in [ids]; the rest end their processes. */
    @Synchronized
    fun retain(ids: Set<Long>) {
        val stale = sessions.keys.filterNot(ids::contains)
        stale.forEach { close(it) }
    }

    /**
     * Reconciles the live processes with the session lists the app shows: a session in
     * [sessions] keeps its process only while its environment's files are on the device.
     */
    fun retainForSessions(
        sessions: List<TerminalSession>,
        environments: List<LinuxEnvironment>,
    ) = retain(realSessionIds(sessions, environments, filesDir))

    /** Drops every process — the service calls this only if it is being torn down. */
    @Synchronized
    fun closeAll() {
        sessions.keys.toList().forEach(::close)
    }

    /**
     * The LaunchSpec for [session]: its pinned [SessionOverride] when one was registered,
     * otherwise the environment's normal session launch. Null for runtimes that cannot
     * open a session.
     */
    private fun launchSpec(
        session: TerminalSession,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        start: SessionStart? = null,
    ): LaunchSpec? = synchronized(this) {
        overrides[session.id]?.spec
    } ?: specFor(session, environment, profile, start)

    companion object {
        /**
         * The production host over [context]: real pty spawns and launch specs built from the
         * app's files. su is re-resolved per launch, not taken from the cached paths:
         * KernelSU's su appears only for authorized uids and that answer can change while
         * the app runs.
         */
        fun create(context: Context): SessionHost {
            val app = context.applicationContext
            val paths = runtimePaths(app)
            return SessionHost(
                filesDir = app.filesDir,
                filesPresent = { environmentFilesPresent(app.filesDir, it) },
                specFor = { session, environment, profile, start ->
                    environmentLaunchSpec(
                        app.filesDir,
                        paths.copy(suPath = findSuPath()),
                        environment,
                        profile,
                        sharedStorageReadable = canReadSharedStorage(app),
                        rootManager = detectRootManager(app),
                        start = start,
                        startDirectory = session.workingDirectory,
                    )
                },
                defaultsFor = { environment, profile -> sessionStartDefaults(paths, environment, profile) },
                spawnProcess = { spec, size -> SpawnedProcess.start(spec, size) },
                startService = {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, TerminalSessionService::class.java),
                    )
                },
            )
        }

        private const val TAG = "SessionHost"
        // The surface reports the real size right after attach; these only cover the gap.
        private const val INITIAL_COLUMNS = 80
        private const val INITIAL_ROWS = 24
        private const val EXIT_WAIT_MS = 10_000L
        /** How long an open waits for stream programs to come up, at least; a cold PRoot start takes about this. */
        private const val OPEN_ACTIVATION_MS = 2_000L
        private val STREAM_REGIONS = listOf(RegionContracts.SessionInput.id, RegionContracts.SessionOutput.id)
    }

    /** What `session.close@1` tells about a session the person opened. */
    private class OpenedSession(val environment: LinuxEnvironment, val origin: RegionCallOrigin, val title: String?)
}

/**
 * A spawned session process as the host tracks it: the transport the tab attaches, the pid
 * /proc run stats read, and the guest-directory probe a session opened from it inherits.
 */
internal class SpawnedProcess(
    val transport: TerminalTransport,
    val pid: Int,
    val guestWorkingDirectory: () -> String? = { null },
) {
    companion object {
        /** The real pty spawn; tests substitute [SessionHost]'s `spawnProcess` instead. */
        fun start(spec: LaunchSpec, size: TerminalSize): SpawnedProcess {
            val process = PtyProcess.start(spec, size)
            return SpawnedProcess(process, process.pid, process::guestWorkingDirectory)
        }
    }
}

/**
 * A transport for a session whose process could not start: no output, writes dropped, and
 * the exit status already set so the workspace marks the tab ended at once.
 */
private object FailedTransport : TerminalTransport {
    override val output = emptyFlow<ByteArray>()
    private val status = MutableStateFlow<Int?>(1)
    override val exitStatus: StateFlow<Int?> = status
    override suspend fun write(bytes: ByteArray) = Unit
    override fun resize(size: TerminalSize) = Unit
    override fun close() = Unit
}

/**
 * The session ids that must keep a live process: every session in [sessions] whose
 * environment is in [environments] and really has its files on the device under [filesDir].
 * A session whose environment is missing from the list ends its process.
 */
internal fun realSessionIds(
    sessions: List<TerminalSession>,
    environments: List<LinuxEnvironment>,
    filesDir: File,
): Set<Long> {
    return sessions.mapNotNull { session ->
        environments.find { it.id == session.environmentId }
            ?.takeIf { environmentFilesPresent(filesDir, it) }
            ?.let { session.id }
    }.toSet()
}

/**
 * The process-wide [SessionHost]; the app attaches transports through it and the service
 * reads [SessionHost.runningCount] for its notification. Created on first use and kept for
 * the process's life, like [dev.zerotermux.environment.data.EnvironmentListing].
 */
internal object RealSessions {
    @Volatile
    private var instance: SessionHost? = null

    fun host(context: Context): SessionHost = instance ?: synchronized(this) {
        instance ?: SessionHost.create(context.applicationContext).also { instance = it }
    }

    /** A transport that reports the session ended at once, for environments that cannot run. */
    fun endedTransport(): TerminalTransport = FailedTransport
}

/**
 * A launch pinned to one session before its first attach: [spec] replaces the environment's
 * own session launch, and [onEnd] runs once when the session's process exits or the session
 * closes — the plugin session's request-file cleanup hangs here.
 */
internal class SessionOverride(
    val spec: LaunchSpec,
    val onEnd: (() -> Unit)? = null,
)
