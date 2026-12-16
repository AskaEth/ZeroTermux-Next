package dev.zerotermux.app

import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSyncConfigurePatch
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import dev.zerotermux.ssh.data.SshClientSession
import dev.zerotermux.ssh.data.SshConnector
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.sync.data.PreferencesSyncSecretStorage
import dev.zerotermux.sync.data.SyncBaselineStore
import dev.zerotermux.sync.data.SyncCipher
import dev.zerotermux.sync.data.SyncFileCodec
import dev.zerotermux.sync.data.SyncSecrets
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.sync.data.SyncSnapshotStore
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppMcpSyncOpsTest {
    @get:Rule val directory = TemporaryFolder()

    private val settings = LocalSyncSettings(FakePreferences(emptyMap()))
    private val sealer = object : PrivateKeySealer {
        override fun seal(plain: ByteArray) = plain.copyOf()
        override fun open(sealed: ByteArray) = sealed.copyOf()
    }
    private val secrets = AndroidSyncSecrets(
        PreferencesSyncSecretStorage(FakePreferences(emptyMap())),
        sealer,
    )
    private val keys = SshKeyStore(PreferencesKeyValueStorage(FakePreferences(emptyMap())), sealer)

    private fun service(
        scope: CoroutineScope,
        connect: suspend (SshConnectCallbacks, Long) -> SshClientSession = { _, _ ->
            error("no SFTP connect expected")
        },
    ): SyncService {
        val root = directory.root
        return SyncService(
            settings = settings,
            secrets = secrets,
            keyStore = keys,
            scope = scope,
            exportConfig = { SyncAppConfig() },
            importConfig = {},
            baselineStore = SyncBaselineStore(File(root, "baseline")),
            snapshotStore = SyncSnapshotStore(File(root, "snapshots")),
            connectSsh = { _, callbacks, timeout -> connect(callbacks, timeout) },
        )
    }

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    /**
     * [SyncService.init] collects the engine status forever on the scope it is given, and
     * runBlocking waits on every child of its own scope — a test that hands it `this`
     * without cancelling would wait on that collector forever.
     */
    private fun <T> runSyncTest(block: suspend CoroutineScope.() -> T): T =
        runBlocking {
            try {
                block()
            } finally {
                coroutineContext.cancelChildren()
            }
        }

    @Test
    fun `status before any configuration reports unconfigured`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        val status = ok(ops.status())

        assertFalse(status.configured)
        assertFalse(status.running)
        assertNull(status.outcome)
        assertNull(status.at)
        assertFalse(status.keysSkippedForPassphrase)
        assertNull(status.configuration)
    }

    @Test
    fun `status reports the configured target without secrets`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))
        settings.save(
            SyncConfiguration(
                method = SyncMethod.Sftp,
                address = "sync.example.com",
                username = "sync",
                directory = "zt-sync",
                port = 2222,
            ),
        )

        val status = ok(ops.status())

        assertTrue(status.configured)
        val configuration = status.configuration!!
        assertEquals("sftp", configuration.method)
        assertEquals("sync.example.com", configuration.address)
        assertEquals("sync", configuration.username)
        assertEquals("zt-sync", configuration.directory)
        assertEquals(2222, configuration.port)
    }

    @Test
    fun `status maps every sync method to its wire word`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        mapOf(
            SyncMethod.WebDav to "webdav",
            SyncMethod.Workers to "workers",
            SyncMethod.Sftp to "sftp",
        ).forEach { (method, word) ->
            settings.save(SyncConfiguration(method = method, address = "target.example.com"))
            assertEquals(word, ok(ops.status()).configuration?.method)
        }
    }

    @Test
    fun `status reports the last finished run's bookkeeping`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))
        settings.save(SyncConfiguration(SyncMethod.WebDav, "https://dav.example.com"))

        settings.recordSync(1_700_000_000_000, SyncOutcome.Synced)
        var status = ok(ops.status())
        assertEquals("synced", status.outcome)
        assertEquals(1_700_000_000_000L, status.at)
        assertFalse(status.keysSkippedForPassphrase)

        settings.recordSync(
            1_700_000_100_000,
            SyncOutcome.Failed(SyncFailure.Network),
            keysSkippedForPassphrase = true,
        )
        status = ok(ops.status())
        assertEquals("failed:Network", status.outcome)
        assertEquals(1_700_000_100_000L, status.at)
        assertTrue(status.keysSkippedForPassphrase)
    }

    @Test(timeout = 30_000)
    fun `status reports a run in flight`() = runSyncTest {
        settings.save(SyncConfiguration(SyncMethod.Sftp, "sync.example.com"))
        val service = service(this) { _, _ ->
            CompletableDeferred<SshClientSession>().await()
        }
        service.syncNow()
        service.status.first { it.running }

        val status = ok(AppMcpSyncOps(service).status())

        assertTrue(status.running)
        assertTrue(status.configured)
    }

    @Test
    fun `syncNow when unconfigured settles immediately`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        val status = ok(ops.syncNow())

        assertFalse(status.configured)
        assertFalse(status.running)
        assertNull(status.outcome)
    }

    @Test(timeout = 30_000)
    fun `syncNow when SFTP connect fails settles with failed outcome`() = runSyncTest {
        settings.save(SyncConfiguration(SyncMethod.Sftp, "sync.example.com"))
        val service = service(this) { _, _ ->
            throw SshConnectException(SshConnectException.Kind.Connect, "offline")
        }
        val status = ok(AppMcpSyncOps(service).syncNow())

        assertFalse(status.running)
        assertTrue(status.outcome?.startsWith("failed:") == true)
    }

    @Test(timeout = 30_000)
    fun `syncNow when SFTP asks for password parks and returns running status`() = runSyncTest {
        settings.save(SyncConfiguration(SyncMethod.Sftp, "sync.example.com"))
        val service = service(this) { callbacks, _ ->
            callbacks.password()
            CompletableDeferred<SshClientSession>().await()
        }
        val status = ok(AppMcpSyncOps(service).syncNow())

        assertTrue(status.running)
        assertTrue(status.configured)
    }

    @Test
    fun `settings before configuration reports unconfigured and unset secret flags`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        val result = ok(ops.settings())

        assertFalse(result.configured)
        assertNull(result.method)
        assertNull(result.address)
        assertNull(result.username)
        assertNull(result.directory)
        assertNull(result.port)
        assertNull(result.authMethod)
        assertNull(result.keyId)
        assertFalse(result.autoSync)
        assertFalse(result.keySyncEnabled)
        assertFalse(result.webdavPasswordSet)
        assertFalse(result.webdavPasswordUnreadable)
        assertFalse(result.workersTokenSet)
        assertFalse(result.workersTokenUnreadable)
    }

    @Test
    fun `configure seals secrets without exposing them and preserves omitted secrets`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        val saved = ok(
            ops.configure(
                McpSyncConfigurePatch(
                    method = "webdav",
                    address = "https://dav.example.com/zt",
                    username = "alice",
                    directory = "/sync",
                    autoSync = true,
                    webdavPassword = "super-secret-password",
                    webdavPasswordSet = true,
                ),
            ),
        )

        assertTrue(saved.configured)
        assertEquals("webdav", saved.method)
        assertEquals("https://dav.example.com/zt", saved.address)
        assertEquals("alice", saved.username)
        assertEquals("/sync", saved.directory)
        assertTrue(saved.autoSync)
        assertTrue(saved.webdavPasswordSet)
        assertEquals("super-secret-password", secrets.read(SyncSecrets.WEB_DAV_PASSWORD))

        // Omitting webdavPassword keeps the sealed password intact.
        val updated = ok(ops.configure(McpSyncConfigurePatch(directory = "/sync-v2")))
        assertEquals("/sync-v2", updated.directory)
        assertTrue(updated.webdavPasswordSet)
        assertEquals("super-secret-password", secrets.read(SyncSecrets.WEB_DAV_PASSWORD))

        // Passing "" clears the sealed password.
        val cleared = ok(ops.configure(McpSyncConfigurePatch(webdavPassword = "", webdavPasswordSet = true)))
        assertFalse(cleared.webdavPasswordSet)
        assertNull(secrets.read(SyncSecrets.WEB_DAV_PASSWORD))
    }

    @Test
    fun `configure validates URL, workers token, SFTP fields and passphrase length`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        fun assertInvalid(patch: McpSyncConfigurePatch) = runBlocking {
            val res = ops.configure(patch)
            val err = (res as? McpOpResult.Failed)?.error as? McpToolError.Failed
                ?: error("expected Failed, got $res")
            assertEquals(McpFailReason.InvalidArgument, err.reason)
        }

        assertInvalid(McpSyncConfigurePatch(method = "webdav", address = "http://dav.example.com"))
        assertInvalid(McpSyncConfigurePatch(method = "webdav", address = "https://u:p@dav.example.com"))
        assertInvalid(McpSyncConfigurePatch(method = "workers", address = "https://w.example.com"))
        assertInvalid(McpSyncConfigurePatch(method = "sftp", address = "bad host", username = "u"))
        assertInvalid(McpSyncConfigurePatch(method = "sftp", address = "sftp.example.com", username = "u", port = 70000))
        assertInvalid(McpSyncConfigurePatch(method = "sftp", address = "sftp.example.com", username = "u", authMethod = "key"))
        // Fewer than 8 characters (even 7 emoji code points) must be rejected.
        assertInvalid(McpSyncConfigurePatch(passphrase = "1234567", passphraseSet = true))
        assertInvalid(McpSyncConfigurePatch(passphrase = "\uD83D\uDD11".repeat(7), passphraseSet = true))
    }

    @Test
    fun `configure enables key sync when passphrase has at least 8 characters and no target yet`() = runSyncTest {
        val ops = AppMcpSyncOps(service(this))

        val res = ok(ops.configure(McpSyncConfigurePatch(passphrase = "correct-passphrase", passphraseSet = true)))

        assertTrue(res.keySyncEnabled)
        assertTrue(settings.keySyncEnabled.value)
    }

    @Test(timeout = 60_000)
    fun `configure returns NeedsAuth when passphrase fails verification against remote keys`() = runSyncTest {
        val remoteRoot = Files.createTempDirectory("mcp-sync-passphrase-test").toFile()
        val sealedKeys = SyncCipher.seal(SyncFileCodec.encodeKeys(emptyList()), "right-passphrase")
        File(remoteRoot, "keys.ztenc").writeBytes(sealedKeys)

        val server = SshServer.setUpDefaultServer().apply {
            port = 0
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            keyPairProvider = KeyPairProvider.wrap(pair)
            passwordAuthenticator = PasswordAuthenticator { _, _, _ -> true }
            subsystemFactories = listOf(SftpSubsystemFactory())
            fileSystemFactory = VirtualFileSystemFactory(remoteRoot.toPath())
            start()
        }
        try {
            val port = (server.boundAddresses.single() as InetSocketAddress).port
            val service = SyncService(
                settings = settings,
                secrets = secrets,
                keyStore = keys,
                scope = this,
                exportConfig = { SyncAppConfig() },
                importConfig = {},
                baselineStore = SyncBaselineStore(File(directory.root, "baseline")),
                snapshotStore = SyncSnapshotStore(File(directory.root, "snapshots")),
                connectSsh = { host, callbacks, _ -> SshConnector().connect(host, callbacks) },
            )
            val ops = AppMcpSyncOps(service)

            val authResponder = launch {
                service.authRequest.collectLatest { request ->
                    request?.flow?.state?.collect { state ->
                        when (state.step) {
                            AuthStep.HostKeyNew -> request.flow.trustHostKey()
                            AuthStep.Password -> request.flow.submitSecret("pw")
                            else -> Unit
                        }
                    }
                }
            }
            try {
                settings.save(
                    SyncConfiguration(
                        method = SyncMethod.Sftp,
                        address = "127.0.0.1",
                        username = "sync",
                        directory = "",
                        port = port,
                    ),
                )
                val wrong = ops.configure(
                    McpSyncConfigurePatch(passphrase = "wrong-passphrase", passphraseSet = true),
                )
                val err = (wrong as? McpOpResult.Failed)?.error as? McpToolError.Failed
                    ?: error("expected Failed, got $wrong")
                assertEquals(McpFailReason.NeedsAuth, err.reason)
                assertFalse(settings.keySyncEnabled.value)
            } finally {
                authResponder.cancel()
            }
        } finally {
            server.stop(true)
            remoteRoot.deleteRecursively()
        }
    }
}
