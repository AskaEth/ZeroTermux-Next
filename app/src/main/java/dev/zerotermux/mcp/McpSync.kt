package dev.zerotermux.mcp

/** `sync/status` as it reports it; `configured` is false before sync settings exist. */
internal data class McpSyncStatus(
    val configured: Boolean,
    val running: Boolean,
    /** The last finished run's outcome word, e.g. "synced", "conflicts", "failed". */
    val outcome: String?,
    val at: Long?,
    /** Keys were skipped because the passphrase was missing or wrong. */
    val keysSkippedForPassphrase: Boolean,
    /** The configured target, when sync is set up; secrets never appear here. */
    val configuration: McpSyncConfiguration? = null,
)

/** The sync target settings `sync/status` reports; secrets never appear here. */
internal data class McpSyncConfiguration(
    /** "webdav", "workers" or "sftp". */
    val method: String,
    val address: String,
    val username: String,
    val directory: String,
    val port: Int,
)
