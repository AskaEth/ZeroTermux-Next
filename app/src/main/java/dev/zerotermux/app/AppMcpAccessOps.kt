package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessStorageDamagedException
import dev.zerotermux.access.AccessStorageState
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.AccessTokenStatus
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.CertificateSource
import dev.zerotermux.access.McpService
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.UserAccessTemplate
import dev.zerotermux.access.data.AccessTemplateStore
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.mcp.McpAccessInfo
import dev.zerotermux.mcp.McpAccessPermission
import dev.zerotermux.mcp.McpAccessTemplate
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPairedBrowserInfo
import dev.zerotermux.mcp.McpRemoteCertificateInfo
import dev.zerotermux.mcp.McpServiceInfo
import dev.zerotermux.mcp.McpServicePermission
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpAccessOps

/**
 * The app's [McpAccessOps]: manages permission templates, MCP service permissions and
 * read-only remote access info over the same stores the settings UI and [AccessServer] use.
 *
 * Stores are resolved lazily via providers so constructing [AppMcpBackend] during
 * [AccessServer.create] does not recurse back into [AccessServers.server].
 */
internal class AppMcpAccessOps(
    private val templateStoreProvider: () -> AccessTemplateStore,
    private val mcpStoreProvider: () -> McpServiceStore,
    private val remoteStoreProvider: () -> RemoteAccessStore,
) : McpAccessOps {

    constructor(
        templateStore: AccessTemplateStore,
        mcpStore: McpServiceStore,
        remoteStore: RemoteAccessStore,
    ) : this(
        templateStoreProvider = { templateStore },
        mcpStoreProvider = { mcpStore },
        remoteStoreProvider = { remoteStore },
    )

    override suspend fun listTemplates(): McpOpResult<List<McpAccessTemplate>> {
        val store = templateStoreProvider()
        if (store.storedTemplates.value is AccessStorageState.Damaged) {
            return damaged("access templates storage is damaged")
        }
        return McpOpResult.Ok(store.templates.value.map { it.toMcp() })
    }

    override suspend fun saveTemplate(template: McpAccessTemplate): McpOpResult<McpAccessTemplate> {
        val store = templateStoreProvider()
        if (store.storedTemplates.value is AccessStorageState.Damaged) {
            return damaged("access templates storage is damaged")
        }
        val rawId = template.id.trim()
        if (template.builtin || (rawId.isNotEmpty() && BuiltInAccessTemplate.byId(rawId) != null)) {
            return invalid("built-in templates cannot be modified")
        }
        if (template.permission.fullAccess) {
            return McpOpResult.Failed(McpToolError.PermissionDenied)
        }
        val resolvedName = template.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: return invalid("template name must not be blank")
        val domainPerm = toDomainPermission(template.permission)
            ?: return invalid("template permission contains an invalid zone, level or approval")
        val resolvedId = rawId.ifEmpty { store.newId() }
        val saved = UserAccessTemplate(
            id = resolvedId,
            name = resolvedName,
            permission = domainPerm,
        )
        try {
            store.save(saved)
        } catch (_: AccessStorageDamagedException) {
            return damaged("access templates storage is damaged")
        }
        return McpOpResult.Ok(saved.toMcp())
    }

    override suspend fun deleteTemplate(templateId: String): McpOpResult<Unit> {
        val id = templateId.trim()
        if (id.isEmpty()) return invalid("templateId is required")
        if (BuiltInAccessTemplate.byId(id) != null) {
            return invalid("built-in templates cannot be deleted")
        }
        val store = templateStoreProvider()
        if (store.storedTemplates.value is AccessStorageState.Damaged) {
            return damaged("access templates storage is damaged")
        }
        val removed = try {
            store.delete(id)
        } catch (_: AccessStorageDamagedException) {
            return damaged("access templates storage is damaged")
        }
        if (!removed) return McpOpResult.Failed(McpToolError.NotFound("template"))
        return McpOpResult.Ok(Unit)
    }

    override suspend fun listServices(): McpOpResult<List<McpServiceInfo>> {
        val mcpStore = mcpStoreProvider()
        if (mcpStore.storedServices.value is AccessStorageState.Damaged) {
            return damaged("MCP services storage is damaged")
        }
        val templates = templateStoreProvider().templates.value
        val services = mcpStore.services.value.map { service ->
            service.toMcp(
                tokenStatus = mcpStore.tokenStatus(service.id).toWireName(),
                templates = templates,
            )
        }
        return McpOpResult.Ok(services)
    }

    override suspend fun updateServicePermission(
        serviceId: String,
        permission: McpServicePermission,
    ): McpOpResult<Unit> {
        val id = serviceId.trim()
        if (id.isEmpty()) return invalid("serviceId is required")
        val mcpStore = mcpStoreProvider()
        if (mcpStore.storedServices.value is AccessStorageState.Damaged) {
            return damaged("MCP services storage is damaged")
        }
        val existing = mcpStore.service(id)
            ?: return McpOpResult.Failed(McpToolError.NotFound("service"))

        val resolvedDomainPermission: ServicePermission = when (permission) {
            is McpServicePermission.TemplateRef -> {
                val templateId = permission.templateId.trim()
                if (templateId.isEmpty()) return invalid("templateId is required")
                val template = templateStoreProvider().templates.value.firstOrNull { it.id == templateId }
                    ?: return McpOpResult.Failed(McpToolError.NotFound("template"))
                // Remote callers may never grant full access; keep that switch on the device.
                if (template.permission.fullAccess) {
                    return McpOpResult.Failed(McpToolError.PermissionDenied)
                }
                ServicePermission.TemplateRef(template.id)
            }
            is McpServicePermission.Custom -> {
                if (permission.permission.fullAccess) {
                    return McpOpResult.Failed(McpToolError.PermissionDenied)
                }
                val domainPerm = toDomainPermission(permission.permission)
                    ?: return invalid("permission contains an invalid zone, level or approval")
                ServicePermission.Custom(
                    permission = domainPerm,
                    basedOnTemplateId = permission.basedOnTemplateId?.trim()?.takeIf { it.isNotEmpty() },
                    basedOnName = permission.basedOnName?.trim()?.takeIf { it.isNotEmpty() },
                )
            }
        }

        val updated = try {
            mcpStore.updateService(existing.copy(permission = resolvedDomainPermission))
        } catch (_: AccessStorageDamagedException) {
            return damaged("MCP services storage is damaged")
        }
        if (!updated) return McpOpResult.Failed(McpToolError.NotFound("service"))
        return McpOpResult.Ok(Unit)
    }

    override suspend fun accessInfo(): McpOpResult<McpAccessInfo> {
        val store = remoteStoreProvider()
        if (store.storedConfig.value is AccessStorageState.Damaged) {
            return damaged("remote access storage is damaged")
        }
        val config = store.config.value
        val cert = config.certificate?.metadata?.let { meta ->
            McpRemoteCertificateInfo(
                fingerprint = meta.fingerprint,
                subject = meta.subject,
                issuer = meta.issuer,
                notBefore = meta.notBefore,
                notAfter = meta.notAfter,
            )
        }
        val browsers = config.pairedBrowsers.map { browser ->
            McpPairedBrowserInfo(
                id = browser.id,
                name = browser.displayName,
                pairedAt = browser.pairedAt,
                lastAccessAt = browser.lastAccessAt,
            )
        }
        return McpOpResult.Ok(
            McpAccessInfo(
                enabled = config.enabled,
                port = config.port,
                certificateSource = config.certificateSource.toWireName(),
                certificate = cert,
                pairedBrowsers = browsers,
            ),
        )
    }

    private fun <T> invalid(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    private fun <T> damaged(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Io, detail))

    private fun toDomainPermission(perm: McpAccessPermission): AccessPermission? {
        val zones = LinkedHashMap<AccessZone, AccessLevel>(perm.zones.size)
        for ((zoneKey, levelValue) in perm.zones) {
            val zone = zoneFromWire(zoneKey) ?: return null
            val level = levelFromWire(levelValue) ?: return null
            zones[zone] = level
        }
        val approval = approvalFromWire(perm.approval) ?: return null
        val envScope = perm.environments?.let { AccessScope.Selected(it.toSet()) } ?: AccessScope.All
        val sshScope = perm.sshHosts?.let { AccessScope.Selected(it.toSet()) } ?: AccessScope.All
        return AccessPermission(
            zones = zones,
            environments = envScope,
            sshHosts = sshScope,
            approval = approval,
            fullAccess = perm.fullAccess,
        )
    }

    private fun AccessTemplate.toMcp(): McpAccessTemplate = McpAccessTemplate(
        id = id,
        builtin = this is BuiltInAccessTemplate,
        name = (this as? UserAccessTemplate)?.name,
        permission = permission.toMcp(),
    )

    private fun McpService.toMcp(
        tokenStatus: String,
        templates: List<AccessTemplate>,
    ): McpServiceInfo = McpServiceInfo(
        id = id,
        name = name,
        pathSegment = pathSegment,
        disabled = disabled,
        tokenStatus = tokenStatus,
        permission = when (val perm = permission) {
            is ServicePermission.TemplateRef -> {
                val baseName = (templates.firstOrNull { it.id == perm.templateId } as? UserAccessTemplate)?.name
                McpServicePermission.TemplateRef(templateId = perm.templateId, basedOnName = baseName)
            }
            is ServicePermission.Custom -> McpServicePermission.Custom(
                permission = perm.permission.toMcp(),
                basedOnTemplateId = perm.basedOnTemplateId,
                basedOnName = perm.basedOnName,
            )
        },
    )

    private fun AccessPermission.toMcp(): McpAccessPermission = McpAccessPermission(
        fullAccess = fullAccess,
        zones = zones.entries.associate { (zone, level) -> zone.toWireName() to level.toWireName() },
        environments = when (val scope = environments) {
            AccessScope.All -> null
            is AccessScope.Selected -> scope.ids.toList().sorted()
        },
        sshHosts = when (val scope = sshHosts) {
            AccessScope.All -> null
            is AccessScope.Selected -> scope.ids.toList().sorted()
        },
        approval = approval.toWireName(),
    )

    private fun AccessZone.toWireName(): String = when (this) {
        AccessZone.Environments -> "environments"
        AccessZone.Sessions -> "sessions"
        AccessZone.Files -> "files"
        AccessZone.Ssh -> "ssh"
        AccessZone.Plugins -> "plugins"
        AccessZone.Sync -> "sync"
        AccessZone.RuntimeProfiles -> "profiles"
        AccessZone.Settings -> "settings"
    }

    private fun zoneFromWire(wire: String): AccessZone? = when (wire) {
        "environments" -> AccessZone.Environments
        "sessions" -> AccessZone.Sessions
        "files" -> AccessZone.Files
        "ssh" -> AccessZone.Ssh
        "plugins" -> AccessZone.Plugins
        "sync" -> AccessZone.Sync
        "profiles" -> AccessZone.RuntimeProfiles
        "settings" -> AccessZone.Settings
        else -> null
    }

    private fun AccessLevel.toWireName(): String = when (this) {
        AccessLevel.Unavailable -> "unavailable"
        AccessLevel.ReadOnly -> "readonly"
        AccessLevel.Operate -> "operate"
        AccessLevel.Manage -> "manage"
    }

    private fun levelFromWire(wire: String): AccessLevel? = when (wire) {
        "unavailable" -> AccessLevel.Unavailable
        "readonly" -> AccessLevel.ReadOnly
        "operate" -> AccessLevel.Operate
        "manage" -> AccessLevel.Manage
        else -> null
    }

    private fun AiApproval.toWireName(): String = when (this) {
        AiApproval.ReadOnly -> "read-only"
        AiApproval.Every -> "every"
        AiApproval.None -> "none"
    }

    private fun approvalFromWire(wire: String): AiApproval? = when (wire) {
        "read-only" -> AiApproval.ReadOnly
        "every" -> AiApproval.Every
        "none" -> AiApproval.None
        else -> null
    }

    private fun AccessTokenStatus.toWireName(): String = when (this) {
        AccessTokenStatus.None -> "none"
        AccessTokenStatus.Set -> "set"
        AccessTokenStatus.Unreadable -> "unreadable"
    }

    private fun CertificateSource.toWireName(): String = when (this) {
        CertificateSource.Generated -> "generated"
        CertificateSource.Uploaded -> "uploaded"
    }

    companion object {
        fun create(context: Context): AppMcpAccessOps {
            val app = context.applicationContext
            return AppMcpAccessOps(
                templateStoreProvider = { AccessServers.server(app).templateStore },
                mcpStoreProvider = { AccessServers.server(app).mcpStore },
                remoteStoreProvider = { AccessServers.server(app).remoteStore },
            )
        }
    }
}
