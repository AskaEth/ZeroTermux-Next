package dev.zerotermux.remote.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEnvironment
import dev.zerotermux.remote.RemoteErrorKind
import dev.zerotermux.remote.RemoteRequest
import dev.zerotermux.remote.RemoteResponse
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteObserverEnd
import dev.zerotermux.remote.RemoteTerminalAttach
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.RemoteTerminalSize
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteRequestHandlerTest {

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
        val environments = mutableListOf<RemoteEnvironment>()
        val sessions = mutableListOf<RemoteSession>()
        val started = mutableListOf<Long>()
        val stopped = mutableListOf<Long>()
        var attachObserver: RemoteTerminalObserver? = null
        var openSessionResult: RemoteSession? = null
        var newSessionResult: RemoteSession? = null

        override fun environments(): List<RemoteEnvironment> = environments.toList()
        override fun environment(id: Long): RemoteEnvironment? =
            environments.firstOrNull { it.id == id }
        override suspend fun startEnvironment(id: Long) {
            started += id
        }
        override fun stopEnvironment(id: Long) {
            stopped += id
        }
        override fun sessions(): List<RemoteSession> = sessions.toList()
        override fun openSession(environmentId: Long): RemoteSession? =
            openSessionResult?.takeIf { it.environmentId == environmentId }
                ?: sessions.firstOrNull { it.environmentId == environmentId }
        override fun newSession(environmentId: Long): RemoteSession? =
            newSessionResult?.takeIf { it.environmentId == environmentId }
        override fun attachTerminal(sessionId: Long): RemoteTerminalObserver? =
            attachObserver?.takeIf { sessions.any { it.id == sessionId } }
    }

    private class FakeObserver : RemoteTerminalObserver {
        override val snapshot: ByteArray = byteArrayOf(1, 2, 3)
        override val snapshotComplete: Boolean = true
        override val output: Flow<ByteArray> = emptyFlow()
        override val exitStatus: StateFlow<Int?> = MutableStateFlow(null)
        override val endReason: StateFlow<RemoteObserverEnd?> = MutableStateFlow(null)
        override val sessionSize: StateFlow<RemoteTerminalSize?> = MutableStateFlow(null)
        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: RemoteTerminalSize) = Unit
        override fun close() = Unit
    }

    private lateinit var store: RemoteAccessStore
    private lateinit var pairing: PairingManager
    private lateinit var backend: FakeBackend
    private var now = 1_000_000L

    @Before
    fun setUp() {
        store = RemoteAccessStore(MemoryStorage(), AccessSealer(ReversingSealer()))
        pairing = PairingManager(store, now = { now })
        backend = FakeBackend()
        backend.environments.addAll(listOf(environment(1), environment(2)))
        backend.sessions += session(10, environmentId = 1)
    }

    private fun defaultAssets(): RemoteAssets {
        val files = mapOf("remote/index.html" to "<!doctype html><html><body>web-ui</body></html>".toByteArray())
        return RemoteAssets { path -> files[path]?.inputStream() }
    }

    private fun handler(
        templates: List<AccessTemplate> = BuiltInAccessTemplate.entries.toList(),
        assets: RemoteAssets = defaultAssets(),
    ) = RemoteRequestHandler(
        store = store,
        pairing = pairing,
        backend = backend,
        templates = { templates },
        assets = assets,
        now = { now },
    )

    private fun environment(id: Long) = RemoteEnvironment(
        id = id,
        name = "env$id",
        distribution = "Debian",
        runtime = "PRoot",
        status = "Running",
        storage = "1 GB",
        startedAt = null,
        lastUsedAt = null,
        failure = null,
        install = null,
        filesReady = true,
    )

    private fun session(id: Long, environmentId: Long) = RemoteSession(
        id = id,
        environmentId = environmentId,
        number = 1,
        directory = "/",
        title = null,
        lastCommand = null,
        lastActiveAt = 0L,
        runningProgram = null,
        exitCode = null,
    )

    private fun request(
        method: String,
        path: String,
        credential: String? = null,
        userAgent: String? = null,
        body: String? = null,
    ) = RemoteRequest(
        method = method,
        path = path,
        credential = credential,
        userAgent = userAgent,
        body = body,
    )

    private fun errorKind(response: RemoteResponse): String =
        JSONObject(response.body!!).getJSONObject("error").getString("kind")

    /** Pairs a browser through the real flow and returns its credential. */
    private suspend fun pairBrowser(handler: RemoteRequestHandler, code: String? = null): String {
        val offer = pairing.start()
        val response = handler.handle(
            request(
                "POST",
                "/api/pairing",
                body = """{"code":"${code ?: offer.code}"}""",
            ),
        )
        assertEquals(200, response.status)
        return JSONObject(response.body!!).getString("credential")
    }

    // --- pairing page and endpoint --------------------------------------------

    @Test
    fun rootServesWebIndexFromAssets() = kotlinx.coroutines.runBlocking {
        val response = handler().handle(request("GET", "/"))
        assertEquals(200, response.status)
        assertEquals("text/html; charset=utf-8", response.contentType)
        assertTrue(response.body!!.contains("web-ui"))
    }

    @Test
    fun unpairedApiRequestsGet401() = kotlinx.coroutines.runBlocking {
        val response = handler().handle(request("GET", "/api/environments"))
        assertEquals(401, response.status)
        assertEquals(RemoteErrorKind.AUTH_REQUIRED, errorKind(response))
    }

    @Test
    fun pairingIssuesCredentialAndCookie() = kotlinx.coroutines.runBlocking {
        val h = handler()
        val offer = pairing.start()
        val response = h.handle(
            request(
                "POST",
                "/api/pairing",
                userAgent = "Mozilla/5.0 (Linux; Android 14) Chrome/120.0",
                body = """{"code":"${offer.code}"}""",
            ),
        )
        assertEquals(200, response.status)
        val body = JSONObject(response.body!!)
        val credential = body.getString("credential")
        assertEquals("Chrome on Android", body.getJSONObject("browser").getString("name"))
        val cookie = response.headers.single { it.first == "Set-Cookie" }.second
        assertTrue(cookie.startsWith("zt_remote=$credential"))
        assertTrue(cookie.contains("HttpOnly") && cookie.contains("Secure"))
        // The credential now authenticates.
        val authed = h.handle(request("GET", "/api/environments", credential = credential))
        assertEquals(200, authed.status)
    }

    @Test
    fun wrongPairingCodeReportsAttemptsLeft() = kotlinx.coroutines.runBlocking {
        val h = handler()
        val offer = pairing.start()
        val wrong = if (offer.code == "000000") "111111" else "000000"
        val response = h.handle(
            request("POST", "/api/pairing", body = """{"code":"$wrong"}"""),
        )
        assertEquals(400, response.status)
        assertEquals(RemoteErrorKind.PAIRING_WRONG_CODE, errorKind(response))
        assertEquals(
            4,
            JSONObject(response.body!!).getJSONObject("error").getInt("attemptsLeft"),
        )
    }

    @Test
    fun pairedBrowserCannotPairAgain() = kotlinx.coroutines.runBlocking {
        val h = handler()
        val credential = pairBrowser(h)
        val response = h.handle(
            request("POST", "/api/pairing", credential = credential, body = """{"code":"000000"}"""),
        )
        assertEquals(409, response.status)
        assertEquals(RemoteErrorKind.PAIRING_ALREADY_PAIRED, errorKind(response))
    }

    @Test
    fun malformedPairingBodyIsRejected() = kotlinx.coroutines.runBlocking {
        val response = handler().handle(
            request("POST", "/api/pairing", body = "not json"),
        )
        assertEquals(400, response.status)
        assertEquals(RemoteErrorKind.MALFORMED, errorKind(response))
    }

    // --- environments -----------------------------------------------------------

    @Test
    fun environmentListRequiresAuthAndReturnsScopedItems() = kotlinx.coroutines.runBlocking {
        val h = handler()
        store.addPairedBrowser("Test", "cred")
        val response = h.handle(request("GET", "/api/environments", credential = "cred"))
        assertEquals(200, response.status)
        val environments = JSONObject(response.body!!).getJSONArray("environments")
        assertEquals(2, environments.length())
        assertEquals("env1", environments.getJSONObject(0).getString("name"))
    }

    @Test
    fun environmentListFiltersByScope() = kotlinx.coroutines.runBlocking {
        store.setPermission(
            ServicePermission.Custom(
                AccessPermission(
                    zones = mapOf(AccessZone.Environments to AccessLevel.ReadOnly),
                    environments = AccessScope.Selected(setOf(2L)),
                    approval = AiApproval.ReadOnly,
                ),
            ),
        )
        store.addPairedBrowser("Test", "cred")
        val response = handler().handle(request("GET", "/api/environments", credential = "cred"))
        val environments = JSONObject(response.body!!).getJSONArray("environments")
        assertEquals(1, environments.length())
        assertEquals(2L, environments.getJSONObject(0).getLong("id"))
        // The out-of-scope detail is denied, not found.
        val detail = handler().handle(request("GET", "/api/environments/1", credential = "cred"))
        assertEquals(403, detail.status)
        assertEquals(RemoteErrorKind.PERMISSION_DENIED, errorKind(detail))
    }

    @Test
    fun readOnlyTemplateDeniesStart() = kotlinx.coroutines.runBlocking {
        store.addPairedBrowser("Test", "cred")
        val response = handler().handle(
            request("POST", "/api/environments/1/start", credential = "cred"),
        )
        assertEquals(403, response.status)
        assertTrue(backend.started.isEmpty())
    }

    @Test
    fun operateTemplateStartsAndStops() = kotlinx.coroutines.runBlocking {
        store.setPermission(
            ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
        )
        store.addPairedBrowser("Test", "cred")
        val h = handler()
        val start = h.handle(request("POST", "/api/environments/1/start", credential = "cred"))
        assertEquals(200, start.status)
        assertEquals(listOf(1L), backend.started)
        val stop = h.handle(request("POST", "/api/environments/1/stop", credential = "cred"))
        assertEquals(200, stop.status)
        assertEquals(listOf(1L), backend.stopped)
        // Missing environment is a 404 after permission passes.
        val missing = h.handle(request("POST", "/api/environments/99/start", credential = "cred"))
        assertEquals(404, missing.status)
    }

    @Test
    fun environmentDetailAndUnknownRoutes() = kotlinx.coroutines.runBlocking {
        store.addPairedBrowser("Test", "cred")
        val h = handler()
        val detail = h.handle(request("GET", "/api/environments/2", credential = "cred"))
        assertEquals(200, detail.status)
        assertEquals("env2", JSONObject(detail.body!!).getString("name"))
        val missing = h.handle(request("GET", "/api/environments/99", credential = "cred"))
        assertEquals(404, missing.status)
        assertEquals(RemoteErrorKind.NOT_FOUND, errorKind(missing))
        val nonsense = h.handle(request("GET", "/api/nope", credential = "cred"))
        assertEquals(404, nonsense.status)
        val wrongMethod = h.handle(request("DELETE", "/api/environments", credential = "cred"))
        assertEquals(405, wrongMethod.status)
        assertEquals(RemoteErrorKind.METHOD_NOT_ALLOWED, errorKind(wrongMethod))
    }

    // --- sessions ----------------------------------------------------------------

    @Test
    fun sessionListAndDetail() = kotlinx.coroutines.runBlocking {
        store.addPairedBrowser("Test", "cred")
        val h = handler()
        val list = h.handle(request("GET", "/api/sessions", credential = "cred"))
        assertEquals(200, list.status)
        val sessions = JSONObject(list.body!!).getJSONArray("sessions")
        assertEquals(1, sessions.length())
        assertEquals(10L, sessions.getJSONObject(0).getLong("id"))
        val detail = h.handle(request("GET", "/api/sessions/10", credential = "cred"))
        assertEquals(200, detail.status)
        val missing = h.handle(request("GET", "/api/sessions/99", credential = "cred"))
        assertEquals(404, missing.status)
    }

    @Test
    fun openSessionReturnsSessionOrNotRunning() = kotlinx.coroutines.runBlocking {
        store.setPermission(
            ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
        )
        store.addPairedBrowser("Test", "cred")
        val h = handler()
        val opened = h.handle(
            request(
                "POST",
                "/api/sessions",
                credential = "cred",
                body = """{"environmentId":1,"new":false}""",
            ),
        )
        assertEquals(200, opened.status)
        assertEquals(10L, JSONObject(opened.body!!).getJSONObject("session").getLong("id"))
        // Environment 2 has files but no session plumbing in the fake.
        val unavailable = h.handle(
            request(
                "POST",
                "/api/sessions",
                credential = "cred",
                body = """{"environmentId":2,"new":true}""",
            ),
        )
        assertEquals(409, unavailable.status)
        assertEquals(RemoteErrorKind.ENVIRONMENT_NOT_RUNNING, errorKind(unavailable))
        // "new" always creates rather than reusing the current session.
        backend.newSessionResult = session(11, environmentId = 1)
        val created = h.handle(
            request(
                "POST",
                "/api/sessions",
                credential = "cred",
                body = """{"environmentId":1,"new":true}""",
            ),
        )
        assertEquals(200, created.status)
        assertEquals(11L, JSONObject(created.body!!).getJSONObject("session").getLong("id"))
        val malformed = h.handle(
            request("POST", "/api/sessions", credential = "cred", body = """{"new":true}"""),
        )
        assertEquals(400, malformed.status)
        assertEquals(RemoteErrorKind.MALFORMED, errorKind(malformed))
    }

    // --- terminal attach ---------------------------------------------------------

    @Test
    fun terminalAttachChecksAuthPermissionAndSession() {
        val h = handler()
        // No credential.
        assertEquals(
            RemoteTerminalAttach.Unauthenticated,
            h.attachTerminal(request("GET", "/api/terminal/10")),
        )
        store.addPairedBrowser("Test", "cred")
        // Default ReadOnly template: Sessions is ReadOnly, attach needs Operate.
        assertEquals(
            RemoteTerminalAttach.PermissionDenied,
            h.attachTerminal(request("GET", "/api/terminal/10", credential = "cred")),
        )
        store.setPermission(
            ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id),
        )
        // Session does not exist.
        assertEquals(
            RemoteTerminalAttach.NotFound,
            h.attachTerminal(request("GET", "/api/terminal/99", credential = "cred")),
        )
        // Backend has no live observer.
        assertEquals(
            RemoteTerminalAttach.Unavailable,
            h.attachTerminal(request("GET", "/api/terminal/10", credential = "cred")),
        )
        backend.attachObserver = FakeObserver()
        val attached = h.attachTerminal(request("GET", "/api/terminal/10", credential = "cred"))
        assertTrue(attached is RemoteTerminalAttach.Attached)
    }

    @Test
    fun terminalGetIsMethodNotAllowed() = kotlinx.coroutines.runBlocking {
        store.addPairedBrowser("Test", "cred")
        val response = handler().handle(request("GET", "/api/terminal/10", credential = "cred"))
        assertEquals(405, response.status)
        assertEquals(RemoteErrorKind.METHOD_NOT_ALLOWED, errorKind(response))
    }

    @Test
    fun assetsHandlerServesStaticFilesAndKeepsApiSeparate() = kotlinx.coroutines.runBlocking {
        val files = mapOf(
            "remote/index.html" to "<html>web-app</html>".toByteArray(),
            "remote/assets/app.js" to "export default 1;".toByteArray(),
        )
        val assets = RemoteAssets { path -> files[path]?.inputStream() }
        val h = handler(assets = assets)

        val root = h.handle(request("GET", "/"))
        assertEquals(200, root.status)
        assertEquals("text/html; charset=utf-8", root.contentType)
        assertEquals("<html>web-app</html>", root.body)

        val js = h.handle(request("GET", "/assets/app.js"))
        assertEquals(200, js.status)
        assertEquals("application/javascript; charset=utf-8", js.contentType)

        val missing = h.handle(request("GET", "/assets/missing.js"))
        assertEquals(404, missing.status)

        // /api/* must still go through auth/API routing, never RemoteAssets.
        val apiResp = h.handle(request("GET", "/api/environments"))
        assertEquals(401, apiResp.status)
        assertEquals(RemoteErrorKind.AUTH_REQUIRED, errorKind(apiResp))
    }

    @Test
    fun assetReadFailureReturns500WithInternalErrorKind() = kotlinx.coroutines.runBlocking {
        val brokenAssets = RemoteAssets { throw java.io.IOException("disk read error") }
        val resp = handler(assets = brokenAssets).handle(request("GET", "/index.html"))
        assertEquals(500, resp.status)
        assertEquals(RemoteErrorKind.INTERNAL_ERROR, errorKind(resp))
    }
}
