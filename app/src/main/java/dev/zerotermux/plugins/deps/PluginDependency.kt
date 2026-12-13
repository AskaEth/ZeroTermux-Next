package dev.zerotermux.plugins.deps

import dev.zerotermux.plugins.compareVersions
import dev.zerotermux.plugins.isSemanticVersion

/**
 * One declared dependency of a plugin: another plugin's id plus the minimum version the
 * dependent needs (plugin.json `dependencies`, doc/plugins.md). [minVersion] is semantic
 * versioning; the manifest parser is what rejects a malformed one, so resolution can
 * compare it directly.
 */
internal data class PluginDependency(
    val pluginId: String,
    val minVersion: String,
)

/**
 * A plugin version as dependency resolution sees it: identity, version and declared
 * dependencies, nothing else. The wiring layer builds these from
 * `dev.zerotermux.plugins.InstalledPlugin` manifests and catalog items once plugin.json
 * carries `dependencies`; keeping the input this small is what lets the same resolver
 * serve file installs, catalog installs and updates without knowing where a version came
 * from.
 */
internal data class PluginDepNode(
    val id: String,
    val version: String,
    val dependencies: List<PluginDependency> = emptyList(),
)

/**
 * An installed plugin as the runtime dependency check sees it: [PluginDepNode] plus
 * [runnable], the plugin's own gates before dependency checks — enabled, not tampered,
 * not an outdated schema. The wiring layer computes it from `InstalledPlugin`; dependency
 * satisfaction is layered on top, so a runnable plugin whose dependencies fail is treated
 * as disabled for exactly the same reasons a tampered one is.
 */
internal data class InstalledDepNode(
    val id: String,
    val version: String,
    val dependencies: List<PluginDependency> = emptyList(),
    val runnable: Boolean,
)

/**
 * Whether [version] meets [minVersion]. Both sides must parse as semantic versions: a
 * malformed requirement never counts as satisfied, it surfaces as an unmet dependency
 * instead of silently passing.
 */
internal fun depVersionSatisfies(version: String, minVersion: String): Boolean =
    isSemanticVersion(version) && isSemanticVersion(minVersion) &&
        compareVersions(version, minVersion) >= 0
