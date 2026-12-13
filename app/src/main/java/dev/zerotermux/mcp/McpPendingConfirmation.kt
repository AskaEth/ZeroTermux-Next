package dev.zerotermux.mcp

/**
 * One command an MCP service wants to run and that the service's permission says
 * must wait for the person. The confirmation gate (`mcp/data/McpConfirmationGate`)
 * publishes these on its `pending` StateFlow; the app layer turns them into the
 * same confirmation UI the built-in AI uses and answers through
 * `McpConfirmationGate.answer`. A pending entry lives only in memory: when the
 * process dies the waiting `tools/call` dies with it, so nothing needs restoring.
 */
internal data class McpPendingConfirmation(
    val id: String,
    /** Which MCP service asked, for the "哪个 MCP 服务" marker the interface shows. */
    val serviceId: String,
    val serviceName: String,
    /** The workspace key of the terminal session the command will run in. */
    val sessionKey: String,
    /** The environment the session belongs to, when it is a local one; null for SSH. */
    val environmentId: Long?,
    /** The command text exactly as it will be typed. */
    val command: String,
    val createdAt: Long,
)
