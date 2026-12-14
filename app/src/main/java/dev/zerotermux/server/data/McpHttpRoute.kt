package dev.zerotermux.server.data

import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.data.AccessSecretException
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.resolve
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
) {

    suspend fun route(head: HttpRequestHead, body: HttpBodyReader): HttpReply {
        val segments = head.path.split('/').filter(String::isNotEmpty)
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
                protocolVersionHeader = head.header(HEADER_PROTOCOL_VERSION),
                methodHeader = head.header(HEADER_METHOD),
                nameHeader = head.header(HEADER_NAME),
            ),
        )
        return toReply(reply)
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

    private fun toReply(reply: McpEndpointReply): HttpReply = when (reply) {
        is McpEndpointReply.Json ->
            HttpReply.Fixed(reply.status, JSON_HEADERS, reply.body.toByteArray(Charsets.UTF_8))
        McpEndpointReply.Accepted -> HttpReply.Fixed(202)
        is McpEndpointReply.EventStream -> HttpReply.Stream(
            reply.status,
            SSE_HEADERS,
            reply.events.map { event -> sseEncode(event.data).toByteArray(Charsets.UTF_8) },
        )
    }

    /** `event: message` plus one `data:` line per payload line, per the SSE mapping. */
    private fun sseEncode(data: String): String = buildString {
        append("event: message\n")
        data.lineSequence().forEach { line -> append("data: ").append(line).append('\n') }
        append('\n')
    }

    private fun notFound(): HttpReply.Fixed = HttpReply.Fixed(404)

    private fun unauthorized(): HttpReply.Fixed =
        HttpReply.Fixed(401, listOf("WWW-Authenticate" to "Bearer"))

    private companion object {
        const val MCP_ROOT = "mcp"
        const val BEARER_PREFIX = "Bearer "

        /** Mirrors `McpProtocol.HEADER_*`; server cannot import the mcp package yet. */
        const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
        const val HEADER_METHOD = "Mcp-Method"
        const val HEADER_NAME = "Mcp-Name"

        val JSON_HEADERS = listOf("Content-Type" to "application/json; charset=utf-8")
        val SSE_HEADERS = listOf(
            "Content-Type" to "text/event-stream; charset=utf-8",
            "Cache-Control" to "no-cache",
        )
    }
}
