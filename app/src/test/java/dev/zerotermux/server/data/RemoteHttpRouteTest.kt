package dev.zerotermux.server.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.app.AppMcpEndpointHandler
import dev.zerotermux.mcp.McpProtocol
import dev.zerotermux.mcp.data.FakeData
import dev.zerotermux.mcp.data.FakeSessionOps
import dev.zerotermux.mcp.data.McpBackend
import dev.zerotermux.mcp.data.McpConfirmationGate
import dev.zerotermux.mcp.data.McpRequestHandler
import dev.zerotermux.mcp.data.fakeBackend
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEvents
import dev.zerotermux.remote.RemoteFitAvailability
import dev.zerotermux.remote.RemoteObserverEnd
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.RemoteTerminalSize
import dev.zerotermux.remote.data.PairingManager
import dev.zerotermux.remote.data.RemoteAssets
import dev.zerotermux.remote.data.RemoteRequestHandler
import dev.zerotermux.server.McpEndpointHandler
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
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

    private class FakeBackend(
        private val sessionList: List<RemoteSession> = emptyList(),
        private val observerById: Map<Long, RemoteTerminalObserver> = emptyMap(),
    ) : RemoteBackend {
        override fun sessions(): List<RemoteSession> = sessionList
        override fun attachTerminal(sessionId: Long): RemoteTerminalObserver? = observerById[sessionId]
    }

    private class FakeTerminalObserver(
        fitFlow: Flow<RemoteFitAvailability>? = null,
    ) : RemoteTerminalObserver {
        val closed = CountDownLatch(1)
        private val detached = CompletableDeferred<Unit>()
        val sizes = mutableListOf<Triple<RemoteTerminalSize, Boolean, Long?>>()
        val watching = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        override val fitAvailability: Flow<RemoteFitAvailability> = fitFlow ?: flow {
            try {
                emit(RemoteFitAvailability.Available(0L))
                watching.countDown()
                awaitCancellation()
            } finally {
                stopped.countDown()
            }
        }
        override val snapshot: ByteArray = ByteArray(0)
        override val snapshotComplete: Boolean = true
        override val output: Flow<ByteArray> = flow { detached.await() }
        override val exitStatus: StateFlow<Int?> = MutableStateFlow(null)
        override val endReason: StateFlow<RemoteObserverEnd?> = MutableStateFlow(null)
        override val sessionSize: StateFlow<RemoteTerminalSize?> = MutableStateFlow(null)
        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: RemoteTerminalSize, fit: Boolean, fitGeneration: Long?) {
            sizes.add(Triple(size, fit, fitGeneration))
        }

        override fun close() {
            detached.complete(Unit)
            closed.countDown()
        }
    }

    private fun newStore(): RemoteAccessStore =
        RemoteAccessStore(MemoryStorage(), AccessSealer(ReversingSealer()))

    private fun route(
        store: RemoteAccessStore = newStore(),
        mcpHandler: McpEndpointHandler = McpEndpointHandler { _ ->
            throw AssertionError("the tools endpoint was not expected to run")
        },
        events: RemoteEvents = RemoteEvents { emptyFlow() },
        backend: RemoteBackend = FakeBackend(),
        templateFlow: StateFlow<List<AccessTemplate>>? = null,
        downloadRoute: McpBackupDownloadRoute? = null,
        uploadRoute: McpBackupUploadRoute? = null,
    ): RemoteHttpRoute = RemoteHttpRoute(
        RemoteRequestHandler(
            store = store,
            pairing = PairingManager(store),
            backend = backend,
            templates = { templateFlow?.value ?: BuiltInAccessTemplate.entries.toList() },
            assets = RemoteAssets { null },
            templateFlow = templateFlow,
        ),
        mcpHandler,
        events,
        serviceName = { "Remote access" },
        downloadRoute = downloadRoute,
        uploadRoute = uploadRoute,
    )

    private fun realMcpHandler(backend: McpBackend = fakeBackend()): McpEndpointHandler =
        AppMcpEndpointHandler(McpRequestHandler(backend, "TestServer", "9.9.9"))

    private fun upgradeHead(origin: String?, credential: String? = null): HttpRequestHead = HttpRequestHead(
        method = "GET",
        target = "/api/terminal/10",
        path = "/api/terminal/10",
        version = "HTTP/1.1",
        headers = buildList {
            add("Host" to "192.168.1.5:8443")
            if (origin != null) add("Origin" to origin)
            if (credential != null) add("Authorization" to "Bearer $credential")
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

    private fun rpcBody(method: String, params: JSONObject): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", 1)
        .put("method", method)
        .put("params", params)
        .toString()

    private suspend fun postToolsSuspend(
        route: RemoteHttpRoute,
        endpoint: String,
        credential: String?,
        headers: List<Pair<String, String>> = emptyList(),
        params: JSONObject = JSONObject(),
    ): HttpReply = route.route(toolsHead(endpoint, credential, headers)) {
        rpcBody("tools/$endpoint", params).toByteArray(Charsets.UTF_8)
    }

    private fun postTools(
        route: RemoteHttpRoute,
        endpoint: String,
        credential: String?,
        headers: List<Pair<String, String>> = emptyList(),
        params: JSONObject = JSONObject(),
    ): HttpReply = runBlocking {
        postToolsSuspend(route, endpoint, credential, headers, params)
    }

    /** `POST /api/tools/call` for [name] with [arguments] as the tool's JSON object. */
    private suspend fun postToolCallSuspend(
        route: RemoteHttpRoute,
        name: String,
        arguments: JSONObject,
        credential: String?,
    ): HttpReply = postToolsSuspend(
        route,
        "call",
        credential,
        headers = listOf("Mcp-Name" to name),
        params = JSONObject().put("name", name).put("arguments", arguments),
    )

    /** A store with one paired browser and the remote access entry on [permission]. */
    private fun pairedStore(permission: AccessPermission): RemoteAccessStore {
        val store = newStore()
        store.addPairedBrowser("Test browser", "pair-credential")
        store.setPermission(ServicePermission.Custom(permission))
        return store
    }

    /** The `result` object of a `tools/call` JSON reply. */
    private fun toolCallResult(reply: HttpReply): JSONObject {
        assertTrue("expected a fixed reply, got $reply", reply is HttpReply.Fixed)
        val fixed = reply as HttpReply.Fixed
        assertEquals(200, fixed.status)
        return JSONObject(String(fixed.body!!, Charsets.UTF_8)).getJSONObject("result")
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
        val store = pairedStore(
            AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.Operate)),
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

    // -- tools/call: the confirmation gate ----------------------------------------------

    private fun sessionsPermission(): AccessPermission = AccessPermission(
        zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
        approval = AiApproval.Every,
    )

    @Test
    fun toolsCallWaitsOnTheConfirmationGateAsTheRemoteCaller() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val httpRoute = route(
            pairedStore(sessionsPermission()),
            realMcpHandler(fakeBackend(sessions = sessions, gate = gate)),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "rm -rf /tmp/x")

        val call = async {
            postToolCallSuspend(httpRoute, "sessions/run-command", args, "pair-credential")
        }
        val pending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        // The gate sees the remote access entry as the asking service, not an MCP one.
        assertEquals("remote-access", pending.serviceId)
        assertEquals("Remote access", pending.serviceName)
        assertEquals("rm -rf /tmp/x", pending.command)
        assertEquals(1L, pending.environmentId)

        gate.answer(pending.id, run = false)
        val result = toolCallResult(call.await())
        assertTrue(result.getBoolean("isError"))
        val error = result.getJSONObject("structuredContent").getJSONObject("error")
        assertEquals("user_denied", error.getString("kind"))
        assertFalse(sessions.calls.any { it.startsWith("sessions.runCommand") })
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun toolsCallApprovedCommandRunsUnderTheRemoteCaller() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val httpRoute = route(
            pairedStore(sessionsPermission()),
            realMcpHandler(fakeBackend(sessions = sessions, gate = gate)),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "apt upgrade")

        val call = async {
            postToolCallSuspend(httpRoute, "sessions/run-command", args, "pair-credential")
        }
        val pending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        gate.answer(pending.id, run = true)

        val result = toolCallResult(call.await())
        assertFalse(result.getBoolean("isError"))
        assertTrue(sessions.calls.any { it.startsWith("sessions.runCommand:7:apt upgrade") })
        assertEquals("remote-access", sessions.lastCommandSource?.serviceId)
        assertEquals("Remote access", sessions.lastCommandSource?.serviceName)
    }

    // -- /api/events ---------------------------------------------------------------------

    private fun eventsHead(credential: String?): HttpRequestHead = HttpRequestHead(
        method = "GET",
        target = "/api/events",
        path = "/api/events",
        version = "HTTP/1.1",
        headers = buildList {
            if (credential != null) add("Authorization" to "Bearer $credential")
        },
        contentLength = -1,
        chunked = false,
        expectContinue = false,
    )

    @Test
    fun eventsRequiresAPairedCredential() {
        val reply = runBlocking { route().route(eventsHead(credential = null)) { ByteArray(0) } }
        assertTrue(reply is HttpReply.Fixed)
        assertEquals(401, (reply as HttpReply.Fixed).status)
        assertTrue(String(reply.body!!, Charsets.UTF_8).contains("auth.required"))
    }

    @Test
    fun eventsStreamCarriesInvalidateMessages() = runBlocking {
        // A cold flow emits its set when the stream starts collecting — no subscription race.
        val httpRoute = route(
            store = pairedStore(AccessPermission()),
            events = RemoteEvents { flow { emit(setOf("environments", "sessions")) } },
        )

        val reply = httpRoute.route(eventsHead("pair-credential")) { ByteArray(0) }
        assertTrue("expected a stream reply, got $reply", reply is HttpReply.Stream)
        val stream = reply as HttpReply.Stream
        assertEquals(200, stream.status)
        assertTrue(
            stream.headers.any {
                it.first.equals("Content-Type", true) && it.second.startsWith("text/event-stream")
            },
        )

        val text = withTimeout(5_000) { String(stream.chunks.first(), Charsets.UTF_8) }
        assertTrue(text.startsWith("event: message\n"))
        val data = text.lineSequence()
            .first { it.startsWith("data: ") }
            .removePrefix("data: ")
        val event = JSONObject(data)
        assertEquals("invalidate", event.getString("type"))
        val domains = event.getJSONArray("domains")
        assertEquals(
            listOf("environments", "sessions"),
            (0 until domains.length()).map { domains.getString(it) },
        )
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

    @Test
    fun eventsStreamClosesWhenBrowserIsRemoved() = runBlocking {
        val store = newStore()
        val browser = store.addPairedBrowser("Test browser", "pair-credential")
        val httpRoute = route(
            store = store,
            events = RemoteEvents { flow { awaitCancellation() } },
        )

        val reply = httpRoute.route(eventsHead("pair-credential")) { ByteArray(0) }
        assertTrue(reply is HttpReply.Stream)
        val stream = reply as HttpReply.Stream

        val collector = launch(Dispatchers.Default) {
            stream.chunks.collect()
        }
        try {
            store.removePairedBrowser(browser.id)
            withTimeout(3_000) { collector.join() }
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun upgradedTerminalForwardsValidReportsUntilTheClientLeaves() = runBlocking {
        val store = pairedStore(
            AccessPermission(zones = mapOf(AccessZone.Sessions to AccessLevel.Operate)),
        )
        val observer = FakeTerminalObserver()
        val session = RemoteSession(10L, 1L, 1, "/", null, null, 0L, null, null)
        val route = route(store = store, backend = FakeBackend(listOf(session), mapOf(10L to observer)))
        val reply = route.route(upgradeHead("https://192.168.1.5:8443", "pair-credential")) { ByteArray(0) }
        assertTrue(reply is HttpReply.Upgrade)

        // Small, masked text frames, followed by EOF. The final valid report proves
        // that an out-of-range measurement does not terminate the session.
        val frames = java.io.ByteArrayOutputStream()
        fun report(columns: Number, rows: Number, extra: String = "") {
            val text = """{"type":"resize","columns":$columns,"rows":$rows$extra}""".toByteArray()
            val mask = byteArrayOf(3, 1, 4, 1)
            frames.write(0x81)
            frames.write(0x80 or text.size)
            frames.write(mask)
            text.forEachIndexed { i, b -> frames.write(b.toInt() xor mask[i % 4].toInt()) }
        }
        report(120, 42)
        report(0, 41)
        report(80, 1001)
        report(-1, 18)
        report(25.9, 18)
        report(4_294_967_297L, 41)
        report(99, 22, ",\"fit\":\"true\",\"generation\":0")
        report(98, 22, ",\"fit\":true")
        report(97, 22, ",\"fit\":true,\"generation\":null")
        report(96, 22, ",\"fit\":true,\"generation\":\"0\"")
        report(95, 22, ",\"fit\":true,\"generation\":true")
        report(94, 22, ",\"fit\":true,\"generation\":1.0")
        report(93, 22, ",\"fit\":true,\"generation\":1.5")
        report(92, 22, ",\"fit\":true,\"generation\":-1")
        report(91, 22, ",\"fit\":true,\"generation\":9007199254740992")
        report(90, 22, ",\"fit\":true,\"generation\":9223372036854775808")
        report(89, 22, ",\"fit\":false,\"generation\":0")
        report(88, 22, ",\"generation\":0")
        report(1, 1000, ",\"fit\":true,\"generation\":0")
        report(2, 999, ",\"fit\":true,\"generation\":2147483647")
        report(3, 998, ",\"fit\":true,\"generation\":2147483648")
        report(4, 997, ",\"fit\":true,\"generation\":9007199254740991")
        report(1000, 1)
        report(100, 30, ",\"fit\":false")
        val ws = WebSocketSession(frames.toByteArray().inputStream(), java.io.ByteArrayOutputStream())
        withTimeout(3_000) { (reply as HttpReply.Upgrade).session(ws) }
        assertEquals(
            listOf(
                Triple(RemoteTerminalSize(120, 42), false, null),
                Triple(RemoteTerminalSize(1, 1000), true, 0L),
                Triple(RemoteTerminalSize(2, 999), true, 2_147_483_647L),
                Triple(RemoteTerminalSize(3, 998), true, 2_147_483_648L),
                Triple(RemoteTerminalSize(4, 997), true, 9_007_199_254_740_991L),
                Triple(RemoteTerminalSize(1000, 1), false, null),
                Triple(RemoteTerminalSize(100, 30), false, null),
            ),
            observer.sizes,
        )
        assertEquals(0L, observer.closed.count)
    }

    @Test
    fun fitFramesCarryGenerationOnlyWhenAvailable() = runBlocking {
        val store = pairedStore(
            AccessPermission(zones = mapOf(AccessZone.Sessions to AccessLevel.Operate)),
        )
        val states = listOf(
            RemoteFitAvailability.Available(0L),
            RemoteFitAvailability.Unavailable,
            RemoteFitAvailability.Available(42L),
            RemoteFitAvailability.Available(9_007_199_254_740_991L),
        )
        val observer = FakeTerminalObserver(
            fitFlow = flow {
                states.forEach { emit(it) }
                awaitCancellation()
            },
        )
        val session = RemoteSession(10L, 1L, 1, "/", null, null, 0L, null, null)
        val httpRoute = route(store = store, backend = FakeBackend(listOf(session), mapOf(10L to observer)))
        val reply = httpRoute.route(upgradeHead("https://192.168.1.5:8443", "pair-credential")) { ByteArray(0) }
        assertTrue(reply is HttpReply.Upgrade)

        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut)
        val serverOut = PipedOutputStream()
        val clientIn = PipedInputStream(serverOut)
        val ws = WebSocketSession(
            serverIn,
            serverOut,
            onClose = {
                runCatching { clientOut.close() }
                runCatching { serverIn.close() }
                runCatching { serverOut.close() }
            },
        )
        val sessionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val sessionJob = sessionScope.launch { (reply as HttpReply.Upgrade).session(ws) }
        val fitFrames = mutableListOf<JSONObject>()
        try {
            withTimeout(3_000) {
                while (fitFrames.size < states.size) {
                    // A missing frame must time out even while the pipe is blocked in read().
                    val text = runInterruptible(Dispatchers.IO) { readServerTextFrame(clientIn) } ?: break
                    val json = JSONObject(text)
                    if (json.optString("type") == "fit") fitFrames += json
                }
            }
        } finally {
            runCatching { clientOut.close() }
            runCatching { clientIn.close() }
            runCatching { serverIn.close() }
            runCatching { serverOut.close() }
            sessionJob.cancel()
            sessionScope.cancel()
        }
        assertEquals(states.size, fitFrames.size)
        fun assertFitGeneration(expected: Long, frame: JSONObject) {
            assertTrue(frame.getBoolean("available"))
            val raw = frame.opt("generation")
            assertTrue("expected integer generation, got ${raw?.javaClass}", raw is Int || raw is Long)
            assertEquals(expected, (raw as Number).toLong())
        }
        assertFitGeneration(0L, fitFrames[0])
        assertFalse(fitFrames[1].getBoolean("available"))
        assertFalse(fitFrames[1].has("generation"))
        assertFitGeneration(42L, fitFrames[2])
        assertFitGeneration(9_007_199_254_740_991L, fitFrames[3])
    }

    private fun readServerTextFrame(input: java.io.InputStream): String? {
        while (true) {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) return null
            val opcode = first and 0x0F
            var length = second and 0x7F
            if (length == 126) {
                val b0 = input.read()
                val b1 = input.read()
                if (b0 < 0 || b1 < 0) return null
                length = (b0 shl 8) or b1
            }
            val payload = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val read = input.read(payload, offset, length - offset)
                if (read < 0) return null
                offset += read
            }
            if (opcode == 0x1) return String(payload, Charsets.UTF_8)
        }
    }

    @Test
    fun terminalSessionClosesWhenBrowserIsRemoved() = runBlocking {
        val store = newStore()
        val browser = store.addPairedBrowser("Test browser", "pair-credential")
        store.setPermission(
            ServicePermission.Custom(
                AccessPermission(zones = mapOf(AccessZone.Sessions to AccessLevel.Operate)),
            ),
        )
        val observer = FakeTerminalObserver()
        val session = RemoteSession(10L, 1L, 1, "/", null, null, 0L, null, null)
        val httpRoute = route(
            store = store,
            backend = FakeBackend(listOf(session), mapOf(10L to observer)),
        )

        val reply = httpRoute.route(upgradeHead("https://192.168.1.5:8443", "pair-credential")) {
            ByteArray(0)
        }
        assertTrue(reply is HttpReply.Upgrade)
        assertTerminalSessionCloses(reply as HttpReply.Upgrade, observer) {
            store.removePairedBrowser(browser.id)
        }
    }

    @Test
    fun terminalSessionClosesWhenPermissionTightens() = runBlocking {
        val store = pairedStore(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                environments = AccessScope.All,
            ),
        )
        val observer = FakeTerminalObserver()
        val session = RemoteSession(10L, 1L, 1, "/", null, null, 0L, null, null)
        val httpRoute = route(
            store = store,
            backend = FakeBackend(listOf(session), mapOf(10L to observer)),
        )

        val reply = httpRoute.route(upgradeHead("https://192.168.1.5:8443", "pair-credential")) {
            ByteArray(0)
        }
        assertTrue(reply is HttpReply.Upgrade)
        assertTerminalSessionCloses(reply as HttpReply.Upgrade, observer) {
            store.setPermission(
                ServicePermission.Custom(
                    AccessPermission(
                        zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                        environments = AccessScope.Selected(setOf(2L)),
                    ),
                ),
            )
        }
    }

    @Test
    fun terminalSessionClosesWhenTemplateTightens() = runBlocking {
        val templateId = "tpl-1"
        val templatesFlow = MutableStateFlow<List<AccessTemplate>>(
            listOf(
                UserAccessTemplate(
                    id = templateId,
                    name = "Full",
                    permission = AccessPermission(zones = mapOf(AccessZone.Sessions to AccessLevel.Operate)),
                ),
            ),
        )
        val store = newStore()
        store.addPairedBrowser("Test browser", "pair-credential")
        store.setPermission(ServicePermission.TemplateRef(templateId))
        val observer = FakeTerminalObserver()
        val session = RemoteSession(10L, 1L, 1, "/", null, null, 0L, null, null)
        val httpRoute = route(
            store = store,
            backend = FakeBackend(listOf(session), mapOf(10L to observer)),
            templateFlow = templatesFlow,
        )

        val reply = httpRoute.route(upgradeHead("https://192.168.1.5:8443", "pair-credential")) {
            ByteArray(0)
        }
        assertTrue(reply is HttpReply.Upgrade)
        assertTerminalSessionCloses(reply as HttpReply.Upgrade, observer) {
            templatesFlow.value = listOf(
                UserAccessTemplate(
                    id = templateId,
                    name = "ReadOnly",
                    permission = AccessPermission(zones = mapOf(AccessZone.Sessions to AccessLevel.ReadOnly)),
                ),
            )
        }
    }

    private suspend fun assertTerminalSessionCloses(
        upgrade: HttpReply.Upgrade,
        observer: FakeTerminalObserver,
        triggerRevoke: () -> Unit,
    ) {
        val (ws, closePipes) = newPipedWebSocket()
        // The session runs in its own scope: on a timeout runBlocking must not wait for a pipe read that never returns.
        val sessionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val sessionJob = sessionScope.launch {
            upgrade.session(ws)
        }
        try {
            assertTrue(observer.watching.await(3, TimeUnit.SECONDS))
            triggerRevoke()
            withTimeout(3_000) { sessionJob.join() }
            assertTrue(observer.closed.await(1, TimeUnit.SECONDS))
            assertEquals(0L, observer.stopped.count)
        } finally {
            closePipes()
            sessionJob.cancel()
            sessionScope.cancel()
        }
    }

    @Test
    fun backupDownloadAndUploadWorkForPairedBrowserWithManagePermission() = runBlocking {
        val rootDir = java.nio.file.Files.createTempDirectory("remote-backup-route").toFile()
        // Staging launches 30-minute expiration jobs; the upload ticket is never consumed, so in
        // runBlocking's own scope that job would keep the test running.
        val stagingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val exportStaging = McpBackupStaging(java.io.File(rootDir, "exports"), stagingScope)
            val uploadStaging = McpBackupStaging(java.io.File(rootDir, "uploads"), stagingScope)
            val store = newStore()
            store.addPairedBrowser("Browser", "pair-cred")
            store.setPermission(
                ServicePermission.Custom(AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.Manage))),
            )
            val httpRoute = route(
                store = store,
                downloadRoute = McpBackupDownloadRoute(exportStaging),
                uploadRoute = McpBackupUploadRoute(uploadStaging),
            )

            val file = exportStaging.createFile().apply { writeText("remote-export") }
            val entry = exportStaging.publish(file, "remote.tar.zst")
            val ticket = entry.token + McpBackupDownloadRoute.TICKET_SUFFIX
            val dlHead = HttpRequestHead(
                method = "GET",
                target = "${RemoteHttpRoute.BACKUP_DOWNLOAD_PATH}?ticket=$ticket",
                path = RemoteHttpRoute.BACKUP_DOWNLOAD_PATH,
                version = "HTTP/1.1",
                headers = listOf("Cookie" to "zt_remote=pair-cred"),
                contentLength = -1,
                chunked = false,
                expectContinue = false,
            )
            val dlReply = httpRoute.route(dlHead) { ByteArray(0) } as HttpReply.Stream
            val out = java.io.ByteArrayOutputStream()
            dlReply.chunks.collect { out.write(it) }
            dlReply.onComplete?.invoke(true)
            assertEquals("remote-export", out.toString(Charsets.UTF_8))

            val payload = "remote-upload".toByteArray(Charsets.UTF_8)
            val unauthHead = HttpRequestHead(
                method = "POST",
                target = RemoteHttpRoute.BACKUP_UPLOAD_PATH,
                path = RemoteHttpRoute.BACKUP_UPLOAD_PATH,
                version = "HTTP/1.1",
                headers = listOf("Content-Type" to "application/octet-stream"),
                contentLength = payload.size.toLong(),
                chunked = false,
                expectContinue = false,
            )
            assertEquals(401, (httpRoute.route(unauthHead) { payload } as HttpReply.Fixed).status)

            val uploadHead = HttpRequestHead(
                method = "POST",
                target = RemoteHttpRoute.BACKUP_UPLOAD_PATH,
                path = RemoteHttpRoute.BACKUP_UPLOAD_PATH,
                version = "HTTP/1.1",
                headers = listOf(
                    "Cookie" to "zt_remote=pair-cred",
                    "Content-Type" to "application/octet-stream",
                ),
                contentLength = payload.size.toLong(),
                chunked = false,
                expectContinue = false,
            )
            val upReply = httpRoute.route(uploadHead) { payload } as HttpReply.Fixed
            assertEquals(201, upReply.status)
            assertTrue(JSONObject(upReply.body!!.toString(Charsets.UTF_8)).getString("path").startsWith(McpBackupUploadRoute.PATH_PREFIX))
        } finally {
            stagingScope.cancel()
            rootDir.deleteRecursively()
        }
    }

    private fun newPipedWebSocket(): Pair<WebSocketSession, () -> Unit> {
        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut)
        val serverOut = PipedOutputStream()
        val clientIn = PipedInputStream(serverOut)
        val ws = WebSocketSession(
            serverIn,
            serverOut,
            onClose = {
                // A waiting JDK PipedInputStream.read() ignores closedByReader: the writing end must close too to wake the reader.
                runCatching { clientOut.close() }
                runCatching { serverIn.close() }
                runCatching { serverOut.close() }
            },
        )
        return ws to {
            runCatching { clientOut.close() }
            runCatching { clientIn.close() }
            runCatching { serverIn.close() }
            runCatching { serverOut.close() }
        }
    }
}
