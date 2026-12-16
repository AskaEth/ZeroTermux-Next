package dev.zerotermux.server.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.McpService
import java.net.URLDecoder
import dev.zerotermux.remote.RemoteErrorKind
import dev.zerotermux.remote.RemoteEvents
import dev.zerotermux.remote.RemoteRequest
import dev.zerotermux.remote.RemoteResponse
import dev.zerotermux.remote.RemoteTerminalAttach
import dev.zerotermux.remote.RemoteToolsCaller
import dev.zerotermux.remote.data.RemoteJson
import dev.zerotermux.remote.data.RemoteRequestHandler
import dev.zerotermux.server.MCP_HEADER_METHOD
import dev.zerotermux.server.MCP_HEADER_NAME
import dev.zerotermux.server.MCP_HEADER_PROTOCOL_VERSION
import dev.zerotermux.server.McpEndpointCall
import dev.zerotermux.server.McpEndpointHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The remote-access listener's routing: every request becomes a [RemoteRequest] for
 * [RemoteRequestHandler] — which owns routing, pairing, permissions and the JSON shape —
 * except `POST /api/tools/{list,call}`, which becomes an [McpEndpointCall] for the MCP
 * endpoint handler running under the remote access entry's permission, `GET /api/events`,
 * which streams [RemoteEvents.invalidations] as SSE to a paired browser, and a WebSocket
 * upgrade on `/api/terminal/{id}`, which becomes [RemoteRequestHandler.attachTerminal]
 * plus [pumpTerminalSession]. The credential comes from `Authorization: Bearer` first,
 * then the `zt_remote` pair cookie; both are opaque strings the handler resolves to a
 * paired browser through the store's digest lookup.
 */
