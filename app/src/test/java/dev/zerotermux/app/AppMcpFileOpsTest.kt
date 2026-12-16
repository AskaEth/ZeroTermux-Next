package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpToolError
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppMcpFileOpsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun env(id: Long = 1L, runtime: RuntimeKind = RuntimeKind.PRoot) = LinuxEnvironment(
        id, Distribution.Other, runtime, 1_000_000_000L, EnvironmentStatus.Ready,
    )

    private fun ops(
        environments: List<LinuxEnvironment> = listOf(env()),
        profiles: List<RuntimeProfile> = emptyList(),
    ) = AppMcpFileOps(
        filesDir = folder.root,
        environments = { environments },
        profiles = { profiles },
    )

    /** The environment's fake-root home: filesDir/environments/1/rootfs/root. */
    private fun home(): File =
        File(folder.root, "environments/1/rootfs/root").apply { mkdirs() }

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    private fun failed(result: McpOpResult<*>): McpToolError =
        (result as? McpOpResult.Failed)?.error ?: error("expected Failed, got $result")

    private fun assertReason(error: McpToolError, reason: McpFailReason, path: String = "") {
        assertTrue("'$path' must be Failed, got $error", error is McpToolError.Failed)
        assertEquals(reason, (error as McpToolError.Failed).reason)
    }

    @Test
    fun `list returns home entries sorted with their fields`() = runBlocking {
        val home = home()
        File(home, "b.txt").writeText("bb")
        File(home, "a-dir").mkdir()
        File(home, "a.txt").writeText("aaa")

        val entries = ok(ops().list(1, ""))

        assertEquals(listOf("a-dir", "a.txt", "b.txt"), entries.map { it.name })
        val dir = entries[0]
        assertTrue(dir.directory)
        assertNull(dir.sizeBytes)
        assertEquals("a-dir", dir.path)
        assertNotNull(dir.modifiedAt)
        val file = entries[1]
        assertFalse(file.directory)
        assertEquals(3L, file.sizeBytes)
        assertEquals("a.txt", file.path)
    }

    @Test
    fun `list dot and empty path both name the home`() = runBlocking {
        val home = home()
        File(home, "f.txt").writeText("x")

        assertEquals(ok(ops().list(1, "")), ok(ops().list(1, ".")))
    }

    @Test
    fun `list reports child paths relative to the listed directory`() = runBlocking {
        val home = home()
        File(home, "dir/sub").mkdirs()
        File(home, "dir/sub/f.txt").writeText("x")

        val entries = ok(ops().list(1, "dir"))
        assertEquals(listOf("dir/sub"), entries.map { it.path })
        assertTrue(entries.single().directory)
    }

    @Test
    fun `list of an unknown environment is not found`() = runBlocking {
        home()
        assertTrue(failed(ops().list(99, "")) is McpToolError.NotFound)
    }

    @Test
    fun `list of an environment without files is unavailable`() = runBlocking {
        // The environment exists but its rootfs was never installed on this device.
        assertReason(
            failed(ops(environments = listOf(env(2))).list(2, "")),
            McpFailReason.Unavailable,
        )
    }

    @Test
    fun `list honors the profile's fake-root choice`() = runBlocking {
        // fakeRoot=false exposes the rootfs itself, not its root/ subdirectory.
        val rootfs = File(folder.root, "environments/1/rootfs").apply { mkdirs() }
        File(rootfs, "etc").mkdir()
        File(rootfs, "root").mkdir()
        val profiles = listOf(
            RuntimeProfile(defaultProfileId(RuntimeKind.PRoot), RuntimeKind.PRoot, name = null, fakeRoot = false),
        )

        val entries = ok(ops(profiles = profiles).list(1, ""))
        assertEquals(setOf("etc", "root"), entries.map { it.name }.toSet())
    }

    @Test
    fun `list rejects malformed and escaping paths`() = runBlocking {
        home()
        listOf("..", "../x", "a/../b", "a//b", "/abs", "a/", "./a", "a/./b", "a/b/..").forEach {
            assertReason(failed(ops().list(1, it)), McpFailReason.InvalidArgument, it)
        }
    }

    @Test
    fun `list rejects paths through symlinks leaving the home`() = runBlocking {
        val home = home()
        val outside = folder.newFolder("outside")
        File(outside, "secret.txt").writeText("x")
        symlink(File(home, "link"), outside)

        listOf("link", "link/secret.txt", "link/deep/file").forEach {
            assertTrue("'$it' must be NotFound", failed(ops().list(1, it)) is McpToolError.NotFound)
        }
    }

    @Test
    fun `list of a file is invalid and of a missing path is not found`() = runBlocking {
        val home = home()
        File(home, "a.txt").writeText("x")

        assertReason(failed(ops().list(1, "a.txt")), McpFailReason.InvalidArgument)
        assertTrue(failed(ops().list(1, "missing")) is McpToolError.NotFound)
    }

    @Test
    fun `read returns text content`() = runBlocking {
        val home = home()
        File(home, "note.txt").writeText("héllo→", Charsets.UTF_8)

        val content = ok(ops().read(1, "note.txt", 1024))
        assertTrue(content is McpFileContent.Text)
        val text = content as McpFileContent.Text
        assertEquals("héllo→", text.text)
        assertFalse(text.truncated)
        assertEquals(9, text.sizeBytes)
    }

    @Test
    fun `read sends non UTF-8 bytes back as base64`() = runBlocking {
        val home = home()
        val bytes = byteArrayOf(0x00, 0xFF.toByte(), 0xFE.toByte(), 0x41)
        File(home, "bin.dat").writeBytes(bytes)

        val content = ok(ops().read(1, "bin.dat", 1024))
        assertTrue(content is McpFileContent.Base64)
        val base64 = content as McpFileContent.Base64
        assertTrue(base64.data.isNotEmpty())
        assertArrayEquals(bytes, Base64.getDecoder().decode(base64.data))
        assertFalse(base64.truncated)
        assertEquals(4, base64.sizeBytes)
    }

    @Test
    fun `read truncates at the byte cap and reports the full size`() = runBlocking {
        val home = home()
        File(home, "big.txt").writeText("0123456789")

        val content = ok(ops().read(1, "big.txt", 4))
        val text = content as McpFileContent.Text
        assertEquals("0123", text.text)
        assertTrue(text.truncated)
        assertEquals(10, text.sizeBytes)
    }

    @Test
    fun `a cut inside a multibyte character falls back to base64`() = runBlocking {
        val home = home()
        // "é" is two UTF-8 bytes; a 2-byte cap keeps 'h' plus half of it.
        File(home, "cut.txt").writeText("héllo", Charsets.UTF_8)

        val content = ok(ops().read(1, "cut.txt", 2))
        assertTrue(content is McpFileContent.Base64)
        assertEquals(6, content.sizeBytes)
        assertTrue(content.truncated)
    }

    @Test
    fun `read of a directory is invalid and of a missing path is not found`() = runBlocking {
        val home = home()
        File(home, "dir").mkdir()

        assertReason(failed(ops().read(1, "dir", 10)), McpFailReason.InvalidArgument)
        assertTrue(failed(ops().read(1, "missing", 10)) is McpToolError.NotFound)
    }

    @Test
    fun `write creates the file and its missing parents`() = runBlocking {
        home()

        ok(ops().write(1, "dir/sub/note.txt", McpFileWrite.Text("hello")))

        val file = File(folder.root, "environments/1/rootfs/root/dir/sub/note.txt")
        assertEquals("hello", file.readText())
    }

    @Test
    fun `write replaces existing content`() = runBlocking {
        val home = home()
        File(home, "f.txt").writeText("old")

        ok(ops().write(1, "f.txt", McpFileWrite.Text("new content")))
        assertEquals("new content", File(home, "f.txt").readText())
    }

    @Test
    fun `write base64 round-trips arbitrary bytes`() = runBlocking {
        val home = home()
        val bytes = byteArrayOf(0x00, 0xFF.toByte(), 0x10, 0x7F)

        ok(ops().write(1, "bin.dat", McpFileWrite.Base64(Base64.getEncoder().encodeToString(bytes))))

        assertArrayEquals(bytes, File(home, "bin.dat").readBytes())
    }

    @Test
    fun `write rejects invalid base64 and directory targets`() = runBlocking {
        val home = home()
        File(home, "dir").mkdir()

        assertReason(
            failed(ops().write(1, "f.txt", McpFileWrite.Base64("!!not base64!!"))),
            McpFailReason.InvalidArgument,
        )
        assertReason(
            failed(ops().write(1, "dir", McpFileWrite.Text("x"))),
            McpFailReason.InvalidArgument,
        )
        assertReason(
            failed(ops().write(1, "", McpFileWrite.Text("x"))),
            McpFailReason.InvalidArgument,
        )
    }

    @Test
    fun `write under a file parent is invalid`() = runBlocking {
        val home = home()
        File(home, "blocker").writeText("x")

        assertReason(
            failed(ops().write(1, "blocker/child.txt", McpFileWrite.Text("x"))),
            McpFailReason.InvalidArgument,
        )
    }

    @Test
    fun `write through a symlink escape is not found`() = runBlocking {
        val home = home()
        val outside = folder.newFolder("outside")
        symlink(File(home, "link"), outside)

        assertTrue(
            failed(ops().write(1, "link/evil.txt", McpFileWrite.Text("x"))) is McpToolError.NotFound,
        )
        assertFalse(File(outside, "evil.txt").exists())
    }

    @Test
    fun `delete removes a file and an empty directory`() = runBlocking {
        val home = home()
        File(home, "f.txt").writeText("x")
        File(home, "empty").mkdir()

        ok(ops().delete(1, "f.txt", recursive = false))
        ok(ops().delete(1, "empty", recursive = false))

        assertFalse(File(home, "f.txt").exists())
        assertFalse(File(home, "empty").exists())
    }

    @Test
    fun `delete refuses a non-empty directory without recursive`() = runBlocking {
        val home = home()
        File(home, "dir/inner").mkdirs()

        assertReason(
            failed(ops().delete(1, "dir", recursive = false)),
            McpFailReason.InvalidArgument,
        )
        assertTrue(File(home, "dir/inner").isDirectory)

        ok(ops().delete(1, "dir", recursive = true))
        assertFalse(File(home, "dir").exists())
    }

    @Test
    fun `delete never removes the environment home`() = runBlocking {
        home()
        listOf("", ".").forEach {
            assertReason(failed(ops().delete(1, it, recursive = true)), McpFailReason.InvalidArgument, it)
        }
        assertTrue(home().isDirectory)
    }

    @Test
    fun `delete of a missing path is not found`() = runBlocking {
        home()
        assertTrue(failed(ops().delete(1, "missing", recursive = false)) is McpToolError.NotFound)
    }

    @Test
    fun `delete removes a symlink itself, never its target`() = runBlocking {
        val home = home()
        File(home, "target.txt").writeText("keep")
        symlink(File(home, "link"), File(home, "target.txt"))

        // The link's canonical target stays inside the home, so the path resolves;
        // deleteTree removes the link itself and the target keeps its content.
        ok(ops().delete(1, "link", recursive = false))

        assertFalse(File(home, "link").exists())
        assertEquals("keep", File(home, "target.txt").readText())
    }

    @Test
    fun `delete of a symlink leaving the home is not found`() = runBlocking {
        val home = home()
        val outside = folder.newFolder("outside")
        symlink(File(home, "link"), outside)

        // Like every other op, the canonical target decides: outside the home is not a path.
        assertTrue(failed(ops().delete(1, "link", recursive = false)) is McpToolError.NotFound)
        assertTrue(File(home, "link").exists())
        assertTrue(outside.isDirectory)
    }

    private fun symlink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: Exception) {
            assumeNoException(e)
        }
    }
}
