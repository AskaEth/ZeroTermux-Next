package dev.zerotermux.ssh.data

import dev.zerotermux.ssh.SshConnectException
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode

/** What [SshFileStore.stat] reports: the file's size and modification time in epoch millis. */
internal data class SshFileInfo(val size: Long, val modifiedAtMs: Long)

/**
 * The file operations SFTP sync needs, kept free of cbssh types so `sync/data` can use them.
 * Paths are absolute on the server; [makeDirectories] creates every missing level of one.
 */
internal interface SshFileStore {
    /** Attributes of [path], or null when nothing exists there. */
    suspend fun stat(path: String): SshFileInfo?

    /**
     * The whole content of [path] up to [maxBytes], or null when nothing exists there; a file
     * past the cap fails rather than buffering whatever the server sends.
     */
    suspend fun read(path: String, maxBytes: Long): ByteArray?

    /** Replaces [path] with [data], creating it when missing. */
    suspend fun write(path: String, data: ByteArray)

    /** Creates [path] and any missing parents; an existing directory is fine, anything else fails. */
    suspend fun makeDirectories(path: String)

    /**
     * Whether [rename] may replace a file already at its target. Plain SFTP `SSH_FXP_RENAME`
     * cannot; a server advertising `posix-rename@openssh.com` can, when the client can send it.
     */
    val renameReplacesExisting: Boolean

    /** Moves [path] to [target], replacing an existing file there when the server allows it. */
    suspend fun rename(path: String, target: String)

    /** Deletes the file at [path]; a missing file is not an error. */
    suspend fun remove(path: String)

    /** The canonical absolute form of [path]; "." resolves to the sign-in's home directory. */
    suspend fun realpath(path: String): String
}

/**
 * [SshFileStore] over cbssh's [SftpClient]. Server-side status errors map onto
 * [SshConnectException] kinds the callers already translate: a status the server answered
 * with — a refused permission, a missing file, an unsupported request — reads as a remote
 * refusal, and only a lost connection reads as a connect-level failure.
 */
