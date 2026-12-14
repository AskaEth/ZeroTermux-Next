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

    suspend fun route(head: HttpRequestHead, body: HttpBodyReader): HttpReply {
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
                    pumpTerminalSession(ws, attach.observer, sessionId)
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
        val response = handler.handle(remoteRequest(head, body.read(limit)))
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

    /**
     * The paired-browser credential: an explicit `Authorization: Bearer` wins — it is what
     * non-browser clients send — and the `zt_remote` cookie the pairing response set covers
     * browsers. An unrecognized scheme or an empty token falls through to the cookie.
     */
    private fun HttpRequestHead.credential(): String? {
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
