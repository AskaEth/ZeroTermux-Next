package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpSession

/**
 * The terminal-session operations the `sessions/` tools call, covering both
 * local environment sessions and SSH sessions — [McpSession.id] is the workspace
 * key either way. Implemented in the `app` layer over
 * `terminal/TerminalWorkspace`, `terminal/TerminalAgent`,
 * `environment/data/EnvironmentBackend` session methods and
 * `ssh/data/RealSshBackend`.
 *
 * Like the other ops interfaces this returns unfiltered data; the tool layer
 * filters [list] per item and checks the resolved session's
 * `AccessTarget` before any object-bound call.
 */
internal interface McpSessionOps {
    /** Every open session, local and SSH, in workspace order. */
    suspend fun list(): McpOpResult<List<McpSession>>

    /** Opens a new shell session in [environmentId]; returns the session as listed. */
    suspend fun open(environmentId: Long, title: String?): McpOpResult<McpSession>

    /** Closes the session behind [sessionKey] and ends its process. */
    suspend fun close(sessionKey: String): McpOpResult<Unit>

    /**
     * The session's visible screen text — the terminal buffer tail the workspace
     * renders, not scrollback history.
     */
    suspend fun screen(sessionKey: String): McpOpResult<String>

    /** Types the strokes into the session's terminal, in order. */
    suspend fun sendKeys(sessionKey: String, strokes: List<McpKeyStroke>): McpOpResult<Unit>

    /**
     * Runs [command] in the session through the terminal agent's end-marker
     * mechanism (the same path the built-in AI uses) and waits up to
     * [timeoutMs] for the marker. [source] identifies the calling MCP service so
     * the app can mark the command's origin on screen; [progress] receives
     * heartbeat updates while the wait runs and may be null.
     */
    suspend fun runCommand(
        sessionKey: String,
        command: String,
        timeoutMs: Long,
        source: McpCommandSource,
        progress: McpProgressSink?,
    ): McpOpResult<McpCommandResult>
}
