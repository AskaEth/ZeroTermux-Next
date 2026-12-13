package dev.zerotermux.mcp

/**
 * A tool a plugin contributes through its MCP extension point. The app layer builds
 * these from installed manifests and plugin-provided tool listings; the tool layer
 * namespaces each name as `plugin.<pluginId>.<name>` so plugin tools can never shadow
 * built-in ones and stay inside the tool-name character set. Calls reach the plugin
 * through the app-side provider — the tool layer itself never touches plugins directly.
 */
internal data class McpPluginTool(
    /** The plugin's id, used for namespacing and for the call routing back. */
    val pluginId: String,
    /** The tool's own name inside the plugin, e.g. "deploy". */
    val name: String,
    val title: String?,
    val description: String,
    /** JSON Schema 2020-12 object describing `arguments`. */
    val inputSchema: org.json.JSONObject,
) {
    /** Wire-visible namespace name: `plugin.<pluginId>.<name>`. */
    val qualifiedName: String get() = "plugin.$pluginId.$name"
}
