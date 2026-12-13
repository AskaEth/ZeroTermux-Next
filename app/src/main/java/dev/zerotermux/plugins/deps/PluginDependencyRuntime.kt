package dev.zerotermux.plugins.deps

/**
 * Runtime dependency health (doc/plugins.md, plugin.json `dependencies`): which installed
 * plugins may actually run given what is installed. A plugin counts as active only when
 * its own gates pass ([InstalledDepNode.runnable]) AND every declared dependency is met
 * by an active plugin — so a missing, too-old or itself-disabled dependency disables the
 * dependent exactly like tampering does, and the disablement cascades down the chain.
 *
 * The active set is the greatest fixpoint: start from every runnable plugin and remove
 * the ones whose dependencies fail until nothing changes. A cycle whose members all
 * satisfy each other's version requirements stays active — install-time resolution
 * already rejects cycles, so one seen here comes from sideloaded or legacy packages and
 * is treated like any other satisfied set.
 *
 * [evaluatePluginDependencies] is pure; the wiring layer maps `InstalledPlugin` (enabled,
 * tampered, outdatedSchema and manifest `dependencies`) into [InstalledDepNode] and feeds
 * the report to the detail page ("disabled because dependency X is missing") and to the
 * uninstall/disable confirm flows via [pluginsAffectedByUninstall] and
 * [pluginsAffectedByDisable].
 */
internal fun evaluatePluginDependencies(
    installed: List<InstalledDepNode>,
): PluginDependencyReport {
    val byId = installed.associateBy { it.id }
    val active = byId.values.filter { it.runnable }.mapTo(HashSet()) { it.id }
    var changed: Boolean
    do {
        changed = false
        for (id in active.toList()) {
            val node = byId.getValue(id)
            if (node.dependencies.any { !depActive(byId, active, it) }) {
                active -= id
                changed = true
            }
        }
    } while (changed)

    val issues = LinkedHashMap<String, List<PluginDependencyIssue>>()
    for (node in byId.values) {
        val unmet = node.dependencies.mapNotNull { depIssue(byId, active, it) }
        if (unmet.isNotEmpty()) issues[node.id] = unmet
    }
    return PluginDependencyReport(active = active, issues = issues)
}

/**
 * The installed plugins that would newly fail their dependencies if [pluginId] were
 * uninstalled: plugins whose own gates pass, that depend on it directly or through other
 * plugins, and that have no unmet dependency today. Plugins already dependency-blocked
 * are not listed — they were broken before this action.
 */
internal fun pluginsAffectedByUninstall(
    installed: List<InstalledDepNode>,
    pluginId: String,
): List<PluginDependencyImpact> = dependencyImpact(installed, pluginId) { list ->
    list.filterNot { it.id == pluginId }
}

/**
 * The same as [pluginsAffectedByUninstall] for disabling instead of removing: the plugin
 * stays installed but stops being runnable, so dependents see
 * [RuntimeDependencyReason.DependencyInactive] rather than [RuntimeDependencyReason.NotInstalled].
 */
internal fun pluginsAffectedByDisable(
    installed: List<InstalledDepNode>,
    pluginId: String,
): List<PluginDependencyImpact> = dependencyImpact(installed, pluginId) { list ->
    list.map { if (it.id == pluginId) it.copy(runnable = false) else it }
}

private fun dependencyImpact(
    installed: List<InstalledDepNode>,
    pluginId: String,
    transform: (List<InstalledDepNode>) -> List<InstalledDepNode>,
): List<PluginDependencyImpact> {
    if (installed.none { it.id == pluginId }) return emptyList()
    val before = evaluatePluginDependencies(installed)
    val after = evaluatePluginDependencies(transform(installed))
    val runnableBefore = installed.filter { it.runnable }.mapTo(HashSet()) { it.id }
    val newlyUnmet = after.issues.keys - before.issues.keys - pluginId
    return installed.mapNotNull { node ->
        if (node.id in newlyUnmet && node.id in runnableBefore) {
            PluginDependencyImpact(pluginId = node.id, issues = after.issues.getValue(node.id))
        } else {
            null
        }
    }
}

/** The runtime dependency check's answer: the active set plus every unmet edge found. */
internal data class PluginDependencyReport(
    /**
     * Plugin ids treated as enabled: own gates pass and every declared dependency is met
     * by an active plugin. Anything installed but absent here behaves as disabled.
     */
    val active: Set<String>,
    /**
     * pluginId → its unmet dependency edges, for every installed plugin that has at least
     * one — runnable or not, so a disabled plugin's broken dependencies still show. Only
     * plugins in [active] are guaranteed absent from this map.
     */
    val issues: Map<String, List<PluginDependencyIssue>>,
)

/** One dependency edge an installed plugin cannot currently satisfy. */
internal data class PluginDependencyIssue(
    val dependency: PluginDependency,
    val reason: RuntimeDependencyReason,
)

/** Why a declared dependency is unmet at runtime; each variant maps to its own interface text. */
internal enum class RuntimeDependencyReason {
    /** No installed plugin carries the id — the interface names [PluginDependency.pluginId]. */
    NotInstalled,

    /** Installed, but its version is below the required minimum. */
    VersionTooLow,

    /**
     * Installed and new enough, but the dependency is not effectively runnable itself —
     * disabled by the user, tampered, an outdated schema, or its own dependencies unmet.
     * The dependency's own detail page carries the deeper reason.
     */
    DependencyInactive,
}

/** One plugin the uninstall/disable confirm flow must warn about, with its new unmet edges. */
internal data class PluginDependencyImpact(
    val pluginId: String,
    val issues: List<PluginDependencyIssue>,
)

/** Whether [dep] is met by an active plugin: installed, active and new enough. */
private fun depActive(
    byId: Map<String, InstalledDepNode>,
    active: Set<String>,
    dep: PluginDependency,
): Boolean {
    val target = byId[dep.pluginId] ?: return false
    return dep.pluginId in active && depVersionSatisfies(target.version, dep.minVersion)
}

/** The unmet edge [dep] represents, or null when it is satisfied. */
private fun depIssue(
    byId: Map<String, InstalledDepNode>,
    active: Set<String>,
    dep: PluginDependency,
): PluginDependencyIssue? {
    val target = byId[dep.pluginId]
    val reason = when {
        target == null -> RuntimeDependencyReason.NotInstalled
        !depVersionSatisfies(target.version, dep.minVersion) -> RuntimeDependencyReason.VersionTooLow
        dep.pluginId !in active -> RuntimeDependencyReason.DependencyInactive
        else -> return null
    }
    return PluginDependencyIssue(dependency = dep, reason = reason)
}
