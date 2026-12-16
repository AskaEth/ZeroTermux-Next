package dev.zerotermux.mcp

import org.json.JSONArray
import org.json.JSONObject

/** One installed plugin as `plugins/list` reports it. */
internal data class McpPlugin(
    val id: String,
    val name: String,
    val version: String,
    val summary: String?,
    val enabled: Boolean,
    /** Capability words the manifest declares, e.g. "terminal-actions". */
    val capabilities: List<String>,
    /** Environment ids the plugin is scoped to; empty means every environment. */
    val environments: List<Long>,
    /** The installed package does not match its recorded hash. */
    val tampered: Boolean,
    /** The plugin declares a newer manifest schema than this build understands. */
    val outdatedSchema: Boolean,
    val developer: String?,
)

/** One entry of the downloadable catalog as `plugins/catalog` reports it. */
internal data class McpPluginCatalogEntry(
    val id: String,
    val name: String,
    val version: String,
    val summary: String?,
    val sizeBytes: Long,
)

/** `plugins/catalog` state: the catalog is still loading, ready, or unreachable. */
internal sealed interface McpPluginCatalogState {
    data object Loading : McpPluginCatalogState
    data class Ready(val entries: List<McpPluginCatalogEntry>) : McpPluginCatalogState
    data object Unavailable : McpPluginCatalogState
}

/** How an install finished, or why it did not. */
internal data class McpPluginInstallResult(
    val pluginId: String?,
    val name: String?,
    val message: String?,
)

/** How a plugin run finished, as `plugins/run` reports it. */
internal data class McpPluginRunOutcome(
    /** "succeeded", "failed", "cancelled", "interrupted" or "session_ended". */
    val status: String,
    val message: String?,
    /** The session the run opened, when it had one. */
    val sessionKey: String?,
    val exitCode: Int?,
)

/** One plugin page or panel summary reported by `plugins/contributions`. */
internal data class McpPluginUiSummary(
    val pluginId: String,
    val id: String,
    val title: String,
    val info: String?,
)

/** One plugin extra-keys layout reported by `plugins/contributions`. */
internal data class McpPluginKeyLayout(
    val pluginId: String,
    val key: String,
    val name: String,
    val rows: List<List<String>>,
)

/** Terminal palette colors in `#rrggbb` hex strings. */
internal data class McpPluginTerminalColors(
    val foreground: String,
    val background: String,
    val cursor: String?,
    val ansi: List<String>,
)

/** One plugin color scheme reported by `plugins/contributions`. */
internal data class McpPluginColorScheme(
    val pluginId: String,
    val key: String,
    val name: String,
    val colors: McpPluginTerminalColors,
)

/** One plugin terminal menu action reported by `plugins/contributions`. */
internal data class McpPluginTerminalAction(
    val pluginId: String,
    val pluginName: String,
    val id: String,
    val title: String,
)

/** Enabled plugin UI contributions reported by `plugins/contributions`. */
internal data class McpPluginContributions(
    val pages: List<McpPluginUiSummary>,
    val panels: List<McpPluginUiSummary>,
    val keyLayouts: List<McpPluginKeyLayout>,
    val colorSchemes: List<McpPluginColorScheme>,
    val terminalActions: List<McpPluginTerminalAction>,
)

/** Loaded plugin page or panel returned by `plugins/ui-open`. */
internal data class McpPluginUiOpenResult(
    val title: String?,
    val info: String?,
    val components: JSONArray,
    val values: JSONObject,
    val items: JSONArray,
    val options: JSONObject,
    val status: String,
    val progress: Double?,
    val message: String?,
)

/** Result of submitting a plugin page or panel via `plugins/ui-submit`. */
internal data class McpPluginUiSubmitResult(
    val ok: Boolean,
    val message: String?,
    val updates: JSONObject,
)
