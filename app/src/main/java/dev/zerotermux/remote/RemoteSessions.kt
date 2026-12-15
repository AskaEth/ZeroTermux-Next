package dev.zerotermux.remote

/** The remote view of one terminal session record. */
internal data class RemoteSession(
    val id: Long,
    val environmentId: Long,
    val number: Int,
    val directory: String,
    val title: String?,
    val lastCommand: String?,
    val lastActiveAt: Long,
    /** A foreground program still running in the session, such as an editor or a server. */
    val runningProgram: String?,
    /** The exit status the session's process reported; null while it runs. */
    val exitCode: Int?,
)
