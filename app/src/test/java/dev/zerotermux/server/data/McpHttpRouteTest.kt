package dev.zerotermux.server.data

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.app.AppMcpEndpointHandler
import dev.zerotermux.mcp.McpProtocol
import dev.zerotermux.mcp.data.McpRequestHandler
import dev.zerotermux.mcp.data.fakeBackend
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The MCP route end to end minus the socket: `McpHttpRoute` authentication and path
 * rules, then the app's [AppMcpEndpointHandler] adapter into the real
 * [McpRequestHandler] over a fake backend, and the reply mapped back to HTTP.
 */
class McpHttpRouteTest {

    private class MemoryStorage : KeyValueStorage {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    /** Reverses the bytes so a stored value is visibly not the secret it seals. */
    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private fun newStore(): McpServiceStore =
        McpServiceStore(MemoryStorage(), AccessSealer(ReversingSealer()))

    private fun route(store: McpServiceStore): McpHttpRoute =
        McpHttpRoute(
            store = store,
            templates = { emptyList() },
            handler = AppMcpEndpointHandler(
                McpRequestHandler(fakeBackend(), "TestServer", "9.9.9"),
            ),
        )

    private fun head(
        segment: String,
        token: String?,
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpRequestHead = HttpRequestHead(
        method = "POST",
        target = "/mcp/$segment",
        path = "/mcp/$segment",
        version = "HTTP/1.1",
        headers = buildList {
            if (token != null) add("Authorization" to "Bearer $token")
            add("Content-Type" to "application/json")
            addAll(headers)
        },
        contentLength = -1,
        chunked = false,
        expectContinue = false,
    )

    private fun post(
        route: McpHttpRoute,
        segment: String,
        token: String?,
        body: String,
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpReply = runBlocking {
        route.route(head(segment, token, headers)) { body.toByteArray(Charsets.UTF_8) }
    }

    private fun json(reply: HttpReply): JSONObject {
        assertTrue("expected a fixed reply, got $reply", reply is HttpReply.Fixed)
        val fixed = reply as HttpReply.Fixed
        assertEquals(200, fixed.status)
        return JSONObject(String(fixed.body!!, Charsets.UTF_8))
    }

    @Test
    fun initializeAnswersWithServerInfo() {
        val store = newStore()
        val service = store.addService(
            "claude",
            ServicePermission.Custom(AccessPermission(fullAccess = true)),
        )
        val token = store.accessToken(service.id)!!

        val reply = json(
            post(
                route(store),
                service.pathSegment,
                token,
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""",
            ),
        )
        val result = reply.getJSONObject("result")
        assertEquals(McpProtocol.VERSION, result.getString("protocolVersion"))
        assertEquals("TestServer", result.getJSONObject("serverInfo").getString("name"))
    }

    @Test
    fun toolsListAnswersWithTheCatalog() {
        val store = newStore()
        val service = store.addService(
            "claude",
            ServicePermission.Custom(AccessPermission(fullAccess = true)),
        )
        val token = store.accessToken(service.id)!!

        val reply = json(
            post(
                route(store),
                service.pathSegment,
                token,
                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                headers = listOf(
                    "MCP-Protocol-Version" to McpProtocol.VERSION,
                    "Mcp-Method" to "tools/list",
                ),
            ),
        )
        val tools = reply.getJSONObject("result").getJSONArray("tools")
        assertTrue("tools/list returned no tools", tools.length() > 0)
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertTrue(names.contains("environments/list"))
    }

    @Test
    fun missingTokenIsUnauthorized() {
        val store = newStore()
        val service = store.addService(
            "claude",
            ServicePermission.Custom(AccessPermission(fullAccess = true)),
        )

        val reply = post(
            route(store),
            service.pathSegment,
            token = null,
            body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""",
        )
        assertTrue(reply is HttpReply.Fixed)
        assertEquals(401, (reply as HttpReply.Fixed).status)
    }

    @Test
    fun rejectedRequestNeverReadsTheBody() {
        val store = newStore()
        val service = store.addService(
            "claude",
            ServicePermission.Custom(AccessPermission(fullAccess = true)),
        )

        var bodyReads = 0
        val reply = runBlocking {
            route(store).route(head(service.pathSegment, token = null)) {
                bodyReads++
                "{}".toByteArray(Charsets.UTF_8)
            }
        }
        assertTrue(reply is HttpReply.Fixed)
        assertEquals(401, (reply as HttpReply.Fixed).status)
        assertEquals("an unauthenticated request must not pull its body", 0, bodyReads)
    }

    @Test
    fun unknownSegmentIsNotFound() {
        val store = newStore()
        val reply = post(
            route(store),
            "no-such-segment",
            token = "whatever",
            body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""",
        )
        assertTrue(reply is HttpReply.Fixed)
        assertEquals(404, (reply as HttpReply.Fixed).status)
    }

    @Test
    fun notificationIsAccepted() {
        val store = newStore()
        val service = store.addService(
            "claude",
            ServicePermission.Custom(AccessPermission(fullAccess = true)),
        )
        val token = store.accessToken(service.id)!!

        val reply = post(
            route(store),
            service.pathSegment,
            token,
            """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""",
        )
        assertTrue(reply is HttpReply.Fixed)
        assertEquals(202, (reply as HttpReply.Fixed).status)
    }
}
