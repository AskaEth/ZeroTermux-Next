package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSyncConfigurePatch
import dev.zerotermux.mcp.McpSyncSettings
import dev.zerotermux.mcp.McpSyncStatus

/**
 * The sync-side operations the `sync/` tools call. Implemented in the `app`
 * layer over `sync/`'s status flow and run trigger; secrets (passphrases, keys)
 * never cross this interface — [McpSyncStatus.configuration] carries only the
 * non-secret target fields.
 */
internal interface McpSyncOps {
    suspend fun status(): McpOpResult<McpSyncStatus>

    /**
     * Starts a sync pass and resolves when it settles — synced, conflicted,
     * failed, or parked waiting for a person (passphrase prompt, conflict
     * resolution). The result is the status after the run.
     */
    suspend fun syncNow(): McpOpResult<McpSyncStatus>

    /** Reads non-secret sync settings and credential-presence flags; never returns secrets. */
    suspend fun settings(): McpOpResult<McpSyncSettings>

    /** Updates sync settings and seals any provided credentials on the device. */
    suspend fun configure(patch: McpSyncConfigurePatch): McpOpResult<McpSyncSettings>
}
