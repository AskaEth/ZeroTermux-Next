package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpHttpRequest
import dev.zerotermux.mcp.McpProgress
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpProtocol
import dev.zerotermux.mcp.McpReply
import dev.zerotermux.mcp.McpRequest
import dev.zerotermux.mcp.McpSseEvent
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The transport-independent MCP protocol engine: one POST in, one [McpReply]
 * out. It owns JSON-RPC framing, the 2026-07-28 header rules
 * (`MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name`), method dispatch and the
 * SSE-vs-JSON answer choice. The HTTP server task (`r4-mcp-server`) maps a
 * request to [McpHttpRequest] — bearer-token authentication, service lookup and
 * `Origin` validation happen there, before this is ever called — and maps the
 * [McpReply] back to a response (`Json` -> status+body, `EventStream` -> an SSE
 * response with `X-Accel-Buffering: no`, `Accepted` -> 202).
 *
 * Era note: `initialize` and `ping` are answered as a legacy shim for clients
 * that probe with them — they skip the modern header requirements and establish
 * no state, because this server is stateless by design. Every other method is
 * served strictly per 2026-07-28.
 */
internal class McpRequestHandler(
    private val backend: McpBackend,
    private val serverName: String,
    private val serverVersion: String,
    private val errorLog: McpErrorLog = McpErrorLog.Logcat,
) {
    private val dispatcher = McpDispatcher(backend, errorLog)

    suspend fun handle(request: McpHttpRequest): McpReply = when (val body = parseBody(request.body)) {
        Parsed.InvalidJson -> jsonError(null, McpProtocol.PARSE_ERROR, "Parse error", status = 400)
        Parsed.InvalidRequest -> jsonError(null, McpProtocol.INVALID_REQUEST, "Invalid JSON-RPC request", status = 400)
        Parsed.Batch -> jsonError(null, McpProtocol.INVALID_REQUEST, "Batch requests are not supported", status = 400)
        is Parsed.Message -> dispatch(request, body.request)
    }

    // -- body parsing ---------------------------------------------------------

    private sealed interface Parsed {
        data class Message(val request: McpRequest) : Parsed
        data object Batch : Parsed
        data object InvalidJson : Parsed
        data object InvalidRequest : Parsed
    }

    private fun parseBody(body: String): Parsed {
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) return Parsed.Batch
        val json = try {
            JSONObject(trimmed)
        } catch (e: JSONException) {
            return Parsed.InvalidJson
        }
        if (json.str("jsonrpc") != "2.0") return Parsed.InvalidRequest
        val method = json.str("method")?.takeIf { it.isNotBlank() } ?: return Parsed.InvalidRequest
        val paramsValue = if (json.has("params")) json.opt("params") else null
        if (paramsValue != null && paramsValue !is JSONObject) return Parsed.InvalidRequest
        return Parsed.Message(
            McpRequest(
                // has("id") distinguishes absent (notification) from explicit
                // null (a request whose response echoes "id": null).
                id = if (json.has("id")) json.opt("id") else null,
                method = method,
                params = paramsValue as? JSONObject ?: JSONObject(),
            ),
        )
    }

    // -- dispatch ---------------------------------------------------------------

    private suspend fun dispatch(request: McpHttpRequest, req: McpRequest): McpReply {
        // Notifications get no response on any transport; on HTTP the spec
        // defines no notification header rules, so they are accepted and ignored
        // (closing the SSE stream is the real cancellation signal).
        if (req.isNotification) return McpReply.Accepted

        // The legacy shim: initialize/ping skip the modern header rules.
        if (req.method == McpProtocol.METHOD_INITIALIZE) {
            return jsonOk(req.id, initializeResult())
        }
        if (req.method == McpProtocol.METHOD_PING) {
            return jsonOk(req.id, JSONObject())
        }

        headerError(request, req)?.let { return it }

        return when (req.method) {
            McpProtocol.METHOD_DISCOVER -> jsonOk(req.id, discoverResult())
            McpProtocol.METHOD_TOOLS_LIST -> toolsList(request, req)
            McpProtocol.METHOD_TOOLS_CALL -> toolsCall(request, req)
            else -> jsonError(req.id, McpProtocol.METHOD_NOT_FOUND, "Method not found: ${req.method}", status = 404)
        }
    }

    private suspend fun toolsList(request: McpHttpRequest, req: McpRequest): McpReply {
        if (req.params.has("cursor")) {
            return jsonError(req.id, McpProtocol.INVALID_PARAMS, "This server does not paginate; omit cursor", status = 200)
        }
        return jsonOk(req.id, dispatcher.listTools(request.caller))
    }

    private suspend fun toolsCall(request: McpHttpRequest, req: McpRequest): McpReply {
        val name = req.params.str("name")?.takeIf { it.isNotBlank() }
            ?: return jsonError(req.id, McpProtocol.INVALID_PARAMS, "params.name is required", status = 200)
        val rawArgs = req.params.opt("arguments")
        val arguments = when {
            rawArgs == null || rawArgs === JSONObject.NULL -> JSONObject()
            rawArgs is JSONObject -> rawArgs
            else -> return jsonError(req.id, McpProtocol.INVALID_PARAMS, "params.arguments must be an object", status = 200)
        }
        val token = progressToken(req.params)
        if (token != null) {
            // SSE: the tool call runs inside the cold flow so a dropped stream
            // cancels it; progress notifications precede the single response.
            return McpReply.EventStream(200, sseEvents(request, req.id, name, arguments, token))
        }
        val outcome = try {
            dispatcher.callTool(request.caller, name, arguments, null)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            errorLog.warn("tools/call $name: dispatch failed for service ${request.caller.service.id}", e)
            return jsonError(req.id, McpProtocol.INTERNAL_ERROR, "Internal error", status = 200)
        }
        return when (outcome) {
            is McpToolCall.Done -> McpReply.Json(200, resultJson(req.id, outcome.result).toString())
            is McpToolCall.UnknownTool ->
                jsonError(req.id, McpProtocol.INVALID_PARAMS, "Unknown tool: ${outcome.name}", status = 200)
        }
    }

    /**
     * The SSE event sequence for a progress-tracked `tools/call`: zero or more
     * `notifications/progress` events, then exactly one JSON-RPC response which
     * terminates the stream.
     */
    private fun sseEvents(
        request: McpHttpRequest,
        id: Any?,
        name: String,
        arguments: JSONObject,
        token: Any,
    ) = flow {
        var heartbeat = 0
        val sink = McpProgressSink { progress ->
            heartbeat += 1
            emit(McpSseEvent(progressEventJson(token, progress, heartbeat).toString()))
        }
        val response = try {
            when (val outcome = dispatcher.callTool(request.caller, name, arguments, sink)) {
                is McpToolCall.Done -> resultJson(id, outcome.result)
                is McpToolCall.UnknownTool -> errorJson(id, McpProtocol.INVALID_PARAMS, "Unknown tool: ${outcome.name}")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            errorLog.warn("tools/call $name: dispatch failed for service ${request.caller.service.id}", e)
            errorJson(id, McpProtocol.INTERNAL_ERROR, "Internal error")
        }
        emit(McpSseEvent(response.toString()))
    }

    /** `notifications/progress` params: fraction -> progress/total, else a heartbeat count. */
    private fun progressEventJson(token: Any, progress: McpProgress, heartbeat: Int): JSONObject {
        val params = JSONObject().put(McpProtocol.META_PROGRESS_TOKEN, token)
        if (progress.fraction != null) {
            params.put("progress", progress.fraction).put("total", 1.0)
        } else {
            params.put("progress", heartbeat.toDouble())
        }
        progress.message?.let { params.put("message", it) }
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", McpProtocol.NOTIFICATION_PROGRESS)
            .put("params", params)
    }

    // -- header validation ---------------------------------------------------------

    /**
     * The 2026-07-28 header rules for non-notification, non-legacy requests.
     * Returns the error reply to send, or null when the headers check out.
     */
    private fun headerError(request: McpHttpRequest, req: McpRequest): McpReply? {
        val version = request.protocolVersionHeader
            ?: return jsonError(req.id, McpProtocol.HEADER_MISMATCH, "Missing required header: ${McpProtocol.HEADER_PROTOCOL_VERSION}", status = 400)
        if (version != McpProtocol.VERSION) {
            return jsonError(
                req.id, McpProtocol.UNSUPPORTED_PROTOCOL_VERSION, "Unsupported protocol version", status = 400,
                data = JSONObject()
                    .put("supported", JSONArray(McpProtocol.SUPPORTED_VERSIONS))
                    .put("requested", version),
            )
        }
        val methodHeader = request.methodHeader
        if (methodHeader == null || methodHeader != req.method) {
            return jsonError(req.id, McpProtocol.HEADER_MISMATCH, "Mcp-Method header is missing or does not match the body method", status = 400)
        }
        if (req.method == McpProtocol.METHOD_TOOLS_CALL) {
            val nameHeader = request.nameHeader
                ?: return jsonError(req.id, McpProtocol.HEADER_MISMATCH, "Missing required header: ${McpProtocol.HEADER_NAME}", status = 400)
            val bodyName = req.params.str("name")
                ?: return jsonError(req.id, McpProtocol.INVALID_PARAMS, "params.name is required", status = 200)
            if (decodeHeaderValue(nameHeader) != bodyName) {
                return jsonError(req.id, McpProtocol.HEADER_MISMATCH, "Mcp-Name header value does not match params.name", status = 400)
            }
        }
        val metaVersion = req.params.obj("_meta")?.str(McpProtocol.META_PROTOCOL_VERSION)
        if (metaVersion != null && metaVersion != version) {
            return jsonError(req.id, McpProtocol.HEADER_MISMATCH, "MCP-Protocol-Version header does not match the _meta protocolVersion", status = 400)
        }
        return null
    }

    /** `=?base64?...?=` sentinel decode per the transport's value-encoding rule. */
    private fun decodeHeaderValue(value: String): String {
        val prefix = McpProtocol.BASE64_SENTINEL_PREFIX
        val suffix = McpProtocol.BASE64_SENTINEL_SUFFIX
        if (!value.startsWith(prefix) || !value.endsWith(suffix) || value.length <= prefix.length + suffix.length) {
            return value
        }
        val encoded = value.substring(prefix.length, value.length - suffix.length)
        return try {
            String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            value
        }
    }

    // -- results ---------------------------------------------------------------------

    /** `params._meta.progressToken`: a string or number, anything else means "no progress". */
    private fun progressToken(params: JSONObject): Any? {
        val meta = params.obj("_meta") ?: return null
        return when (val token = meta.opt(McpProtocol.META_PROGRESS_TOKEN)) {
            is String, is Number -> token
            else -> null
        }
    }

    private fun initializeResult(): JSONObject = JSONObject()
        .put("protocolVersion", McpProtocol.VERSION)
        .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
        .put("serverInfo", JSONObject().put("name", serverName).put("version", serverVersion))

    private fun discoverResult(): JSONObject = JSONObject()
        .put("resultType", "complete")
        .put("supportedVersions", JSONArray(McpProtocol.SUPPORTED_VERSIONS))
        .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
        .put(
            "_meta",
            JSONObject().put(
                McpProtocol.META_SERVER_INFO,
                JSONObject().put("name", serverName).put("version", serverVersion),
            ),
        )
        .put("instructions", "ZeroTermux Next device management: environments, terminal sessions, files, SSH hosts, plugins, sync, runtime profiles and app settings, gated per service by its configured permission.")
        .put("ttlMs", DISCOVER_TTL_MS)
        .put("cacheScope", "public")

    private fun resultJson(id: Any?, result: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    private fun errorJson(id: Any?, code: Int, message: String, data: JSONObject? = null): JSONObject {
        val error = JSONObject().put("code", code).put("message", message)
        if (data != null) error.put("data", data)
        return JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("error", error)
    }

    private fun jsonOk(id: Any?, result: JSONObject): McpReply.Json =
        McpReply.Json(200, resultJson(id, result).toString())

    private fun jsonError(id: Any?, code: Int, message: String, status: Int, data: JSONObject? = null): McpReply.Json =
        McpReply.Json(status, errorJson(id, code, message, data).toString())

    private companion object {
        const val DISCOVER_TTL_MS = 300_000L
    }
}
