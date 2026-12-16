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

/**
 * Sync settings `sync/settings` and `sync/configure` report. Secrets (WebDAV password,
 * Workers token, key-sync passphrase) never cross this boundary — only their
 * saved/unreadable flags do.
 */
internal data class McpSyncSettings(
    val configured: Boolean,
    /** "webdav", "workers" or "sftp", or null before sync is configured. */
    val method: String?,
    val address: String?,
    val username: String?,
    val directory: String?,
    val port: Int?,
    /** "password" or "key" for SFTP, or null when unconfigured. */
    val authMethod: String?,
    val keyId: String?,
    val autoSync: Boolean,
    val keySyncEnabled: Boolean,
    val webdavPasswordSet: Boolean,
    val webdavPasswordUnreadable: Boolean = false,
    val workersTokenSet: Boolean,
    val workersTokenUnreadable: Boolean = false,
)

/**
 * Partial update for `sync/configure`. Secret fields ([webdavPassword], [workersToken],
 * [passphrase]) are write-only; omitting them leaves existing credentials untouched.
 * Passing `""` clears that secret (or disables key sync for [passphrase]).
 */
internal data class McpSyncConfigurePatch(
    val method: String? = null,
    val address: String? = null,
    val username: String? = null,
    val directory: String? = null,
    val port: Int? = null,
    val authMethod: String? = null,
    val keyId: String? = null,
    val keyIdSet: Boolean = false,
    val autoSync: Boolean? = null,
    val webdavPassword: String? = null,
    val webdavPasswordSet: Boolean = false,
    val workersToken: String? = null,
    val workersTokenSet: Boolean = false,
    val passphrase: String? = null,
    val passphraseSet: Boolean = false,
    val currentPassphrase: String? = null,
) {
    val isEmpty: Boolean
        get() = method == null && address == null && username == null &&
            directory == null && port == null && authMethod == null && !keyIdSet &&
            autoSync == null && !webdavPasswordSet && !workersTokenSet &&
            !passphraseSet && currentPassphrase == null
}
