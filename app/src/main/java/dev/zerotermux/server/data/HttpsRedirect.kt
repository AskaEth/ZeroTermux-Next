package dev.zerotermux.server.data

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * The HTTPS listener's first look at a connection. A browser given `http://` sends a plain
 * request to the TLS port, which TLS would only answer with a failed handshake; the first
 * byte tells the two apart, so a plain request is sent to the same address over `https://`
 * instead. The byte is peeked, not read: TLS then reads the stream from its start, which
 * Android's TLS sockets need because they take no already-consumed bytes.
 */
internal object HttpsRedirect {

    /** TLS records start with their content type; a ClientHello is a handshake record. */
    private const val TLS_HANDSHAKE: Int = 0x16

    /** A request head larger than this is no browser's address-bar visit. */
    private const val MAX_HEAD_BYTES = 8 * 1024

    private val TLS_PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")

    private val HOST = Regex("""[A-Za-z0-9.\-]+(:[0-9]{1,5})?|\[[0-9A-Fa-f:.]+](:[0-9]{1,5})?""")
    private val TARGET = Regex("""/[\x21-\x7E]*""")

    /**
     * The connection as a server-side TLS socket, or null after a plain HTTP request was
     * answered with a redirect (or the peer closed before sending anything). [peek] returns
     * the first byte without consuming it, -1 at end of stream.
     */
    fun accept(client: Socket, tls: SSLContext, peek: (Socket) -> Int = ::peekFirstByte): SSLSocket? {
        val first = peek(client)
        if (first < 0) return null
        if (first == TLS_HANDSHAKE) {
            val peer = client.inetAddress.hostAddress
            return (tls.socketFactory.createSocket(client, peer, client.port, true) as SSLSocket).apply {
                useClientMode = false
                enabledProtocols = TLS_PROTOCOLS
            }
        }
        redirect(client, client.getInputStream())
        return null
    }

    /** MSG_PEEK on a dup of the socket's descriptor, waiting at most the socket's read timeout. */
    private fun peekFirstByte(client: Socket): Int = try {
        ParcelFileDescriptor.fromSocket(client).use { dup ->
            val fd = dup.fileDescriptor
            val poll = StructPollfd().apply {
                this.fd = fd
                events = OsConstants.POLLIN.toShort()
            }
            if (Os.poll(arrayOf(poll), client.soTimeout) == 0) throw SocketTimeoutException("no request")
            val byte = ByteArray(1)
            if (Os.recvfrom(fd, byte, 0, 1, OsConstants.MSG_PEEK, null) <= 0) -1 else byte[0].toInt() and 0xFF
        }
    } catch (e: ErrnoException) {
        throw IOException("peek failed", e)
    }

    private fun redirect(client: Socket, input: InputStream) {
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val target = lines.first().split(' ').getOrNull(1)?.takeIf { TARGET.matches(it) } ?: "/"
        val host = lines.drop(1)
            .firstOrNull { it.startsWith("host:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()
            ?.takeIf { HOST.matches(it) }
            ?: localHost(client)
        val response = "HTTP/1.1 308 Permanent Redirect\r\n" +
            "Location: https://$host$target\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(response.toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    /** The request head up to its blank line, or null when it never ends within the cap. */
    private fun readHead(input: InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        var tail = 0
        while (bytes.size() < MAX_HEAD_BYTES) {
            val next = input.read()
            if (next < 0) return null
            bytes.write(next)
            tail = (tail shl 8 or next) and 0xFFFFFFFF.toInt()
            if (tail == 0x0D0A0D0A) return bytes.toString(Charsets.ISO_8859_1.name())
        }
        return null
    }

    /** The address the browser reached, for a request that names no usable Host. */
    private fun localHost(client: Socket): String {
        val address = client.localAddress
        val host = if (address is Inet6Address) "[${address.hostAddress?.substringBefore('%')}]" else address.hostAddress
        return "$host:${client.localPort}"
    }
}
