package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSyncConfiguration
import dev.zerotermux.mcp.McpSyncStatus
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSyncOps
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.data.SyncService

/**
 * The app's [McpSyncOps]: status and the run trigger over the process-wide
 * [SyncService] the settings page shares, so a sync the person starts and one an MCP
 * client starts are the same run on the same engine.
 *
 * [McpSyncStatus.configuration] carries only the non-secret target fields — the WebDAV
 * password, Workers token, key passphrase and SFTP credentials never cross this
 * interface. The outcome, timestamp and skipped-keys flag are the bookkeeping
 * [dev.zerotermux.sync.data.LocalSyncSettings] records when a run finishes, so they keep
 * naming the last finished run while a new one is in flight.
 */
internal class AppMcpSyncOps(
    private val service: SyncService,
) : McpSyncOps {

    override suspend fun status(): McpOpResult<McpSyncStatus> = McpOpResult.Ok(currentStatus())

    override suspend fun syncNow(): McpOpResult<McpSyncStatus> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))

    private fun currentStatus(): McpSyncStatus {
        val settings = service.settings
        val configuration = settings.configuration.value
        return McpSyncStatus(
            configured = configuration != null,
            running = service.status.value.running,
            outcome = settings.lastOutcome,
            at = settings.lastSyncAt.takeIf { it > 0 },
            keysSkippedForPassphrase = settings.lastKeysSkippedForPassphrase,
            configuration = configuration?.toMcp(),
        )
    }

    private fun SyncConfiguration.toMcp() = McpSyncConfiguration(
        method = method.name.lowercase(),
        address = address,
        username = username,
        directory = directory,
        port = port,
    )

    companion object {
        /** The ops instance [AppMcpBackend] serves; the service is the process-wide one. */
        fun create(context: Context): AppMcpSyncOps =
            AppMcpSyncOps(SyncServices.service(context.applicationContext))
    }
}
