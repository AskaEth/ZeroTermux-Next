package dev.zerotermux.plugins.deps

/**
 * Inter-plugin call permission (doc/plugins.md, plugin.json `dependencies`): a plugin's
 * script may invoke an operation on another plugin only when it declares a dependency on
 * that plugin whose minimum version the installed copy meets, and the target plugin
 * exports the operation. Everything else is denied with a reason the channel can log or
 * return to the script.
 *
 * This checks the declaration rule only. Whether the callee is installed, enabled and
 * dependency-healthy is the runtime check's answer ([evaluatePluginDependencies]); the
 * wiring layer gates the call on both — a dependency-blocked plugin's scripts do not run
 * at all, so a permitted call never reaches an inactive callee through a healthy caller.
 *
 * "Public" is the callee's own declaration: the manifest lists the operation ids other
 * plugins may call (proposed as plugin.json `exports`; see the wiring notes). Operations
 * a plugin does not export — including every UI contribution — are never callable.
 */
internal fun pluginCallPermitted(
    callerId: String,
    callerDependencies: List<PluginDependency>,
    callee: PluginDepNode?,
    calleeOperations: Set<String>,
    operation: String,
): PluginCallVerdict {
    if (callee == null) {
        return PluginCallVerdict.Denied(PluginCallDenyReason.UnknownPlugin)
    }
    if (callee.id == callerId) {
        return PluginCallVerdict.Denied(PluginCallDenyReason.NotDeclared)
    }
    val edges = callerDependencies.filter { it.pluginId == callee.id }
    if (edges.isEmpty()) {
        return PluginCallVerdict.Denied(PluginCallDenyReason.NotDeclared)
    }
    if (edges.none { depVersionSatisfies(callee.version, it.minVersion) }) {
        return PluginCallVerdict.Denied(PluginCallDenyReason.VersionTooLow)
    }
    if (operation !in calleeOperations) {
        return PluginCallVerdict.Denied(PluginCallDenyReason.NotExported)
    }
    return PluginCallVerdict.Allowed
}

/** Whether one `zt_call`-style plugin-to-plugin invocation may proceed. */
internal sealed interface PluginCallVerdict {
    data object Allowed : PluginCallVerdict

    /** [reason] names which rule failed, precise enough for logs and script-facing errors. */
    data class Denied(val reason: PluginCallDenyReason) : PluginCallVerdict
}

/** Why a plugin-to-plugin call was denied. */
internal enum class PluginCallDenyReason {
    /** No installed plugin carries the callee id. */
    UnknownPlugin,

    /** The caller declares no dependency on the callee; a plugin cannot call itself either. */
    NotDeclared,

    /** The caller depends on the callee, but every declared minimum is above its installed version. */
    VersionTooLow,

    /** The callee is a declared, new-enough dependency but does not export the operation. */
    NotExported,
}

/** True when the verdict allows the call. */
internal val PluginCallVerdict.allowed: Boolean
    get() = this is PluginCallVerdict.Allowed
