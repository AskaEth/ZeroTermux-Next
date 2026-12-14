package dev.zerotermux.plugins

/**
 * One plugin's live status entry shown under the terminal top bar while a session
 * is open (doc/plugins.md, `terminalStatus`). Emitted by the plugin's resident
 * `terminalStatus` script as `{"status", "action"}` JSON lines.
 */
internal data class TerminalPluginStatus(
    val pluginId: String,
    val pluginName: LocalizedText,
    val status: String,
    /**
     * Optional contribution id (a `terminalActions`, `pages` or `panels` id of the same
     * plugin) the terminal UI may trigger when the user taps the status row.
     */
    val action: String? = null,
)
