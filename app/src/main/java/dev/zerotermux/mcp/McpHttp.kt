package dev.zerotermux.mcp

import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

/**
 * One parsed JSON-RPC message body. [id] is the raw `id` member — a String or a Number —
 * kept untouched so responses echo it byte-for-byte; null marks a notification, which
 * never gets a response. [params] is always a JSONObject (an absent or non-object
 * `params` member parses as an empty object; methods that need parameters validate
 * their own fields).
 */
internal data class McpRequest(
    val id: Any?,
    val method: String,
    val params: JSONObject,
) {
    val isNotification: Boolean get() = id == null
}

/**
 * What one POST carried, before any protocol rules run: the JSON-RPC layer plus the
 * HTTP headers the Streamable HTTP transport mirrors. The server task maps request
 * headers into these three fields; `Mcp-Param-*` headers are not mirrored because no
 * tool declares `x-mcp-header` parameters.
 */
internal data class McpHttpRequest(
    /** The authenticated service the request arrived on, with its resolved permission. */
    val caller: McpCaller,
    /** The raw request body; parsed as a single JSON-RPC message, never a batch. */
    val body: String,
    /** `MCP-Protocol-Version` header value; null when the header was absent. */
    val protocolVersionHeader: String?,
    /** `Mcp-Method` header value; null when the header was absent. */
    val methodHeader: String?,
    /** `Mcp-Name` header value, still Base64-sentinel encoded when it was; null when absent. */
    val nameHeader: String?,
)

/**
 * What the server sends back for one POST. [Json] is a single JSON body with an HTTP
 * status (200 for results, 400/404/500 for protocol errors); [EventStream] is the
 * request-scoped SSE stream — progress notifications first, exactly one JSON-RPC
 * response last; [Accepted] answers a notification with HTTP 202 and no body.
 */
internal sealed interface McpReply {
    data class Json(val status: Int, val body: String) : McpReply

    /**
     * An SSE stream of JSON-RPC messages. Each event's `data` carries one complete
     * JSON-RPC message (a `notifications/progress` or the final response); the event
     * name is always `message` per the transport's SSE mapping.
     */
    data class EventStream(val status: Int, val events: Flow<McpSseEvent>) : McpReply

    data object Accepted : McpReply
}

/** One SSE `message` event: [data] is the serialized JSON-RPC message. */
internal data class McpSseEvent(val data: String)

/** Progress a long-running tool reports; the handler forwards it only when the request opted in. */
internal data class McpProgress(
    /** Fraction done in [0, 1]; null when the operation cannot say. */
    val fraction: Double?,
    /** Optional human-readable status line. */
    val message: String?,
)

/** The sink long-running operations report through; implementations must be cancellation-safe. */
internal fun interface McpProgressSink {
    suspend fun report(progress: McpProgress)
}
