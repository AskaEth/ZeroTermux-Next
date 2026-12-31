package dev.zerotermux.files.data

import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.ssh.HostKey
import dev.zerotermux.ssh.HostQuestions
import dev.zerotermux.ssh.SshConnectCallbacks
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshIdentity
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.data.SshConnector
import dev.zerotermux.ssh.data.SshDirectoryEntry
import dev.zerotermux.ssh.data.SshFileAttributes
import dev.zerotermux.ssh.data.SshFileKind
import dev.zerotermux.ssh.data.SshFileStore
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import net.i2p.crypto.eddsa.EdDSASecurityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [SftpFileSystem] against a real SSH connection into a local MINA sshd SFTP server.
 */
class SftpFileSystemTest {
    private val servers = mutableListOf<SshServer>()
    private val tempDirs = mutableListOf<Path>()

    @After
    fun tearDown() {
        servers.forEach {
            try {
                it.stop(true)
            } catch (_: Exception) {
            }
        }
        tempDirs.forEach { root ->
            try {
                root.toFile().deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }

    @Test(timeout = 60_000)
    fun `list returns links, empty dirs, and names with spaces and newlines`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-list")
        val targetDir = Files.createDirectory(root.resolve("target-dir"))
        val emptyDir = Files.createDirectory(root.resolve("empty dir"))
        val specialFile = Files.write(root.resolve("hello world\nline2.txt"), byteArrayOf(1, 2, 3))
        Files.createSymbolicLink(root.resolve("link-to-dir"), targetDir)
        Files.createSymbolicLink(root.resolve("link-to-file"), specialFile)
        Files.createSymbolicLink(root.resolve("dangling-link"), root.resolve("missing"))

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())
            assertEquals("/", fs.top)
            assertTrue(fs.start().startsWith("/"))

            val entries = fs.list(root.toString()).associateBy { it.name }
            assertFalse("." in entries)
            assertFalse(".." in entries)

            val emptyEntry = entries.getValue(emptyDir.fileName.toString())
            assertEquals(FileKind.Directory, emptyEntry.kind)
            assertFalse(emptyEntry.mountPoint)
            assertTrue(fs.list(emptyEntry.path).isEmpty())

            val fileEntry = entries.getValue("hello world\nline2.txt")
            assertEquals(FileKind.File, fileEntry.kind)
            assertEquals(3L, fileEntry.sizeBytes)
            assertNotNull(fileEntry.modifiedAt)
            assertFalse(fileEntry.mountPoint)

            val dirLink = entries.getValue("link-to-dir")
            assertEquals(FileKind.Link, dirLink.kind)
            assertEquals(targetDir.toString(), dirLink.linkTarget)
            assertTrue(dirLink.linkToDirectory)
            assertFalse(dirLink.mountPoint)

            val fileLink = entries.getValue("link-to-file")
            assertEquals(FileKind.Link, fileLink.kind)
            assertEquals(specialFile.toString(), fileLink.linkTarget)
            assertFalse(fileLink.linkToDirectory)

            val danglingLink = entries.getValue("dangling-link")
            assertEquals(FileKind.Link, danglingLink.kind)
            assertEquals(root.resolve("missing").toString(), danglingLink.linkTarget)
            assertFalse(danglingLink.linkToDirectory)
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `delete removes tree without following symlinks to external directories`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-delete")
        val outsideDir = Files.createDirectory(root.resolve("outside"))
        val outsideFile = Files.write(outsideDir.resolve("keep.txt"), "keep".toByteArray())

        val tree = Files.createDirectory(root.resolve("tree"))
        val sub = Files.createDirectory(tree.resolve("sub"))
        Files.write(sub.resolve("inner.txt"), "bye".toByteArray())
        Files.createSymbolicLink(tree.resolve("escape"), outsideDir)

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())
            val removed = mutableListOf<String>()
            fs.delete(tree.toString()) { removed.add(it) }

