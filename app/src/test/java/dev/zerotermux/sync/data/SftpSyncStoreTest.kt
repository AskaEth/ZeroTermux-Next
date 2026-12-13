package dev.zerotermux.sync.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.data.SshConnector
import dev.zerotermux.sync.SyncFailure
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPair
import java.security.KeyPairGenerator
import kotlinx.coroutines.runBlocking
import net.i2p.crypto.eddsa.EdDSASecurityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.sftp.SftpModuleProperties
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The SFTP transport end to end: a real SSH connection through [SshConnector] into a local
 * MINA server's SFTP subsystem, then [SftpSyncStore] file operations under one directory.
 */
class SftpSyncStoreTest {
    private val servers = mutableListOf<SshServer>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop() } }
    }

    @Test(timeout = 60_000)
    fun `sync objects round-trip through sftp under the base directory`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val base = tempDir.resolve("nested/sync").toString()

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val sftp = connection.openSftp()
            val store = SftpSyncStore(sftp, base, onClose = { connection.disconnect() })
            store.makeDirectories()
            store.write(SyncObject.Config, "config-bytes".toByteArray(), SyncExpectation.Absent)
            store.write(SyncObject.Keys, "sealed-keys".toByteArray(), SyncExpectation.Absent)

            assertArrayEquals("config-bytes".toByteArray(), store.read(SyncObject.Config)?.data)
            assertArrayEquals("sealed-keys".toByteArray(), store.read(SyncObject.Keys)?.data)

            // Files landed inside the base directory on the real filesystem.
            assertTrue(Files.isRegularFile(tempDir.resolve("nested/sync/config.json")))
            assertTrue(Files.isRegularFile(tempDir.resolve("nested/sync/keys.ztenc")))
            store.close()
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `conditional write rejects a remote that moved since the read`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val base = tempDir.resolve("sync").toString()
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val sftp = connection.openSftp()
            val store = SftpSyncStore(sftp, base)
            store.makeDirectories()
            store.write(SyncObject.Config, "v1".toByteArray(), SyncExpectation.Absent)
            val read = store.read(SyncObject.Config)!!
            assertTrue(read.version != null)

            // Another writer lands between this run's read and its write.
            sftp.write("$base/config.json", "other".toByteArray())
            try {
                store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(read.version))
                fail("expected RemoteChanged")
            } catch (e: SyncException) {
                assertEquals(SyncFailure.RemoteChanged, e.failure)
            }
            // The remote content is untouched by the rejected write.
            assertEquals("other", String(sftp.read("$base/config.json", MAX_SYNC_FILE_BYTES)!!))
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `a conditional write replaces an existing remote file through posix-rename`() = runBlocking {
        val server = startServer(sshExtensions = "posix-rename@openssh.com=1")
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val base = tempDir.resolve("sync").toString()
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), base)
            store.makeDirectories()
            store.write(SyncObject.Config, "v1".toByteArray(), SyncExpectation.Absent)
            val read = store.read(SyncObject.Config)!!
            assertTrue(read.version != null)

            // The target exists now: bare SSH_FXP_RENAME cannot replace it, only
            // posix-rename@openssh.com can — the exchange every sync after the first needs.
            store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(read.version))

            assertEquals("v2", String(store.read(SyncObject.Config)!!.data))
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `a conditional write on a server without posix-rename fails as unsupported`() = runBlocking {
        val server = startServer(sshExtensions = "")
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val base = tempDir.resolve("sync").toString()
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), base)
            store.makeDirectories()
            // The first write still works: the target is absent, so the bare rename suffices.
            store.write(SyncObject.Config, "v1".toByteArray(), SyncExpectation.Absent)
            val read = store.read(SyncObject.Config)!!

            try {
                store.write(SyncObject.Config, "v2".toByteArray(), SyncExpectation.Match(read.version))
                fail("expected the missing posix-rename extension to refuse the write")
            } catch (e: SyncException) {
                assertEquals(SyncFailure.Unsupported, e.failure)
            }
            assertEquals("v1", String(store.read(SyncObject.Config)!!.data))
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `read of a missing object is null`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), tempDir.toString())
            assertNull(store.read(SyncObject.Config))
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `makeDirectories inside a read-only directory is a permission refusal`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val locked = Files.createDirectory(tempDir.resolve("locked"))
        // No write bit: the server must refuse the mkdir with SSH_FX_PERMISSION_DENIED.
        Files.setPosixFilePermissions(
            locked,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_EXECUTE,
            ),
        )
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), "$locked/nested")
            try {
                store.makeDirectories()
                fail("expected the refused mkdir to fail")
            } catch (e: SshConnectException) {
                assertEquals(SshConnectException.Kind.PermissionDenied, e.kind)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `write into a read-only directory is a permission refusal`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val locked = Files.createDirectory(tempDir.resolve("locked"))
        Files.setPosixFilePermissions(
            locked,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_EXECUTE,
            ),
        )
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), locked.toString())
            try {
                store.write(SyncObject.Config, byteArrayOf(1), SyncExpectation.Absent)
                fail("expected the refused write to fail")
            } catch (e: SshConnectException) {
                assertEquals(SshConnectException.Kind.PermissionDenied, e.kind)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `makeDirectories refuses a path that runs through a regular file`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val blocker = tempDir.resolve("blocker")
        Files.write(blocker, byteArrayOf(1))
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), "$blocker/nested")
            try {
                store.makeDirectories()
                fail("expected the non-directory segment to be refused")
            } catch (e: SshConnectException) {
                assertEquals(SshConnectException.Kind.Session, e.kind)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `read refuses an oversized remote object`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-sync-test")
        val base = tempDir.resolve("sync").toString()
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val store = SftpSyncStore(connection.openSftp(), base)
            store.makeDirectories()
            Files.write(
                tempDir.resolve("sync/config.json"),
                ByteArray(MAX_SYNC_FILE_BYTES.toInt() + 1),
            )
            assertFailure(SyncFailure.Format) { store.read(SyncObject.Config) }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun assertFailure(kind: SyncFailure, block: suspend () -> Unit) {
        try {
            block()
            fail("expected a SyncException with $kind")
        } catch (e: SyncException) {
            assertEquals(kind, e.failure)
        }
    }

    private fun sshHost(server: SshServer): SshHost = SshHost(
        id = "sftp-test",
        name = "sftp-test",
        address = "127.0.0.1",
        username = "user",
        port = (server.boundAddresses.first() as InetSocketAddress).port,
    )

    private fun startServer(sshExtensions: String? = null): SshServer {
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(hostKeyPair())
        server.subsystemFactories = listOf(SftpSubsystemFactory())
        if (sshExtensions != null) {
            server.properties.put(SftpModuleProperties.OPENSSH_EXTENSIONS.name, sshExtensions)
        }
        server.passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
            username == "user" && password == "s3cret"
        }
        server.start()
        servers += server
        return server
    }

    private val edDsaProvider = EdDSASecurityProvider()

    private fun hostKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EdDSA", edDsaProvider).apply { initialize(256) }.generateKeyPair()

    private class PasswordCallbacks : SshConnectCallbacks {
        override suspend fun confirmHostKey(presented: HostKey, known: HostKey?): Boolean = true
        override suspend fun password(): String? = "s3cret"
        override suspend fun publicKeys(): List<SshKey> = emptyList()
        override suspend fun identity(key: SshKey): SshIdentity? = null
        override suspend fun questions(questions: HostQuestions): List<String>? = null
    }
}
