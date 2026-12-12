package dev.zerotermux.app

import dev.zerotermux.plugins.PluginDownloadState

/**
 * The finished plugin download allowed to take over the confirm page, or null while
 * that page is already open. The page belongs to the package it shows: another Ready
 * download waits for the page to close instead of silently replacing the pending
 * import — and orphaning the file the user was about to confirm.
 */
internal fun pluginImportHandoff(
    states: Map<String, PluginDownloadState>,
    importPageOpen: Boolean,
): Pair<String, PluginDownloadState.Ready>? {
    if (importPageOpen) return null
    val entry = states.entries.firstOrNull { it.value is PluginDownloadState.Ready }
        ?: return null
    return entry.key to entry.value as PluginDownloadState.Ready
}
