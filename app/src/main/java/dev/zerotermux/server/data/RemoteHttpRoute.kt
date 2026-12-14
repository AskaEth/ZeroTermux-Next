package dev.zerotermux.server.data

import dev.zerotermux.remote.RemoteErrorKind
import dev.zerotermux.remote.RemoteRequest
import dev.zerotermux.remote.RemoteResponse
import dev.zerotermux.remote.RemoteTerminalAttach
import dev.zerotermux.remote.data.RemoteJson
import dev.zerotermux.remote.data.RemoteRequestHandler

/**
 * The remote-access listener's routing: every request becomes a [RemoteRequest] for
 * [RemoteRequestHandler] — which owns routing, pairing, permissions and the JSON shape —
 * except a WebSocket upgrade on `/api/terminal/{id}`, which becomes
 * [RemoteRequestHandler.attachTerminal] plus [pumpTerminalSession]. The credential comes
 * from `Authorization: Bearer` first, then the `zt_remote` pair cookie; both are opaque
 * strings the handler resolves to a paired browser through the store's digest lookup.
 */
internal class RemoteHttpRoute(
    private val handler: RemoteRequestHandler,
) {

    suspend fun route(request: HttpRequest): HttpReply {
        val remote = request.toRemoteRequest()
        val upgrade = WebSocket.upgradeHeaders(request)
        if (upgrade != null && isTerminalPath(request.path)) {
            return when (val attach = handler.attachTerminal(remote)) {
                is RemoteTerminalAttach.Attached -> {
                    // attachTerminal only attaches a parseable id, so this is set here.
                    val sessionId = terminalSessionId(request.path)
                        ?: return errorReply(404, RemoteErrorKind.NOT_FOUND)
                    HttpReply.Upgrade(upgrade) { ws ->
                        pumpTerminalSession(ws, attach.observer, sessionId)
                    }
                }
                RemoteTerminalAttach.Unauthenticated -> errorReply(401, RemoteErrorKind.AUTH_REQUIRED)
                RemoteTerminalAttach.PermissionDenied -> errorReply(403, RemoteErrorKind.PERMISSION_DENIED)
                RemoteTerminalAttach.NotFound -> errorReply(404, RemoteErrorKind.NOT_FOUND)
                RemoteTerminalAttach.Unavailable -> errorReply(503, RemoteErrorKind.SESSION_UNAVAILABLE)
            }
        }
        val response = handler.handle(remote)
        return HttpReply.Fixed(response.status, responseHeaders(response), responseBody(response))
    }

    /** `/api/terminal/{id}` — the only path the remote API upgrades to WebSocket on. */
    private fun isTerminalPath(path: String): Boolean {
        val segments = path.split('/').filter(String::isNotEmpty)
        return segments.size == 3 && segments[0] == API_ROOT && segments[1] == "terminal"
    }

    /** The session id inside a terminal path; null for a non-numeric tail. */
    private fun terminalSessionId(path: String): Long? =
        path.split('/').filter(String::isNotEmpty).getOrNull(2)?.toLongOrNull()

    private fun HttpRequest.toRemoteRequest(): RemoteRequest = RemoteRequest(
        method = method,
        path = path,
        credential = credential(),
        userAgent = header("User-Agent"),
        body = if (body.isEmpty()) null else body.toString(Charsets.UTF_8),
    )

    /**
     * The paired-browser credential: an explicit `Authorization: Bearer` wins — it is what
     * non-browser clients send — and the `zt_remote` cookie the pairing response set covers
     * browsers. An unrecognized scheme or an empty token falls through to the cookie.
     */
    private fun HttpRequest.credential(): String? {
        header("Authorization")?.let { value ->
            if (value.startsWith(BEARER_PREFIX, ignoreCase = true)) {
                value.substring(BEARER_PREFIX.length).trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let { return it }
            }
        }
        return header("Cookie")
            ?.split(';')
            ?.asSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$PAIR_COOKIE=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotEmpty() }
    }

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

    private companion object {
        const val API_ROOT = "api"
        const val BEARER_PREFIX = "Bearer "
        const val PAIR_COOKIE = "zt_remote"
    }
}
