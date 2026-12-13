package dev.zerotermux.remote

/**
 * The operations the remote request handler and the terminal attach need from the app,
 * expressed in remote DTOs so this package never sees the environment or terminal models.
 * The app layer implements this once, on top of `EnvironmentBackend`, the session snapshot
 * and `SessionHost`; mock-data and real backends answer through the same calls.
 *
 * Every method is called only after the handler's permission check passed; implementations
 * still answer null/false for objects that do not exist rather than throwing.
 */
internal interface RemoteBackend {
    /** Every environment the snapshot lists, mapped to [RemoteEnvironment]. */
    fun environments(): List<RemoteEnvironment>

    /** One environment by id; null when the id names nothing. */
    fun environment(id: Long): RemoteEnvironment?

    /**
     * Starts the environment: the backend's own start path, which may install first (Termux)
     * or refuse quietly (an unfinished rootfs install, an export in progress). Failures
     * surface later through [environments] as the environment's `failure`/`status`.
     */
    suspend fun startEnvironment(id: Long)

    /** Stops the environment and its sessions; idempotent. */
    fun stopEnvironment(id: Long)

    /** Every terminal session record, mapped to [RemoteSession]. */
    fun sessions(): List<RemoteSession>

    /**
     * The environment's current session — the most recently used one, created when none is
     * open — or null when the environment cannot host a session right now.
     */
    fun openSession(environmentId: Long): RemoteSession?

    /** Always a new session on the environment; null under the same conditions as [openSession]. */
    fun newSession(environmentId: Long): RemoteSession?

    /**
     * Attaches a live observer to [sessionId]'s output — the `r4-session-fanout` external
     * observer, adapted to [RemoteTerminalObserver]. Null when the session is gone or its
     * environment cannot run a real process; an already-ended session still attaches and its
     * observer reports the exit at once.
     */
    fun attachTerminal(sessionId: Long): RemoteTerminalObserver?
}