            assertFalse(Files.exists(tree))
            assertTrue(Files.exists(outsideDir))
            assertTrue(Files.exists(outsideFile))
            assertEquals("keep", String(Files.readAllBytes(outsideFile)))
            assertTrue("escape" in removed)
            assertTrue("inner.txt" in removed)
            assertTrue("tree" in removed)
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `removeFile and removeEmptyDirectory enforce non-recursive and no-follow guarantees`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-single")
        val realDir = Files.createDirectory(root.resolve("real"))
        val alias = Files.createSymbolicLink(root.resolve("alias"), realDir)
        val outsideDir = Files.createDirectory(root.resolve("outside"))
        val outsideKeep = Files.write(outsideDir.resolve("keep.txt"), "keep".toByteArray())
        val emptyDir = Files.createDirectory(realDir.resolve("empty"))
        val nonEmptyDir = Files.createDirectory(realDir.resolve("nonempty"))
        val innerKeep = Files.write(nonEmptyDir.resolve("inner.txt"), "inner".toByteArray())
        val file = Files.write(realDir.resolve("file.txt"), "data".toByteArray())
        val dirLink = Files.createSymbolicLink(realDir.resolve("sub-link"), outsideDir)
        val fileLink = Files.createSymbolicLink(realDir.resolve("link-out"), outsideKeep)

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())

            try {
                fs.removeFile(emptyDir.toString())
                fail("expected Failed removing directory as file")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.Failed, e.failure)
            }
            try {
                fs.removeEmptyDirectory(nonEmptyDir.toString())
                fail("expected Failed removing non-empty directory")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.Failed, e.failure)
            }
            assertTrue(Files.exists(innerKeep))
            try {
                fs.removeEmptyDirectory(file.toString())
                fail("expected Failed removing file as directory")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.Failed, e.failure)
            }
            try {
                fs.removeFile(dirLink.resolve("keep.txt").toString(), noFollowFrom = realDir.toString())
                fail("expected Failed following symlink below noFollowFrom")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.Failed, e.failure)
            }
            assertTrue(Files.exists(outsideKeep))

            // Symlink removal does not touch target; ancestor symlink above noFollowFrom works.
            fs.removeFile(fileLink.toString(), noFollowFrom = fileLink.toString())
            assertFalse(Files.exists(fileLink))
            assertTrue(Files.exists(outsideKeep))

            val viaAlias = alias.resolve("file.txt").toString()
            fs.removeFile(viaAlias, noFollowFrom = viaAlias)
            assertFalse(Files.exists(file))
            try {
                fs.removeFile(viaAlias)
                fail("expected NotFound for missing file")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.NotFound, e.failure)
            }

            fs.removeEmptyDirectory(emptyDir.toString(), noFollowFrom = emptyDir.toString())
            assertFalse(Files.exists(emptyDir))
            try {
                fs.removeEmptyDirectory(emptyDir.toString())
                fail("expected NotFound for missing directory")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.NotFound, e.failure)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `cancelled write leaves no temporary or partial files`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-cancel")
        val target = root.resolve("cancelled.bin")

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())
            try {
                coroutineScope {
                    fs.write(target.toString(), executable = false) { writeChunk ->
                        writeChunk(ByteArray(16 * 1024) { 7 }, 16 * 1024)
                        this@coroutineScope.cancel()
                        awaitCancellation()
                    }
                }
                fail("expected CancellationException")
            } catch (_: CancellationException) {
            }

            assertFalse(Files.exists(target))
            val leftovers = Files.list(root).use { stream -> stream.toList() }
            assertTrue("expected no leftover files, found $leftovers", leftovers.isEmpty())
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `streaming read and write round-trips multi-megabyte file and sets executable bit`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-big")
        val target = root.resolve("big.bin")
        val payload = ByteArray(3 * 1024 * 1024 + 321) { (it % 251).toByte() }

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())
            fs.write(target.toString(), executable = true) { writeChunk ->
                var offset = 0
                val chunkSize = 100 * 1024
                while (offset < payload.size) {
                    val end = minOf(offset + chunkSize, payload.size)
                    writeChunk(payload.copyOfRange(offset, end), end - offset)
                    offset = end
                }
            }

            val perms = Files.getPosixFilePermissions(target)
            assertTrue(PosixFilePermission.OWNER_EXECUTE in perms)
            assertTrue(fs.stat(target.toString())!!.executable)
            assertTrue(fs.list(root.toString()).single { it.name == "big.bin" }.executable)

            val received = ByteArrayOutputStream()
            val readBytes = fs.read(target.toString()) { bytes, count ->
                received.write(bytes, 0, count)
            }
            assertEquals(payload.size.toLong(), readBytes)
            assertArrayEquals(payload, received.toByteArray())
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `makeDirectory and rename on existing target fail with AlreadyExists`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-exists")
        val existingDir = Files.createDirectory(root.resolve("existing"))
        val srcFile = Files.write(root.resolve("src.txt"), byteArrayOf(1))
        val dstFile = Files.write(root.resolve("dst.txt"), byteArrayOf(2))

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())
            try {
                fs.makeDirectory(existingDir.toString())
                fail("expected AlreadyExists")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.AlreadyExists, e.failure)
            }

            try {
                fs.rename(srcFile.toString(), dstFile.toString())
                fail("expected AlreadyExists")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.AlreadyExists, e.failure)
            }
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `makeLink creates symbolic link with expected target`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-symlink")
        val linkPath = root.resolve("my-link")

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        try {
            val fs = SftpFileSystem(connection.openSftp())
            fs.makeLink(linkPath.toString(), "../relative-target")
            val entry = fs.stat(linkPath.toString())
            assertNotNull(entry)
            assertEquals(FileKind.Link, entry!!.kind)
            assertEquals("../relative-target", entry.linkTarget)
        } finally {
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `refused permission maps to PermissionDenied`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-perm")
        val locked = Files.createDirectory(root.resolve("locked"))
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
            val fs = SftpFileSystem(connection.openSftp())
            try {
                fs.makeDirectory(locked.resolve("child").toString())
                fail("expected PermissionDenied")
            } catch (e: FileOperationException) {
                assertEquals(FileFailure.PermissionDenied, e.failure)
            }
        } finally {
            Files.setPosixFilePermissions(
                locked,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
            connection.disconnect()
        }
    }

    @Test(timeout = 60_000)
    fun `server disconnect maps subsequent calls to Connection without reconnecting`() = runBlocking {
        val server = startServer()
        val root = createTempDir("sftp-fs-disconnect")
        val disconnectCount = AtomicInteger(0)

        val connection = SshConnector().connect(sshHost(server), PasswordCallbacks())
        val fs = SftpFileSystem(connection.openSftp()) {
            disconnectCount.incrementAndGet()
        }
        assertTrue(fs.start().startsWith("/"))

        server.stop(true)

        try {
            fs.list(root.toString())
            fail("expected Connection failure")
        } catch (e: FileOperationException) {
            assertEquals(FileFailure.Connection, e.failure)
        }
        assertEquals(1, disconnectCount.get())

        try {
            fs.stat(root.toString())
            fail("expected Connection failure on subsequent call")
        } catch (e: FileOperationException) {
            assertEquals(FileFailure.Connection, e.failure)
        }
        assertEquals(1, disconnectCount.get())
    }

    @Test
    fun `stat and list decode owner execute bit only for regular files`() = runBlocking {
        val fixtures = linkedMapOf(
            "exec.sh" to (SshFileAttributes(SshFileKind.File, 12L, 14_000L, 0x81ed) to true),       // 0100755
            "owner-exec.sh" to (SshFileAttributes(SshFileKind.File, 12L, 14_000L, 0x81c0) to true), // 0100700
            "plain.txt" to (SshFileAttributes(SshFileKind.File, 12L, 14_000L, 0x81a4) to false),    // 0100644
            "group-exec.sh" to (SshFileAttributes(SshFileKind.File, 12L, 14_000L, 0x8188) to false), // 0100610
            "no-owner.sh" to (SshFileAttributes(SshFileKind.File, 12L, 14_000L, 0x81ad) to false),  // 0100655
            "no-perms.txt" to (SshFileAttributes(SshFileKind.File, 12L, 14_000L, null) to false),
            "dir" to (SshFileAttributes(SshFileKind.Directory, null, 14_000L, 0x41ed) to false),    // 0040755
            "link" to (SshFileAttributes(SshFileKind.Link, null, 14_000L, 0xa1ff) to false),        // 0120777
            "fifo" to (SshFileAttributes(SshFileKind.Other, null, 14_000L, 0x11ed) to false),       // 0010755
        )
        val payload = "test-content".toByteArray(Charsets.UTF_8)
        val store = object : SshFileStore {
            override suspend fun stat(path: String): Long? = fixtures[path.removePrefix("/")]?.first?.sizeBytes
            override suspend fun read(path: String, maxBytes: Long): ByteArray? = payload
            override suspend fun write(path: String, data: ByteArray) = Unit
            override suspend fun makeDirectories(path: String) = Unit
            override val renameReplacesExisting: Boolean = true
            override suspend fun rename(path: String, target: String) = Unit
            override suspend fun remove(path: String) = Unit
            override suspend fun realpath(path: String): String = "/"
            override suspend fun list(directory: String): List<SshDirectoryEntry> =
                fixtures.map { (name, pair) -> SshDirectoryEntry(name, pair.first) }
            override suspend fun lstat(path: String): SshFileAttributes? = fixtures[path.removePrefix("/")]?.first
            override suspend fun statAttributes(path: String): SshFileAttributes? = null
            override suspend fun readlink(path: String): String = "dest"
            override suspend fun symlink(path: String, target: String) = Unit
            override suspend fun mkdir(path: String) = Unit
            override suspend fun rmdir(path: String) = Unit
            override suspend fun setExecutable(path: String, executable: Boolean) = Unit
            override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
                sink(payload, payload.size)
                return payload.size.toLong()
            }
            override suspend fun write(path: String, source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit) = Unit
        }
        val fs = SftpFileSystem(store)

        val listed = fs.list("/").associateBy { it.name }
        for ((name, pair) in fixtures) {
            val expected = pair.second
            assertEquals("list executable mismatch for $name", expected, listed.getValue(name).executable)
            assertEquals("stat executable mismatch for $name", expected, fs.stat("/$name")!!.executable)
        }

        val writtenExec = mutableMapOf<String, Boolean>()
        val target = object : FileSystem {
            override val top: String = "/"
            override suspend fun start(): String = "/"
            override suspend fun list(directory: String): List<FileEntry> = emptyList()
            override suspend fun stat(path: String): FileEntry? = null
            override suspend fun makeDirectory(path: String) = Unit
            override suspend fun rename(path: String, target: String) = Unit
            override suspend fun delete(path: String, onRemoved: (String) -> Unit) = Unit
            override suspend fun removeFile(path: String, noFollowFrom: String?) = Unit
            override suspend fun removeEmptyDirectory(path: String, noFollowFrom: String?) = Unit
            override suspend fun makeLink(path: String, target: String) = Unit
            override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long = 0L
            override suspend fun write(
                path: String,
                executable: Boolean,
                source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
            ) {
                source { _, _ -> }
                writtenExec[path] = executable
            }
        }
        val filesToCopy = listOf("/exec.sh", "/owner-exec.sh", "/plain.txt", "/group-exec.sh", "/no-owner.sh", "/no-perms.txt")
        val result = copyEntries(fs, filesToCopy, target, "/dst", { ConflictChoice.Replace }, {})
        assertEquals(null, result.failure)
        assertEquals(filesToCopy.size, result.completed)
        assertEquals(
            mapOf(
                "/dst/exec.sh" to true,
                "/dst/owner-exec.sh" to true,
                "/dst/plain.txt" to false,
                "/dst/group-exec.sh" to false,
                "/dst/no-owner.sh" to false,
                "/dst/no-perms.txt" to false,
            ),
            writtenExec,
        )
    }

    private fun createTempDir(prefix: String): Path =
        Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    private fun sshHost(server: SshServer): SshHost = SshHost(
        id = "sftp-fs-test",
        name = "sftp-fs-test",
        address = "127.0.0.1",
        username = "user",
        port = (server.boundAddresses.first() as InetSocketAddress).port,
    )

    private fun startServer(): SshServer {
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(hostKeyPair())
        server.subsystemFactories = listOf(SftpSubsystemFactory())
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
