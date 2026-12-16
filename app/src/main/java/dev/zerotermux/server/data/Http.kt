package dev.zerotermux.server.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The minimal HTTP/1.1 surface the access servers need: request-head parsing with
 * `Content-Length` and `chunked` bodies, keep-alive, `Expect: 100-continue`, and the
 * three response shapes — a fixed body, a chunked stream for SSE, and a protocol
 * upgrade into WebSocket. Everything outside that (compression, trailers on requests,
 * absolute-form targets, HTTP/2) is refused rather than half-supported.
 */

/** One complete request as routes see it; [path] carries no query string. */
internal data class HttpRequest(
    val method: String,
    val target: String,
    val path: String,
    val version: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
) {
    /** First value of [name], case-insensitive; null when absent. */
    fun header(name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    /** Every value of [name], case-insensitive, in order. */
    fun headerValues(name: String): List<String> =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    /**
     * HTTP/1.1 keeps the connection open unless `Connection: close`; HTTP/1.0 needs an
     * explicit `Connection: keep-alive`. `Upgrade` requests never come back here — the
     * connection hands them to the WebSocket session instead.
     */
    val keepAlive: Boolean
        get() {
            val tokens = headerValues("Connection")
                .flatMap { it.split(',') }
                .map { it.trim().lowercase() }
            return if (version == "HTTP/1.1") "close" !in tokens else "keep-alive" in tokens
        }
}

/** The request head plus what the body reader needs; produced before [HttpParser.readBody]. */
internal class HttpRequestHead(
    val method: String,
    val target: String,
    val path: String,
    val version: String,
    val headers: List<Pair<String, String>>,
    /** `Content-Length` value, or -1 when the header is absent. */
    val contentLength: Long,
    val chunked: Boolean,
    val expectContinue: Boolean,
) {
    fun header(name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun headerValues(name: String): List<String> =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    val keepAlive: Boolean
        get() {
            val tokens = headerValues("Connection")
                .flatMap { it.split(',') }
                .map { it.trim().lowercase() }
                .toSet()
            return if (version == "HTTP/1.1") "close" !in tokens else "keep-alive" in tokens
        }

    fun toRequest(body: ByteArray): HttpRequest =
        HttpRequest(method, target, path, version, headers, body)
}

/**
 * What a route answers with. [headers] are extra response headers — hop-by-hop names
 * (`Connection`, `Content-Length`, `Transfer-Encoding`) and `Date` are written by the
 * connection itself and ignored here so a route cannot desynchronize the stream.
 */
internal sealed interface HttpReply {
    /** Status line, headers and one body; HEAD requests get the headers without the bytes. */
    data class Fixed(
        val status: Int,
        val headers: List<Pair<String, String>> = emptyList(),
        val body: ByteArray? = null,
    ) : HttpReply

    /**
     * A `Transfer-Encoding: chunked` response — SSE for MCP. [chunks] is collected once;
     * each emission becomes one chunk and is flushed immediately. The connection closes
     * when the flow completes, errors or the client goes away.
     */
    data class Stream(
        val status: Int,
        val headers: List<Pair<String, String>> = emptyList(),
        val chunks: Flow<ByteArray>,
        val onComplete: ((Boolean) -> Unit)? = null,
    ) : HttpReply

    /**
     * `101 Switching Protocols`: [headers] must carry `Upgrade`, `Connection` and
     * `Sec-WebSocket-Accept` (see `WebSocket.upgradeHeaders`), then [session] owns the
     * socket until it returns — no further HTTP happens on this connection.
     */
    data class Upgrade(
        val headers: List<Pair<String, String>>,
        val session: suspend (WebSocketSession) -> Unit,
    ) : HttpReply
}

/** A request the connection answers with an error status and then closes. */
internal class HttpError(val status: Int) : Exception("HTTP $status")

/**
 * Request-body budgets. [MAX_BODY_BYTES] is the absolute ceiling a request head may
 * announce — JSON-RPC file writes stay under it. [UNAUTHENTICATED_BODY_BYTES] is what
 * the connection lets a route buffer for a request no credential authenticated:
 * pairing requests fit, an advertised megabyte does not.
 */
internal object HttpLimits {
    const val MAX_BODY_BYTES = 8L * 1024 * 1024
    const val UNAUTHENTICATED_BODY_BYTES = 64L * 1024
}

/** Per-read ceiling while a request is in flight; the request deadline usually arms lower. */
internal const val HTTP_READ_TIMEOUT_MS = 120_000L

/**
 * Pulls the body [HttpRequestHead] announced, on demand. The route authenticates from
 * the head first, then picks the budget: [read] answers at most [maxBytes] and throws
 * [HttpError] 413 past it. Callable once per request; whatever the route leaves unread
 * is drained by the connection inside the anonymous budget.
 */
internal fun interface HttpBodyReader {
    suspend fun read(maxBytes: Long): ByteArray

    /**
     * Streams a fixed-length request body directly into [output] using the connection's
     * upload idle deadline instead of buffering in memory.
     */
    suspend fun copyTo(output: OutputStream, length: Long) {
        output.write(read(length))
    }
}

/**
 * One accepted socket's HTTP loop; [route] sees the request head first and pulls the
 * body through [HttpBodyReader] only after authenticating, so an unverified request
 * never buffers an advertised body.
 */
internal class HttpConnection(
    private val socket: Socket,
    private val route: suspend (HttpRequestHead, HttpBodyReader) -> HttpReply,
    private val requestTimeoutMs: Long,
    private val sseKeepaliveMs: Long = DEFAULT_SSE_KEEPALIVE_MS,
    private val wsPingIntervalMs: Long = DEFAULT_WS_PING_INTERVAL_MS,
    private val wsPongTimeoutMs: Long = DEFAULT_WS_PONG_TIMEOUT_MS,
    private val routeDisconnectPollMs: Long = DEFAULT_ROUTE_DISCONNECT_POLL_MS,
    private val uploadIdleTimeoutMs: Long = HTTP_READ_TIMEOUT_MS,
    private val maxContentLength: (String) -> Long = { HttpLimits.MAX_BODY_BYTES },
) {
    /** End of the in-flight request's head+body budget, in System.nanoTime() units. */
    private var requestDeadlineNanos = 0L

    suspend fun serve() {
        // One buffered stream shared by parser and WebSocket: anything the parser
        // over-read stays available to the upgrade instead of being dropped.
        val input = socket.getInputStream().buffered(INPUT_BUFFER_BYTES)
        val output = socket.getOutputStream()
        val parser = HttpParser(input, ::armReadTimeout, maxContentLength)
        try {
            while (true) {
                // Head and body share one budget: a client trickling bytes must not
                // stretch a single request past it.
                requestDeadlineNanos = System.nanoTime() +
                    TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs)
                val head = parser.readHead() ?: return
                if (head.expectContinue) writeInterim100(output)
                var bodyRead = false
                val hasBody = head.chunked || head.contentLength > 0
                val bodyReady = CompletableDeferred<Unit>()
                if (!hasBody) bodyReady.complete(Unit)
                val body = object : HttpBodyReader {
                    override suspend fun read(maxBytes: Long): ByteArray {
                        if (bodyRead) throw IllegalStateException("request body already read")
                        bodyRead = true
                        return try {
                            parser.readBody(head, maxBytes)
                        } finally {
                            bodyReady.complete(Unit)
                        }
                    }

                    override suspend fun copyTo(output: OutputStream, length: Long) {
                        if (bodyRead) throw IllegalStateException("request body already read")
                        bodyRead = true
                        requestDeadlineNanos = System.nanoTime() +
                            TimeUnit.MILLISECONDS.toNanos(uploadIdleTimeoutMs)
                        try {
                            parser.copyFixed(length, output) {
                                requestDeadlineNanos = System.nanoTime() +
                                    TimeUnit.MILLISECONDS.toNanos(uploadIdleTimeoutMs)
                            }
                        } finally {
                            bodyReady.complete(Unit)
                        }
                    }
                }
                val reply = runRouteWithDisconnectProbe(head, body, bodyReady, input)
                    ?: return
                // A route that answered from the head alone leaves an announced body
                // unread; consume it inside the anonymous budget so the next request on
                // a keep-alive connection still parses at a frame boundary. Past the
                // budget readBody throws to the outer handler, which closes. For upload
                // endpoints, reply and close directly instead of draining and masking the
                // route's rejection status (401/403/415/507) with 413.
                var forceClose = false
                if (reply !is HttpReply.Upgrade && !bodyRead &&
                    (head.chunked || head.contentLength > 0)
                ) {
                    if (maxContentLength(head.path) > HttpLimits.MAX_BODY_BYTES) {
                        forceClose = true
                    } else {
                        parser.readBody(head, HttpLimits.UNAUTHENTICATED_BODY_BYTES)
                    }
                }
                when (reply) {
                    is HttpReply.Upgrade -> {
                        writeStatusLine(output, 101, "Switching Protocols")
                        // The handshake's own headers — Upgrade, Connection,
                        // Sec-WebSocket-Accept — must pass through unfiltered.
                        // keepAlive stays true so no "Connection: close" is appended —
                        // the route's own "Connection: Upgrade" is the last word here.
                        writeHeaders(output, reply.headers, keepAlive = true, filterBlocked = false)
                        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                        output.flush()
                        // The socket's read timeout is an HTTP-phase guard; a WebSocket
                        // session may idle for hours between frames.
                        socket.soTimeout = 0
                        val ws = WebSocketSession(input, output, onClose = ::closeSocketQuietly)
                        try {
                            runWebSocketSession(ws, reply.session)
                        } catch (e: WsException) {
                            // A protocol violation still owes the peer its close code;
                            // a dead socket makes that best-effort.
                            try {
                                ws.sendClose(e.closeCode)
                            } catch (_: IOException) {
                            }
                        }
                        return
                    }
                    is HttpReply.Stream -> {
                        writeStreamBegin(output, head, reply, forceClose)
                        var completed = false
                        try {
                            // A HEAD answer carries the headers and the terminal chunk only.
                            if (head.method == "HEAD") {
                                writeChunkEnd(output)
                            } else {
                                streamBodyWithDisconnectClose(output, input, reply)
                                writeChunkEnd(output)
                            }
                            completed = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // The client went away mid-stream or the flow failed; the
                            // socket is not trustworthy either way.
                            return
                        } finally {
                            reply.onComplete?.invoke(completed)
                        }
                        if (forceClose || !head.keepAlive) return
                    }
                    is HttpReply.Fixed -> {
                        writeFixed(output, head, reply, forceClose)
                        if (forceClose || !head.keepAlive) return
                    }
                }
            }
        } catch (e: HttpError) {
            // The head or body never completed cleanly, so framing is unknown: answer
            // once and close rather than risk a desynchronized keep-alive.
            try {
                writeErrorPage(output, e.status)
            } catch (_: IOException) {
            }
        } catch (_: SocketTimeoutException) {
            // The keep-alive read timed out; an idle close needs no response.
        } catch (_: IOException) {
            // The client hung up or the TLS handshake failed; both end the connection.
        }
    }

    /**
     * Re-arms the socket timeout to what the request budget has left before every
     * parser read. A per-read cap alone cannot stop a client sending one byte per
     * interval; shrinking soTimeout to the remaining budget can.
     */
    private fun armReadTimeout() {
        val remaining = requestDeadlineNanos - System.nanoTime()
        if (remaining <= 0) throw SocketTimeoutException("request deadline exceeded")
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
        socket.soTimeout = minOf(remainingMs, HTTP_READ_TIMEOUT_MS).toInt()
    }

    /**
     * Runs [route] while polling the socket for peer disconnect once any request body has
     * been consumed. Returns null if the peer disconnected while the route was suspended.
     */
    private suspend fun runRouteWithDisconnectProbe(
        head: HttpRequestHead,
        body: HttpBodyReader,
        bodyReady: CompletableDeferred<Unit>,
        input: InputStream,
    ): HttpReply? {
        if (routeDisconnectPollMs <= 0L) {
            return try {
                route(head, body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpError) {
                throw e
            } catch (e: Exception) {
                HttpReply.Fixed(500)
            }
        }
        var peerDisconnected = false
        var routeReply: HttpReply = HttpReply.Fixed(500)
        var routeFailure: Throwable? = null
        coroutineScope {
            val routeJob = launch {
                try {
                    routeReply = route(head, body)
                } catch (e: CancellationException) {
                    routeFailure = e
                    throw e
                } catch (e: Throwable) {
                    routeFailure = e
                }
            }
            val probeJob = launch {
                bodyReady.await()
                delay(routeDisconnectPollMs)
                val pollMs = routeDisconnectPollMs.toInt().coerceAtLeast(1)
                while (isActive) {
                    socket.soTimeout = pollMs
                    if (input.markSupported()) input.mark(1)
                    val byteOrEof = try {
                        input.read()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: IOException) {
                        -1
                    }
                    if (byteOrEof < 0) {
                        peerDisconnected = true
                        routeJob.cancel()
                        return@launch
                    }
                    if (input.markSupported()) input.reset()
                    return@launch
                }
            }
            routeJob.join()
            probeJob.cancel()
        }
        socket.soTimeout = HTTP_READ_TIMEOUT_MS.toInt()
        if (peerDisconnected) return null
        routeFailure?.let { failure ->
            when (failure) {
                is CancellationException -> throw failure
                is HttpError -> throw failure
                is Exception -> return HttpReply.Fixed(500)
                else -> throw failure
            }
        }
        return routeReply
    }

    private suspend fun runWebSocketSession(
        ws: WebSocketSession,
        session: suspend (WebSocketSession) -> Unit,
    ) {
        if (wsPingIntervalMs <= 0L) {
            session(ws)
            return
        }
        coroutineScope {
            val sessionJob = launch { session(ws) }
            val heartbeatJob = launch {
                while (isActive && !ws.isClosed) {
                    delay(wsPingIntervalMs)
                    if (ws.isClosed) break
                    val pingSentAt = System.nanoTime()
                    try {
                        ws.sendPing()
                    } catch (_: IOException) {
                        closeSocketQuietly()
                        sessionJob.cancel()
                        return@launch
                    }
                    delay(wsPongTimeoutMs)
                    if (!ws.isClosed && !ws.hasInboundSince(pingSentAt)) {
                        closeSocketQuietly()
                        sessionJob.cancel()
                        return@launch
                    }
                }
            }
            sessionJob.join()
            heartbeatJob.cancel()
        }
    }

    private suspend fun streamBodyWithDisconnectClose(
        output: OutputStream,
        input: InputStream,
        reply: HttpReply.Stream,
    ) {
        if (routeDisconnectPollMs <= 0L) {
            streamBody(output, reply)
            return
        }
        coroutineScope {
            val streamJob = launch {
                streamBody(output, reply)
            }
            // Blocking socket writes ignore coroutine cancellation; closing the socket
            // breaks a stalled write when the scope cancels or the peer closes.
            val cancelHandle = streamJob.invokeOnCompletion { cause ->
                if (cause is CancellationException) closeSocketQuietly()
            }
            val probeJob = launch {
                val pollMs = routeDisconnectPollMs.toInt().coerceAtLeast(1)
                while (isActive) {
                    delay(routeDisconnectPollMs)
                    socket.soTimeout = pollMs
                    if (input.markSupported()) input.mark(1)
                    val byteOrEof = try {
                        input.read()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: IOException) {
                        -1
                    }
                    if (byteOrEof < 0) {
                        closeSocketQuietly()
                        streamJob.cancel()
                        return@launch
                    }
                    if (input.markSupported()) input.reset()
                    return@launch
                }
            }
            try {
                streamJob.join()
            } finally {
                cancelHandle.dispose()
                probeJob.cancel()
                socket.soTimeout = HTTP_READ_TIMEOUT_MS.toInt()
            }
        }
    }

    private suspend fun streamBody(output: OutputStream, reply: HttpReply.Stream) {
        val isEventStream = reply.headers.any { (name, value) ->
            name.equals("Content-Type", ignoreCase = true) &&
                value.contains("text/event-stream", ignoreCase = true)
        }
        if (!isEventStream || sseKeepaliveMs <= 0L) {
            reply.chunks.collect { chunk -> writeChunk(output, chunk) }
            return
        }
        val writeMutex = Mutex()
        coroutineScope {
            val keepaliveJob = launch {
                while (isActive) {
                    delay(sseKeepaliveMs)
                    writeMutex.withLock {
                        writeChunk(output, SSE_KEEPALIVE_BYTES)
                    }
                }
            }
            try {
                reply.chunks.collect { chunk ->
                    writeMutex.withLock {
                        writeChunk(output, chunk)
                    }
                }
            } finally {
                keepaliveJob.cancel()
            }
        }
    }

    private fun closeSocketQuietly() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun writeInterim100(output: OutputStream) {
        output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun writeFixed(
        output: OutputStream,
        head: HttpRequestHead,
        reply: HttpReply.Fixed,
        forceClose: Boolean = false,
    ) {
        val hasBody = reply.body != null && statusAllowsBody(reply.status)
        writeStatusLine(output, reply.status, reason(reply.status))
        writeHeaders(
            output,
            reply.headers,
            keepAlive = !forceClose && head.keepAlive,
            extra = if (statusAllowsBody(reply.status)) {
                listOf("Content-Length" to (reply.body?.size ?: 0).toString())
            } else {
                emptyList()
            },
        )
        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        // HEAD answers carry the would-be length in Content-Length but no bytes.
        if (hasBody && head.method != "HEAD") output.write(reply.body)
        output.flush()
    }

    private fun writeStreamBegin(
        output: OutputStream,
        head: HttpRequestHead,
        reply: HttpReply.Stream,
        forceClose: Boolean = false,
    ) {
        writeStatusLine(output, reply.status, reason(reply.status))
        writeHeaders(
            output,
            reply.headers,
            keepAlive = !forceClose && head.keepAlive,
            extra = listOf("Transfer-Encoding" to "chunked"),
        )
        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun writeChunk(output: OutputStream, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        output.write("%x\r\n".format(bytes.size).toByteArray(Charsets.ISO_8859_1))
        output.write(bytes)
        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun writeChunkEnd(output: OutputStream) {
        output.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun writeErrorPage(output: OutputStream, status: Int) {
        val body = "{\"error\":{\"kind\":\"bad_request\"}}".toByteArray(Charsets.UTF_8)
        writeStatusLine(output, status, reason(status))
        writeHeaders(
            output,
            emptyList(),
            keepAlive = false,
            extra = listOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Content-Length" to body.size.toString(),
            ),
        )
        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun writeStatusLine(output: OutputStream, status: Int, text: String) {
        output.write("HTTP/1.1 $status $text\r\n".toByteArray(Charsets.ISO_8859_1))
    }

    private fun writeHeaders(
        output: OutputStream,
        headers: List<Pair<String, String>>,
        keepAlive: Boolean,
        extra: List<Pair<String, String>> = emptyList(),
        filterBlocked: Boolean = true,
    ) {
        val seen = mutableSetOf<String>()
        for ((name, value) in headers) {
            // Hop-by-hop and framing headers belong to the connection; a route that
            // sets them would corrupt keep-alive or chunked framing.
            val lower = name.lowercase()
            if ((filterBlocked && lower in BLOCKED_RESPONSE_HEADERS) || !seen.add(lower)) continue
            output.write(
                "$name: $value\r\n".toByteArray(Charsets.ISO_8859_1),
            )
        }
        // The connection's own framing headers (Content-Length, Transfer-Encoding)
        // are authoritative and must pass — filtering them like route headers left
        // every reply with no length at all.
        for ((name, value) in extra) {
            if (!seen.add(name.lowercase())) continue
            output.write(
                "$name: $value\r\n".toByteArray(Charsets.ISO_8859_1),
            )
        }
        if (!keepAlive) output.write("Connection: close\r\n".toByteArray(Charsets.ISO_8859_1))
        output.write("Date: ${httpDate()}\r\n".toByteArray(Charsets.ISO_8859_1))
    }

    private fun statusAllowsBody(status: Int): Boolean =
        status !in 100..199 && status != 204 && status != 304

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        204 -> "No Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Content Too Large"
        414 -> "URI Too Long"
        415 -> "Unsupported Media Type"
        416 -> "Range Not Satisfiable"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"
        503 -> "Service Unavailable"
        507 -> "Insufficient Storage"
        else -> "Status"
    }

    private companion object {
        val BLOCKED_RESPONSE_HEADERS = setOf(
            "connection", "content-length", "transfer-encoding", "date", "keep-alive",
            "proxy-authenticate", "proxy-authorization", "te", "trailer", "upgrade",
        )
        val DATE_FORMAT = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
        const val INPUT_BUFFER_BYTES = 16 * 1024
        const val DEFAULT_SSE_KEEPALIVE_MS = 15_000L
        const val DEFAULT_WS_PING_INTERVAL_MS = 15_000L
        const val DEFAULT_WS_PONG_TIMEOUT_MS = 15_000L
        const val DEFAULT_ROUTE_DISCONNECT_POLL_MS = 200L
        val SSE_KEEPALIVE_BYTES = ": keepalive\n\n".toByteArray(Charsets.UTF_8)
    }

    private fun httpDate(): String = synchronized(DATE_FORMAT) { DATE_FORMAT.format(Date()) }
}

/**
 * Incremental request parser over one socket stream. [readHead] returns null only on a
 * clean close before the request line; every malformed or oversized input throws
 * [HttpError] with the status the connection should answer. [readBody] runs after the
 * head — and after the `100 Continue` interim when the client asked for it — so a body
 * the client has not sent yet cannot stall the head parse.
 */
internal class HttpParser(
    private val input: InputStream,
    /** Runs before every blocking read; [HttpConnection] uses it to enforce the request deadline. */
    private val beforeRead: () -> Unit = {},
    private val maxContentLength: (String) -> Long = { HttpLimits.MAX_BODY_BYTES },
) {

    /** The request head, or null when the peer closed before sending anything. */
    suspend fun readHead(): HttpRequestHead? {
        val requestLine = readLine(
            MAX_REQUEST_LINE_BYTES,
            eofAllowed = true,
            tooLongStatus = 414,
        ) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size != 3) throw HttpError(400)
        val (method, target, version) = parts
        if (!isToken(method) || target.isEmpty() || target.any { it <= ' ' || it == '\u007f' }) {
            throw HttpError(400)
        }
        if (!version.startsWith("HTTP/")) throw HttpError(400)
        if (target != "*" && !target.startsWith("/")) throw HttpError(400)

        val headers = mutableListOf<Pair<String, String>>()
        var headerBytes = 0
        while (true) {
            val line = readLine(MAX_HEADER_LINE_BYTES, eofAllowed = false)
                ?: throw HttpError(400)
            if (line.isEmpty()) break
            headerBytes += line.length + 2
            if (headerBytes > MAX_HEADER_BYTES) throw HttpError(431)
            if (line.first() == ' ' || line.first() == '\t') throw HttpError(400)
            val colon = line.indexOf(':')
            if (colon <= 0) throw HttpError(400)
            val name = line.substring(0, colon).trim()
            if (!isToken(name)) throw HttpError(400)
            headers += name to line.substring(colon + 1).trim()
        }

        var contentLength = -1L
        var chunked = false
        var transferEncodingSeen = false
        for ((name, value) in headers) {
            when (name.lowercase()) {
                "content-length" -> {
                    val parsed = value.toLongOrNull()?.takeIf { it >= 0 } ?: throw HttpError(400)
                    if (contentLength >= 0 && contentLength != parsed) throw HttpError(400)
                    contentLength = parsed
                }
                "transfer-encoding" -> {
                    transferEncodingSeen = true
                    val tokens = value.split(',').map { it.trim().lowercase() }
                    if (tokens != listOf("chunked")) throw HttpError(501)
                    chunked = true
                }
            }
        }
        // Both framing headers at once is a request-smuggling shape; refuse it outright.
        if (chunked && contentLength >= 0) throw HttpError(400)
        if (transferEncodingSeen && !chunked) throw HttpError(501)
        val path = target.substringBefore('?').substringBefore('#').ifEmpty { "/" }
        if (contentLength > maxContentLength(path)) throw HttpError(413)

        val expectContinue = headers.any { (name, value) ->
            name.equals("Expect", ignoreCase = true) && value.trim().equals("100-continue", ignoreCase = true)
        }
        return HttpRequestHead(
            method = method,
            target = target,
            path = path,
            version = version,
            headers = headers,
            contentLength = contentLength,
            chunked = chunked,
            expectContinue = expectContinue,
        )
    }

    /**
     * Reads exactly the body [head] announced, refusing more than [maxBytes] with 413.
     * The buffer grows with bytes that actually arrive — a declared length is
     * attacker-controlled and must not size an allocation up front.
     */
    suspend fun readBody(head: HttpRequestHead, maxBytes: Long = HttpLimits.MAX_BODY_BYTES): ByteArray = when {
        head.chunked -> readChunked(maxBytes)
        head.contentLength > 0 -> readFixed(head.contentLength, maxBytes)
        else -> ByteArray(0)
    }

    /** Streams exactly [length] fixed-length body bytes into [output] without full buffering. */
    fun copyFixed(length: Long, output: OutputStream, onChunkRead: () -> Unit = {}) {
        if (length < 0) throw HttpError(400)
        val buffer = ByteArray(STREAM_COPY_CHUNK_BYTES)
        var remaining = length
        while (remaining > 0) {
            val want = minOf(remaining, buffer.size.toLong()).toInt()
            beforeRead()
            val read = try {
                input.read(buffer, 0, want)
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (_: IOException) {
                throw HttpError(400)
            }
            if (read < 0) throw HttpError(400)
            onChunkRead()
            output.write(buffer, 0, read)
            remaining -= read
        }
        output.flush()
    }

    /** [readHead] and [readBody] back to back; tests and simple callers use this. */
    suspend fun readRequest(): HttpRequest? {
        val head = readHead() ?: return null
        return head.toRequest(readBody(head))
    }

    private fun readFixed(length: Long, maxBytes: Long): ByteArray {
        // The announced length is attacker-controlled; refuse anything the caller's
        // budget cannot hold before allocating, then grow only with bytes that arrive.
        if (length < 0) throw HttpError(400)
        if (length > maxBytes) throw HttpError(413)
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(minOf(length, BODY_READ_CHUNK_BYTES.toLong()).toInt().coerceAtLeast(1))
        var remaining = length
        while (remaining > 0) {
            val want = minOf(remaining, buffer.size.toLong()).toInt()
            beforeRead()
            val read = try {
                input.read(buffer, 0, want)
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (e: IOException) {
                throw HttpError(400)
            }
            if (read < 0) throw HttpError(400)
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readFully(out: ByteArray) {
        var offset = 0
        while (offset < out.size) {
            beforeRead()
            val read = try {
                input.read(out, offset, out.size - offset)
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (e: IOException) {
                throw HttpError(400)
            }
            if (read < 0) throw HttpError(400)
            offset += read
        }
    }

    private fun readChunked(maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(MAX_CHUNK_LINE_BYTES, eofAllowed = false)
                ?: throw HttpError(400)
            val semi = sizeLine.indexOf(';')
            val hex = if (semi >= 0) sizeLine.substring(0, semi) else sizeLine
            val size = hex.trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw HttpError(400)
            // Subtract, never add: out.size() + size overflows for huge declared
            // chunks and would slip under the cap.
            if (size > maxBytes - out.size()) throw HttpError(413)
            if (size == 0L) {
                // Trailer section: read and ignore fields until the empty line.
                var trailerBytes = 0
                while (true) {
                    val line = readLine(MAX_HEADER_LINE_BYTES, eofAllowed = false)
                        ?: throw HttpError(400)
                    if (line.isEmpty()) return out.toByteArray()
                    trailerBytes += line.length + 2
                    if (trailerBytes > MAX_TRAILER_BYTES) throw HttpError(431)
                }
            }
            val chunk = readFixed(size, maxBytes)
            val crlf = ByteArray(2)
            readFully(crlf)
            if (crlf[0] != '\r'.code.toByte() || crlf[1] != '\n'.code.toByte()) {
                throw HttpError(400)
            }
            out.write(chunk)
        }
    }

    /**
     * One CRLF-terminated line without the terminator. Returns null only when [eofAllowed]
     * and the peer closed before any byte; a close mid-line is a truncated request (400),
     * and a line past [maxBytes] is refused with [tooLongStatus].
     */
    private fun readLine(maxBytes: Int, eofAllowed: Boolean, tooLongStatus: Int = 431): String? {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            beforeRead()
            val b = try {
                input.read()
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (e: IOException) {
                throw HttpError(400)
            }
            if (b < 0) {
                if (out.size() == 0 && eofAllowed) return null
                throw HttpError(400)
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, length, Charsets.UTF_8)
            }
            if (out.size() >= maxBytes) throw HttpError(tooLongStatus)
            out.write(b)
        }
    }

    private fun isToken(value: String): Boolean = value.isNotEmpty() && value.all(::isTokenChar)

    /** RFC 7230 token characters: alphanumerics plus `!#$%&'*+-.^_`|~`. */
    private fun isTokenChar(c: Char): Boolean = when (c) {
        in 'a'..'z', in 'A'..'Z', in '0'..'9' -> true
        else -> c in "!#$%&'*+-.^_`|~"
    }

    private companion object {
        const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_BYTES = 32 * 1024
        const val MAX_TRAILER_BYTES = 8 * 1024
        const val MAX_CHUNK_LINE_BYTES = 1024
        const val BODY_READ_CHUNK_BYTES = 16 * 1024
        const val STREAM_COPY_CHUNK_BYTES = 64 * 1024
    }
}
