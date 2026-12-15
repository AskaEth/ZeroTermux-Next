package dev.zerotermux.remote

/**
 * The session lookups the remote request handler's terminal attach needs from the app,
 * expressed in remote DTOs so this package never sees the terminal models. The app layer
 * implements this once, on top of the environment snapshot and `SessionHost`.
 *
 * Environment and session operations the web page needs go through the MCP tool catalog
 * instead — `POST /api/tools/{list,call}` runs the same handlers an MCP service would,
 * under the remote access entry's permission, so this interface only covers what the
 * WebSocket attach cannot get from the tools layer.
 *
 * Every method is called only after the handler's permission check passed; implementations
 * still answer null for objects that do not exist rather than throwing.
 */
internal interface RemoteBackend {
    /** Every terminal session record, mapped to [RemoteSession]. */
    fun sessions(): List<RemoteSession>

    /**
     * Attaches a live observer to [sessionId]'s output — the `r4-session-fanout` external
     * observer, adapted to [RemoteTerminalObserver]. Null when the session is gone or its
     * environment cannot run a real process; an already-ended session still attaches and its
     * observer reports the exit at once.
     */
    fun attachTerminal(sessionId: Long): RemoteTerminalObserver?
}
