package dev.zerotermux.app

import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import dev.zerotermux.ssh.data.SshClientSession
import dev.zerotermux.ssh.data.SshFileStore
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.SshSessionHost
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AppMcpSshOpsTest {

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }

    /** A [SshClientSession] whose channel opens instantly; drops are never triggered. */
    private open class FakeSession : SshClientSession {
        private val dropped = MutableSharedFlow<Throwable?>(replay = 1, extraBufferCapacity = 8)
        override val disconnected: Flow<Throwable?> = dropped

        override suspend fun openTerminal(size: TerminalSize): TerminalTransport = FakeTransport()
        override suspend fun readOsRelease(): RemoteSystem? = null
        override suspend fun openSftp(): SshFileStore = throw UnsupportedOperationException()
        override suspend fun disconnect() = Unit
    }

    private class FakeTransport : TerminalTransport {
        private val _exitStatus = MutableStateFlow<Int?>(null)
        override val exitStatus: StateFlow<Int?> = _exitStatus
        private val _output = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
        override val output: Flow<ByteArray> = _output

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: TerminalSize) = Unit
        override fun close() = Unit
    }

    /** The ops under test plus the fakes its collaborators call. */
    private inner class Fixture(
        connect: suspend (SshHost, SshConnectCallbacks) -> SshClientSession =
            { _, _ -> FakeSession() },
    ) {
        val realHosts = mutableListOf<SshHost>()
        val sessions = SshSessionHost(startService = {}, connect = connect)
        val ops = AppMcpSshOps(
            sessions = sessions,
            realHosts = { realHosts.toList() },
            keyStore = { SshKeyStore(MemoryStorage(), MemorySealer()) },
        )
    }

    private fun host(id: String = "h1") = SshHost(
        id = id,
        name = "build",
        address = "build.example.com",
        username = "ci",
        port = 2222,
    )

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    private fun failed(result: McpOpResult<*>): McpToolError =
        (result as? McpOpResult.Failed)?.error ?: error("expected Failed, got $result")

    private fun assertReason(error: McpToolError, reason: McpFailReason) {
        assertTrue("expected Failed, got $error", error is McpToolError.Failed)
        assertEquals(reason, (error as McpToolError.Failed).reason)
    }

    @Test
    fun `listHosts returns the real hosts`() = runBlocking {
        val f = Fixture()
        f.realHosts += host().copy(
            system = RemoteSystem("ubuntu", "Ubuntu 24.04"),
            lastConnectedAt = 1234,
        )

        val hosts = ok(f.ops.listHosts())

        assertEquals(listOf("h1"), hosts.map { it.id })
        val real = hosts.single()
        assertEquals("build", real.name)
        assertEquals("build.example.com", real.address)
        assertEquals("ci", real.username)
        assertEquals(2222, real.port)
        assertEquals("Ubuntu 24.04", real.systemPrettyName)
        assertEquals(1234L, real.lastConnectedAt)
    }

    @Test
    fun `connect on an unknown host is not found`() = runBlocking {
        val f = Fixture()
        assertTrue(failed(f.ops.connect("missing")) is McpToolError.NotFound)
    }

    @Test
    fun `connect on a real host opens a session on the shared session host`() = runBlocking {
        val f = Fixture()
        f.realHosts += host()

        val session = ok(f.ops.connect("h1"))

        assertEquals("h1", session.hostId)
        assertEquals("connected", session.connection)
        val record = f.sessions.records.value.single { it.id == session.sessionKey }
        assertEquals("h1", record.hostId)
        assertEquals(1, record.number)
    }

    @Test
    fun `connect answers the silent handshake with the remembered password`() = runBlocking {
        val seen = CopyOnWriteArrayList<String?>()
        val f = Fixture(connect = { _, callbacks ->
            seen += callbacks.password()
            FakeSession()
        })
        f.realHosts += host()
        f.sessions.rememberPassword("h1", "s3cret")

        ok(f.ops.connect("h1"))
        ok(f.ops.connect("h1"))

        assertEquals(listOf<String?>("s3cret", "s3cret"), seen)
    }

    @Test
    fun `connect without a remembered password offers none`() = runBlocking {
        val seen = CopyOnWriteArrayList<String?>()
        val f = Fixture(connect = { _, callbacks ->
            seen += callbacks.password()
            FakeSession()
        })
        f.realHosts += host()

        ok(f.ops.connect("h1"))

        assertEquals(listOf<String?>(null), seen)
    }

    @Test
    fun `connect maps sign-in walls to needs-auth`() = runBlocking {
        listOf(
            SshConnectException.Kind.AuthFailed,
            SshConnectException.Kind.HostKeyRefused,
        ).forEach { kind ->
            val f = Fixture(connect = { _, _ -> throw SshConnectException(kind, "no") })
            f.realHosts += host()
            assertReason(failed(f.ops.connect("h1")), McpFailReason.NeedsAuth)
        }
    }

    @Test
    fun `connect maps an unreachable host to unavailable`() = runBlocking {
        val f = Fixture(connect = { _, _ ->
            throw SshConnectException(SshConnectException.Kind.Connect, "refused")
        })
        f.realHosts += host()

        assertReason(failed(f.ops.connect("h1")), McpFailReason.Unavailable)
    }

    /**
     * A failure outside [SshConnectException] is a bug or a cancellation, not a tool
     * error: it propagates so the dispatcher reports it instead of folding it into a
     * client-visible "unknown".
     */
    @Test
    fun `connect lets unexpected failures propagate`() = runBlocking {
        val f = Fixture(connect = { _, _ -> throw IllegalStateException("boom") })
        f.realHosts += host()

        try {
            f.ops.connect("h1")
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
        }
    }
}
