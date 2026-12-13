package dev.zerotermux.mcp

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.McpService

/**
 * Who a request runs as: the authenticated [McpService] plus the permission it
 * currently resolves to. The HTTP server task authenticates the bearer token, looks
 * the service up in `access/data/McpServiceStore` and resolves its
 * `ServicePermission` against the template list before calling the handler; a
 * service whose template reference dangles arrives with `permission == null`,
 * which [effectivePermission] answers as "everything unavailable".
 */
internal data class McpCaller(
    val service: McpService,
    val permission: AccessPermission?,
) {
    /** The permission checks run against; null resolves to a deny-everything default. */
    val effectivePermission: AccessPermission get() = permission ?: AccessPermission()
}
