package dev.zerotermux.server.data

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * `SocketListener` over real loopback sockets: the accept loop, per-connection HTTP
 * phase and runtime accounting run for real, so abuse cases (oversized chunk
 * declarations, handler crashes, connection floods) are exercised end to end.
 */
class SocketListenerTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val listeners = mutableListOf<SocketListener>()

    @After
    fun tearDown() {
        listeners.forEach { it.close() }
        scopes.forEach { it.cancel() }
    }

    private fun newListener(
        route: suspend (HttpRequestHead, HttpBodyReader) -> HttpReply =
            { _, _ -> HttpReply.Fixed(200, body = OK_BODY) },
        onConnectionError: (Throwable) -> Unit = {},
        requestTimeoutMs: Long = 30_000,
    ): Int {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also(scopes::add)
        val listener = SocketListener(
            scope,
            route,
            onConnectionError = onConnectionError,
            requestTimeoutMs = requestTimeoutMs,
        ).also(listeners::add)
        val port = ServerSocket(0).use { it.localPort }
        val bound = listener.bind(listOf(InetAddress.getByName("127.0.0.1")), port, null)
        assertEquals(1, bound)
        return port
    }

    /** Sends [request] raw and reads until the server closes or the read times out. */
    private fun exchange(port: Int, request: String): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            socket.soTimeout = 5_000
            socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val reply = StringBuilder()
            val buffer = ByteArray(8 * 1024)
            try {
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read < 0) break
                    reply.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                }
            } catch (e: SocketTimeoutException) {
                fail("server kept the connection open without finishing the reply")
            } catch (e: java.net.SocketException) {
                // A reset is the peer's close arriving while request bytes were
                // still unread; whatever was read is still the reply.
            }
            return reply.toString()
        }
    }

    @Test
    fun oversizedChunkLengthGets413AndListenerSurvives() {
        val port = newListener()
        // A normal chunk, then a declared size that overflows a naive
        // out.size() + size comparison — the regression this guards crashed the process.
        val exploit = "POST /mcp/x HTTP/1.1\r\n" +
            "Host: test\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "\r\n" +
            "1\r\nA\r\n" +
            "7fffffffffffffff\r\n"
        val reply = exchange(port, exploit)
        assertTrue("expected 413, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 413"))

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun escapedHandlerErrorClosesOnlyThatConnection() {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val port = newListener(
            route = { head, _ ->
                if (head.path == "/upgrade") {
                    // An upgrade session's failure escapes serve() — serve only maps
                    // WsException to a close code, everything else is a bug.
                    HttpReply.Upgrade(
                        listOf(
                            "Upgrade" to "websocket",
                            "Connection" to "Upgrade",
                            "Sec-WebSocket-Accept" to "dGVzdA==",
                        ),
                    ) {
                        throw IllegalStateException("handler boom")
                    }
                } else {
                    HttpReply.Fixed(200, body = OK_BODY)
                }
            },
            onConnectionError = { errors += it },
        )

        val reply = exchange(port, "GET /upgrade HTTP/1.1\r\nHost: test\r\n\r\n")
        assertTrue("expected the 101 handshake, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 101"))
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IllegalStateException)

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    /** A route that only serves bodies to a bearer credential, like the real ones. */
    private val bearerRoute: suspend (HttpRequestHead, HttpBodyReader) -> HttpReply =
        { head, body ->
            if (head.header("Authorization") == "Bearer good") {
                HttpReply.Fixed(200, body = body.read(HttpLimits.MAX_BODY_BYTES))
            } else {
                HttpReply.Fixed(401)
            }
        }

    @Test
    fun unauthenticatedBodyIsCappedAtTheAnonymousBudget() {
        val port = newListener(route = bearerRoute)
        // Declares the full 8 MiB but sends none of it: the post-route drain hits the
        // 64 KiB budget and answers 413 without buffering the advertised size.
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 8388608\r\n\r\n",
        )
        assertTrue("expected 413, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 413"))
    }

    @Test
    fun unauthenticatedSmallBodyStillAnswers() {
        val port = newListener(route = bearerRoute)
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 4\r\nConnection: close\r\n\r\npair",
        )
        assertTrue("expected 401, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 401"))
    }

    @Test
    fun authenticatedLargeBodyStillReads() {
        val port = newListener(route = bearerRoute)
        val size = 1024 * 1024
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nAuthorization: Bearer good\r\n" +
                "Content-Length: $size\r\nConnection: close\r\n\r\n" +
                "x".repeat(size),
        )
        assertTrue("expected 200, got: ${reply.take(80)}", reply.startsWith("HTTP/1.1 200"))
        assertTrue(reply.contains("Content-Length: $size"))
    }

    @Test
    fun streamReplyIsChunkedFramed() {
        val port = newListener(route = { _, _ ->
            HttpReply.Stream(
                200,
                chunks = kotlinx.coroutines.flow.flowOf(
                    "a".toByteArray(Charsets.UTF_8),
                    "b".toByteArray(Charsets.UTF_8),
                ),
            )
        })
        val reply = exchange(
            port,
            "GET /events HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n",
        )
        assertTrue("expected chunked framing, got: ${reply.take(120)}", reply.contains("Transfer-Encoding: chunked"))
        assertTrue(reply.contains("1\r\na\r\n1\r\nb\r\n0\r\n\r\n"))
    }

    @Test
    fun requestDeadlineKillsStalledBody() {
        val port = newListener(requestTimeoutMs = 400)
        // Announces a body it never sends; the shared head+body deadline closes the
        // connection instead of letting it idle on the per-read timeout.
        val reply = exchange(
            port,
            "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 64\r\n\r\n",
        )
        assertTrue("expected the server to close without a reply, got: ${reply.take(80)}", reply.isEmpty())

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun requestDeadlineKillsTrickledHead() {
        val port = newListener(requestTimeoutMs = 500)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write("POST /x HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            try {
                // One byte every 120 ms: every read succeeds, yet the shared deadline
                // still kills the request partway through the headers.
                "Host: t\r\n\r\n".forEach { c ->
                    out.write(byteArrayOf(c.code.toByte()))
                    out.flush()
                    Thread.sleep(120)
                }
            } catch (e: java.net.SocketException) {
                // The deadline closed the connection mid-drip — the expected outcome.
            }
            val reply = StringBuilder()
            val buffer = ByteArray(1024)
            try {
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read < 0) break
                    reply.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                }
            } catch (e: SocketTimeoutException) {
                fail("server kept a trickled request open past its deadline")
            } catch (e: java.net.SocketException) {
                // Closed with unread request bytes in flight — a reset, not a FIN.
            }
            assertTrue("expected no reply, got: ${reply.take(80)}", reply.isEmpty())
        }

        val ok = exchange(port, "GET / HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertTrue("listener did not survive: ${ok.take(80)}", ok.startsWith("HTTP/1.1 200"))
    }

    @Test
    fun perSourceAddressCapClosesConnectionsPastTheLimit() {
        val port = newListener()
        val held = (1..8).map {
            Socket().apply {
                connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            }
        }
        try {
            // The ninth connection from the same source address is accepted then closed.
            Socket().use { extra ->
                extra.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                extra.soTimeout = 5_000
                val closed = try {
                    extra.getInputStream().read() < 0
                } catch (e: java.net.SocketException) {
                    true
                }
                assertTrue("expected the over-cap connection to be closed", closed)
            }
        } finally {
            held.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun overCapConnectionsAreNotCounted() {
        val port = newListener()
        val listener = listeners.single()
        val held = (1..8).map {
            Socket().apply {
                connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
            }
        }
        try {
            // Wait until all eight held connections are accounted for.
            val settleBy = System.currentTimeMillis() + 2_000
            while (listener.runtime.value.connectedClients != 8 &&
                System.currentTimeMillis() < settleBy
            ) {
                Thread.sleep(10)
            }
            assertEquals(8, listener.runtime.value.connectedClients)

            // Two connections past the per-source cap: accepted, closed, and — the
            // regression — never counted, because the old code fell through the
            // synchronized block into the accounting below it.
            repeat(2) {
                Socket().use { extra ->
                    extra.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000)
                    extra.soTimeout = 5_000
                    try {
                        while (extra.getInputStream().read() >= 0) {
                        }
                    } catch (e: java.net.SocketException) {
                    }
                }
            }
            Thread.sleep(400)
            assertEquals(8, listener.runtime.value.connectedClients)
        } finally {
            held.forEach { runCatching { it.close() } }
        }
    }

    private companion object {
        val OK_BODY = "ok".toByteArray(Charsets.UTF_8)
    }
}
