package dev.zerotermux.plugins

/**
 * Where the dependency installs a confirmed `.ztplugin` import runs stand
 * (doc/plugins.md, `dependencies`): before the picked package itself, every dependency
 * the download manifest can supply is downloaded, verified and installed in dependency
 * order. The confirm page collects this flow to say which plugin is being fetched or
 * installed and to report where a failure stopped the pass; it stays null while no
 * pass runs and once the picked package's own install result is out.
 */
internal sealed interface PluginDependencyProgress {
    /**
     * Downloading [pluginId] [version]'s package; [downloadedBytes] and [totalBytes]
     * mean what [PluginDownloadState.Downloading]'s do.
     */
    data class Downloading(
        val pluginId: String,
        val version: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : PluginDependencyProgress

    /** [pluginId] [version]'s package is verified and being installed. */
    data class Installing(val pluginId: String, val version: String) : PluginDependencyProgress

    /** The pass stopped at [pluginId] [version]; [failure] says which stage and why. */
    data class Failed(
        val pluginId: String,
        val version: String,
        val failure: PluginDependencyFailure,
    ) : PluginDependencyProgress
}

/** Why a dependency install stopped; the confirm page maps each variant to its own text. */
internal sealed interface PluginDependencyFailure {
    /** The package download failed; [kind] is the PluginDownloadFailure the downloader reported. */
    data class Download(val kind: PluginDownloadFailure) : PluginDependencyFailure

    /**
     * The verified package failed to install; [result] is what the store's import
     * returned — never [PluginImportResult.Installed].
     */
    data class Install(val result: PluginImportResult) : PluginDependencyFailure
}
