package dev.zerotermux.app

import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.plugins.PluginDependencyFailure
import dev.zerotermux.plugins.PluginDependencyProgress
import dev.zerotermux.plugins.PluginDownloadFailure
import dev.zerotermux.plugins.PluginDownloadState
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.data.PluginPackageDownloads
import dev.zerotermux.plugins.data.PluginStore
import dev.zerotermux.plugins.deps.PluginDepNode
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The dependency half of a confirmed `.ztplugin` import (doc/plugins.md,
 * `dependencies`): [install] resolves the picked package's declared dependencies
 * against the installed plugins and the download manifest — the same inputs
 * `PluginStore.inspectPackage` uses — then downloads each catalog-supplied dependency
 * through the shared [PluginPackageDownloads] and installs it in dependency order
 * before the picked package itself goes through [PluginStore.importPackage].
 *
 * A dependency that cannot be downloaded or installed stops the pass: the picked
 * package is never attempted and dependencies already installed stay, since each is
 * a valid plugin on its own. Failures surface through [progress]; a null return
 * means the picked package was never attempted, while a non-null return is its own
 * install outcome — including [PluginImportResult.DependenciesUnmet] when the
 * re-resolution itself fails.
 */
internal class PluginDependencyInstaller(
    private val store: PluginStore,
    private val downloads: PluginPackageDownloads,
    private val catalogItems: () -> List<PluginItem>,
) {
    private val _progress = MutableStateFlow<PluginDependencyProgress?>(null)

    /**
     * The running or last failed dependency pass; null while idle or once the picked
     * package's own result is out. The confirm page shows it instead of a bare busy
     * indicator while [install] runs.
     */
    val progress: StateFlow<PluginDependencyProgress?> = _progress.asStateFlow()

    /**
     * Installs [file] and the dependencies its manifest declares, in dependency order.
     * @return the picked package's [PluginImportResult], or null when a dependency
     *   install failed first — [progress] then holds a [PluginDependencyProgress.Failed].
     */
    suspend fun install(file: File): PluginImportResult? {
        _progress.value = null
        val items = catalogItems()
        val catalog = items.map { PluginDepNode(it.id, it.version, it.manifest.dependencies) }
        val ready = when (val inspection = store.inspectPackage(file, catalog)) {
            is PluginInspection.Ready -> inspection
            is PluginInspection.Rejected ->
                return PluginImportResult.Rejected(inspection.reason, inspection.detail)
            is PluginInspection.NeedsNewerApp ->
                return PluginImportResult.NeedsNewerApp(inspection.minAppVersion)
        }
        val resolution = ready.dependencyResolution
            ?: return store.importPackage(file, catalog)
        if (!resolution.satisfied) {
            return PluginImportResult.DependenciesUnmet(resolution.unmet)
        }
        val itemsById = items.associateBy { it.id }
        for (dep in resolution.installs.filterNot { it.id == ready.manifest.id }) {
            val item = itemsById[dep.id]
            if (item == null) {
                // Resolution only selects catalog nodes, so a miss means the catalog
                // changed between the page's inspection and this install.
                _progress.value = PluginDependencyProgress.Failed(
                    dep.id,
                    dep.version,
                    PluginDependencyFailure.Download(PluginDownloadFailure.Unreachable),
                )
                return null
            }
            _progress.value = PluginDependencyProgress.Downloading(dep.id, dep.version, 0, item.size)
            val state = downloads.download(item.toPackageRequest(installScope = null)) { done, total ->
                _progress.value = PluginDependencyProgress.Downloading(dep.id, dep.version, done, total)
            }
            when (state) {
                is PluginDownloadState.Downloading -> error("download() resolves to a terminal state")
                is PluginDownloadState.Failed -> {
                    _progress.value = PluginDependencyProgress.Failed(
                        dep.id,
                        dep.version,
                        PluginDependencyFailure.Download(state.kind),
                    )
                    return null
                }
                is PluginDownloadState.Ready -> {
                    _progress.value = PluginDependencyProgress.Installing(dep.id, dep.version)
                    val depResult = try {
                        store.importPackage(state.file, catalog)
                    } finally {
                        state.file.delete()
                    }
                    if (depResult !is PluginImportResult.Installed) {
                        _progress.value = PluginDependencyProgress.Failed(
                            dep.id,
                            dep.version,
                            PluginDependencyFailure.Install(depResult),
                        )
                        return null
                    }
                }
            }
        }
        _progress.value = PluginDependencyProgress.Installing(ready.manifest.id, ready.manifest.version)
        val result = store.importPackage(file, catalog)
        _progress.value = null
        return result
    }
}
