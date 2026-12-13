package dev.zerotermux.mcp

/**
 * The app settings `settings/read` reports. Every value is a plain wire word —
 * theme mode "system"/"light"/"dark", color "system"/"blue"/"green"/"terracotta",
 * start page "environments"/"sessions"/"plugins", language a BCP-47 tag or
 * "system". Secrets are never part of settings.
 */
internal data class McpAppSettings(
    val appearanceMode: String,
    val appearanceColor: String,
    /** The page the app opens on. */
    val startPage: String,
    val homeShowLocal: Boolean,
    val homeShowSsh: Boolean,
    val homeSshFirst: Boolean,
    val language: String,
    val bellVibrate: Boolean,
    val keyVibrate: Boolean,
    val gestureMode: Boolean,
    val motionScale: Float,
)

/**
 * `settings/modify` payload: only the fields to change, each nullable so "absent"
 * and "set to null" stay distinct where a field supports clearing.
 */
internal data class McpSettingsPatch(
    val appearanceMode: String? = null,
    val appearanceColor: String? = null,
    val startPage: String? = null,
    val homeShowLocal: Boolean? = null,
    val homeShowSsh: Boolean? = null,
    val homeSshFirst: Boolean? = null,
    val language: String? = null,
    val bellVibrate: Boolean? = null,
    val keyVibrate: Boolean? = null,
    val gestureMode: Boolean? = null,
    val motionScale: Float? = null,
) {
    /** True when the patch carries at least one change. */
    val isEmpty: Boolean
        get() = appearanceMode == null && appearanceColor == null && startPage == null &&
            homeShowLocal == null && homeShowSsh == null && homeSshFirst == null &&
            language == null && bellVibrate == null && keyVibrate == null &&
            gestureMode == null && motionScale == null
}
