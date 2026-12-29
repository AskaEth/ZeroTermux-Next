package dev.zerotermux.environment.data

import kotlin.coroutines.coroutineContext
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Raised when writing the incoming archive fails due to insufficient disk space. */
internal class LegacySpaceException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * One-shot loopback receiver for migrating an existing Termux/ZeroTermux environment.
 *
 * Binds 127.0.0.1 with mutual random tokens, streams the tar archive directly to [target],
 * and removes partial files on failure or cancellation without logging tokens or commands.
 */
internal object LegacyTransfer {

    private const val TOKEN_BYTES = 16
    /** The single window a sender has to connect; the migration page's countdown shares it. */
    internal const val ACCEPT_TIMEOUT_MS = 5 * 60 * 1000L
    private const val HANDSHAKE_TIMEOUT_MS = 5_000
    private const val STREAM_TIMEOUT_MS = 30_000
    private const val MAX_HANDSHAKE_LINE_BYTES = 128
    private const val BUFFER_SIZE = 32 * 1024
    private const val PROGRESS_INTERVAL_NS = 100_000_000L
    private const val MIN_TAR_BYTES = 1024L
    private const val TAR_BLOCK_SIZE = 512
    private const val TAR_MAGIC_OFFSET = 257

    private val USTAR_MAGIC = "ustar".toByteArray(Charsets.US_ASCII)
    private val secureRandom = SecureRandom()

