package dev.zerotermux.server.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpBackupDownloadRouteTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun downloadsOnceAndDeletesAfterStreaming() = runBlocking {
        val staging = McpBackupStaging(temporaryFolder.newFolder(), this)
        val route = McpBackupDownloadRoute(staging)
        val payload = ByteArray(150_000) { it.toByte() }
        val file = staging.createFile().apply { writeBytes(payload) }
        val transfer = staging.publish(file, "备份 1.tar.zst")
        val request = head(transfer.token + McpBackupDownloadRoute.TICKET_SUFFIX)

        assertEquals(401, (route.route(head(null)) as HttpReply.Fixed).status)
        assertEquals(404, (route.route(head("wrong.ztbackup.tar.zst")) as HttpReply.Fixed).status)
        val reply = route.route(request) as HttpReply.Stream
        assertEquals(404, (route.route(request) as HttpReply.Fixed).status)
        val downloaded = ByteArrayOutputStream()
        reply.chunks.collect { downloaded.write(it) }
        assertTrue(file.exists())
        reply.onComplete?.invoke(true)

        assertEquals(200, reply.status)
        assertTrue("Content-Disposition" to "attachment; filename*=UTF-8''%E5%A4%87%E4%BB%BD%201.tar.zst" in reply.headers)
        assertArrayEquals(payload, downloaded.toByteArray())
        assertFalse(file.exists())
        assertEquals(404, (route.route(request) as HttpReply.Fixed).status)
    }

    @Test
    fun interruptedWriteReleasesTheTicketForRetry() = runBlocking {
        val staging = McpBackupStaging(temporaryFolder.newFolder(), this)
        val route = McpBackupDownloadRoute(staging)
        val file = staging.createFile().apply { writeText("backup") }
        val transfer = staging.publish(file, "backup.tar.zst")
        val request = head(transfer.token + McpBackupDownloadRoute.TICKET_SUFFIX)

        val first = route.route(request) as HttpReply.Stream
        val interrupted = IOException("connection closed")
        try {
            first.chunks.collect { throw interrupted }
            throw AssertionError("the failed write must propagate")
        } catch (e: IOException) {
            assertEquals(interrupted, e)
        }
        assertTrue(file.exists())
        val retry = route.route(request) as HttpReply.Stream
        retry.chunks.collect { assertEquals("backup", it.toString(Charsets.UTF_8)) }
        retry.onComplete?.invoke(true)
        assertFalse(file.exists())
    }

    @Test
    fun expiredTicketIsRejectedEvenBeforeItsTimerRuns() = runBlocking {
        var now = 0L
        val staging = McpBackupStaging(temporaryFolder.newFolder(), this, now = { now })
        val file = staging.createFile()
        val transfer = staging.publish(file, "backup.tar.zst")
        now = transfer.expiresAt
        val request = head(transfer.token + McpBackupDownloadRoute.TICKET_SUFFIX)

        assertEquals(404, (McpBackupDownloadRoute(staging).route(request) as HttpReply.Fixed).status)
        assertFalse(file.exists())
    }

    @Test
    fun startupAndExpiryRemoveFilesWithoutDownloadRequests() = runBlocking {
        val directory = temporaryFolder.newFolder()
        val leftover = File(directory, "old-export.tar.zst").apply { writeText("old") }
        val staging = McpBackupStaging(directory, this, lifetimeMs = 20L)
        val file = staging.createFile().apply { writeText("new") }
        assertFalse(leftover.exists())
        staging.publish(file, "backup.tar.zst")

        withTimeout(5_000) {
            while (file.exists()) delay(10)
        }
        assertFalse(file.exists())
    }

    private fun head(ticket: String?) = HttpRequestHead(
        method = "GET",
        target = McpBackupDownloadRoute.PATH,
        path = McpBackupDownloadRoute.PATH,
        version = "HTTP/1.1",
        headers = if (ticket == null) emptyList() else listOf("Authorization" to "Bearer $ticket"),
        contentLength = -1,
        chunked = false,
        expectContinue = false,
    )
}
