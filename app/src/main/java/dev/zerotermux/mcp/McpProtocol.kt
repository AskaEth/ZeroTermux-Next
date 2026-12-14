package dev.zerotermux.mcp

/**
 * The MCP protocol constants this server speaks: revision 2026-07-28, the stateless
 * Streamable HTTP shape (no session header, no GET stream). Everything the HTTP layer
 * needs to know about framing lives here so the request handler stays transport-blind;
 * see [McpRequestHandler] for how a server task wires requests into it.
 */
internal object McpProtocol {
    /** The only protocol revision this server implements. */
    const val VERSION = "2026-07-28"

    /** Versions advertised by `server/discover` and `UnsupportedProtocolVersionError`. */
    val SUPPORTED_VERSIONS = listOf(VERSION)

    // -- JSON-RPC methods ----------------------------------------------------

    /** Capability discovery; servers MUST implement it (SEP-2575). */
    const val METHOD_DISCOVER = "server/discover"

    const val METHOD_PING = "ping"
    const val METHOD_TOOLS_LIST = "tools/list"
    const val METHOD_TOOLS_CALL = "tools/call"

    /**
     * Pre-2026-07-28 handshake kept for dual-era clients that probe with it; answered
     * with a legacy-shaped result, never used to establish state (there is none).
     */
    const val METHOD_INITIALIZE = "initialize"

    /** stdio-era cancellation; on HTTP a dropped stream is the cancel signal instead. */
    const val METHOD_NOTIFICATIONS_CANCELLED = "notifications/cancelled"

    const val NOTIFICATION_PROGRESS = "notifications/progress"

    // -- _meta keys ------------------------------------------------------------

    const val META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
    const val META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo"
    const val META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
    const val META_SERVER_INFO = "io.modelcontextprotocol/serverInfo"
    const val META_PROGRESS_TOKEN = "progressToken"

    // -- HTTP header names the transport mirrors --------------------------------

    const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
    const val HEADER_METHOD = "Mcp-Method"
    const val HEADER_NAME = "Mcp-Name"

    /**
     * Tool parameters may be mirrored into `Mcp-Param-{Name}` headers via the
     * `x-mcp-header` schema annotation. No built-in tool declares one, so the handler
     * does not read or validate them; the server layer may forward them untouched.
     */
    const val HEADER_PARAM_PREFIX = "Mcp-Param-"

    /** `=?base64?...?=` sentinel marking a header value that needed encoding. */
    const val BASE64_SENTINEL_PREFIX = "=?base64?"
    const val BASE64_SENTINEL_SUFFIX = "?="

    // -- JSON-RPC error codes ---------------------------------------------------

    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603

    /** MCP-allocated range: header/body disagreement or a missing required header. */
    const val HEADER_MISMATCH = -32020

    /** The request needs a client capability the caller did not declare. */
    const val MISSING_CLIENT_CAPABILITY = -32021

    /** The requested protocol version is not one this server implements. */
    const val UNSUPPORTED_PROTOCOL_VERSION = -32022
}
