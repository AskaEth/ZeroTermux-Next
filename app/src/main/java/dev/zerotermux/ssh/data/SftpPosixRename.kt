package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshConnectException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SftpStatusCode
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession

/** The OpenSSH SFTP extension name carried in the VERSION packet's extension list. */
internal const val SFTP_POSIX_RENAME = "posix-rename@openssh.com"

private const val SFTP_SUBSYSTEM = "sftp"
private const val SFTP_VERSION = 3
private const val POSIX_RENAME_REQUEST_ID = 1
private const val REQUEST_TIMEOUT_MS = 30_000L
private const val MAX_PACKET_BYTES = 1024 * 1024

// SFTP message types (draft-ietf-secsh-filexfer-02).
private const val MSG_INIT = 1
private const val MSG_VERSION = 2
private const val MSG_STATUS = 101
private const val MSG_EXTENDED = 200
private const val STATUS_OK = 0

/**
 * Sends `posix-rename@openssh.com` — the only SFTP rename allowed to replace an existing
 * target — over a dedicated subsystem channel. sshlib's SftpClient exposes the extensions
 * the server advertised but has no generic extended-request call, so this speaks the few
 * packets the exchange needs itself: INIT/VERSION, one EXTENDED, its STATUS.
 *
 * One channel per rename keeps the helper stateless; sync writes are rare enough that the
 * extra subsystem handshake costs less than tracking a second long-lived channel.
 */
internal class SftpPosixRenamer(private val client: SshClient) {

    suspend fun rename(oldPath: String, newPath: String) {
        val session = client.openSession() ?: throw SshConnectException(
            SshConnectException.Kind.Connect,
            "the server refused a session channel",
        )
        try {
            if (!session.requestSubsystem(SFTP_SUBSYSTEM)) {
                throw SshConnectException(
                    SshConnectException.Kind.Session,
                    "the server refused the SFTP subsystem",
                )
            }
            val answered = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                Exchange(session).rename(oldPath, newPath)
            }
            if (answered == null) {
                throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    "the posix-rename request timed out",
                )
            }
        } catch (e: ClosedReceiveChannelException) {
            throw SshConnectException(
                SshConnectException.Kind.Connect,
                "the SFTP channel closed during posix-rename",
                e,
            )
        } catch (e: SshConnectException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SshConnectException(
                SshConnectException.Kind.Connect,
                e.message ?: "the posix-rename request failed",
                e,
            )
        } finally {
            session.close()
        }
    }

    /** The packet exchange on one already-open SFTP subsystem channel. */
    private class Exchange(private val session: SshSession) {
        private var pending = ByteArray(0)

        suspend fun rename(oldPath: String, newPath: String) {
            writePacket(MSG_INIT, uint32(SFTP_VERSION))
            val (versionType, versionPayload) = readPacket()
            if (versionType != MSG_VERSION) {
                malformed("expected SSH_FXP_VERSION, got $versionType")
            }
            // The main SFTP channel already gated on the advertised set; this second check
            // keeps the helper honest if a server ever answers the two channels differently.
            if (!String(versionPayload, StandardCharsets.UTF_8).contains(SFTP_POSIX_RENAME)) {
                throw SshConnectException(
                    SshConnectException.Kind.Session,
                    "the server does not offer $SFTP_POSIX_RENAME",
                )
            }

            val name = SFTP_POSIX_RENAME.toByteArray(StandardCharsets.UTF_8)
            val old = oldPath.toByteArray(StandardCharsets.UTF_8)
            val new = newPath.toByteArray(StandardCharsets.UTF_8)
            val payload = ByteBuffer.allocate(4 + 4 + name.size + 4 + old.size + 4 + new.size)
            payload.putInt(POSIX_RENAME_REQUEST_ID)
            payload.putString(name)
            payload.putString(old)
            payload.putString(new)
            writePacket(MSG_EXTENDED, payload.array())

            while (true) {
                val (type, body) = readPacket()
                if (type != MSG_STATUS || body.size < 8) continue
                val status = ByteBuffer.wrap(body)
                if (status.getInt() != POSIX_RENAME_REQUEST_ID) continue
                val code = status.getInt()
                if (code == STATUS_OK) return
                // The message string is optional in practice: a packet that ends after
                // the status code has none to read. A corrupt length still fails as a
                // malformed packet through string()'s own check.
                val message = try {
                    status.string()
                } catch (e: BufferUnderflowException) {
                    ""
                }
                // A refused rename is a refused write, same as the statuses SftpClientStore maps.
                val kind = when (SftpStatusCode.fromCode(code)) {
                    SftpStatusCode.PERMISSION_DENIED -> SshConnectException.Kind.PermissionDenied
                    else -> SshConnectException.Kind.Session
                }
                throw SshConnectException(kind, "$code: $message")
            }
        }

        private suspend fun writePacket(type: Int, payload: ByteArray) {
            val frame = ByteBuffer.allocate(5 + payload.size)
            frame.putInt(payload.size + 1)
            frame.put(type.toByte())
            frame.put(payload)
            session.write(frame.array())
        }

        /** One SFTP packet is `uint32 length`, `byte type`, then `length - 1` payload bytes. */
        private suspend fun readPacket(): Pair<Int, ByteArray> {
            val length = ByteBuffer.wrap(readExact(4)).int
            if (length < 1 || length > MAX_PACKET_BYTES) {
                malformed("invalid SFTP packet length $length")
            }
            val body = readExact(length)
            return (body[0].toInt() and 0xFF) to body.copyOfRange(1, body.size)
        }

        private suspend fun readExact(count: Int): ByteArray {
            while (pending.size < count) {
                pending += session.stdout.receive()
            }
            val out = pending.copyOf(count)
            pending = pending.copyOfRange(count, pending.size)
            return out
        }

        private fun malformed(detail: String): Nothing = throw SshConnectException(
            SshConnectException.Kind.Connect,
            "malformed SFTP packet during posix-rename: $detail",
        )

        private fun ByteBuffer.putString(data: ByteArray) {
            putInt(data.size)
            put(data)
        }

        private fun ByteBuffer.string(): String {
            val size = getInt()
            if (size < 0 || size > remaining()) malformed("invalid string length $size")
            val bytes = ByteArray(size)
            get(bytes)
            return String(bytes, StandardCharsets.UTF_8)
        }
    }
}

private fun uint32(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
