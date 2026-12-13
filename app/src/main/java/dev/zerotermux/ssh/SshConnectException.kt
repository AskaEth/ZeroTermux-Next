package dev.zerotermux.ssh

/**
 * Why establishing an SSH connection failed. [kind] lets the caller pick the message without
 * parsing [message]; the underlying library error, when there is one, is [cause].
 */
internal class SshConnectException(
    val kind: Kind,
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Kind {
        /** The server could not be reached, or the SSH handshake or a request failed. */
        Connect,

        /** The person refused the host key the server presented. */
        HostKeyRefused,

        /** Every sign-in the server allows was rejected or declined. */
        AuthFailed,

        /** The server refused a request after sign-in — a channel, or an SFTP file operation. */
        Session,

        /** The server refused a file operation for lack of permission — e.g. SFTP on a read-only location. */
        PermissionDenied,
    }
}
