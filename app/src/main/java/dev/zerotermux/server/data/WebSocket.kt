package dev.zerotermux.server.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The RFC 6455 surface the remote terminal channel needs: the server-side handshake
 * answer ([upgradeHeaders]), then one [WebSocketSession] per upgraded connection that
 * reassembles masked client frames — fragmentation included — answers ping with pong,
 * and speaks close. Only what a terminal channel uses is implemented: text and binary
 * messages, no permessage-deflate, no extensions.
 */
internal object WebSocket {

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    /** `Sec-WebSocket-Accept` for [clientKey]: base64(SHA-1(key + GUID)). */
    fun acceptKey(clientKey: String): String =
        Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest("$clientKey$GUID".toByteArray(Charsets.ISO_8859_1)),
        )

    /**
     * The 101 response headers when [head] is a well-formed WebSocket upgrade —
     * GET, `Upgrade: websocket`, `Connection: upgrade`, a key and version 13 — or null
     * when it is not one. Callers route non-matches to ordinary HTTP handling.
     */
    fun upgradeHeaders(head: HttpRequestHead): List<Pair<String, String>>? {
        if (head.method != "GET") return null
        val key = head.header("Sec-WebSocket-Key")?.takeIf { it.isNotBlank() } ?: return null
        if (head.header("Sec-WebSocket-Version") != "13") return null
        if (!head.headerValues("Upgrade").any { hasToken(it, "websocket") }) return null
        if (!head.headerValues("Connection").any { hasToken(it, "upgrade") }) return null
        return listOf(
            "Upgrade" to "websocket",
            "Connection" to "Upgrade",
            "Sec-WebSocket-Accept" to acceptKey(key),
        )
    }

    private fun hasToken(headerValue: String, token: String): Boolean =
        headerValue.split(',').any { it.trim().equals(token, ignoreCase = true) }
}

/** One assembled WebSocket message from the peer. */
internal sealed interface WsMessage {
    data class Text(val text: String) : WsMessage
    data class Binary(val bytes: ByteArray) : WsMessage

    /** The peer's close frame: [code] is 1005 when it sent none, [reason] may be empty. */
    data class Close(val code: Int, val reason: String) : WsMessage
}

/** The session is over because the peer broke the protocol; [closeCode] goes in our close frame. */
internal class WsException(val closeCode: Int) : Exception("WebSocket protocol error $closeCode")

/**
 * One upgraded connection's frame pump. Reads are strict — client frames must be
 * masked, control frames finite and unfragmented, messages under [MAX_MESSAGE_BYTES] —
 * and every protocol violation throws [WsException] so the caller can answer with the
 * matching close code before the socket dies. Writes serialize through one mutex so the
 * terminal pump's output thread and its input reader never interleave frames.
 *
 * After a close frame is sent or received, sends become no-ops and [next] returns null;
 * a clean TCP EOF before any frame also ends the session with null.
 */
