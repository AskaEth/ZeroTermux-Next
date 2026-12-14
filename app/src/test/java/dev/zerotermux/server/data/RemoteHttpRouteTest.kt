package dev.zerotermux.server.data

import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.data.AccessSealer
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEnvironment
import dev.zerotermux.remote.RemoteSession
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.data.PairingManager
import dev.zerotermux.remote.data.RemoteAssets
import dev.zerotermux.remote.data.RemoteRequestHandler
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RemoteHttpRoute` over a real [RemoteRequestHandler] backed by empty fakes: the
 * terminal WebSocket upgrade's Origin gate is exercised end to end, and requests it
 * rejects never reach the handler's attach path.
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

    private fun route(): RemoteHttpRoute {
        val store = RemoteAccessStore(MemoryStorage(), AccessSealer(ReversingSealer()))
        return RemoteHttpRoute(
            RemoteRequestHandler(
                store = store,
                pairing = PairingManager(store),
                backend = FakeBackend(),
                templates = { BuiltInAccessTemplate.entries.toList() },
                assets = RemoteAssets { null },
            ),
        )
    }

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
