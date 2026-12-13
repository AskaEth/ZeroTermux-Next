package dev.zerotermux.plugins.deps

import dev.zerotermux.plugins.compareVersions

/**
 * Install- and update-time dependency resolution (doc/plugins.md, plugin.json
 * `dependencies`): given the plugin version about to be installed or updated, the
 * installed plugins and the versions the download manifest offers, work out which
 * plugins must come along and which declared dependencies cannot be satisfied.
 *
 * The resolver is pure: it knows nothing about `.ztplugin` files, the catalog format or
 * where a version came from — the wiring layer adapts [InstalledPlugin] and catalog items
 * into [PluginDepNode]s. Satisfaction rules, in order for each declared edge:
 *
 * - an installed plugin whose version meets the minimum is left alone (its own dependency
 *   health is the runtime check's job, not this transaction's);
 * - otherwise the manifest's version is pulled in — installed or not, it becomes an
 *   install/update entry whose own dependencies are resolved transitively;
 * - whatever cannot be met is reported in [PluginDependencyResolution.unmet] with a
 *   reason the interface can word.
 *
 * Enabled state, tampering and schema age do not participate: resolution answers "can
 * this version set exist", the runtime check answers "does it run".
 */
internal fun resolvePluginDependencies(
    target: PluginDepNode,
    installed: List<PluginDepNode>,
    catalog: List<PluginDepNode>,
): PluginDependencyResolution = DependencyResolver(
    installedById = installed.associateBy { it.id },
    catalogById = catalog.associateBy { it.id },
).run(target)

/**
 * The depth-first walk behind [resolvePluginDependencies]. Member functions rather than
 * local ones so [visit] and [resolveEdge] can recurse into each other.
 */
private class DependencyResolver(
    private val installedById: Map<String, PluginDepNode>,
    private val catalogById: Map<String, PluginDepNode>,
) {
    // id → the version this transaction installs. The target seeds the map so a
    // dependency edge pointing back at it sees the incoming version, not the installed
    // one it replaces.
    private val selected = LinkedHashMap<String, PluginDepNode>()
    private val visiting = HashSet<String>()
    private val stack = mutableListOf<String>()
    private val unmet = mutableListOf<UnmetDependency>()
    private val order = mutableListOf<String>()

    fun run(target: PluginDepNode): PluginDependencyResolution {
        selected[target.id] = target
        visit(target)
        return PluginDependencyResolution(
            installs = order.map { selected.getValue(it) },
            unmet = unmet,
        )
    }

    private fun cycleThrough(depId: String): List<String> =
        stack.dropWhile { it != depId } + depId

    /** The highest version the device or manifest can field for [id], for failure details. */
    private fun bestKnownVersion(id: String): String? =
        listOfNotNull(installedById[id]?.version, catalogById[id]?.version)
            .maxWithOrNull { a, b -> compareVersions(a, b) }

    private fun visit(node: PluginDepNode) {
        visiting += node.id
        stack += node.id
        for (dep in node.dependencies) resolveEdge(node, dep)
        visiting -= node.id
        stack.removeAt(stack.lastIndex)
        order += node.id
    }

    private fun resolveEdge(from: PluginDepNode, dep: PluginDependency) {
        val depId = dep.pluginId
        if (depId in visiting) {
            unmet += UnmetDependency(
                pluginId = from.id,
                pluginVersion = from.version,
                dependency = dep,
                reason = UnmetDependencyReason.Circular(cycle = cycleThrough(depId)),
            )
            return
        }
        selected[depId]?.let { chosen ->
            if (depVersionSatisfies(chosen.version, dep.minVersion)) return
            unmet += UnmetDependency(
                pluginId = from.id,
                pluginVersion = from.version,
                dependency = dep,
                reason = UnmetDependencyReason.VersionTooLow(availableVersion = chosen.version),
            )
            return
        }
        val installedNode = installedById[depId]
        if (installedNode != null && depVersionSatisfies(installedNode.version, dep.minVersion)) {
            return
        }
        val catalogNode = catalogById[depId]
        if (catalogNode != null && depVersionSatisfies(catalogNode.version, dep.minVersion)) {
            selected[depId] = catalogNode
            visit(catalogNode)
            return
        }
        unmet += UnmetDependency(
            pluginId = from.id,
            pluginVersion = from.version,
            dependency = dep,
            reason = when {
                catalogNode == null && installedNode == null -> UnmetDependencyReason.NotFound
                catalogNode == null -> UnmetDependencyReason.NotInCatalog(
                    installedVersion = installedNode!!.version,
                )
                else -> UnmetDependencyReason.VersionTooLow(
                    availableVersion = bestKnownVersion(depId) ?: catalogNode.version,
                )
            },
        )
    }
}

/** [PluginDependencyResolution.installs] in dependency order: every entry's dependencies precede it, [target] last. */
internal data class PluginDependencyResolution(
    val installs: List<PluginDepNode>,
    /**
     * Every declared dependency that cannot be satisfied, one entry per failing edge.
     * Non-empty means the requested install or update cannot complete as declared; callers
     * must treat it as blocking even though [installs] still lists the resolvable part.
     */
    val unmet: List<UnmetDependency>,
) {
    /** True when every declared dependency resolved; false means [unmet] must block the install. */
    val satisfied: Boolean get() = unmet.isEmpty()
}

/** One dependency edge that resolution could not satisfy. */
internal data class UnmetDependency(
    /** The plugin whose declaration failed: its id and the version that declares the edge. */
    val pluginId: String,
    val pluginVersion: String,
    /** The dependency edge that failed. */
    val dependency: PluginDependency,
    val reason: UnmetDependencyReason,
)

/** Why a declared dependency cannot be satisfied; each variant maps to its own interface text. */
internal sealed interface UnmetDependencyReason {
    /** Neither an installed plugin nor a manifest entry carries the id. */
    data object NotFound : UnmetDependencyReason

    /**
     * The plugin is installed but absent from the download manifest, and the installed
     * version is below the minimum: the market cannot supply a new enough copy, so only a
     * manual install can satisfy it. [installedVersion] is what the device has.
     */
    data class NotInCatalog(val installedVersion: String) : UnmetDependencyReason

    /**
     * A manifest entry exists but its version — the highest the transaction can field —
     * is still below the minimum. [availableVersion] is that highest version.
     */
    data class VersionTooLow(val availableVersion: String) : UnmetDependencyReason

    /**
     * The dependency chain loops back on a plugin already being resolved; installing in
     * dependency order is impossible. [cycle] lists plugin ids from the re-entered plugin
     * through the current one and back to it, e.g. `[a, b, a]`.
     */
    data class Circular(val cycle: List<String>) : UnmetDependencyReason
}
