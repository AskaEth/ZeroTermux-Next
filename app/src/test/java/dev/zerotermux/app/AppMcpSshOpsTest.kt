package dev.zerotermux.app

import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSshHostDraft
import dev.zerotermux.mcp.McpSshKeyDraft
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import dev.zerotermux.ssh.data.SshClientSession
import dev.zerotermux.ssh.data.SshFileStore
import dev.zerotermux.ssh.data.SshHostStore
import dev.zerotermux.ssh.data.SshKeyFixtures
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AppMcpSshOpsTest {

    private class MemoryStorage(initial: Map<String, String> = emptyMap()) : KeyValueStorage {
        private val values = initial.toMutableMap()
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
        hostStorage: KeyValueStorage = MemoryStorage(),
        keyStorage: KeyValueStorage = MemoryStorage(),
    ) {
        val hostStore = SshHostStore(hostStorage, MemoryStorage())
        val keyStore = SshKeyStore(keyStorage, MemorySealer())
        val sessions = SshSessionHost(startService = {}, connect = connect)
        val ops = AppMcpSshOps(
            sessions = sessions,
            hostStore = hostStore,
            keyStore = keyStore,
        )

        fun addHost(host: SshHost = host()) {
            hostStore.update { it + host }
        }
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
        f.addHost(
            host().copy(
                system = RemoteSystem("ubuntu", "Ubuntu 24.04"),
                lastConnectedAt = 1234,
            ),
        )

        val hosts = ok(f.ops.listHosts())

        assertEquals(listOf("h1"), hosts.map { it.id })
        val real = hosts.single()
        assertEquals("build", real.name)
        assertEquals("build.example.com", real.address)
        assertEquals("ci", real.username)
        assertEquals(2222, real.port)
        assertEquals("password", real.authMethod)
        assertNull(real.keyId)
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
        f.addHost()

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
        f.addHost()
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
        f.addHost()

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
            f.addHost()
            assertReason(failed(f.ops.connect("h1")), McpFailReason.NeedsAuth)
        }
    }

    @Test
    fun `connect maps an unreachable host to unavailable`() = runBlocking {
        val f = Fixture(connect = { _, _ ->
            throw SshConnectException(SshConnectException.Kind.Connect, "refused")
        })
        f.addHost()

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
        f.addHost()

        try {
            f.ops.connect("h1")
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
        }
    }

    @Test
    fun `saveHost creates and updates hosts with password or key authentication`() = runBlocking {
        val f = Fixture()
        val key = f.keyStore.generateKey("deploy", SshKeyType.Ed25519, null)

        val created = ok(
            f.ops.saveHost(
                McpSshHostDraft(
                    name = "",
                    address = "prod.example.com",
                    username = "deploy",
                    port = 2222,
                    authMethod = "key",
                    keyId = key.id,
                ),
            ),
        )
        assertEquals("prod.example.com", created.name)
        assertEquals("key", created.authMethod)
        assertEquals(key.id, created.keyId)

        // Switching to password keeps hostKey/system when address and port stay the same.
        f.hostStore.update { list ->
            list.map {
                if (it.id == created.id) {
                    it.copy(
                        system = RemoteSystem("debian", "Debian 12"),
                        hostKey = HostKey("ssh-ed25519", "SHA256:abc"),
                    )
                } else {
                    it
                }
            }
        }
        f.sessions.rememberPassword(created.id, "pw")

        val updated = ok(
            f.ops.saveHost(
                McpSshHostDraft(
                    id = created.id,
                    name = "Prod",
                    address = "prod.example.com",
                    username = "deploy",
                    port = 2222,
                    authMethod = "password",
                ),
            ),
        )
        assertEquals("Prod", updated.name)
        assertEquals("password", updated.authMethod)
        assertNull(updated.keyId)
        assertEquals("Debian 12", updated.systemPrettyName)

        // Switching to key auth forgets any remembered password.
        ok(
            f.ops.saveHost(
                McpSshHostDraft(
                    id = created.id,
                    name = "Prod",
                    address = "prod.example.com",
                    username = "deploy",
                    port = 2222,
                    authMethod = "key",
                    keyId = key.id,
                ),
            ),
        )
        assertNull(f.sessions.rememberedPassword(created.id))
    }

    @Test
    fun `saveHost rejects duplicate endpoints, unknown ids and invalid keys`() = runBlocking {
        val f = Fixture()
        f.addHost(host("h1"))

        assertTrue(
            failed(
                f.ops.saveHost(
                    McpSshHostDraft(id = "missing", address = "a.example.com", username = "u", port = 22),
                ),
            ) is McpToolError.NotFound,
        )

        assertReason(
            failed(
                f.ops.saveHost(
                    McpSshHostDraft(address = "BUILD.EXAMPLE.COM", username = "ci", port = 2222),
                ),
            ),
            McpFailReason.InvalidArgument,
        )

        assertReason(
            failed(
                f.ops.saveHost(
                    McpSshHostDraft(
                        address = "other.example.com",
                        username = "ci",
                        port = 22,
                        authMethod = "key",
                        keyId = "no-such-key",
                    ),
                ),
            ),
            McpFailReason.InvalidArgument,
        )
    }

    @Test
    fun `deleteHost removes host, closes live sessions and forgets cached password`() = runBlocking {
        val f = Fixture()
        f.addHost(host("h1"))
        f.sessions.rememberPassword("h1", "secret")
        val session = ok(f.ops.connect("h1"))

        ok(f.ops.deleteHost("h1"))

        assertTrue(f.hostStore.hosts.value.isEmpty())
        assertTrue(f.sessions.records.value.none { it.id == session.sessionKey })
        assertNull(f.sessions.rememberedPassword("h1"))
        assertTrue(failed(f.ops.deleteHost("h1")) is McpToolError.NotFound)
    }

    @Test
    fun `saveKey generates, imports and renames keys without exposing private material`() = runBlocking {
        val f = Fixture()
        val generated = ok(f.ops.saveKey(McpSshKeyDraft(name = "Laptop", type = "ed25519")))
        assertEquals("Laptop", generated.name)
        assertEquals("ed25519", generated.type)
        assertEquals("generated", generated.origin)
        assertFalse(generated.hasPassphrase)
        assertTrue(generated.publicKey.startsWith("ssh-ed25519 "))
        assertTrue(generated.fingerprint.startsWith("SHA256:"))

        val renamed = ok(f.ops.saveKey(McpSshKeyDraft(id = generated.id, name = "Workstation")))
        assertEquals(generated.id, renamed.id)
        assertEquals("Workstation", renamed.name)

        val fixtures = SshKeyFixtures.generate()
        val importedPem = fixtures.privatePem.getValue("id_ed25519").toString(Charsets.UTF_8)
        val imported = ok(f.ops.saveKey(McpSshKeyDraft(name = "Imported", privateKey = importedPem)))
        assertEquals("imported", imported.origin)
        assertEquals("ed25519", imported.type)

        val encryptedPem = fixtures.privatePem.getValue("id_ed25519_enc").toString(Charsets.UTF_8)
        assertReason(
            failed(f.ops.saveKey(McpSshKeyDraft(name = "BadPass", privateKey = encryptedPem, passphrase = "wrong"))),
            McpFailReason.InvalidArgument,
        )
        val importedEnc = ok(
            f.ops.saveKey(
                McpSshKeyDraft(
                    name = "Encrypted",
                    privateKey = encryptedPem,
                    passphrase = SshKeyFixtures.PASSPHRASE,
                ),
            ),
        )
        assertTrue(importedEnc.hasPassphrase)
    }

    @Test
    fun `listKeys reports host usage and deleteKey clears host references`() = runBlocking {
        val f = Fixture()
        val key = ok(f.ops.saveKey(McpSshKeyDraft(name = "Deploy")))
        val savedHost = ok(
            f.ops.saveHost(
                McpSshHostDraft(
                    name = "App",
                    address = "app.example.com",
                    username = "deploy",
                    port = 22,
                    authMethod = "key",
                    keyId = key.id,
                ),
            ),
        )

        val listed = ok(f.ops.listKeys()).single()
        assertEquals(listOf(savedHost.id), listed.usedBy)

        ok(f.ops.deleteKey(key.id))

        assertTrue(ok(f.ops.listKeys()).isEmpty())
        val hostAfter = f.hostStore.hosts.value.single { it.id == savedHost.id }
        assertEquals(SshAuthMethod.Key, hostAfter.authentication.method)
        assertNull(hostAfter.authentication.keyId)
        assertTrue(failed(f.ops.deleteKey(key.id)) is McpToolError.NotFound)
    }

    @Test
    fun `unreadable stores fail instead of treating corrupt data as empty`() = runBlocking {
        val f = Fixture(
            hostStorage = MemoryStorage(mapOf("hosts" to "{not-json")),
            keyStorage = MemoryStorage(mapOf("keys" to "{not-json")),
        )
        assertReason(failed(f.ops.listHosts()), McpFailReason.Unavailable)
        assertReason(
            failed(f.ops.saveHost(McpSshHostDraft(address = "a.example.com", username = "u"))),
            McpFailReason.Unavailable,
        )
        assertReason(failed(f.ops.listKeys()), McpFailReason.Unavailable)
        assertReason(failed(f.ops.saveKey(McpSshKeyDraft(name = "k"))), McpFailReason.Unavailable)
    }
}
