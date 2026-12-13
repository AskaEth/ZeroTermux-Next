package dev.zerotermux.ai.data

import dev.zerotermux.ai.AiFailure
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** One HTTP request the AI client sends: method, absolute URL, headers and an optional UTF-8 body. */
internal data class AiHttpCall(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: String?,
)

/** What came back, whatever the status: [status] is the HTTP code and [body] the decoded text. */
internal data class AiHttpResponse(val status: Int, val body: String)

/** A request that never got a usable answer; [failure] is the kind the UI shows. */
internal class AiHttpException(val failure: AiFailure) : Exception(failure.name)

/**
 * The only network code the AI feature has: JDK's HttpURLConnection, no extra dependencies.
 * Transport problems become [AiHttpException] with a failure kind; every HTTP status — errors
 * included — comes back as an [AiHttpResponse] for the caller to interpret.
 */
internal object AiHttp {
    /** Responses past this are refused as malformed: a hostile or broken endpoint must not be able to exhaust memory. */
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    suspend fun call(call: AiHttpCall, connectTimeoutMs: Int, readTimeoutMs: Int): AiHttpResponse {
        val connection = URL(call.url).openConnection() as HttpURLConnection
        return try {
            // connectTimeout/readTimeout bound each blocking socket call; this bounds the
            // whole exchange, so a response trickling one byte per read cannot run forever.
            // On timeout or cancellation the socket is disconnected under the worker,
            // which is the only way to end a blocked read.
            withTimeoutOrNull((connectTimeoutMs + readTimeoutMs).toLong()) {
                exchange(connection, call, connectTimeoutMs, readTimeoutMs)
            } ?: throw AiHttpException(AiFailure.Timeout)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A streaming (SSE) request: same exchange as [call], but instead of reading the body whole,
     * every `data:` payload is handed to [onData] as it arrives — on the worker thread, so the
     * callback must be quick and thread-safe. [deadlineMs] bounds the whole stream; [readTimeoutMs]
     * bounds each silent gap between reads, so a stalled stream dies while a slow one lives.
     * A non-2xx status reads the error body and fails through [failureForStatus], which maps it
     * to a failure kind the way [AiApi.failureFor] does for plain responses.
     */
    suspend fun stream(
        call: AiHttpCall,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        deadlineMs: Long,
        onData: (String) -> Unit,
        failureForStatus: (status: Int, body: String) -> AiFailure,
    ) {
        val connection = URL(call.url).openConnection() as HttpURLConnection
        try {
            withTimeoutOrNull(deadlineMs) {
                streamExchange(connection, call, connectTimeoutMs, readTimeoutMs, onData, failureForStatus)
            } ?: throw AiHttpException(AiFailure.Timeout)
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun streamExchange(
        connection: HttpURLConnection,
        call: AiHttpCall,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onData: (String) -> Unit,
        failureForStatus: (status: Int, body: String) -> AiFailure,
    ): Unit = suspendCancellableCoroutine { cont ->
        thread(isDaemon = true, name = "ai-stream") {
            try {
                blockingStream(connection, call, connectTimeoutMs, readTimeoutMs, onData, failureForStatus)
                cont.resume(Unit)
            } catch (e: Throwable) {
                cont.resumeWithException(e)
            }
        }
        cont.invokeOnCancellation { connection.disconnect() }
    }

    private fun blockingStream(
        connection: HttpURLConnection,
        call: AiHttpCall,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        onData: (String) -> Unit,
        failureForStatus: (status: Int, body: String) -> AiFailure,
    ) {
        try {
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = call.method
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "text/event-stream")
            call.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (call.body != null) {
                connection.doOutput = true
                val bytes = call.body.toByteArray(StandardCharsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val body = connection.errorStream?.use { readBounded(it) }.orEmpty()
                throw AiHttpException(failureForStatus(status, body))
            }
            val reader = connection.inputStream.bufferedReader(StandardCharsets.UTF_8)
            // SSE framing: "data:" lines accumulate until a blank line dispatches them;
            // "event:"/"id:"/"retry:" lines and ":" keep-alives carry nothing the parser needs.
            val data = StringBuilder()
            var totalChars = 0
            while (true) {
                val line = reader.readLine() ?: break
                totalChars += line.length
                if (totalChars > MAX_BODY_BYTES) throw AiHttpException(AiFailure.Malformed)
                when {
                    line.isEmpty() -> {
                        if (data.isNotEmpty()) {
                            onData(data.toString())
                            data.setLength(0)
                        }
                    }
                    line.startsWith("data:") -> {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    }
                }
            }
            if (data.isNotEmpty()) onData(data.toString())
        } catch (e: SocketTimeoutException) {
            throw AiHttpException(AiFailure.Timeout)
        } catch (e: IOException) {
            throw AiHttpException(AiFailure.Unreachable)
        }
    }

    /**
     * The blocking half of [call] on its own daemon thread: [suspendCancellableCoroutine]
     * lets the deadline and outer cancellation disconnect the socket under the blocked
     * read right away, which a [kotlinx.coroutines.withContext] block cannot do. If the
     * close does not unwind the read at once the daemon thread still ends with the
     * response or the per-read socket timeout.
     */
    private suspend fun exchange(
        connection: HttpURLConnection,
        call: AiHttpCall,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): AiHttpResponse = suspendCancellableCoroutine { cont ->
        thread(isDaemon = true, name = "ai-http") {
            try {
                cont.resume(blockingExchange(connection, call, connectTimeoutMs, readTimeoutMs))
            } catch (e: Throwable) {
                cont.resumeWithException(e)
            }
        }
        cont.invokeOnCancellation { connection.disconnect() }
    }

    private fun blockingExchange(
        connection: HttpURLConnection,
        call: AiHttpCall,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): AiHttpResponse {
        try {
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = call.method
            // API redirects are answered, not followed: a 3xx is a failure kind, not a new request.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            call.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (call.body != null) {
                connection.doOutput = true
                val bytes = call.body.toByteArray(StandardCharsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readBounded(it) }.orEmpty()
            return AiHttpResponse(status, body)
        } catch (e: SocketTimeoutException) {
            throw AiHttpException(AiFailure.Timeout)
        } catch (e: IOException) {
            throw AiHttpException(AiFailure.Unreachable)
        }
    }

    /** Reads at most [MAX_BODY_BYTES]; one byte more fails the request as malformed. */
    private fun readBounded(stream: InputStream): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(chunk)
            if (n < 0) break
            total += n
            if (total > MAX_BODY_BYTES) throw AiHttpException(AiFailure.Malformed)
            buffer.write(chunk, 0, n)
        }
        return buffer.toString(StandardCharsets.UTF_8.name())
    }
}
