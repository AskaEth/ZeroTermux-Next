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
import dev.zerotermux.ssh.data.SshDirectoryEntry
import dev.zerotermux.ssh.data.SshFileAttributes
import dev.zerotermux.ssh.data.SshFileStore
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.sync.SyncAppConfig
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.SyncOutcome
import dev.zerotermux.terminal.TerminalSize
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    @Test(timeout = 30_000)
    fun `withLocalWriteLock serializes sync application against concurrent local writes`() = runSyncTest {
        val key = keys.generateKey("sync test", SshKeyType.EcdsaP384, passphrase = null)
        settings.save(
            config.copy(
                authentication = SshAuthentication(SshAuthMethod.Key, key.id),
                hostKey = HostKey("ecdsa-sha2-nistp384", "test-pinned-host-key"),
            ),
        )
        val remoteStore = FakeSshFileStore().apply {
            files["/home/sync/config.json"] = SyncFileCodec.encodeConfig(
                SyncAppConfig(sshHostsJson = """[{"id":"remote-host"}]"""),
            )
        }
        val writeLock = Mutex()
        val importEntered = CompletableDeferred<Unit>()
        val releaseImport = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val root = directory.root
        val service = SyncService(
            settings = settings,
            secrets = AndroidSyncSecrets(FakePreferences(emptyMap())),
            keyStore = keys,
            scope = this,
            exportConfig = { SyncAppConfig() },
            importConfig = {
                events.add("import-start")
                importEntered.complete(Unit)
                releaseImport.await()
                events.add("import-end")
            },
            baselineStore = SyncBaselineStore(File(root, "baseline")),
            snapshotStore = SyncSnapshotStore(File(root, "snapshots")),
            connectSsh = { _, _, _ -> WorkingSession(remoteStore) },
            withLocalWriteLock = { block -> writeLock.withLock { block() } },
        )

        service.syncNow()
        service.plan.filterNotNull().first()
        service.confirmPlan()
        importEntered.await()

        val concurrentWriteDone = CompletableDeferred<Unit>()
        launch {
            writeLock.withLock {
                events.add("concurrent-write")
            }
            concurrentWriteDone.complete(Unit)
        }
        // Let the concurrent writer attempt to acquire writeLock while importConfig is suspended.
        kotlinx.coroutines.yield()
        assertEquals(listOf("import-start"), events)

        releaseImport.complete(Unit)
        concurrentWriteDone.await()
        service.status.first { !it.running && it.outcome == SyncOutcome.Synced }
        assertEquals(listOf("import-start", "import-end", "concurrent-write"), events)
    }

    @Test(timeout = 30_000)
    fun `onForegrounded skips the automatic sync while a backup holds the gate`() = runSyncTest {
        val key = keys.generateKey("sync test", SshKeyType.EcdsaP384, passphrase = null)
        settings.save(
            config.copy(
                authentication = SshAuthentication(SshAuthMethod.Key, key.id),
                hostKey = HostKey("ecdsa-sha2-nistp384", "test-pinned-host-key"),
            ),
        )
        settings.setAutoSyncEnabled(true)
        val connections = AtomicInteger(0)
        val service = service(this) { _, _ ->
            connections.incrementAndGet()
            WorkingSession(FakeSshFileStore())
        }

        // The same holds FullBackupController takes for a whole export or import run.
        SyncBackupGate.holdForBackup()
        try {
            service.onForegrounded()
            // The skipped check returns without opening the destination; give the launched
            // coroutine every chance to run before asserting it stayed out.
            delay(300)
            assertEquals(0, connections.get())
            assertFalse(service.status.value.running)
        } finally {
            SyncBackupGate.releaseBackup()
        }

        // The next return to the foreground asks again and the run goes through.
        service.onForegrounded()
        service.status.first { !it.running && it.outcome != null }
        assertEquals(1, connections.get())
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

    private class WorkingSession(
        private val fileStore: SshFileStore,
    ) : SshClientSession {
        override val disconnected = emptyFlow<Throwable?>()
        override suspend fun openTerminal(size: TerminalSize) = error("unexpected shell")
        override suspend fun readOsRelease() = error("unexpected os-release")
        override suspend fun openSftp(): SshFileStore = fileStore
        override suspend fun disconnect() = Unit
    }

    private class FakeSshFileStore : SshFileStore {
        val files = linkedMapOf<String, ByteArray>()
        override val renameReplacesExisting: Boolean = true

        override suspend fun stat(path: String): Long? = files[path]?.size?.toLong()

        override suspend fun read(path: String, maxBytes: Long): ByteArray? = files[path]?.copyOf()

        override suspend fun write(path: String, data: ByteArray) {
            files[path] = data.copyOf()
        }

        override suspend fun makeDirectories(path: String) = Unit

        override suspend fun rename(path: String, target: String) {
            val data = files.remove(path) ?: return
            files[target] = data
        }

        override suspend fun remove(path: String) {
            files.remove(path)
        }

        override suspend fun realpath(path: String): String =
            if (path == ".") "/home" else path

        override suspend fun list(directory: String): List<SshDirectoryEntry> =
            throw UnsupportedOperationException()

        override suspend fun lstat(path: String): SshFileAttributes? =
            throw UnsupportedOperationException()

        override suspend fun statAttributes(path: String): SshFileAttributes? =
            throw UnsupportedOperationException()

        override suspend fun readlink(path: String): String =
            throw UnsupportedOperationException()

        override suspend fun symlink(path: String, target: String) =
            throw UnsupportedOperationException()

        override suspend fun mkdir(path: String) =
            throw UnsupportedOperationException()

        override suspend fun rmdir(path: String) =
            throw UnsupportedOperationException()

        override suspend fun setExecutable(path: String, executable: Boolean) =
            throw UnsupportedOperationException()

        override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long =
            throw UnsupportedOperationException()

        override suspend fun write(path: String, source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit) =
            throw UnsupportedOperationException()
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
