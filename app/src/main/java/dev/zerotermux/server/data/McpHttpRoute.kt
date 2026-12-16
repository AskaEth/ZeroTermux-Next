package dev.zerotermux.server.data

import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.data.AccessSecretException
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.resolve
import dev.zerotermux.server.MCP_HEADER_METHOD
import dev.zerotermux.server.MCP_HEADER_NAME
import dev.zerotermux.server.MCP_HEADER_PROTOCOL_VERSION
import dev.zerotermux.server.McpEndpointCall
import dev.zerotermux.server.McpEndpointHandler
import dev.zerotermux.server.McpEndpointReply
import java.security.MessageDigest
import kotlinx.coroutines.flow.map

/**
 * The MCP listener's whole routing surface: `POST /mcp/{pathSegment}` and nothing else.
 * The path segment selects the service out of [McpServiceStore]; the `Authorization:
 * Bearer` token authenticates it — the store keeps tokens sealed and hands out plaintext
 * only here, compared in constant time — and a disabled or unknown segment answers 404 so
 * the endpoint's existence is not advertised. Everything after authentication goes to the
 * [McpEndpointHandler] — the app's adapter over `mcp/data/McpRequestHandler`, which owns
 * JSON-RPC, the `Mcp-*` header rules and the reply shape; this route only maps its
 * verdicts onto HTTP.
 *
 * There is deliberately no `Origin` check: MCP clients are not browsers and carry no
 * ambient credential — the bearer token is required on every request, which a cross-origin
 * page cannot attach, and no CORS headers are ever sent, so a browser cannot read a
 * response either.
 */
internal class McpHttpRoute(
    private val store: McpServiceStore,
    private val templates: () -> List<AccessTemplate>,
    private val handler: McpEndpointHandler,
    private val downloadRoute: McpBackupDownloadRoute? = null,
    private val uploadRoute: McpBackupUploadRoute? = null,
) {

    suspend fun route(head: HttpRequestHead, body: HttpBodyReader): HttpReply {
        if (downloadRoute != null && head.path == McpBackupDownloadRoute.PATH) {
            return downloadRoute.route(head)
        }
        val segments = head.path.split('/').filter(String::isNotEmpty)
        if (uploadRoute != null &&
            segments.size == 4 &&
            segments[0] == MCP_ROOT &&
            segments[2] == BACKUPS_SEGMENT &&
            segments[3] == UPLOAD_SEGMENT
        ) {
            val service = store.serviceByPathSegment(segments[1])
                ?.takeIf { !it.disabled }
                ?: return notFound()
            val permission = if (authenticated(head, service.id)) {
                service.permission.resolve(templates())
            } else {
                null
            }
            return uploadRoute.route(
                head = head,
                servicePath = service.pathSegment,
                permission = permission,
                copyBodyTo = { out, len -> body.copyTo(out, len) },
            )
        }
        if (segments.size != 2 || segments[0] != MCP_ROOT) return notFound()
        if (head.method != "POST") {
            return HttpReply.Fixed(405, listOf("Allow" to "POST"))
        }
        val service = store.serviceByPathSegment(segments[1])
            ?.takeIf { !it.disabled }
            ?: return notFound()
        // Authentication runs on the head alone; only a verified bearer pulls the
        // body, at the full budget. Anything refused above leaves the read to the
        // connection's anonymous drain.
        if (!authenticated(head, service.id)) return unauthorized()
        val request = head.toRequest(body.read(HttpLimits.MAX_BODY_BYTES))
        val reply = handler.handle(
            McpEndpointCall(
                service = service,
                permission = service.permission.resolve(templates()),
                body = request.body.toString(Charsets.UTF_8),
                protocolVersionHeader = head.header(MCP_HEADER_PROTOCOL_VERSION),
                methodHeader = head.header(MCP_HEADER_METHOD),
                nameHeader = head.header(MCP_HEADER_NAME),
            ),
        )
        return reply.toHttpReply()
    }

    /** Constant-time bearer check against the service's sealed token; unreadable counts as no match. */
    private fun authenticated(head: HttpRequestHead, serviceId: String): Boolean {
        val header = head.header("Authorization") ?: return false
        if (!header.startsWith("Bearer ", ignoreCase = true)) return false
        val presented = header.substring(BEARER_PREFIX.length).trim()
        if (presented.isEmpty()) return false
        val expected = try {
            store.accessToken(serviceId)
        } catch (e: AccessSecretException) {
            // The token exists but the Keystore lost it; the service page reports that
            // through AccessTokenStatus, and no credential can match meanwhile.
            return false
        } ?: return false
        return MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
    }

    private fun notFound(): HttpReply.Fixed = HttpReply.Fixed(404)

    private fun unauthorized(): HttpReply.Fixed =
        HttpReply.Fixed(401, listOf("WWW-Authenticate" to "Bearer"))

    private companion object {
        const val MCP_ROOT = "mcp"
        const val BACKUPS_SEGMENT = "backups"
        const val UPLOAD_SEGMENT = "upload"
        const val BEARER_PREFIX = "Bearer "
    }
}

/**
 * The protocol handler's reply on the wire, shared by the MCP route and the
 * remote-access tools endpoints: a JSON body with its status, a bare 202 for
 * notifications, or the SSE stream a progress-tracked `tools/call` answers with.
 */
internal fun McpEndpointReply.toHttpReply(): HttpReply = when (this) {
    is McpEndpointReply.Json ->
        HttpReply.Fixed(status, JSON_HEADERS, body.toByteArray(Charsets.UTF_8))
    McpEndpointReply.Accepted -> HttpReply.Fixed(202)
    is McpEndpointReply.EventStream -> HttpReply.Stream(
        status,
        SSE_HEADERS,
        events.map { event -> sseEncode(event.data).toByteArray(Charsets.UTF_8) },
    )
}

/** `event: message` plus one `data:` line per payload line, per the SSE mapping. */
internal fun sseEncode(data: String): String = buildString {
    append("event: message\n")
    data.lineSequence().forEach { line -> append("data: ").append(line).append('\n') }
    append('\n')
}

private val JSON_HEADERS = listOf("Content-Type" to "application/json; charset=utf-8")
internal val SSE_HEADERS = listOf(
    "Content-Type" to "text/event-stream; charset=utf-8",
    "Cache-Control" to "no-cache",
)
