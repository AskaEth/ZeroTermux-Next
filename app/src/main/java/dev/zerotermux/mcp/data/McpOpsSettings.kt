package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpAppSettings
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSettingsPatch

/**
 * The app-settings operations the `settings/` tools call. Implemented in the
 * `app` layer over the same stores `PrototypeViewModel` writes; language changes
 * apply without a restart like the settings page's own apply path.
 */
internal interface McpSettingsOps {
    suspend fun read(): McpOpResult<McpAppSettings>

    /**
     * Applies [McpSettingsPatch] and returns the resulting settings. Invalid
     * enum words or out-of-range values fail with
     * `McpFailReason.InvalidArgument`; the patch is applied atomically.
     */
    suspend fun modify(patch: McpSettingsPatch): McpOpResult<McpAppSettings>
}