internal class SftpClientStore(
    private val sftp: SftpClient,
    private val posixRename: (suspend (oldPath: String, newPath: String) -> Unit)? = null,
) : SshFileStore {

    /**
     * sshlib's [SftpClient] reports the server's advertised extensions but cannot send an
     * extended request, so [posixRename] carries the `posix-rename@openssh.com` exchange on a
     * channel of its own; without both halves a rename over an existing target cannot work.
     */
    override val renameReplacesExisting: Boolean
        get() = posixRename != null && sftp.extensions.contains(SFTP_POSIX_RENAME)

    override suspend fun stat(path: String): SshFileInfo? {
        val attrs = when (val result = sftp.stat(path)) {
            is SftpResult.Success -> result.value
            is SftpResult.ServerError -> {
                if (result.statusCode == SftpStatusCode.NO_SUCH_FILE) return null
                throw result.toConnectException()
            }
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }
        return SshFileInfo(attrs.size ?: 0L, (attrs.mtime ?: 0) * 1000L)
    }

    override suspend fun read(path: String, maxBytes: Long): ByteArray? {
        val handle = open(path, SftpOpenFlag.READ) ?: return null
        try {
            val out = java.io.ByteArrayOutputStream()
            var offset = 0L
            var total = 0L
            while (true) {
                val chunk = when (val result = sftp.read(handle, offset, READ_CHUNK)) {
                    is SftpResult.Success -> result.value
                    is SftpResult.ServerError -> throw result.toConnectException()
                    is SftpResult.ProtocolError -> throw SshConnectException(
                        SshConnectException.Kind.Connect, result.message,
                    )
                    is SftpResult.IoError -> throw SshConnectException(
                        SshConnectException.Kind.Connect,
                        result.cause.message ?: "the SFTP connection failed",
                        result.cause,
                    )
                } ?: break
                if (chunk.isEmpty()) break
                total += chunk.size
                if (total > maxBytes) {
                    throw SshConnectException(
                        SshConnectException.Kind.Session,
                        "$path exceeds the read limit",
                    )
                }
                out.write(chunk)
                offset += chunk.size
            }
            return out.toByteArray()
        } finally {
            sftp.close(handle)
        }
    }

    override suspend fun write(path: String, data: ByteArray) {
        val handle = open(path, SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.TRUNCATE)
            ?: throw SshConnectException(
                SshConnectException.Kind.Session,
                "a directory in the path of $path does not exist",
            )
        try {
            // SSH_FXP_WRITE carries no count back, so a request is only known to have landed
            // when the server answers OK; each request stays within the packet size the SFTP
            // spec asks every server to accept, and the file's size is verified once at the end.
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + WRITE_CHUNK, data.size)
                val chunk = if (offset == 0 && end == data.size) {
                    data
                } else {
                    data.copyOfRange(offset, end)
                }
                when (val result = sftp.write(handle, offset.toLong(), chunk)) {
                    is SftpResult.Success -> Unit
                    is SftpResult.ServerError -> throw result.toConnectException()
                    is SftpResult.ProtocolError -> throw SshConnectException(
                        SshConnectException.Kind.Connect, result.message,
                    )
                    is SftpResult.IoError -> throw SshConnectException(
                        SshConnectException.Kind.Connect,
                        result.cause.message ?: "the SFTP connection failed",
                        result.cause,
                    )
                }
                offset = end
            }
            val written = when (val result = sftp.fstat(handle)) {
                is SftpResult.Success -> result.value.size
                is SftpResult.ServerError -> throw result.toConnectException()
                is SftpResult.ProtocolError -> throw SshConnectException(
                    SshConnectException.Kind.Connect, result.message,
                )
                is SftpResult.IoError -> throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    result.cause.message ?: "the SFTP connection failed",
                    result.cause,
                )
            }
            if (written != null && written != data.size.toLong()) {
                throw SshConnectException(
                    SshConnectException.Kind.Session,
                    "the server stored $written of ${data.size} bytes in $path",
                )
            }
        } finally {
            sftp.close(handle)
        }
    }

    override suspend fun makeDirectories(path: String) {
        // Walk the path segment by segment; SFTP has no mkdir -p, and a segment that already
        // exists as anything but a directory fails the stat check below.
        var current = if (path.startsWith('/')) "/" else ""
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            current = if (current == "/") "/$segment" else "$current/$segment"
            when (val result = sftp.stat(current)) {
                is SftpResult.Success -> requireDirectory(result.value, current)
                is SftpResult.ServerError -> {
                    if (result.statusCode != SftpStatusCode.NO_SUCH_FILE) throw result.toConnectException()
                    when (val made = sftp.mkdir(current)) {
                        is SftpResult.Success -> Unit
                        is SftpResult.ServerError -> {
                            // Another writer may have created it between the stat and the mkdir.
                            when (val again = sftp.stat(current)) {
                                is SftpResult.Success -> requireDirectory(again.value, current)
                                else -> throw made.toConnectException()
                            }
                        }
                        is SftpResult.ProtocolError -> throw SshConnectException(
                            SshConnectException.Kind.Connect, made.message,
                        )
                        is SftpResult.IoError -> throw SshConnectException(
                            SshConnectException.Kind.Connect,
                            made.cause.message ?: "the SFTP connection failed",
                            made.cause,
                        )
                    }
                }
                is SftpResult.ProtocolError -> throw SshConnectException(
                    SshConnectException.Kind.Connect, result.message,
                )
                is SftpResult.IoError -> throw SshConnectException(
                    SshConnectException.Kind.Connect,
                    result.cause.message ?: "the SFTP connection failed",
                    result.cause,
                )
            }
        }
    }

    override suspend fun rename(path: String, target: String) {
        val posix = posixRename
        if (posix != null && sftp.extensions.contains(SFTP_POSIX_RENAME)) {
            posix(path, target)
            return
        }
        when (val result = sftp.rename(path, target)) {
            is SftpResult.Success -> Unit
            is SftpResult.ServerError -> throw result.toConnectException()
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }
    }

    override suspend fun remove(path: String) {
        when (val result = sftp.remove(path)) {
            is SftpResult.Success -> Unit
            is SftpResult.ServerError -> {
                if (result.statusCode != SftpStatusCode.NO_SUCH_FILE) throw result.toConnectException()
            }
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }
    }

    override suspend fun realpath(path: String): String = when (val result = sftp.realpath(path)) {
        is SftpResult.Success -> result.value
        is SftpResult.ServerError -> throw result.toConnectException()
        is SftpResult.ProtocolError -> throw SshConnectException(
            SshConnectException.Kind.Connect, result.message,
        )
        is SftpResult.IoError -> throw SshConnectException(
            SshConnectException.Kind.Connect,
            result.cause.message ?: "the SFTP connection failed",
            result.cause,
        )
    }

    private suspend fun open(path: String, vararg flags: SftpOpenFlag): SftpFileHandle? =
        when (val result = sftp.open(path, flags.toSet(), SftpAttributes.EMPTY)) {
            is SftpResult.Success -> result.value
            is SftpResult.ServerError -> {
                if (result.statusCode == SftpStatusCode.NO_SUCH_FILE) null else throw result.toConnectException()
            }
            is SftpResult.ProtocolError -> throw SshConnectException(
                SshConnectException.Kind.Connect, result.message,
            )
            is SftpResult.IoError -> throw SshConnectException(
                SshConnectException.Kind.Connect,
                result.cause.message ?: "the SFTP connection failed",
                result.cause,
            )
        }

    /**
     * A stat hit only counts as "already there" for a directory: the file type rides in the
     * permissions' mode bits, and a segment that is a regular file must stop the walk — the
     * mkdir below would only fail later with a less precise error. Servers that report
     * permission bits without the type nibble keep the old lenient path.
     */
    private fun requireDirectory(attrs: SftpAttributes, path: String) {
        val mode = attrs.permissions ?: return
        val type = mode and S_IFMT
        if (type != 0 && type != S_IFDIR) {
            throw SshConnectException(
                SshConnectException.Kind.Session,
                "$path exists and is not a directory",
            )
        }
    }

    /**
     * A status the server sent back is its answer to the request, so it maps to
     * [SshConnectException.Kind.Session] — the remote refused — rather than to auth or
     * connect; PERMISSION_DENIED in particular must not read as a sign-in failure. Only a
     * lost connection stays a connect-level failure. The status code leads the message so
     * logs keep which refusal the server sent.
     */
    private fun SftpResult.ServerError.toConnectException(): SshConnectException {
        val kind = when (statusCode) {
            SftpStatusCode.NO_CONNECTION, SftpStatusCode.CONNECTION_LOST ->
                SshConnectException.Kind.Connect
            else -> SshConnectException.Kind.Session
        }
        return SshConnectException(kind, "$statusCode: $message")
    }

    private companion object {
        const val READ_CHUNK = 256 * 1024

        /**
         * The SFTP spec asks servers to accept write packets of at least 32 KiB; staying at
         * that floor keeps writes working against servers configured below the common 256 KiB
         * default. Reads can ask for more because a short DATA reply is legal and the loop
         * simply continues.
         */
        const val WRITE_CHUNK = 32 * 1024
        const val S_IFMT = 0xF000
        const val S_IFDIR = 0x4000
    }
}
