package dev.zerotermux.server.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessZone
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Stages an archive for a later environments/import call. */
internal class McpBackupUploadRoute(private val staging: McpBackupStaging) {
    /**
     * [permission] comes from the identified MCP service's verified bearer and live template.
     * [copyBodyTo] consumes exactly the declared length from the same HTTP parser that read the
     * head. It must throw on truncation and keep the connection's read deadline in force.
     */
    suspend fun route(
        head: HttpRequestHead,
        servicePath: String,
        permission: AccessPermission?,
        expectedPath: String = "/mcp/$servicePath/backups/upload",
        copyBodyTo: suspend (OutputStream, Long) -> Unit,
    ): HttpReply {
        if (head.path != expectedPath) return HttpReply.Fixed(404)
        if (head.method != "POST") return HttpReply.Fixed(405, listOf("Allow" to "POST"))
        if (permission == null) return HttpReply.Fixed(401, listOf("WWW-Authenticate" to "Bearer"))
        if (!permission.allows(AccessZone.Environments, AccessLevel.Manage)) return HttpReply.Fixed(403)
        if (head.chunked || head.contentLength == 0L) throw HttpError(400)
        if (head.contentLength < 0L) throw HttpError(411)
        if (head.contentLength > MAX_BYTES) throw HttpError(413)
        val mediaType = head.header("Content-Type")?.substringBefore(';')?.trim()
        if (!"application/octet-stream".equals(mediaType, ignoreCase = true)) throw HttpError(415)

        return withContext(Dispatchers.IO) {
            try {
                stage(head.contentLength, copyBodyTo)
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (_: IOException) {
                // The parser may still owe bytes, so close this HTTP connection on error.
                throw HttpError(500)
            }
        }
    }

    private suspend fun stage(length: Long, copyBodyTo: suspend (OutputStream, Long) -> Unit): HttpReply.Fixed {
        val file = staging.createFile()
        var published = false
        try {
            if (length > file.usableSpace) throw HttpError(507)
            file.outputStream().use { copyBodyTo(it, length) }
            if (Files.size(file.toPath()) != length) throw HttpError(400)
            val entry = staging.publish(file, file.name)
            published = true
            val response = JSONObject().put("path", PATH_PREFIX + entry.token).toString()
            return HttpReply.Fixed(
                status = 201,
                headers = listOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "Cache-Control" to "no-store",
                ),
                body = response.toByteArray(Charsets.UTF_8),
            )
        } finally {
            if (!published) Files.deleteIfExists(file.toPath())
        }
    }

    companion object {
        const val PATH_PREFIX = "mcp-upload:"
        const val MAX_BYTES = 8L * 1024 * 1024 * 1024
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stores = mutableMapOf<File, McpBackupStaging>()

        @Synchronized
        fun staging(filesDir: File): McpBackupStaging = stores.getOrPut(filesDir) {
            McpBackupStaging(File(filesDir, "mcp-uploads"), scope)
        }
    }
}
