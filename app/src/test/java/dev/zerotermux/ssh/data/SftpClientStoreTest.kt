package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import net.i2p.crypto.eddsa.EdDSASecurityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [SftpClientStore] against a real SSH connection into a local MINA server's SFTP subsystem:
 * chunked writes, the written-length check, and how server status errors are classified.
 */
class SftpClientStoreTest {
    private val servers = mutableListOf<SshServer>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop() } }
    }

    @Test(timeout = 60_000)
    fun `write splits a large payload into spec-sized chunks and stores it intact`() = runBlocking {
        val probe = WriteProbe()
        val server = startServer(probe)
        val tempDir = Files.createTempDirectory("sftp-store-test")
        val path = tempDir.resolve("big.bin").toString()
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val files = connection.openSftp()
            // Well past one packet: 300 KiB needs ten 32 KiB writes plus a remainder.
            val data = ByteArray(300 * 1024) { (it % 251).toByte() }
            files.write(path, data)

            // Every WRITE stayed within the size the SFTP spec asks servers to accept, the
            // offsets tile the payload without gaps or overlaps, and nothing was sent twice.
            assertTrue("expected several WRITE requests", probe.writes.size > 1)
            var offset = 0L
            for ((writeOffset, length) in probe.writes) {
                assertEquals(offset, writeOffset)
                assertTrue("a WRITE exceeded the spec floor: $length", length <= SPEC_WRITE_BYTES)
                offset += length
            }
            assertEquals(data.size.toLong(), offset)

            val read = checkNotNull(files.read(path, data.size + 1L)) { "expected the file content" }
            assertArrayEquals(data, read)
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `write reports a refused permission as permission denied, not an auth failure`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-store-test")
        val locked = Files.createDirectory(tempDir.resolve("locked"))
        // No write bit anywhere: creating a file inside must be refused by the server.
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
            val files = connection.openSftp()
            try {
                files.write(locked.resolve("file.bin").toString(), byteArrayOf(1))
                fail("expected the refused write to fail")
            } catch (e: SshConnectException) {
                assertEquals(SshConnectException.Kind.PermissionDenied, e.kind)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `a missing remote file is absent for reads but a remote error for renames`() = runBlocking {
        val server = startServer()
        val tempDir = Files.createTempDirectory("sftp-store-test")
        val missing = tempDir.resolve("missing.bin").toString()
        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val files = connection.openSftp()
            assertNull(files.stat(missing))
            assertNull(files.read(missing, 1024))
            files.remove(missing)

            try {
                files.rename(missing, tempDir.resolve("target.bin").toString())
                fail("expected the missing source to fail the rename")
            } catch (e: SshConnectException) {
                assertEquals(SshConnectException.Kind.Session, e.kind)
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Records every SSH_FXP_WRITE's offset and length as the server receives it. */
    private class WriteProbe : SftpEventListener {
        val writes = CopyOnWriteArrayList<Pair<Long, Int>>()

        override fun writing(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
        ) {
            writes.add(offset to dataLen)
        }
    }

    private fun sshHost(server: SshServer): SshHost = SshHost(
        id = "sftp-store-test",
        name = "sftp-store-test",
        address = "127.0.0.1",
        username = "user",
        port = (server.boundAddresses.first() as InetSocketAddress).port,
    )

    private fun startServer(listener: SftpEventListener? = null): SshServer {
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(hostKeyPair())
        val factory = SftpSubsystemFactory()
        listener?.let { factory.addSftpEventListener(it) }
        server.subsystemFactories = listOf(factory)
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

    private companion object {
        /** The write size the SFTP spec asks every server to accept. */
        const val SPEC_WRITE_BYTES = 32 * 1024
    }
}