internal class WebSocketSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val nowNanos: () -> Long = System::nanoTime,
    private val onClose: () -> Unit = {},
) {
    private val writeMutex = Mutex()

    @Volatile private var closeSent = false
    @Volatile private var peerClosed = false
    @Volatile private var lastInboundNanos = nowNanos()

    /** Whether a valid frame (including pong) arrived at or after [sinceNanos]. */
    fun hasInboundSince(sinceNanos: Long): Boolean = lastInboundNanos >= sinceNanos

    val isClosed: Boolean
        get() = closeSent || peerClosed

    /**
     * The next complete message, reassembling fragments; null once the session ended
     * (peer close already reported, or clean EOF). Ping is answered inside the read loop,
     * pong is ignored, and a close frame comes back as [WsMessage.Close] exactly once.
     */
    suspend fun next(): WsMessage? {
        if (peerClosed) return null
        var messageOpcode = -1
        var fragments = java.io.ByteArrayOutputStream()
        while (true) {
            val frame = readFrame() ?: return null
            when {
                frame.opcode == OPCODE_CLOSE -> {
                    if (!closeSent) {
                        sendClose(frame.code.takeIf { it != 1005 } ?: 1000)
                    }
                    peerClosed = true
                    return WsMessage.Close(frame.code, frame.reason)
                }
                frame.opcode == OPCODE_PING -> {
                    sendRaw(OPCODE_PONG, frame.payload)
                    continue
                }
                frame.opcode == OPCODE_PONG -> continue
                frame.opcode == OPCODE_CONTINUATION -> {
                    if (messageOpcode < 0) throw WsException(1002)
                    append(frame.payload, fragments)
                    if (!frame.fin) continue
                    return finish(messageOpcode, fragments)
                }
                frame.opcode == OPCODE_TEXT || frame.opcode == OPCODE_BINARY -> {
                    if (messageOpcode >= 0) throw WsException(1002)
                    messageOpcode = frame.opcode
                    fragments = java.io.ByteArrayOutputStream()
                    append(frame.payload, fragments)
                    if (!frame.fin) continue
                    return finish(messageOpcode, fragments)
                }
                else -> throw WsException(1002)
            }
        }
    }

    suspend fun sendText(text: String) = sendData(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    suspend fun sendBinary(bytes: ByteArray) = sendData(OPCODE_BINARY, bytes)

    /** Sends a control ping frame; dropped once the session is closing or closed. */
    suspend fun sendPing(payload: ByteArray = ByteArray(0)) {
        if (closeSent || peerClosed) return
        sendRaw(OPCODE_PING, payload)
    }

    /** Close handshake: idempotent, and later sends are dropped. */
    suspend fun sendClose(code: Int = 1000, reason: String = "") {
        if (closeSent) return
        closeSent = true
        sendRaw(OPCODE_CLOSE, buildClosePayload(code, reason))
    }

    /** Ends the session; best-effort close frame, then closes the underlying transport. */
    suspend fun close() {
        peerClosed = true
        try {
            // A writer blocked in a write may hold writeMutex: do not wait for it, close the transport so the blocked read and write return.
            if (!closeSent && writeMutex.tryLock()) {
                try {
                    if (!closeSent) {
                        closeSent = true
                        val payload = buildClosePayload(1000, "")
                        output.write(header(OPCODE_CLOSE, payload.size))
                        output.write(payload)
                        output.flush()
                    }
                } finally {
                    writeMutex.unlock()
                }
            }
        } catch (_: IOException) {
            // The peer may already be gone; closing the transport still unblocks readers.
        } finally {
            onClose()
        }
    }

    private fun buildClosePayload(code: Int, reason: String): ByteArray {
        val reasonBytes = reason.toByteArray(Charsets.UTF_8).copyOf(MAX_CLOSE_REASON_BYTES)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = (code shr 8).toByte()
        payload[1] = code.toByte()
        reasonBytes.copyInto(payload, 2)
        return payload
    }

    private suspend fun sendData(opcode: Int, payload: ByteArray) {
        if (closeSent || peerClosed) return
        sendRaw(opcode, payload)
    }

    private suspend fun sendRaw(opcode: Int, payload: ByteArray) {
        writeMutex.withLock {
            output.write(header(opcode, payload.size))
            output.write(payload)
            output.flush()
        }
    }

    private class Frame(
        val fin: Boolean,
        val opcode: Int,
        val payload: ByteArray,
        val masked: Boolean,
        val code: Int = 1005,
        val reason: String = "",
    )

    /** One frame off the wire; null only on a clean EOF before the first header byte. */
    private fun readFrame(): Frame? {
        val first = readByteOrNull() ?: return null
        val second = readByte() ?: throw WsException(1002)
        val fin = first.toInt() and 0x80 != 0
        if (first.toInt() and 0x70 != 0) throw WsException(1002)
        val opcode = first.toInt() and 0x0F
        // Reserved opcodes are refused before their payload is ever read.
        if (opcode !in VALID_OPCODES) throw WsException(1002)
        val masked = second.toInt() and 0x80 != 0
        // RFC 6455: a client masks every frame it sends, control frames included.
        if (!masked) throw WsException(1002)
        var length = (second.toInt() and 0x7F).toLong()
        when (length) {
            126L -> {
                val b0 = readByte() ?: throw WsException(1002)
                val b1 = readByte() ?: throw WsException(1002)
                length = ((b0.toInt() and 0xFF) shl 8 or (b1.toInt() and 0xFF)).toLong()
                if (length < 126) throw WsException(1002)
            }
            127L -> {
                val buf = ByteArray(8)
                if (!readFullyOrNull(buf)) return null
                length = ByteBuffer.wrap(buf).long
                if (length < 0 || length < 65536) throw WsException(1002)
            }
        }
        // Control frames are never fragmented and carry at most 125 bytes.
        if (opcode >= OPCODE_CLOSE && (!fin || length > 125)) throw WsException(1002)
        // Data frames are capped before allocation: the assembled-message check in
        // append() cannot help a single frame that would not fit in memory.
        if (opcode < OPCODE_CLOSE && length > MAX_MESSAGE_BYTES) throw WsException(1009)
        if (length > Int.MAX_VALUE) throw WsException(1009)
        val mask = ByteArray(4)
        if (!readFullyOrNull(mask)) return null
        val payload = ByteArray(length.toInt())
        if (!readFullyOrNull(payload)) return null
        for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        lastInboundNanos = nowNanos()
        if (opcode == OPCODE_CLOSE) {
            var code = 1005
            var reason = ""
            if (payload.size >= 2) {
                code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                if (payload.size > 2) {
                    reason = decodeUtf8(payload.copyOfRange(2, payload.size))
                }
            }
            return Frame(fin, opcode, payload, masked, code, reason)
        }
        return Frame(fin, opcode, payload, masked)
    }

    private fun finish(opcode: Int, fragments: java.io.ByteArrayOutputStream): WsMessage {
        val bytes = fragments.toByteArray()
        return when (opcode) {
            OPCODE_TEXT -> WsMessage.Text(decodeUtf8(bytes))
            else -> WsMessage.Binary(bytes)
        }
    }

    private fun append(payload: ByteArray, fragments: java.io.ByteArrayOutputStream) {
        if (fragments.size() + payload.size > MAX_MESSAGE_BYTES) throw WsException(1009)
        fragments.write(payload)
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        throw WsException(1007)
    }

    private fun header(opcode: Int, length: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(14)
        out.write(0x80 or opcode)
        when {
            length < 126 -> out.write(length)
            length < 65536 -> {
                out.write(126)
                out.write(length shr 8)
                out.write(length and 0xFF)
            }
            else -> {
                out.write(127)
                var shift = 56
                while (shift >= 0) {
                    out.write((length.toLong() shr shift).toInt() and 0xFF)
                    shift -= 8
                }
            }
        }
        return out.toByteArray()
    }

    private fun readByteOrNull(): Int? {
        val b = try {
            input.read()
        } catch (e: IOException) {
            return null
        }
        return b.takeIf { it >= 0 }
    }

    private fun readByte(): Int? = readByteOrNull()

    /** Fills [out]; false when this side closed the connection, a protocol error when the peer dropped it. */
    private fun readFullyOrNull(out: ByteArray): Boolean {
        var offset = 0
        while (offset < out.size) {
            val read = try {
                input.read(out, offset, out.size - offset)
            } catch (_: IOException) {
                if (isClosed) return false
                throw WsException(1002)
            }
            if (read < 0) {
                if (isClosed) return false
                throw WsException(1002)
            }
            offset += read
        }
        return true
    }

    private companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_TEXT = 0x1
        const val OPCODE_BINARY = 0x2
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA
        val VALID_OPCODES = setOf(OPCODE_CONTINUATION, OPCODE_TEXT, OPCODE_BINARY, OPCODE_CLOSE, OPCODE_PING, OPCODE_PONG)

        /** Terminal input is small; 1 MiB leaves room for large pastes, not for abuse. */
        const val MAX_MESSAGE_BYTES = 1024 * 1024
        const val MAX_CLOSE_REASON_BYTES = 120
    }
}
