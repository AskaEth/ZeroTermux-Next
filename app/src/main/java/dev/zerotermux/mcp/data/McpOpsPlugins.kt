package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginContributions
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpPluginUiOpenResult
import dev.zerotermux.mcp.McpPluginUiSubmitResult
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpToolResult
import org.json.JSONObject

/**
 * The plugin-side operations the `plugins/` tools call. Implemented in the
 * `app` layer over `plugins/data/PluginStore`, `PluginPackageDownloads` and
 * `PluginRuns`; plugin-contributed MCP tools arrive through
 * [McpPluginToolProvider], which the wiring task fills in.
 */
internal interface McpPluginOps {
    /** Every installed plugin with its enabled and integrity state. */
    suspend fun list(): McpOpResult<List<McpPlugin>>

    /** The downloadable catalog's current state (loading, ready or unreachable). */
    suspend fun catalog(): McpOpResult<McpPluginCatalogState>

    /**
     * Downloads and installs the catalog entry [pluginId]; resolves when the
     * install finishes or fails. [progress] reports download fraction while it
     * runs and may be null.
     */
    suspend fun install(pluginId: String, progress: McpProgressSink?): McpOpResult<McpPluginInstallResult>

    suspend fun setEnabled(pluginId: String, enabled: Boolean): McpOpResult<Unit>
    suspend fun uninstall(pluginId: String): McpOpResult<Unit>

    /**
     * Runs one contribution of an installed plugin — a terminal action,
     * environment action or panel — inside [environmentId]. [values] carries the
     * panel's submitted fields or the action's parameters, already parsed.
     */
    suspend fun run(
        pluginId: String,
        contributionId: String,
        environmentId: Long,
        values: JSONObject?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginRunOutcome>

    /** Lists UI contributions of enabled plugins. */
    suspend fun contributions(): McpOpResult<McpPluginContributions>

    /** Opens a plugin page or panel in [environmentId] and returns its component model and initial state. */
    suspend fun uiOpen(
        pluginId: String,
        targetId: String,
        environmentId: Long,
    ): McpOpResult<McpPluginUiOpenResult>

    /** Submits a component event on a plugin page or panel in [environmentId]. */
    suspend fun uiSubmit(
        pluginId: String,
        targetId: String,
        environmentId: Long,
        component: String,
        values: JSONObject?,
        rowId: String?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginUiSubmitResult>
}

/**
 * The extension point for plugin-provided MCP tools. The app layer implements
 * it once plugins can declare MCP tools; until then the wiring task supplies an
 * implementation answering an empty list, and `tools/list`/`tools/call` behave
 * exactly as if no plugin tools existed.
 *
 * Contract: [tools] must be total — a plugin whose listing fails is skipped by
 * the implementation rather than failing the whole call, because one bad plugin
 * must not hide the built-in catalog. Implementations should cache listings
 * briefly; the dispatcher calls [tools] on every `tools/list` and every
 * `tools/call` that misses the built-in catalog.
 *
 * Totality also means never throwing: a throw is a bug and surfaces — `call`
 * still answers a generic logged failure, while `tools` propagates as an
 * INTERNAL_ERROR on `tools/call` or out of `tools/list` — not a silently
 * emptied catalog.
 */
internal interface McpPluginToolProvider {
    /** The plugin tools currently offered, already namespaced via [McpPluginTool.qualifiedName]. */
    suspend fun tools(): List<McpPluginTool>

    /**
     * Routes a call to [tool]'s plugin. The returned [McpToolResult] is passed
     * to the client unchanged, so implementations map plugin failures onto
     * [dev.zerotermux.mcp.McpToolError] themselves.
     */
    suspend fun call(tool: McpPluginTool, arguments: JSONObject): McpToolResult
}
