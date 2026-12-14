package dev.zerotermux.mcp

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
