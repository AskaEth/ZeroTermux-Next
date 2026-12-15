package dev.zerotermux.sync.data

import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.ssh.AuthStep
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshKeyType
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
import dev.zerotermux.terminal.TerminalSize
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncServiceTest {
    @get:Rule val directory = TemporaryFolder()

    private val settings = LocalSyncSettings(FakePreferences(emptyMap()))
    private val sealer = object : PrivateKeySealer {
        override fun seal(plain: ByteArray) = plain.copyOf()
        override fun open(sealed: ByteArray) = sealed.copyOf()
    }
    private val keys = SshKeyStore(PreferencesKeyValueStorage(FakePreferences(emptyMap())), sealer)
    private val config = SyncConfiguration(SyncMethod.Sftp, "sync.example.com", directory = "sync")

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

    @Test(timeout = 30_000)
    fun `closing SFTP login cancels the run and allows another run`() = runSyncTest {
        settings.save(config)
        val service = service(this) { callbacks, _ ->
            callbacks.password()
            error("the password prompt should be canceled")
        }
        repeat(2) {
            service.syncNow()
            val request = service.authRequest.filterNotNull().first()
            request.flow.state.first { it.step == AuthStep.Password }
            assertTrue(service.status.value.running)
            service.clearAuthRequest()
            val completed = service.status.first { !it.running && it.outcome == SyncOutcome.Canceled }
            assertFalse(completed.running)
            assertNull(service.authRequest.value)
        }
    }

    @Test(timeout = 30_000)
    fun `failed SFTP setup disconnects the session in manual and automatic sync`() = runSyncTest {
        val key = keys.generateKey("sync test", SshKeyType.EcdsaP384, passphrase = null)
        settings.save(
            config.copy(
                authentication = SshAuthentication(SshAuthMethod.Key, key.id),
                hostKey = HostKey("ecdsa-sha2-nistp384", "test-pinned-host-key"),
            ),
        )
        settings.setAutoSyncEnabled(true)
        val sessions = mutableListOf<FailingSession>()
        val timeouts = mutableListOf<Long>()
        val automaticConnection = CompletableDeferred<Unit>()
        val service = service(this) { _, timeout ->
            timeouts.add(timeout)
            FailingSession().also {
                sessions.add(it)
                if (sessions.size == 2) automaticConnection.complete(Unit)
            }
        }
        service.syncNow()
        service.status.first { it.outcome != null }
        assertEquals(SyncOutcome.Failed(SyncFailure.Remote), service.status.value.outcome)
        assertEquals(1, sessions.single().disconnects)

        service.onForegrounded()
        automaticConnection.await()
        service.status.first { !it.running }
        assertEquals(SyncOutcome.Failed(SyncFailure.Remote), service.status.value.outcome)
        assertEquals(listOf(1, 1), sessions.map { it.disconnects })
        assertEquals(listOf(0L, 15_000L), timeouts)
    }

    private fun service(
        scope: CoroutineScope,
        connect: suspend (SshConnectCallbacks, Long) -> SshClientSession,
    ): SyncService {
        val root = directory.root
        return SyncService(
            settings = settings,
            secrets = AndroidSyncSecrets(FakePreferences(emptyMap())),
            keyStore = keys,
            scope = scope,
            exportConfig = { SyncAppConfig(sshHostsJson = """[{"id":"host"}]""") },
            importConfig = {},
            baselineStore = SyncBaselineStore(File(root, "baseline")),
            snapshotStore = SyncSnapshotStore(File(root, "snapshots")),
            connectSsh = { _, callbacks, timeout -> connect(callbacks, timeout) },
        )
    }

    private class FailingSession : SshClientSession {
        var disconnects = 0
            private set
        override val disconnected = emptyFlow<Throwable?>()
        override suspend fun openTerminal(size: TerminalSize) = error("unexpected shell")
        override suspend fun readOsRelease() = error("unexpected os-release")
        override suspend fun openSftp(): SshFileStore =
            throw SshConnectException(SshConnectException.Kind.Session, "SFTP subsystem refused")
        override suspend fun disconnect() {
            disconnects++
        }
    }
}
