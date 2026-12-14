package dev.zerotermux.server.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.app.AppMcpEndpointHandler
import dev.zerotermux.mcp.McpProtocol
import dev.zerotermux.mcp.data.McpRequestHandler
import dev.zerotermux.mcp.data.fakeBackend
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEnvironment
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.data.PairingManager
import dev.zerotermux.remote.data.RemoteAssets
import dev.zerotermux.remote.data.RemoteRequestHandler
import dev.zerotermux.server.McpEndpointHandler
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RemoteHttpRoute` over a real [RemoteRequestHandler] backed by empty fakes: the
 * terminal WebSocket upgrade's Origin gate is exercised end to end, and requests it
 * rejects never reach the handler's attach path. The `/api/tools/{list,call}` endpoints run
 * the real [McpRequestHandler] through the app's [AppMcpEndpointHandler] adapter, so
 * the tests see the same permission-filtered catalog an MCP client would.
 */
class RemoteHttpRouteTest {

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

    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private class FakeBackend : RemoteBackend {
        override fun environments(): List<RemoteEnvironment> = emptyList()
        override fun environment(id: Long): RemoteEnvironment? = null
        override suspend fun startEnvironment(id: Long) = Unit
        override fun stopEnvironment(id: Long) = Unit
        override fun sessions(): List<RemoteSession> = emptyList()
        override fun openSession(environmentId: Long): RemoteSession? = null
        override fun newSession(environmentId: Long): RemoteSession? = null
        override fun attachTerminal(sessionId: Long): RemoteTerminalObserver? = null
    }

    private fun newStore(): RemoteAccessStore =
        RemoteAccessStore(MemoryStorage(), AccessSealer(ReversingSealer()))

    private fun route(
        store: RemoteAccessStore = newStore(),
        mcpHandler: McpEndpointHandler = McpEndpointHandler { _ ->
            throw AssertionError("the tools endpoint was not expected to run")
        },
    ): RemoteHttpRoute = RemoteHttpRoute(
        RemoteRequestHandler(
            store = store,
            pairing = PairingManager(store),
            backend = FakeBackend(),
            templates = { BuiltInAccessTemplate.entries.toList() },
            assets = RemoteAssets { null },
        ),
        mcpHandler,
    )

    private fun realMcpHandler(): McpEndpointHandler =
        AppMcpEndpointHandler(McpRequestHandler(fakeBackend(), "TestServer", "9.9.9"))

    private fun upgradeHead(origin: String?): HttpRequestHead = HttpRequestHead(
        method = "GET",
        target = "/api/terminal/10",
        path = "/api/terminal/10",
        version = "HTTP/1.1",
        headers = buildList {
            add("Host" to "192.168.1.5:8443")
            if (origin != null) add("Origin" to origin)
            add("Upgrade" to "websocket")
            add("Connection" to "upgrade")
            add("Sec-WebSocket-Key" to "dGhlIHNhbXBsZSBub25jZQ==")
            add("Sec-WebSocket-Version" to "13")
        },
        contentLength = -1,
        chunked = false,
        expectContinue = false,
    )

    private fun reply(head: HttpRequestHead): HttpReply = runBlocking {
        route().route(head) { ByteArray(0) }
    }

    // -- /api/tools/* --------------------------------------------------------------

    /** `endpoint` is the path tail ("list"/"call"); the wire method is `tools/<endpoint>`. */
    private fun toolsHead(
        endpoint: String,
        credential: String?,
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpRequestHead {
        val method = "tools/$endpoint"
        return HttpRequestHead(
            method = "POST",
            target = "/api/tools/$endpoint",
            path = "/api/tools/$endpoint",
            version = "HTTP/1.1",
            headers = buildList {
                if (credential != null) add("Authorization" to "Bearer $credential")
                add("MCP-Protocol-Version" to McpProtocol.VERSION)
                add("Mcp-Method" to method)
                addAll(headers)
            },
            contentLength = -1,
            chunked = false,
            expectContinue = false,
        )
    }

    private fun rpcBody(method: String): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", 1)
        .put("method", method)
        .put("params", JSONObject())
        .toString()

    private fun postTools(
        route: RemoteHttpRoute,
        endpoint: String,
        credential: String?,
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpReply {
        val method = "tools/$endpoint"
        return runBlocking {
            route.route(toolsHead(endpoint, credential, headers)) {
                rpcBody(method).toByteArray(Charsets.UTF_8)
            }
        }
    }

    private fun toolNames(reply: HttpReply): List<String> {
        assertTrue("expected a fixed reply, got $reply", reply is HttpReply.Fixed)
        val fixed = reply as HttpReply.Fixed
        assertEquals(200, fixed.status)
        val tools = JSONObject(String(fixed.body!!, Charsets.UTF_8))
            .getJSONObject("result")
            .getJSONArray("tools")
        return (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
    }

    @Test
    fun toolsListRequiresAPairedCredential() {
        val reply = postTools(route(), "list", credential = null)
        assertTrue(reply is HttpReply.Fixed)
        assertEquals(401, (reply as HttpReply.Fixed).status)
        assertTrue(String(reply.body!!, Charsets.UTF_8).contains("auth.required"))
    }

    @Test
    fun toolsListReturnsTheCatalogFilteredByTheRemotePermission() {
        val store = newStore()
        store.addPairedBrowser("Test browser", "pair-credential")
        store.setPermission(
            ServicePermission.Custom(
                AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.Operate)),
            ),
        )

        val names = toolNames(
            postTools(route(store, realMcpHandler()), "list", credential = "pair-credential"),
        )
        assertTrue(names.contains("environments/list"))
        assertTrue(names.contains("environments/create"))
        // Manage-level tools and zones the permission leaves unavailable stay out.
        assertFalse(names.contains("environments/export"))
        assertFalse(names.contains("sessions/list"))
        assertFalse(names.contains("files/list"))
    }

    // -- the terminal upgrade ---------------------------------------------------------

    @Test
    fun matchingOriginReachesTheAttachDecision() {
        // Past the Origin gate the request hits attachTerminal, which answers 401
        // for the missing credential — proof the upgrade was not refused here.
        val fixed = reply(upgradeHead("https://192.168.1.5:8443"))
        assertTrue(fixed is HttpReply.Fixed)
        assertEquals(401, (fixed as HttpReply.Fixed).status)
    }

    @Test
    fun foreignOriginGets403() {
        val fixed = reply(upgradeHead("https://evil.example"))
        assertTrue(fixed is HttpReply.Fixed)
        assertEquals(403, (fixed as HttpReply.Fixed).status)
    }

    @Test
    fun missingOriginGets403() {
        val fixed = reply(upgradeHead(origin = null))
        assertTrue(fixed is HttpReply.Fixed)
        assertEquals(403, (fixed as HttpReply.Fixed).status)
    }

    @Test
    fun originMustMatchHostIncludingPort() {
        // Same host without the port is a different origin and must not pass.
        val fixed = reply(upgradeHead("https://192.168.1.5"))
        assertTrue(fixed is HttpReply.Fixed)
        assertEquals(403, (fixed as HttpReply.Fixed).status)
    }
}
