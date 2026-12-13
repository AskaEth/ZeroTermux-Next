package dev.zerotermux.access

/**
 * One MCP service: a named endpoint under the shared MCP port, told apart by [pathSegment].
 * The segment is generated when the service is created and never changes afterwards — clients
 * have it in their configuration, so renaming must not move the address.
 *
 * The access token is deliberately absent: it is sealed with the Android Keystore and lives in
 * `access/data/McpServiceStore`, which exposes only "set" or "not set" to the interface.
 */
internal data class McpService(
    val id: String,
    val name: String,
    val pathSegment: String,
    val permission: ServicePermission,
    /** A disabled service stays configured but is not served. */
    val disabled: Boolean = false,
)

/** The MCP-wide switches: the master toggle and the one port every service shares. */
internal data class McpSettings(
    val enabled: Boolean = false,
    val port: Int = DEFAULT_MCP_PORT,
)

/**
 * What the interface may say about a service's access token. The token itself is sealed and
 * only leaves the store for the server that authenticates requests; [Unreadable] means a value
 * is stored but the Keystore can no longer open it, so it has to be regenerated.
 */
internal enum class AccessTokenStatus {
    /** No token is stored for the service. */
    None,
    /** A token is stored and opens. */
    Set,
    /** A token is stored but cannot be opened; regenerate it. */
    Unreadable,
}

/** The port MCP listens on when the person has not chosen one; HTTP on the local network. */
internal const val DEFAULT_MCP_PORT = 8080
