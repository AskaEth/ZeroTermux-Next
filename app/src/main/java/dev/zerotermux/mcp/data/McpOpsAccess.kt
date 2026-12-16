package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpAccessInfo
import dev.zerotermux.mcp.McpAccessTemplate
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpServiceInfo
import dev.zerotermux.mcp.McpServicePermission

/**
 * The access-management operations the `access/` tools call. Implemented in the
 * `app` layer over the same stores the settings UI and server use.
 */
internal interface McpAccessOps {
    /** Every permission template, built-ins first followed by user templates. */
    suspend fun listTemplates(): McpOpResult<List<McpAccessTemplate>>

    /** Creates or replaces a user template; built-in templates cannot be saved here. */
    suspend fun saveTemplate(template: McpAccessTemplate): McpOpResult<McpAccessTemplate>

    /** Deletes a user template by id; built-ins cannot be deleted. */
    suspend fun deleteTemplate(templateId: String): McpOpResult<Unit>

    /** Every configured MCP service without exposing any access token. */
    suspend fun listServices(): McpOpResult<List<McpServiceInfo>>

    /**
     * Updates an MCP service's permission. Granting full access from remote callers
     * is forbidden and fails with [dev.zerotermux.mcp.McpToolError.PermissionDenied].
     */
    suspend fun updateServicePermission(
        serviceId: String,
        permission: McpServicePermission,
    ): McpOpResult<Unit>

    /** Read-only remote access status, certificate metadata and paired browsers. */
    suspend fun accessInfo(): McpOpResult<McpAccessInfo>
}
