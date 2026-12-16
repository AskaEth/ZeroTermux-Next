package dev.zerotermux.server.data

import java.io.File
import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flow

/** Redeems a short-lived export ticket on the MCP listener. */
internal class McpBackupDownloadRoute(private val staging: McpBackupStaging) {
    fun route(
        head: HttpRequestHead,
        expectedPath: String = PATH,
        ticketOverride: String? = null,
    ): HttpReply {
        if (head.path != expectedPath) return HttpReply.Fixed(404)
        if (head.method != "GET") return HttpReply.Fixed(405, listOf("Allow" to "GET"))
        if (head.chunked || head.contentLength > 0) throw HttpError(400)
        val ticket = ticketOverride ?: run {
            val bearer = head.header("Authorization")
            if (bearer == null || !bearer.startsWith("Bearer ", ignoreCase = true)) {
                return HttpReply.Fixed(401, listOf("WWW-Authenticate" to "Bearer"))
            }
            bearer.substringAfter(' ')
        }
        if (!ticket.endsWith(TICKET_SUFFIX)) return HttpReply.Fixed(404)
        val entry = staging.reserve(ticket.removeSuffix(TICKET_SUFFIX), deferReading = true)
            ?: return HttpReply.Fixed(404)
        val encodedName = URLEncoder.encode(entry.fileName, "UTF-8").replace("+", "%20")
        return HttpReply.Stream(
            status = 200,
            headers = listOf(
                "Content-Type" to "application/octet-stream",
                "Content-Disposition" to "attachment; filename*=UTF-8''$encodedName",
                "Cache-Control" to "no-store",
            ),
            chunks = flow {
                if (!staging.beginReading(entry)) throw IOException("Backup ticket expired")
                var complete = false
                try {
                    entry.file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            emit(buffer.copyOf(count))
                        }
                    }
                    complete = true
                } finally {
                    // On read/emit failure release immediately; normal completion deletes
                    // only after HttpConnection flushes the terminal chunk in onComplete.
                    if (!complete) staging.finish(entry, consumed = false)
                }
            },
            onComplete = { completed -> staging.finish(entry, consumed = completed) },
        )
    }

    companion object {
        const val PATH = "/mcp/backups/download"
        const val TICKET_SUFFIX = ".ztbackup.tar.zst"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stores = mutableMapOf<File, McpBackupStaging>()

        @Synchronized
        fun staging(filesDir: File): McpBackupStaging = stores.getOrPut(filesDir) {
            McpBackupStaging(File(filesDir, "mcp-exports"), scope)
        }
    }
}
