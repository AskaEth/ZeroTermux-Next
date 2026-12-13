package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessZone
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.mcp.McpProtocol
import dev.zerotermux.mcp.McpReply
import java.util.Base64
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JSON-RPC framing, header rules and method dispatch, with fakes underneath. */
class McpRequestHandlerTest {

    private val fullAccess = FakeData.caller(AccessPermission(fullAccess = true))

    private fun setup(
        environments: FakeEnvironmentOps = FakeEnvironmentOps(
            environments = listOf(FakeData.environment(1), FakeData.environment(2)),
        ),
        sessions: FakeSessionOps = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1))),
    ): Triple<McpRequestHandler, FakeEnvironmentOps, FakeSessionOps> {
        val backend = fakeBackend(environments = environments, sessions = sessions)
        return Triple(fakeHandler(backend), environments, sessions)
    }

    // -- discovery and legacy methods -------------------------------------------

    @Test
    fun discoverReturnsVersionsCapabilitiesAndIdentity() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "server/discover") as McpReply.Json
        assertEquals(200, reply.status)
        val result = reply.json().result()
        assertEquals("complete", result.getString("resultType"))
        assertEquals(McpProtocol.VERSION, result.getJSONArray("supportedVersions").getString(0))
        val serverInfo = result.getJSONObject("_meta")
            .getJSONObject("io.modelcontextprotocol/serverInfo")
        assertEquals("TestServer", serverInfo.getString("name"))
        assertEquals("9.9.9", serverInfo.getString("version"))
        assertTrue(result.has("capabilities"))
    }

    @Test
    fun initializeReturnsLegacyShapeWithoutHeaders() {
        val (handler, _, _) = setup()
        val reply = post(
            handler, fullAccess, "initialize",
            params = JSONObject().put("protocolVersion", "2025-11-25"),
            version = null, methodHeader = null,
        ) as McpReply.Json
        assertEquals(200, reply.status)
        val result = reply.json().result()
        assertEquals(McpProtocol.VERSION, result.getString("protocolVersion"))
        assertTrue(result.has("capabilities"))
        assertEquals("TestServer", result.getJSONObject("serverInfo").getString("name"))
    }

    @Test
    fun pingReturnsEmptyResult() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "ping", version = null, methodHeader = null) as McpReply.Json
        assertEquals(200, reply.status)
        assertEquals(0, reply.json().result().length())
    }

    @Test
    fun unknownMethodReturns404MethodNotFound() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "resources/list") as McpReply.Json
        assertEquals(404, reply.status)
        assertEquals(McpProtocol.METHOD_NOT_FOUND, reply.json().errorCode())
    }

    // -- body validation -----------------------------------------------------------

    @Test
    fun invalidJsonReturnsParseError() {
        val (handler, _, _) = setup()
        val reply = rawPost(handler, fullAccess, "this is not json") as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.PARSE_ERROR, reply.json().errorCode())
    }

    @Test
    fun batchRequestReturnsInvalidRequest() {
        val (handler, _, _) = setup()
        val body = """[{"jsonrpc":"2.0","id":1,"method":"ping"}]"""
        val reply = rawPost(handler, fullAccess, body) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.INVALID_REQUEST, reply.json().errorCode())
    }

    @Test
    fun missingJsonrpcVersionReturnsInvalidRequest() {
        val (handler, _, _) = setup()
        val reply = rawPost(handler, fullAccess, """{"id":1,"method":"ping"}""") as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.INVALID_REQUEST, reply.json().errorCode())
    }

    @Test
    fun notificationIsAcceptedWithoutResponse() {
        val (handler, _, _) = setup()
        val reply = post(
            handler, fullAccess, "notifications/cancelled",
            version = null, methodHeader = null, notification = true,
        )
        assertEquals(McpReply.Accepted, reply)
    }

    // -- header rules -----------------------------------------------------------------

    @Test
    fun missingProtocolVersionHeaderIsHeaderMismatch() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "server/discover", version = null) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.HEADER_MISMATCH, reply.json().errorCode())
    }

    @Test
    fun unsupportedProtocolVersionListsSupported() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "server/discover", version = "2025-11-25") as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.UNSUPPORTED_PROTOCOL_VERSION, reply.json().errorCode())
        val data = reply.json().error().getJSONObject("data")
        assertEquals(McpProtocol.VERSION, data.getJSONArray("supported").getString(0))
        assertEquals("2025-11-25", data.getString("requested"))
    }

    @Test
    fun methodHeaderMismatchIsHeaderMismatch() {
        val (handler, _, _) = setup()
        val reply = post(
            handler, fullAccess, "server/discover", methodHeader = "tools/list",
        ) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.HEADER_MISMATCH, reply.json().errorCode())
    }

    @Test
    fun missingMethodHeaderIsHeaderMismatch() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "server/discover", methodHeader = null) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.HEADER_MISMATCH, reply.json().errorCode())
    }

    @Test
    fun toolsCallRequiresNameHeader() {
        val (handler, _, _) = setup()
        val params = FakeData.callParams("environments/list")
        val reply = post(
            handler, fullAccess, "tools/call", params,
            methodHeader = "tools/call", nameHeader = null,
        ) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.HEADER_MISMATCH, reply.json().errorCode())
    }

    @Test
    fun toolsCallNameHeaderMismatchIsRejected() {
        val (handler, _, _) = setup()
        val params = FakeData.callParams("environments/list")
        val reply = post(
            handler, fullAccess, "tools/call", params,
            methodHeader = "tools/call", nameHeader = "environments/start",
        ) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.HEADER_MISMATCH, reply.json().errorCode())
    }

    @Test
    fun toolsCallBase64NameHeaderMatches() {
        val (handler, _, _) = setup()
        val encoded = "=?base64?" + Base64.getEncoder().encodeToString("environments/list".toByteArray()) + "?="
        val reply = post(
            handler, fullAccess, "tools/call", FakeData.callParams("environments/list"),
            methodHeader = "tools/call", nameHeader = encoded,
        ) as McpReply.Json
        assertEquals(200, reply.status)
        assertFalse(reply.json().result().getBoolean("isError"))
    }

    @Test
    fun metaProtocolVersionMismatchIsHeaderMismatch() {
        val (handler, _, _) = setup()
        val params = JSONObject()
            .put("_meta", JSONObject().put("io.modelcontextprotocol/protocolVersion", "1999-01-01"))
        val reply = post(handler, fullAccess, "tools/list", params) as McpReply.Json
        assertEquals(400, reply.status)
        assertEquals(McpProtocol.HEADER_MISMATCH, reply.json().errorCode())
    }

    // -- tools/list ---------------------------------------------------------------------

    @Test
    fun toolsListFiltersByZonePermission() {
        val (handler, _, _) = setup()
        val limited = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.ReadOnly)),
        )
        val reply = post(handler, limited, "tools/list") as McpReply.Json
        assertEquals(200, reply.status)
        val names = reply.json().result().getJSONArray("tools")
            .let { array -> (0 until array.length()).map { array.getJSONObject(it).getString("name") } }
        assertTrue("environments/list" in names)
        assertTrue("environments/details" in names)
        assertFalse("environments/start" in names)
        assertFalse("sessions/list" in names)
        assertFalse("settings/read" in names)
    }

    @Test
    fun toolsListRejectsCursor() {
        val (handler, _, _) = setup()
        val reply = post(handler, fullAccess, "tools/list", JSONObject().put("cursor", "abc")) as McpReply.Json
        assertEquals(200, reply.status)
        assertEquals(McpProtocol.INVALID_PARAMS, reply.json().errorCode())
    }

    // -- tools/call -----------------------------------------------------------------------

    @Test
    fun unknownToolIsInvalidParams() {
        val (handler, _, _) = setup()
        val reply = post(
            handler, fullAccess, "tools/call", FakeData.callParams("bogus/tool"),
            methodHeader = "tools/call", nameHeader = "bogus/tool",
        ) as McpReply.Json
        assertEquals(200, reply.status)
        assertEquals(McpProtocol.INVALID_PARAMS, reply.json().errorCode())
        assertTrue(reply.json().error().getString("message").contains("bogus/tool"))
    }

    @Test
    fun permissionDeniedIsToolErrorNotProtocolError() {
        val (handler, envOps, _) = setup()
        val readOnly = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.ReadOnly)),
        )
        val reply = post(
            handler, readOnly, "tools/call",
            FakeData.callParams("environments/start", JSONObject().put("environmentId", 1)),
            methodHeader = "tools/call", nameHeader = "environments/start",
        ) as McpReply.Json
        assertEquals(200, reply.status)
        val result = reply.json().result()
        assertTrue(result.getBoolean("isError"))
        val error = result.getJSONObject("structuredContent").getJSONObject("error")
        assertEquals("permission_denied", error.getString("kind"))
        // The denied call must never reach the backend.
        assertFalse(envOps.calls.any { it.startsWith("environments.start") })
    }

    @Test
    fun environmentsListReturnsStructuredContent() {
        val (handler, _, _) = setup()
        val reply = post(
            handler, fullAccess, "tools/call", FakeData.callParams("environments/list"),
            methodHeader = "tools/call", nameHeader = "environments/list",
        ) as McpReply.Json
        val result = reply.json().result()
        assertFalse(result.getBoolean("isError"))
        val environments = result.getJSONObject("structuredContent").getJSONArray("environments")
        assertEquals(2, environments.length())
        assertEquals(1L, environments.getJSONObject(0).getLong("id"))
    }

    @Test
    fun badToolArgumentsAreToolErrors() {
        val (handler, _, _) = setup()
        val args = JSONObject().put("environmentId", 1).put("path", "x").put("text", "a").put("base64", "Yg==")
        val reply = post(
            handler, fullAccess, "tools/call", FakeData.callParams("files/write", args),
            methodHeader = "tools/call", nameHeader = "files/write",
        ) as McpReply.Json
        val result = reply.json().result()
        assertTrue(result.getBoolean("isError"))
        val error = result.getJSONObject("structuredContent").getJSONObject("error")
        assertEquals("failed", error.getString("kind"))
        assertEquals("invalid-argument", error.getString("reason"))
    }

    @Test
    fun progressTokenProducesEventStream() = runBlocking {
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val (handler, _, _) = setup(sessions = sessions)
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.None,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "echo hi")
        val reply = post(
            handler, caller, "tools/call",
            FakeData.callParams("sessions/run-command", args, progressToken = "tok-1"),
            methodHeader = "tools/call", nameHeader = "sessions/run-command",
        )
        val stream = reply as McpReply.EventStream
        assertEquals(200, stream.status)
        val events = stream.events.toList()
        // two progress notifications (fraction, then heartbeat) + one response
        assertEquals(3, events.size)

        val first = JSONObject(events[0].data)
        assertEquals("notifications/progress", first.getString("method"))
        val firstParams = first.getJSONObject("params")
        assertEquals("tok-1", firstParams.get("progressToken"))
        assertEquals(0.5, firstParams.getDouble("progress"), 0.0001)
        assertEquals(1.0, firstParams.getDouble("total"), 0.0001)
        assertEquals("halfway", firstParams.getString("message"))

        val second = JSONObject(events[1].data)
        assertEquals("notifications/progress", second.getString("method"))
        val secondParams = second.getJSONObject("params")
        assertEquals("tok-1", secondParams.get("progressToken"))
        // fraction == null becomes an increasing heartbeat number, no total
        assertEquals(2.0, secondParams.getDouble("progress"), 0.0001)
        assertFalse(secondParams.has("total"))

        val last = JSONObject(events[2].data)
        assertTrue(last.has("result"))
        assertFalse(last.getJSONObject("result").getBoolean("isError"))
        assertEquals(1, last.getInt("id"))
        assertTrue(sessions.calls.any { it.startsWith("sessions.runCommand") })
    }
}