    suspend fun receive(
        target: File,
        onReady: (String) -> Unit,
        onProgress: (Long) -> Unit,
        acceptTimeoutMs: Long = ACCEPT_TIMEOUT_MS,
        handshakeTimeoutMs: Int = HANDSHAKE_TIMEOUT_MS,
        streamTimeoutMs: Int = STREAM_TIMEOUT_MS,
        progressIntervalNs: Long = PROGRESS_INTERVAL_NS,
    ) = withContext(Dispatchers.IO) {
        val clientToken = randomHexToken()
        val serverToken = randomHexToken()
        val trailer = "ZT_DONE_$serverToken".toByteArray(Charsets.US_ASCII)

        val serverSocket = ServerSocket()
        val activeClient = AtomicReference<Socket?>(null)
        val cancelled = AtomicBoolean(false)

        // Undispatched watcher runs its finally immediately on cancellation to unblock accept() or read().
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                cancelled.set(true)
                closeQuietly(activeClient.get())
                closeQuietly(serverSocket)
            }
        }

        var completed = false
        try {
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            serverSocket.reuseAddress = true
            serverSocket.bind(InetSocketAddress(loopback, 0), 4)

            onReady(buildCommand(serverSocket.localPort, clientToken, serverToken))

            val client = awaitVerifiedClient(
                serverSocket = serverSocket,
                activeClient = activeClient,
                cancelled = cancelled,
                clientToken = clientToken,
                acceptTimeoutMs = acceptTimeoutMs,
                handshakeTimeoutMs = handshakeTimeoutMs,
            )
            // Enforce one-shot transfer by closing the listener once a verified sender connects.
            closeQuietly(serverSocket)
            // Receiving starts when a verified sender is about to be confirmed, not on the
            // first payload byte; before that only the waiting command may be shown.
            onProgress(0L)

            try {
                client.soTimeout = streamTimeoutMs
                val out = client.getOutputStream()
                out.write((serverToken + "\n").toByteArray(Charsets.US_ASCII))
                out.flush()

                streamTarArchive(
                    input = client.getInputStream(),
                    target = target,
                    trailer = trailer,
                    cancelled = cancelled,
                    progressIntervalNs = progressIntervalNs,
                    onProgress = onProgress,
                )
                completed = true
            } finally {
                activeClient.set(null)
                closeQuietly(client)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            if (cancelled.get()) throw CancellationException("Legacy transfer cancelled", e)
            throw e
        } catch (e: SocketException) {
            if (cancelled.get()) throw CancellationException("Legacy transfer cancelled", e)
            throw e
        } finally {
            watcher.cancel()
            closeQuietly(activeClient.get())
            closeQuietly(serverSocket)
            if (!completed) {
                deletePartial(target)
            }
        }
    }

    private suspend fun awaitVerifiedClient(
        serverSocket: ServerSocket,
        activeClient: AtomicReference<Socket?>,
        cancelled: AtomicBoolean,
        clientToken: String,
        acceptTimeoutMs: Long,
        handshakeTimeoutMs: Int,
    ): Socket {
        val deadlineNanos = System.nanoTime() + acceptTimeoutMs * 1_000_000L
        while (true) {
            coroutineContext.ensureActive()
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) {
                throw SocketTimeoutException("Timed out waiting for legacy transfer connection")
            }
            serverSocket.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val candidate = serverSocket.accept()
            activeClient.set(candidate)
            if (cancelled.get()) {
                closeQuietly(candidate)
                activeClient.set(null)
                throw CancellationException("Legacy transfer cancelled")
            }
            if (verifyClientHandshake(candidate, clientToken, handshakeTimeoutMs)) {
                return candidate
            }
            // Drop unauthenticated or timed-out probes without aborting the listener.
            activeClient.set(null)
            closeQuietly(candidate)
        }
    }

    private fun verifyClientHandshake(
        socket: Socket,
        expectedToken: String,
        handshakeTimeoutMs: Int,
    ): Boolean = try {
        socket.soTimeout = handshakeTimeoutMs
        readHandshakeLine(socket.getInputStream()) == expectedToken
    } catch (_: IOException) {
        false
    }

    private fun readHandshakeLine(input: InputStream): String? {
        val bytes = ByteArray(MAX_HANDSHAKE_LINE_BYTES)
        var len = 0
        while (len < bytes.size) {
            val b = input.read()
            if (b == -1) return if (len == 0) null else String(bytes, 0, len, Charsets.US_ASCII)
            if (b == '\n'.code) {
                val trimmedLen = if (len > 0 && bytes[len - 1] == '\r'.code.toByte()) len - 1 else len
                return String(bytes, 0, trimmedLen, Charsets.US_ASCII)
            }
            bytes[len++] = b.toByte()
        }
        return null
    }

    private suspend fun streamTarArchive(
        input: InputStream,
        target: File,
        trailer: ByteArray,
        cancelled: AtomicBoolean,
        progressIntervalNs: Long,
        onProgress: (Long) -> Unit,
    ) {
        target.parentFile?.mkdirs()
        // Reserve trailer.size ahead of BUFFER_SIZE so each chunk writes at most once.
        val buf = ByteArray(BUFFER_SIZE + trailer.size)
        var buffered = 0
        val header = ByteArray(TAR_BLOCK_SIZE)
        var headerLen = 0
        var totalWritten = 0L
        var lastReportNs = System.nanoTime()
        var lastReportedBytes = 0L

        try {
            FileOutputStream(target, false).use { fileOut ->
                while (true) {
                    coroutineContext.ensureActive()
                    if (cancelled.get()) throw CancellationException("Legacy transfer cancelled")
                    val readCount = input.read(buf, buffered, BUFFER_SIZE)
                    if (readCount == -1) break
                    if (readCount == 0) continue

                    val total = buffered + readCount
                    if (total <= trailer.size) {
                        buffered = total
                        continue
                    }

                    val emitCount = total - trailer.size
                    if (headerLen < TAR_BLOCK_SIZE) {
                        val copyLen = minOf(emitCount, TAR_BLOCK_SIZE - headerLen)
                        System.arraycopy(buf, 0, header, headerLen, copyLen)
                        headerLen += copyLen
                    }
                    fileOut.write(buf, 0, emitCount)
                    totalWritten += emitCount

                    System.arraycopy(buf, emitCount, buf, 0, trailer.size)
                    buffered = trailer.size

                    val now = System.nanoTime()
                    if (now - lastReportNs >= progressIntervalNs && totalWritten > lastReportedBytes) {
                        lastReportNs = now
                        lastReportedBytes = totalWritten
                        onProgress(totalWritten)
                    }
                }
                fileOut.flush()
            }
        } catch (e: IOException) {
            throw mapWriteException(e)
        }

        // Require the exact trailer so a truncated stream or failed tar never commits.
        val hasValidTrailer = buffered == trailer.size &&
            (0 until trailer.size).all { buf[it] == trailer[it] }
        if (!hasValidTrailer) {
            throw IOException("Legacy transfer incomplete or tar failed")
        }
        if (!isValidTarHeaderAndSize(header, headerLen, totalWritten)) {
            throw IOException("Invalid tar archive stream")
        }
        if (totalWritten != lastReportedBytes) {
            onProgress(totalWritten)
        }
    }

    private fun isValidTarHeaderAndSize(header: ByteArray, headerLen: Int, totalWritten: Long): Boolean {
        if (headerLen < TAR_BLOCK_SIZE) return false
        if (totalWritten < MIN_TAR_BYTES || totalWritten % TAR_BLOCK_SIZE != 0L) return false
        for (i in USTAR_MAGIC.indices) {
            if (header[TAR_MAGIC_OFFSET + i] != USTAR_MAGIC[i]) return false
        }
        return true
    }

    private fun buildCommand(port: Int, clientToken: String, serverToken: String): String {
        val script = buildString {
            append("[ -n \"\$HOME\" ] && ")
            append("cd -- \"\$HOME/..\" && ")
            append("[ -d usr ] && [ -d home ] && ")
            append("exec 3<>/dev/tcp/127.0.0.1/").append(port).append(" && ")
            append("printf \"%s\\n\" \"").append(clientToken).append("\" >&3 && ")
            append("IFS= read -r -t 10 -u 3 s && ")
            append("[ \"\$s\" = \"").append(serverToken).append("\" ] && ")
            append("t=(usr home) && ")
            append("{ [ ! -e xinhao_system.infoJson ] || t+=(xinhao_system.infoJson); } && ")
            // Exclude home/storage only when it is a Termux-generated symlink directory to avoid dropping user files.
            append("ex=() && ")
            append("if [ -d home/storage ] && [ ! -L home/storage ]; then ")
            append("l=0; o=0; ")
            append("for p in home/storage/* home/storage/.[!.]* home/storage/..?*; do ")
            append("[ -e \"\$p\" ] || [ -L \"\$p\" ] || continue; ")
            append("if [ -L \"\$p\" ]; then l=1; else o=1; break; fi; ")
            append("done; ")
            append("if [ \"\$l\" -eq 1 ] && [ \"\$o\" -eq 0 ]; then ex=(--exclude=home/storage); fi; ")
            append("fi && ")
            append("tar \"\${ex[@]}\" -cpf - \"\${t[@]}\" >&3 && ")
            append("printf \"ZT_DONE_").append(serverToken).append("\" >&3")
        }
        return "bash -c '$script'"
    }

    internal fun mapWriteException(e: IOException): IOException =
        if (e.isNoSpace()) LegacySpaceException("Not enough space for legacy transfer", e) else e

    private fun randomHexToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        secureRandom.nextBytes(bytes)
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private fun IOException.isNoSpace(): Boolean =
        message?.contains("ENOSPC") == true || message?.contains("No space", ignoreCase = true) == true

    private fun deletePartial(target: File) {
        if (target.exists()) target.delete()
    }

    private fun closeQuietly(closeable: Closeable?) {
        if (closeable == null) return
        try {
            closeable.close()
        } catch (_: IOException) {
            // Cleanup errors during teardown do not override the primary outcome.
        }
    }
}
