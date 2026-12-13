package dev.zerotermux.access

import dev.zerotermux.ai.AiApproval

/**
 * A permission template the template manager lists: either one of the three built-ins or a
 * template the person made. Built-ins are fixed — their display names are resources the
 * interface resolves, so they carry no name here and can never be edited or deleted. User
 * templates persist through `access/data/AccessTemplateStore`.
 */
internal sealed interface AccessTemplate {
    val id: String
    val permission: AccessPermission
}

/** The templates shipped with the app; [id] is stable because services may reference it. */
internal enum class BuiltInAccessTemplate(
    override val id: String,
    override val permission: AccessPermission,
) : AccessTemplate {
    /** Everything viewable, nothing changeable; commands that only read run unasked. */
    ReadOnly(
        "builtin-read-only",
        AccessPermission(
            zones = zonesAt(AccessLevel.ReadOnly),
            approval = AiApproval.ReadOnly,
        ),
    ),

    /**
     * Environments and sessions are workable — look, start and stop, run commands with every
     * command confirmed — while every other zone stays view-only.
     */
    Everyday(
        "builtin-everyday",
        AccessPermission(
            zones = AccessZone.entries.associateWith {
                when (it) {
                    AccessZone.Environments, AccessZone.Sessions -> AccessLevel.Operate
                    else -> AccessLevel.ReadOnly
                }
            },
            approval = AiApproval.Every,
        ),
    ),

    /** Everything, including deletes and settings; commands run unconfirmed but for the sensitive few. */
    FullAccess(
        "builtin-full-access",
        AccessPermission(approval = AiApproval.None, fullAccess = true),
    ),
    ;

    companion object {
        fun byId(id: String?): BuiltInAccessTemplate? = entries.firstOrNull { it.id == id }
    }
}

/** A template the person created, copied or renamed in the template manager. */
internal data class UserAccessTemplate(
    override val id: String,
    val name: String,
    override val permission: AccessPermission,
) : AccessTemplate

private fun zonesAt(level: AccessLevel): Map<AccessZone, AccessLevel> =
    AccessZone.entries.associateWith { level }

/**
 * The permission [this] currently stands for: a template reference resolves to the template's
 * content — null when the template was deleted while still referenced, which callers must
 * surface instead of silently falling back — and a custom copy is already the answer.
 */
internal fun ServicePermission.resolve(templates: List<AccessTemplate>): AccessPermission? =
    when (this) {
        is ServicePermission.TemplateRef -> templates.firstOrNull { it.id == templateId }?.permission
        is ServicePermission.Custom -> permission
    }

/** Who references a template, for the "in use by" list shown before deleting it. */
internal sealed interface TemplateUser {
    data class McpService(val id: String, val name: String) : TemplateUser
    /** The single remote access entry; it has no name of its own. */
    data object RemoteAccess : TemplateUser
}

/**
 * Every MCP service and the remote access entry whose permission references [templateId]
 * through [ServicePermission.TemplateRef]. Custom copies do not count: they stopped following
 * the template when they were edited, so deleting it cannot change what they allow.
 */
internal fun templateUsers(
    templateId: String,
    mcpServices: List<McpService>,
    remoteAccess: ServicePermission?,
): List<TemplateUser> = buildList {
    mcpServices.forEach { service ->
        val permission = service.permission
        if (permission is ServicePermission.TemplateRef && permission.templateId == templateId) {
            add(TemplateUser.McpService(service.id, service.name))
        }
    }
    if (remoteAccess is ServicePermission.TemplateRef && remoteAccess.templateId == templateId) {
        add(TemplateUser.RemoteAccess)
    }
}
