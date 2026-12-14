package dev.zerotermux.server

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.McpService
import kotlinx.coroutines.flow.Flow

/**
 * One authenticated MCP request as the server layer hands it to the protocol handler.
 * The listener has already done everything transport-level: matched the `/mcp/{segment}`
 * path to a service, checked the bearer token against `McpServiceStore`, rejected
 * disabled services and cross-origin browser posts, and resolved the service's
 * [ServicePermission] against the current template list — so [permission] is null only
 * when the referenced template was deleted, which the handler reads as deny-everything.
 *
 * The three header fields mirror `McpHttpRequest` on the protocol side; the app adapter
 * maps this call onto it one-to-one.
 */
internal data class McpEndpointCall(
    /** The service the request authenticated as. */
    val service: McpService,
    /** The service's resolved permission; null when its template reference dangles. */
    val permission: AccessPermission?,
    /** The raw request body, UTF-8; the handler parses it as one JSON-RPC message. */
    val body: String,
    /** `MCP-Protocol-Version` header value; null when absent. */
    val protocolVersionHeader: String?,
    /** `Mcp-Method` header value; null when absent. */
    val methodHeader: String?,
    /** `Mcp-Name` header value, still base64-sentinel encoded when it was; null when absent. */
    val nameHeader: String?,
)

/** One SSE `message` event: [data] is the serialized JSON-RPC message. */
internal data class McpEndpointEvent(val data: String)

/**
 * What the protocol handler asks the server to send back — the server-package mirror of
 * the protocol package's reply type, kept here so `server` never imports `mcp/` (which
 * lands with `r4-mcp-protocol-tools`). The app adapter converts between the two.
 */
internal sealed interface McpEndpointReply {
    /** A single JSON body with an HTTP status (200 for results, 4xx/5xx for errors). */
    data class Json(val status: Int, val body: String) : McpEndpointReply

    /**
     * The request-scoped SSE stream: progress notifications first, exactly one JSON-RPC
     * response last. The server writes each event as `event: message` + `data:` and ends
     * the chunked body when the flow completes; a dropped connection cancels the flow,
     * which is how the handler learns the client went away.
     */
    data class EventStream(val status: Int, val events: Flow<McpEndpointEvent>) : McpEndpointReply

    /** A notification's answer: HTTP 202 with no body. */
    data object Accepted : McpEndpointReply
}

/**
 * The seam between the MCP listener and the protocol engine. The app layer's
 * `AppMcpEndpointHandler` implements it over `mcp/data/McpRequestHandler`; tests
 * substitute fakes.
 */
internal fun interface McpEndpointHandler {
    suspend fun handle(call: McpEndpointCall): McpEndpointReply
}

// -- header names shared by both listeners' routes -------------------------------
//
// Mirrors `McpProtocol.HEADER_*` on the protocol side; `server` cannot import the
// mcp package, so the wire names live here once for `McpHttpRoute` and the
// remote-access tools endpoints alike.

internal const val MCP_HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
internal const val MCP_HEADER_METHOD = "Mcp-Method"
internal const val MCP_HEADER_NAME = "Mcp-Name"
