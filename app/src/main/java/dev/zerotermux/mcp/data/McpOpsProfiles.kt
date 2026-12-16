package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpRuntimeProfile

/**
 * The runtime-profile operations the `profiles/` tools call. Implemented in
 * the `app` layer over `environment/data/RuntimeProfileStore`; built-in
 * profiles are editable through the same save path the profile editor uses.
 */
internal interface McpProfileOps {
    /** Every profile, built-in defaults included. */
    suspend fun list(): McpOpResult<List<McpRuntimeProfile>>

    /**
     * Creates or replaces the profile [McpRuntimeProfile.id] names; a blank id
     * asks the implementation to generate a fresh one and return the saved profile.
     */
    suspend fun save(profile: McpRuntimeProfile): McpOpResult<McpRuntimeProfile>

    /** Deletes a custom profile; built-in default profiles cannot be deleted. */
    suspend fun delete(profileId: String): McpOpResult<Unit>
}
