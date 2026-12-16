package dev.zerotermux.mcp

/**
 * The permission payload shared by `access/templates*` and `access/services/permission`.
 * Zone keys and levels use lowercase wire names (`"environments"`, `"readonly"`, etc.).
 * `environments` and `sshHosts` are null when the scope covers every object (`"all"` on the wire).
 */
internal data class McpAccessPermission(
    val fullAccess: Boolean = false,
    val zones: Map<String, String> = emptyMap(),
    val environments: List<Long>? = null,
    val sshHosts: List<String>? = null,
    val approval: String = "read-only",
)

/** One permission template reported by `access/templates` or saved by `access/templates/save`. */
internal data class McpAccessTemplate(
    val id: String,
    val builtin: Boolean,
    val name: String?,
    val permission: McpAccessPermission,
)

/** How an MCP service's permission is represented on the wire: a template reference or a custom set. */
internal sealed interface McpServicePermission {
    data class TemplateRef(
        val templateId: String,
        val basedOnName: String? = null,
    ) : McpServicePermission

    data class Custom(
        val permission: McpAccessPermission,
        val basedOnTemplateId: String? = null,
        val basedOnName: String? = null,
    ) : McpServicePermission
}

/**
 * One MCP service returned by `access/services`. The access token itself is never exposed;
 * only [tokenStatus] (`"none"`, `"set"`, `"unreadable"`) is reported.
 */
internal data class McpServiceInfo(
    val id: String,
    val name: String,
    val pathSegment: String,
    val disabled: Boolean,
    val tokenStatus: String,
    val permission: McpServicePermission,
)

/** TLS certificate metadata reported inside [McpAccessInfo]. */
internal data class McpRemoteCertificateInfo(
    val fingerprint: String,
    val subject: String,
    val issuer: String,
    val notBefore: Long,
    val notAfter: Long,
)

/** One paired browser entry reported inside [McpAccessInfo], without credential digests. */
internal data class McpPairedBrowserInfo(
    val id: String,
    val name: String,
    val pairedAt: Long,
    val lastAccessAt: Long?,
)

/** Read-only snapshot of remote web access returned by `access/info`. */
internal data class McpAccessInfo(
    val enabled: Boolean,
    val port: Int,
    val certificateSource: String,
    val certificate: McpRemoteCertificateInfo?,
    val pairedBrowsers: List<McpPairedBrowserInfo>,
)
