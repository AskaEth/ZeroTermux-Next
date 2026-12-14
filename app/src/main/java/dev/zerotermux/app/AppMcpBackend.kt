package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.mcp.McpPendingConfirmation
import dev.zerotermux.mcp.data.McpBackend
import dev.zerotermux.mcp.data.McpConfirmationGate
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's [McpBackend]: the operations the MCP tools call, assembled over the same
 * backends the interface uses. The per-zone implementations land one feature area at
 * a time; until a zone's implementation exists its operations answer
 * `McpFailReason.Unsupported` rather than failing silently, which is the contract the
 * ops interfaces define for operations the build cannot serve yet.
 *
 * [confirmations] is the person-facing rendezvous `sessions/run-command` waits on;
 * its [pendingConfirmations] flow is what the notification and terminal-page wiring
 * observes.
 */
internal object AppMcpBackend {
    private val confirmations = McpConfirmationGate()

    /** Command confirmations currently waiting for the person on the device, oldest first. */
    val pendingConfirmations: StateFlow<List<McpPendingConfirmation>>
        get() = confirmations.pending

    fun create(context: Context): McpBackend {
        val app = context.applicationContext
        return McpBackend(
            environments = AppMcpUnsupportedOps.environments,
            sessions = AppMcpUnsupportedOps.sessions,
            files = AppMcpFileOps.create(app),
            ssh = AppMcpSshOps.create(app),
            plugins = AppMcpUnsupportedOps.plugins,
            sync = AppMcpUnsupportedOps.sync,
            profiles = AppMcpUnsupportedOps.profiles,
            settings = AppMcpUnsupportedOps.settings,
            pluginTools = AppMcpUnsupportedOps.pluginTools,
            confirmations = confirmations,
        )
    }
}
