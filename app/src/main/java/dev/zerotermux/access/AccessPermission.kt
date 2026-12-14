package dev.zerotermux.access

import dev.zerotermux.ai.AiApproval

/**
 * The functional areas an external client (an MCP service or the remote web access) can reach,
 * divided the way the settings page divides them. Tools a plugin provides through MCP are gated
 * under [Plugins] together with the plugin's own actions.
 */
internal enum class AccessZone {
    /** Environments: create, download, start, stop, edit, export, import, delete. */
    Environments,
    /** Terminal sessions and what runs inside them, including plugin-run sessions. */
    Sessions,
    /** File browsing and file operations. */
    Files,
    /** SSH hosts, keys and connections. */
    Ssh,
    /** Installing, enabling, running and removing plugins, plus their MCP tools. */
    Plugins,
    /** Sync configuration and runs. */
    Sync,
    /** Runtime profiles. */
    RuntimeProfiles,
    /** Application settings. */
    Settings,
}

/**
 * What a zone grants, from nothing to everything. Ordered by capability: an operation asking
 * for [Operate] is also covered by [Manage]. [Manage] is the level where the dangerous actions
 * live — deletes, exports, uninstalls and settings changes.
 */
internal enum class AccessLevel {
    /** The zone is not available at all. */
    Unavailable,
    /** Look but not touch: lists, details and status. */
    ReadOnly,
    /** Use and change content — start sessions, run commands, edit entries — but not delete or reconfigure. */
    Operate,
    /** Everything, including deletes, exports, uninstalls and settings changes. */
    Manage,
}

/**
 * Which objects of one kind a permission reaches: all of them, or only the listed ids.
 * [Id] is `Long` for environments (`LinuxEnvironment.id`) and `String` for SSH hosts
 * (`SshHost.id`); ids compare by equality, never by name or address.
 */
internal sealed interface AccessScope<out Id : Any> {
    /** Every object of the kind. */
    data object All : AccessScope<Nothing>

    /** Only the listed object ids. */
    data class Selected<Id : Any>(val ids: Set<Id>) : AccessScope<Id>

    /**
     * Whether [id] is inside the scope. The parameter is [Any], not [Id]: [All] is an
     * [AccessScope] of [Nothing], and an [Id]-typed parameter would make the bridge method
     * cast the argument to `Void`, crashing on the first real id.
     */
    fun allows(id: Any): Boolean = when (this) {
        All -> true
        is Selected -> ids.contains(id)
    }
}

/**
 * The object an operation acts on. [None] means the operation is not bound to one object —
 * listing, creating or a settings-wide change — so per-object scope does not apply to it;
 * lists are filtered per item through [AccessPermission.allowsTarget] instead.
 */
internal sealed interface AccessTarget {
    data object None : AccessTarget
    data class Environment(val id: Long) : AccessTarget
    data class SshHost(val id: String) : AccessTarget
}

/**
 * One permission set shared by MCP services and the remote access entry: a level per
 * [AccessZone], an object scope for environments and SSH hosts, and the pre-execution
 * confirmation mode commands get. [fullAccess] is the "完全访问" switch: while it is on every
 * zone answers [AccessLevel.Manage], both scopes answer all objects, and commands run without
 * per-command confirmation except the ones [AiApproval.None] still asks about — reading keys
 * or the environment and commands with control characters, exactly like the built-in AI.
 *
 * A zone missing from [zones] is [AccessLevel.Unavailable]: permissions deny by default.
 */
internal data class AccessPermission(
    val zones: Map<AccessZone, AccessLevel> = emptyMap(),
    val environments: AccessScope<Long> = AccessScope.All,
    val sshHosts: AccessScope<String> = AccessScope.All,
    val approval: AiApproval = AiApproval.ReadOnly,
    val fullAccess: Boolean = false,
) {
    /** The level [zone] effectively grants; [AccessLevel.Manage] everywhere under full access. */
    fun level(zone: AccessZone): AccessLevel =
        if (fullAccess) AccessLevel.Manage else zones[zone] ?: AccessLevel.Unavailable

    /**
     * Whether [target] is inside this permission's object scopes. Under full access every
     * object is inside. Scope limits which objects are reachable at all, whatever zone the
     * operation is filed under; it says nothing about the zone's level.
     */
    fun allowsTarget(target: AccessTarget): Boolean {
        if (fullAccess) return true
        return when (target) {
            AccessTarget.None -> true
            is AccessTarget.Environment -> environments.allows(target.id)
            is AccessTarget.SshHost -> sshHosts.allows(target.id)
        }
    }

    /**
     * Whether an operation is allowed: [required] must not exceed [zone]'s effective level and
     * [target] must be inside scope. An operation needing [AccessLevel.Unavailable] asks for
     * nothing and is allowed wherever its target is in scope.
     */
    fun allows(
        zone: AccessZone,
        required: AccessLevel,
        target: AccessTarget = AccessTarget.None,
    ): Boolean = level(zone) >= required && allowsTarget(target)

    /**
     * The confirmation mode commands actually get: full access never confirms per command, but
     * [AiApproval.None] still asks first for the sensitive ones, same as the built-in AI.
     */
    val effectiveApproval: AiApproval get() = if (fullAccess) AiApproval.None else approval

    /** Whether a command has to wait for the person's confirmation under this permission. */
    fun needsConfirmation(command: String): Boolean = effectiveApproval.needsConfirmation(command)
}

/**
 * The permission a service runs with: either a live reference to a template — edits to the
 * template apply here — or an independent copy, optionally remembering the template it was
 * based on so the interface can show "基于 xx 修改".
 */
internal sealed interface ServicePermission {
    /** Follows the template named by [templateId]; dangling when the template is gone. */
    data class TemplateRef(val templateId: String) : ServicePermission

    /**
     * A permission of its own. [basedOnTemplateId] and [basedOnName] record where the copy
     * started: the id resolves the template's current name while it exists, the name snapshot
     * still displays after the template is deleted. Both are null for a from-scratch copy.
     */
    data class Custom(
        val permission: AccessPermission,
        val basedOnTemplateId: String? = null,
        val basedOnName: String? = null,
    ) : ServicePermission
}
