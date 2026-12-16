package dev.zerotermux.server.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpBackupUploadRouteTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val manage = AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.Manage))

    @Test
    fun authorizationRunsBeforeReadingTheBody() = runBlocking {
        val staging = McpBackupStaging(temporaryFolder.newFolder(), this)
        val route = McpBackupUploadRoute(staging)
        val unauthenticated = route.route(head(3), SERVICE, null) { _, _ -> error("read before authentication") }
        val readOnly = AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.ReadOnly))
        val forbidden = route.route(head(3), SERVICE, readOnly) { _, _ -> error("read before authorization") }

        assertEquals(401, (unauthenticated as HttpReply.Fixed).status)
        assertEquals(403, (forbidden as HttpReply.Fixed).status)
    }

    @Test
    fun stagesABodyLargerThanTheJsonRpcLimitUsingTheStreamingReader() = runBlocking {
        val staging = McpBackupStaging(temporaryFolder.newFolder(), this)
        val route = McpBackupUploadRoute(staging)
        val length = HttpLimits.MAX_BODY_BYTES + 1
        val reply = route.route(head(length), SERVICE, manage) { output, size ->
            assertEquals(length, size)
            val chunk = ByteArray(64 * 1024)
            repeat((size / chunk.size).toInt()) { output.write(chunk) }
            output.write(42)
        } as HttpReply.Fixed

        assertEquals(201, reply.status)
        val path = JSONObject(reply.body!!.toString(Charsets.UTF_8)).getString("path")
        assertTrue(path.startsWith(McpBackupUploadRoute.PATH_PREFIX))
        val claimed = staging.reserve(path.removePrefix(McpBackupUploadRoute.PATH_PREFIX))!!
        try {
            assertEquals(length, claimed.file.length())
            claimed.file.inputStream().use {
                assertEquals(length - 1, it.skip(length - 1))
                assertEquals(42, it.read())
            }
        } finally {
            staging.finish(claimed, consumed = true)
        }
        assertFalse(claimed.file.exists())
    }

    @Test
    fun rejectsOversizedAndIncompleteUploadsAndDeletesThePartialFile() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val route = McpBackupUploadRoute(McpBackupStaging(directory, this))
        try {
            route.route(head(McpBackupUploadRoute.MAX_BYTES + 1), SERVICE, manage) { _, _ ->
                error("oversized request body was read")
            }
            fail("expected a request size error")
        } catch (e: HttpError) {
            assertEquals(413, e.status)
        }
        try {
            route.route(head(2), SERVICE, manage) { output, _ -> output.write(1) }
            fail("expected a truncated upload error")
        } catch (e: HttpError) {
            assertEquals(400, e.status)
        }
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun cancelledUploadDeletesThePartialFile() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val route = McpBackupUploadRoute(McpBackupStaging(directory, this))
        try {
            route.route(head(2), SERVICE, manage) { output, _ ->
                output.write(1)
                throw CancellationException("connection closed")
            }
            fail("expected cancellation to propagate")
        } catch (_: CancellationException) {
            assertTrue(directory.listFiles()!!.isEmpty())
        }
    }

    private fun head(length: Long) = HttpRequestHead(
        method = "POST",
        target = "/mcp/$SERVICE/backups/upload",
        path = "/mcp/$SERVICE/backups/upload",
        version = "HTTP/1.1",
        headers = listOf("Content-Type" to "application/octet-stream"),
        contentLength = length,
        chunked = false,
        expectContinue = false,
    )

    private companion object {
        const val SERVICE = "test"
    }
}
