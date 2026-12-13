package dev.zerotermux.mcp

/** One saved SSH host as `ssh/list` reports it. */
internal data class McpSshHost(
    val id: String,
    val name: String,
    val address: String,
    val username: String,
    val port: Int,
    /** The host's system name once known, e.g. "Ubuntu 24.04"; null before first connect. */
    val systemPrettyName: String?,
    val lastConnectedAt: Long?,
)

/** One open SSH shell; [sessionKey] is the workspace key `sessions/` tools use. */
internal data class McpSshSession(
    val sessionKey: String,
    val hostId: String,
    val number: Int,
    /** "connected", "reconnecting", "disconnected" or "ended". */
    val connection: String,
    val openedAt: Long,
)
