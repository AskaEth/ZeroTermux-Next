package dev.zerotermux.server.data

import dev.zerotermux.remote.data.CertificateFixtures
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpsRedirectTest {

    private val serverTls: SSLContext = run {
        val keys = CertificateFixtures.ecKeyPair()
        val now = System.currentTimeMillis()
        val cert = CertificateFixtures.certificate(keys, Date(now - 60_000), Date(now + 86_400_000))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", keys.private, CharArray(0), arrayOf(cert))
        }
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, CharArray(0))
        }
        SSLContext.getInstance("TLS").apply { init(factory.keyManagers, null, null) }
    }

    /**
     * Runs [HttpsRedirect.accept] on one accepted connection and returns what it produced.
     * The JVM has no MSG_PEEK, so [first] stands in for the peeked byte; nothing is consumed.
     */
    private fun serveOnce(first: Int, client: (Int) -> Unit): Any? {
        ServerSocket().use { server ->
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            var result: Any? = null
            val acceptor = thread {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val tls = HttpsRedirect.accept(socket, serverTls) { first }
                    // Drive the handshake on the server side the way HttpConnection's first read would.
                    result = tls?.let { it.startHandshake(); it.session.protocol }
                }
            }
            client(server.localPort)
            acceptor.join(TimeUnit.SECONDS.toMillis(10))
            return result
        }
    }

    private fun plainRequest(port: Int, head: String): String =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); flush() }
            socket.getInputStream().readBytes().toString(Charsets.US_ASCII)
        }

    @Test
    fun plainHttpIsRedirectedToHttpsOnTheSameHostAndPath() {
        var reply = ""
        val result = serveOnce('G'.code) { port ->
            reply = plainRequest(port, "GET /sessions?tab=1 HTTP/1.1\r\nHost: 192.168.1.5:$port\r\n\r\n")
        }
        assertNull(result)
        assertTrue(reply, reply.startsWith("HTTP/1.1 308 "))
        assertTrue(reply, reply.contains("\r\nLocation: https://192.168.1.5:"))
        assertTrue(reply, reply.contains("/sessions?tab=1\r\n"))
    }

    @Test
    fun aHostHeaderThatIsNotAnAddressFallsBackToTheReachedAddress() {
        var reply = ""
        serveOnce('G'.code) { port ->
            reply = plainRequest(port, "GET / HTTP/1.1\r\nHost: evil.example\rX-Injected: 1\r\n\r\n")
        }
        val location = reply.lineSequence().first { it.startsWith("Location: ") }
        assertTrue(location, location.startsWith("Location: https://127.0.0.1:"))
        assertTrue(reply, !reply.contains("X-Injected"))
    }

    @Test
    fun tlsConnectionsCompleteTheirHandshake() {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, trustAll, null) }
        val result = serveOnce(0x16) { port ->
            (clientTls.socketFactory.createSocket(InetAddress.getLoopbackAddress(), port) as SSLSocket).use {
                it.soTimeout = 5_000
                it.startHandshake()
            }
        }
        assertTrue("$result", result == "TLSv1.3" || result == "TLSv1.2")
    }

    @Test
    fun anEmptyConnectionIsDropped() {
        val result = serveOnce(-1) { port -> Socket(InetAddress.getLoopbackAddress(), port).close() }
        assertEquals(null, result)
    }
}
