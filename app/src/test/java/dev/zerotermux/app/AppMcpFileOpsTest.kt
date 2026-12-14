package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpFileContent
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
        id, Distribution.Other, runtime, "1 GB", EnvironmentStatus.Ready,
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

    private fun symlink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: Exception) {
            assumeNoException(e)
        }
    }
}