internal class RemoteHttpRoute(
    private val handler: RemoteRequestHandler,
    private val mcpHandler: McpEndpointHandler,
    private val events: RemoteEvents,
    /** Remote access's name as the settings page shows it, read per call so it follows the app's language. */
    private val serviceName: () -> String,
    private val downloadRoute: McpBackupDownloadRoute? = null,
    private val uploadRoute: McpBackupUploadRoute? = null,
) {

    suspend fun route(head: HttpRequestHead, body: HttpBodyReader): HttpReply {
        if (downloadRoute != null && head.path == BACKUP_DOWNLOAD_PATH) {
            return backupDownloadReply(head)
        }
        if (uploadRoute != null && head.path == BACKUP_UPLOAD_PATH) {
            return backupUploadReply(head, body)
        }
        val upgrade = WebSocket.upgradeHeaders(head)
        if (upgrade != null && isTerminalPath(head.path)) {
            // Browsers always send Origin on the handshake; pinning it to the
            // page's own origin keeps a foreign site from attaching through the
            // victim's paired cookie.
            if (!originMatchesHost(head)) {
                return errorReply(403, RemoteErrorKind.PERMISSION_DENIED)
            }
            // attachTerminal only attaches a parseable id, so this is set here.
            val sessionId = terminalSessionId(head.path)
                ?: return errorReply(404, RemoteErrorKind.NOT_FOUND)
            val remote = remoteRequest(head, ByteArray(0))
            return when (val attach = handler.attachTerminal(remote)) {
                is RemoteTerminalAttach.Attached -> HttpReply.Upgrade(upgrade) { ws ->
                    val credential = remote.credential
                    coroutineScope {
                        val pumpJob = launch {
                            pumpTerminalSession(ws, attach.observer, sessionId)
                        }
                        val accessJob = launch {
                            try {
                                handler.observeTerminalAccess(credential, sessionId).first { !it }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: NoSuchElementException) {
                                // An observation flow that ends early counts as access no longer held, too.
                            }
                            ws.close()
                            attach.observer.close()
                            pumpJob.cancel()
                        }
                        pumpJob.join()
                        accessJob.cancel()
                    }
                }
                RemoteTerminalAttach.Unauthenticated -> errorReply(401, RemoteErrorKind.AUTH_REQUIRED)
                RemoteTerminalAttach.PermissionDenied -> errorReply(403, RemoteErrorKind.PERMISSION_DENIED)
                RemoteTerminalAttach.NotFound -> errorReply(404, RemoteErrorKind.NOT_FOUND)
                RemoteTerminalAttach.Unavailable -> errorReply(503, RemoteErrorKind.SESSION_UNAVAILABLE)
            }
        }
        // The credential lives in the headers, so the body budget is settled before
        // the body is read: a paired browser gets the full limit, everyone else —
        // including the anonymous pairing post — the small one.
        val limit = if (handler.isPairedCredential(head.credential())) {
            HttpLimits.MAX_BODY_BYTES
        } else {
            HttpLimits.UNAUTHENTICATED_BODY_BYTES
        }
        val request = remoteRequest(head, body.read(limit))
        if (head.method == "POST" && isToolsEndpoint(head.path)) {
            return toolsReply(head, request)
        }
        if (head.method == "GET" && isEventsPath(head.path)) {
            return eventsReply(request)
        }
        val response = handler.handle(request)
        return HttpReply.Fixed(response.status, responseHeaders(response), responseBody(response))
    }

    /**
     * `POST /api/tools/{list,call}`: the paired browser runs the same MCP tool catalog
     * an MCP service would, under the remote access entry's resolved permission — the
     * protocol handler owns the JSON-RPC dialect and the per-tool permission checks, so
     * the route only maps the caller and the reply.
     */
    private suspend fun toolsReply(head: HttpRequestHead, request: RemoteRequest): HttpReply {
        val caller = handler.toolsCaller(request)
        if (caller !is RemoteToolsCaller.Paired) {
            return errorReply(401, RemoteErrorKind.AUTH_REQUIRED)
        }
        return mcpHandler.handle(
            McpEndpointCall(
                service = McpService(
                    id = REMOTE_ACCESS_SERVICE_ID,
                    name = serviceName(),
                    pathSegment = REMOTE_ACCESS_SERVICE_ID,
                    permission = caller.servicePermission,
                ),
                permission = caller.permission,
                body = request.body.orEmpty(),
                protocolVersionHeader = head.header(MCP_HEADER_PROTOCOL_VERSION),
                methodHeader = head.header(MCP_HEADER_METHOD),
                nameHeader = head.header(MCP_HEADER_NAME),
            ),
        ).toHttpReply()
    }

    /**
     * `GET /api/events`: the paired browser's invalidation stream. Each upstream set of
     * changed domains becomes one SSE `invalidate` message; conflate keeps a slow client
     * from queueing stale refetch hints — the latest pending set always wins, and the
     * page's EventSource reconnects when the flow completes.
     */
    private fun eventsReply(request: RemoteRequest): HttpReply {
        if (!handler.isPairedRequest(request)) {
            return errorReply(401, RemoteErrorKind.AUTH_REQUIRED)
        }
        val stream = channelFlow {
            val authWatcher = launch {
                handler.observeCredentialValid(request.credential).first { !it }
                close()
            }
            events.invalidations()
                .conflate()
                .collect { domains ->
                    send(sseEncode(invalidationEvent(domains)).toByteArray(Charsets.UTF_8))
                }
            authWatcher.cancel()
        }
        return HttpReply.Stream(200, SSE_HEADERS, stream)
    }

    /** `{"type":"invalidate","domains":[...]}` — sorted so a set's wire form is stable. */
    private fun invalidationEvent(domains: Set<String>): String {
        val array = JSONArray()
        domains.sorted().forEach { array.put(it) }
        return JSONObject()
            .put("type", "invalidate")
            .put("domains", array)
            .toString()
    }

    /** `/api/tools/{list,call}` — the MCP-shaped tool endpoints the web page calls. */
    private fun isToolsEndpoint(path: String): Boolean {
        val segments = path.split('/').filter(String::isNotEmpty)
        return segments.size == 3 &&
            segments[0] == API_ROOT && segments[1] == "tools" &&
            segments[2] in TOOLS_ENDPOINTS
    }

    /** `/api/events` — the invalidation stream; GET only, checked by the caller. */
    private fun isEventsPath(path: String): Boolean {
        val segments = path.split('/').filter(String::isNotEmpty)
        return segments.size == 2 && segments[0] == API_ROOT && segments[1] == "events"
    }

    /** `/api/terminal/{id}` — the only path the remote API upgrades to WebSocket on. */
    private fun isTerminalPath(path: String): Boolean {
        val segments = path.split('/').filter(String::isNotEmpty)
        return segments.size == 3 && segments[0] == API_ROOT && segments[1] == "terminal"
    }

    /** The session id inside a terminal path; null for a non-numeric tail. */
    private fun terminalSessionId(path: String): Long? =
        path.split('/').filter(String::isNotEmpty).getOrNull(2)?.toLongOrNull()

    /**
     * `Origin` must be exactly `https://{Host}` — the origin the paired page runs
     * on, port included. A missing or foreign value fails the upgrade before
     * authentication runs.
     */
    private fun originMatchesHost(head: HttpRequestHead): Boolean {
        val host = head.header("Host") ?: return false
        return head.header("Origin") == "https://$host"
    }

    private fun remoteRequest(head: HttpRequestHead, body: ByteArray): RemoteRequest = RemoteRequest(
        method = head.method,
        path = head.path,
        credential = head.credential(),
        userAgent = head.header("User-Agent"),
        body = if (body.isEmpty()) null else body.toString(Charsets.UTF_8),
    )

    private fun backupDownloadReply(head: HttpRequestHead): HttpReply {
        val route = downloadRoute ?: return HttpReply.Fixed(404)
        val cookieCred = head.cookieCredential()
        val bearerCred = head.bearerCredential()
        val pairedCred = when {
            handler.isPairedCredential(cookieCred) -> cookieCred
            handler.isPairedCredential(bearerCred) -> bearerCred
            else -> return errorReply(401, RemoteErrorKind.AUTH_REQUIRED)
        }
        val caller = handler.toolsCaller(
            RemoteRequest(head.method, head.path, pairedCred, head.header("User-Agent"), null),
        )
        if (caller !is RemoteToolsCaller.Paired) {
            return errorReply(401, RemoteErrorKind.AUTH_REQUIRED)
        }
        // A permission that no longer resolves (its template was deleted) grants nothing.
        if (caller.permission?.allows(AccessZone.Environments, AccessLevel.Manage) != true) {
            return errorReply(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        val ticket = bearerCred?.takeIf { it != pairedCred || it.endsWith(McpBackupDownloadRoute.TICKET_SUFFIX) }
            ?: queryParam(head.target, "ticket")
            ?: ""
        return route.route(head, expectedPath = BACKUP_DOWNLOAD_PATH, ticketOverride = ticket)
    }

    private suspend fun backupUploadReply(head: HttpRequestHead, body: HttpBodyReader): HttpReply {
        val route = uploadRoute ?: return HttpReply.Fixed(404)
        val caller = handler.toolsCaller(remoteRequest(head, ByteArray(0)))
        val permission = (caller as? RemoteToolsCaller.Paired)?.permission
        return route.route(
            head = head,
            servicePath = REMOTE_ACCESS_SERVICE_ID,
            permission = permission,
            copyBodyTo = { out, len -> body.copyTo(out, len) },
            expectedPath = BACKUP_UPLOAD_PATH,
        )
    }

    private fun queryParam(target: String, name: String): String? {
        val query = target.substringAfter('?', missingDelimiterValue = "")
            .substringBefore('#')
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            if (key == name && eq >= 0) {
                return URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }
        }
        return null
    }

    private fun HttpRequestHead.bearerCredential(): String? =
        header("Authorization")?.let { value ->
            if (value.startsWith(BEARER_PREFIX, ignoreCase = true)) {
                value.substring(BEARER_PREFIX.length).trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }

    private fun HttpRequestHead.cookieCredential(): String? =
        header("Cookie")
            ?.split(';')
            ?.asSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$PAIR_COOKIE=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotEmpty() }

    /**
     * The paired-browser credential: an explicit `Authorization: Bearer` wins — it is what
     * non-browser clients send — and the `zt_remote` cookie the pairing response set covers
     * browsers. An unrecognized scheme or an empty token falls through to the cookie.
     */
    private fun HttpRequestHead.credential(): String? =
        bearerCredential() ?: cookieCredential()

    private fun responseHeaders(response: RemoteResponse): List<Pair<String, String>> =
        buildList {
            addAll(response.headers)
            response.contentType?.let { add("Content-Type" to it) }
        }

    private fun responseBody(response: RemoteResponse): ByteArray? =
        response.bodyBytes ?: response.body?.toByteArray(Charsets.UTF_8)

    /** The pre-handshake attach failures answer in the API's own error shape. */
    private fun errorReply(status: Int, kind: String): HttpReply.Fixed = HttpReply.Fixed(
        status,
        listOf("Content-Type" to "application/json; charset=utf-8"),
        RemoteJson.error(kind).toString().toByteArray(Charsets.UTF_8),
    )

    internal companion object {
        const val BACKUP_DOWNLOAD_PATH = "/api/backups/download"
        const val BACKUP_UPLOAD_PATH = "/api/backups/upload"
        private const val API_ROOT = "api"
        private const val BEARER_PREFIX = "Bearer "
        private const val PAIR_COOKIE = "zt_remote"
        private val TOOLS_ENDPOINTS = setOf("list", "call")

        /**
         * The fixed caller identity the tools endpoints run as — the remote access
         * entry itself, so confirmations and command markers name it instead of an
         * MCP service.
         */
        private const val REMOTE_ACCESS_SERVICE_ID = "remote-access"
    }
}
