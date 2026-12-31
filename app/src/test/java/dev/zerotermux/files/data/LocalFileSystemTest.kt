package dev.zerotermux.files.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.termuxHomeDir
import dev.zerotermux.environment.data.termuxPrefixDir
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalFileSystemTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `phone storage top and start are sdcard`() = runBlocking {
        val storage = folder.newFolder("sdcard")
        File(storage, "Download").mkdirs()
        File(storage, "Download/hello.txt").writeText("hi")

        val fs = phoneStorageFileSystem(storage)
        assertEquals("/sdcard", fs.top)
        assertEquals("/sdcard", fs.start())

        val entries = fs.list("/sdcard")
        assertEquals(listOf("Download"), entries.map { it.name })
        assertEquals(FileKind.Directory, entries.single().kind)

        val fileEntry = fs.stat("/sdcard/Download/hello.txt")
        assertNotNull(fileEntry)
        assertEquals(FileKind.File, fileEntry!!.kind)
        assertEquals(2L, fileEntry.sizeBytes)
    }

    @Test
    fun `rootfs start follows fakeRoot and root directory presence`() = runBlocking {
        val filesDir = folder.newFolder("files")
        val env = testEnv(1L, RuntimeKind.PRoot)
        val rootfs = environmentRootfsDir(filesDir, env)
        rootfs.mkdirs()

        val fsNoRootDir = rootfsFileSystem(filesDir, env, fakeRoot = true)
        assertEquals("/", fsNoRootDir.top)
        assertEquals("/", fsNoRootDir.start())

        File(rootfs, "root").mkdirs()
        assertEquals("/root", fsNoRootDir.start())

        val fsNonRoot = rootfsFileSystem(filesDir, env, fakeRoot = false)
        assertEquals("/", fsNonRoot.start())
    }

    @Test
    fun `rootfs resolves absolute and relative symlinks in guest semantics`() = runBlocking {
        assumePosix()
        val filesDir = folder.newFolder("files")
        val env = testEnv(2L, RuntimeKind.PRoot)
        val rootfs = environmentRootfsDir(filesDir, env)
        File(rootfs, "usr/bin").mkdirs()
        File(rootfs, "usr/bin/dash").writeText("#!/bin/sh\n")
        File(rootfs, "etc").mkdirs()
        File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "deep/sub").mkdirs()

        // Absolute symlink inside guest must resolve inside rootfs, not host.
        symlink(File(rootfs, "abs-etc"), "/etc")
        symlink(File(rootfs, "abs-hosts"), "/etc/hosts")
        // Relative symlink with .. clamped at rootfs root.
        symlink(File(rootfs, "deep/sub/up-etc"), "../../../../etc")
        symlink(File(rootfs, "bin/sh"), "../usr/bin/dash")
        // Dangling symlink is not a directory.
        symlink(File(rootfs, "dangling"), "/no/such/dir")

        val fs = rootfsFileSystem(filesDir, env, fakeRoot = true)
        val absEtc = fs.stat("/abs-etc")!!
        assertEquals(FileKind.Link, absEtc.kind)
        assertEquals("/etc", absEtc.linkTarget)
        assertTrue(absEtc.linkToDirectory)

        val absHosts = fs.stat("/abs-hosts")!!
        assertEquals(FileKind.Link, absHosts.kind)
        assertFalse(absHosts.linkToDirectory)

        val upEtc = fs.stat("/deep/sub/up-etc")!!
        assertTrue(upEtc.linkToDirectory)

        val dangling = fs.stat("/dangling")!!
        assertFalse(dangling.linkToDirectory)

        // Listing through an in-tree directory symlink works.
        val listed = fs.list("/abs-etc")
        assertEquals(listOf("hosts"), listed.map { it.name })
        // Reading through an in-tree parent symlink resolves inside rootfs.
        assertEquals("127.0.0.1 localhost\n", readText(fs, "/abs-etc/hosts"))
    }

    @Test
    fun `paths escaping mapped root via dot-dot or symlink parent are rejected as NotFound`() = runBlocking {
        assumePosix()
        val storage = folder.newFolder("sdcard")
        val outside = folder.newFolder("outside")
        File(outside, "secret.txt").writeText("secret")
        symlink(File(storage, "escape"), outside.absolutePath)
        symlink(File(storage, "rel-escape"), "../outside")

        val fs = phoneStorageFileSystem(storage)

        // Stat on the link itself succeeds and reports linkToDirectory = false.
        val escapeEntry = fs.stat("/sdcard/escape")
        assertNotNull(escapeEntry)
        assertEquals(FileKind.Link, escapeEntry!!.kind)
        assertFalse(escapeEntry.linkToDirectory)

        // Escaping via .. or unmapped prefix returns null on stat and NotFound on operations.
        assertNull(fs.stat("/etc/passwd"))
        assertNull(fs.stat("/sdcard/../outside/secret.txt"))
        assertNull(fs.stat("/sdcard/escape/secret.txt"))
        assertNull(fs.stat("/sdcard/rel-escape/secret.txt"))

        assertFailsWith(FileFailure.NotFound) { fs.list("/etc") }
        assertFailsWith(FileFailure.NotFound) { fs.list("/sdcard/../outside") }
        assertFailsWith(FileFailure.NotFound) { fs.list("/sdcard/escape") }
        assertFailsWith(FileFailure.NotFound) { fs.read("/sdcard/escape/secret.txt") { _, _ -> } }
        assertFailsWith(FileFailure.NotFound) { fs.makeDirectory("/sdcard/escape/sub") }
        assertFailsWith(FileFailure.NotFound) {
            fs.write("/sdcard/escape/pwn.txt", executable = false) { writeBytes ->
                writeBytes("x".toByteArray(), 1)
            }
        }
    }

    @Test
    fun `delete removes symlink to outside directory without touching target`() = runBlocking {
        assumePosix()
        val storage = folder.newFolder("sdcard")
        val outside = folder.newFolder("outside")
        val secret = File(outside, "keep.txt")
        secret.writeText("important")
        symlink(File(storage, "link-out"), outside.absolutePath)

        val fs = phoneStorageFileSystem(storage)
        val removed = mutableListOf<String>()
        fs.delete("/sdcard/link-out") { removed.add(it) }

        assertEquals(listOf("link-out"), removed)
        assertFalse(Files.exists(File(storage, "link-out").toPath()))
        assertTrue(secret.exists())
        assertEquals("important", secret.readText())
    }

    @Test
    fun `termux virtual root lists home and usr and rejects writes and protected deletes`() = runBlocking {
        val filesDir = folder.newFolder("files")
        val env = testEnv(5L, RuntimeKind.Termux)
        termuxHomeDir(filesDir, env.id).mkdirs()
        termuxPrefixDir(filesDir, env.id).mkdirs()
        File(termuxHomeDir(filesDir, env.id), "note.txt").writeText("termux")

        val fs = termuxFileSystem(filesDir, env)
        assertEquals(LocalFileSystem.TERMUX_FILES_ROOT, fs.top)
        assertEquals("${LocalFileSystem.TERMUX_FILES_ROOT}/home", fs.start())

        val rootEntries = fs.list(LocalFileSystem.TERMUX_FILES_ROOT)
        assertEquals(setOf("home", "usr"), rootEntries.map { it.name }.toSet())

        // Virtual root is read-only; home and usr cannot be deleted or renamed.
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.makeDirectory("${LocalFileSystem.TERMUX_FILES_ROOT}/extra")
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.write("${LocalFileSystem.TERMUX_FILES_ROOT}/f", executable = false) { it("a".toByteArray(), 1) }
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.makeLink("${LocalFileSystem.TERMUX_FILES_ROOT}/l", "home")
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.delete(LocalFileSystem.TERMUX_FILES_ROOT)
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.delete("${LocalFileSystem.TERMUX_FILES_ROOT}/home")
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.delete("${LocalFileSystem.TERMUX_FILES_ROOT}/usr")
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.rename("${LocalFileSystem.TERMUX_FILES_ROOT}/home", "${LocalFileSystem.TERMUX_FILES_ROOT}/home2")
        }
        assertFailsWith(FileFailure.PermissionDenied) {
            fs.rename("${LocalFileSystem.TERMUX_FILES_ROOT}/home/note.txt", "${LocalFileSystem.TERMUX_FILES_ROOT}/note.txt")
        }

        // Normal writes inside home still work.
        fs.makeDirectory("${LocalFileSystem.TERMUX_FILES_ROOT}/home/sub")
        assertTrue(File(termuxHomeDir(filesDir, env.id), "sub").isDirectory)
    }

    @Test
    fun `write operations fail with Busy when busy callback returns true`() = runBlocking {
        val storage = folder.newFolder("sdcard")
        File(storage, "existing.txt").writeText("data")
        var isBusy = true
        val fs = phoneStorageFileSystem(storage, busy = { isBusy })

        assertFailsWith(FileFailure.Busy) { fs.makeDirectory("/sdcard/dir") }
        assertFailsWith(FileFailure.Busy) { fs.rename("/sdcard/existing.txt", "/sdcard/new.txt") }
        assertFailsWith(FileFailure.Busy) { fs.delete("/sdcard/existing.txt") }
        assertFailsWith(FileFailure.Busy) { fs.makeLink("/sdcard/lnk", "existing.txt") }
        assertFailsWith(FileFailure.Busy) {
            fs.write("/sdcard/w.txt", executable = false) { it("x".toByteArray(), 1) }
        }

        // Read operations still work when busy.
        assertEquals("data", readText(fs, "/sdcard/existing.txt"))
        isBusy = false
        fs.makeDirectory("/sdcard/dir")
        assertTrue(File(storage, "dir").isDirectory)
    }

    @Test
    fun `write sets executable bit and leaves no temp file on failure or cancellation`() = runBlocking {
        assumePosix()
        val storage = folder.newFolder("sdcard")
        val fs = phoneStorageFileSystem(storage)

        fs.write("/sdcard/run.sh", executable = true) { writeChunk ->
            val bytes = "#!/bin/sh\n".toByteArray()
            writeChunk(bytes, bytes.size)
        }
        val entry = fs.stat("/sdcard/run.sh")!!
        assertTrue(entry.executable)
        assertTrue(
            PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(File(storage, "run.sh").toPath()),
        )

        var threw = false
        try {
            fs.write("/sdcard/aborted.txt", executable = false) { writeChunk ->
                writeChunk("partial".toByteArray(), 7)
                throw CancellationException("cancelled")
            }
        } catch (_: CancellationException) {
            threw = true
        }
        assertTrue(threw)
        assertNull(fs.stat("/sdcard/aborted.txt"))
        assertEquals(listOf("run.sh"), storage.list()?.toList())
    }

    @Test
    fun `non-utf8 filenames can be listed read and deleted`() = runBlocking {
        val storage = folder.newFolder("sdcard")
        createNonUtf8File(storage, byteArrayOf('b'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(), 0xFF.toByte()), "raw-bytes")

        val fs = phoneStorageFileSystem(storage)
        val entries = fs.list("/sdcard")
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertTrue(entry.name.contains('\uFFFD'))
        assertEquals("raw-bytes", readText(fs, entry.path))

        fs.delete(entry.path)
        assertTrue(fs.list("/sdcard").isEmpty())
    }

    @Test
    fun `removeFile and removeEmptyDirectory enforce single-entry non-recursive semantics`() = runBlocking {
        val storage = folder.newFolder("sdcard-single")
        val emptyDir = File(storage, "empty").apply { mkdirs() }
        val nonEmptyDir = File(storage, "nonempty").apply { mkdirs() }
        val childFile = File(nonEmptyDir, "keep.txt").apply { writeText("keep") }
        val regularFile = File(storage, "single.txt").apply { writeText("bye") }
        val fs = phoneStorageFileSystem(storage)

        assertFailsWith(FileFailure.Failed) { fs.removeFile("/sdcard/empty") }
        assertTrue(emptyDir.isDirectory)
        assertFailsWith(FileFailure.Failed) { fs.removeEmptyDirectory("/sdcard/nonempty") }
        assertTrue(nonEmptyDir.isDirectory)
        assertTrue(childFile.isFile)
        assertFailsWith(FileFailure.Failed) { fs.removeEmptyDirectory("/sdcard/single.txt") }
        assertTrue(regularFile.isFile)

        fs.removeFile("/sdcard/single.txt")
        assertFalse(regularFile.exists())
        assertFailsWith(FileFailure.NotFound) { fs.removeFile("/sdcard/single.txt") }

        fs.removeEmptyDirectory("/sdcard/empty")
        assertFalse(emptyDir.exists())
        assertFailsWith(FileFailure.NotFound) { fs.removeEmptyDirectory("/sdcard/empty") }
        assertFailsWith(FileFailure.PermissionDenied) { fs.removeEmptyDirectory("/sdcard") }
    }

    @Test
    fun `single-entry removal blocks symlinks from noFollowFrom downward but allows ancestors`() = runBlocking {
        assumePosix()
        val storage = folder.newFolder("sdcard-nofollow")
        val realBase = File(storage, "real").apply { mkdirs() }
        val safeFile = File(realBase, "safe.txt").apply { writeText("ok") }
        val outside = File(storage, "outside").apply { mkdirs() }
        val outsideKeep = File(outside, "keep.txt").apply { writeText("keep") }
        symlink(File(storage, "alias"), "real")
        symlink(File(realBase, "sub-link"), outside.absolutePath)
        val directLink = File(realBase, "direct-link")
        symlink(directLink, outside.absolutePath)

        val fs = phoneStorageFileSystem(storage)
        // A symlink below the noFollowFrom boundary must fail without touching the target.
        assertFailsWith(FileFailure.Failed) {
            fs.removeFile("/sdcard/real/sub-link/keep.txt", noFollowFrom = "/sdcard/real")
        }
        assertTrue(outsideKeep.exists())
        // A symlink directory at the boundary itself must be rejected for rmdir.
        assertFailsWith(FileFailure.Failed) {
            fs.removeEmptyDirectory("/sdcard/real/sub-link", noFollowFrom = "/sdcard/real/sub-link")
        }
        assertTrue(outside.exists())
        // Removing a symlink entry itself succeeds without touching its target.
        fs.removeFile("/sdcard/real/direct-link", noFollowFrom = "/sdcard/real/direct-link")
        assertFalse(Files.exists(directLink.toPath()))
        assertTrue(outsideKeep.exists())
        // A legitimate symlink above noFollowFrom stays traversable.
        fs.removeFile("/sdcard/alias/safe.txt", noFollowFrom = "/sdcard/alias/safe.txt")
        assertFalse(safeFile.exists())
        // Out-of-boundary noFollowFrom is rejected.
        assertFailsWith(FileFailure.Failed) {
            fs.removeFile("/sdcard/outside/keep.txt", noFollowFrom = "/sdcard/real")
        }
        assertTrue(outsideKeep.exists())
    }

    @Test
    fun `single-entry removal honors busy flag`() = runBlocking {
        val storage = folder.newFolder("sdcard-single-busy")
        File(storage, "a.txt").writeText("a")
        File(storage, "d").mkdirs()
        val fs = phoneStorageFileSystem(storage, busy = { true })
        assertFailsWith(FileFailure.Busy) { fs.removeFile("/sdcard/a.txt") }
        assertFailsWith(FileFailure.Busy) { fs.removeEmptyDirectory("/sdcard/d") }
    }

    private fun testEnv(id: Long, runtime: RuntimeKind) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = runtime,
        status = EnvironmentStatus.Stopped,
    )

    private fun assumePosix() {
        assumeTrue(
            "symlinks and permissions need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    private fun symlink(link: File, target: String) {
        try {
            Files.createSymbolicLink(link.toPath(), FileSystems.getDefault().getPath(target))
        } catch (e: Exception) {
            assumeNoException(e)
        }
    }

    private fun createNonUtf8File(dir: File, rawName: ByteArray, content: String) {
        val hex = rawName.joinToString("") { "%02x".format(it) }
        val exit = try {
            ProcessBuilder(
                "python3",
                "-c",
                "import sys, os; open(os.path.join(sys.argv[1].encode(), bytes.fromhex(sys.argv[2])), 'wb').write(sys.argv[3].encode())",
                dir.absolutePath,
                hex,
                content,
            ).start().waitFor()
        } catch (e: Exception) {
            assumeNoException(e)
            return
        }
        assumeTrue("filesystem must support non-UTF-8 filenames", exit == 0)
    }

    private suspend fun readText(fs: FileSystem, path: String): String {
        val out = ByteArrayOutputStream()
        fs.read(path) { bytes, len -> out.write(bytes, 0, len) }
        return out.toString(Charsets.UTF_8.name())
    }

    private suspend fun assertFailsWith(expected: FileFailure, block: suspend () -> Unit) {
        try {
            block()
            throw AssertionError("Expected FileOperationException($expected) but succeeded")
        } catch (e: FileOperationException) {
            assertEquals(expected, e.failure)
        }
    }
}
