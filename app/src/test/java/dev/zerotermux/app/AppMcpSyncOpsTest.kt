package dev.zerotermux.app

import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import dev.zerotermux.ssh.data.SshClientSession
import dev.zerotermux.ssh.data.SshFileStore
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.sync.data.AndroidSyncSecrets
import dev.zerotermux.sync.data.LocalSyncSettings
import dev.zerotermux.sync.data.SyncBaselineStore
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.sync.data.SyncSnapshotStore
import dev.zerotermux.terminal.TerminalSize
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
    private val secrets = AndroidSyncSecrets(FakePreferences(emptyMap()))
    private val sealer = object : PrivateKeySealer {
        override fun seal(plain: ByteArray) = plain.copyOf()
        override fun open(sealed: ByteArray) = sealed.copyOf()
    }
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
}
