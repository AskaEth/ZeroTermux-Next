package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.common.MotionScale
import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.common.supportsSystemColors
import dev.zerotermux.mcp.McpAppSettings
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSettingsPatch
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSettingsOps
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.NavigationSettings
import dev.zerotermux.settings.data.AppLanguages
import dev.zerotermux.settings.data.AppSettings
import dev.zerotermux.settings.data.AppSettingsStore

/**
 * The app's [McpSettingsOps]: reads and atomically patches app settings over the
 * process-wide [AppSettingsStore] and [AppLanguages] that the settings pages use.
 *
 * Every field in a [McpSettingsPatch] is validated before any store write happens, so an
 * invalid enum word, unsupported dynamic color, empty home screen, or out-of-range motion
 * scale fails with [McpFailReason.InvalidArgument] without leaving partial changes behind.
 */
internal class AppMcpSettingsOps(
    private val store: AppSettingsStore,
    private val currentLanguage: () -> AppLanguage,
    private val applyLanguage: (AppLanguage) -> Unit,
    private val systemColorsSupported: Boolean = supportsSystemColors,
) : McpSettingsOps {

    override suspend fun read(): McpOpResult<McpAppSettings> = McpOpResult.Ok(snapshot())

    override suspend fun modify(patch: McpSettingsPatch): McpOpResult<McpAppSettings> {
        if (patch.isEmpty) return invalid("nothing to change")

        val currentAppearance = store.appearance.value
        val nextMode = patch.appearanceMode?.let { word ->
            parseThemeMode(word) ?: return invalid("invalid appearanceMode: $word")
        } ?: currentAppearance.mode

        val nextColor = patch.appearanceColor?.let { word ->
            val parsed = parseThemeColor(word) ?: return invalid("invalid appearanceColor: $word")
            if (parsed == ThemeColor.System && !systemColorsSupported) {
                return invalid("system colors require Android 12 or later")
            }
            parsed
        } ?: currentAppearance.color

        val currentNavigation = store.navigation.value
        val nextStartPage = patch.startPage?.let { word ->
            parseDestination(word) ?: return invalid("invalid startPage: $word")
        } ?: currentNavigation.startPage

        val nextHome = HomeDisplaySettings(
            showLocal = patch.homeShowLocal ?: currentNavigation.home.showLocal,
            showSsh = patch.homeShowSsh ?: currentNavigation.home.showSsh,
            sshFirst = patch.homeSshFirst ?: currentNavigation.home.sshFirst,
        )
        if (!nextHome.showLocal && !nextHome.showSsh) {
            return invalid("at least one home section must remain visible")
        }

        val nextLanguage = patch.language?.let { word ->
            parseLanguage(word) ?: return invalid("unsupported language: $word")
        }

        val nextMotionScale = patch.motionScale?.let { value ->
            MotionScale.CHOICES.firstOrNull { it == value }
                ?: return invalid("motionScale must be one of ${MotionScale.CHOICES.joinToString()}")
        }

        // Validation succeeded for the whole patch; apply every change together.
        val nextAppearance = AppearanceSettings(mode = nextMode, color = nextColor)
        if (nextAppearance != currentAppearance) {
            store.setAppearance(nextAppearance)
        }
        val nextNavigation = NavigationSettings(startPage = nextStartPage, home = nextHome)
        if (nextNavigation != currentNavigation) {
            store.setNavigation(nextNavigation)
        }
        if (nextLanguage != null) {
            applyLanguage(nextLanguage)
        }
        patch.bellVibrate?.let { store.setBellVibrate(it) }
        patch.keyVibrate?.let { store.setKeyVibrate(it) }
        patch.gestureMode?.let { store.setGestureMode(it) }
        nextMotionScale?.let { store.setMotionScale(it) }

        return McpOpResult.Ok(snapshot())
    }

    private fun snapshot(): McpAppSettings {
        val appearance = store.appearance.value
        val navigation = store.navigation.value
        return McpAppSettings(
            appearanceMode = appearance.mode.wireWord(),
            appearanceColor = appearance.color.wireWord(),
            startPage = navigation.startPage.wireWord(),
            homeShowLocal = navigation.home.showLocal,
            homeShowSsh = navigation.home.showSsh,
            homeSshFirst = navigation.home.sshFirst,
            language = currentLanguage().wireWord(),
            bellVibrate = store.bellVibrate.value,
            keyVibrate = store.keyVibrate.value,
            gestureMode = store.gestureMode.value,
            motionScale = store.motionScale.value,
        )
    }

    private fun invalid(detail: String): McpOpResult<McpAppSettings> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    private fun ThemeMode.wireWord(): String = when (this) {
        ThemeMode.System -> "system"
        ThemeMode.Light -> "light"
        ThemeMode.Dark -> "dark"
    }

    private fun parseThemeMode(word: String): ThemeMode? = when (word) {
        "system" -> ThemeMode.System
        "light" -> ThemeMode.Light
        "dark" -> ThemeMode.Dark
        else -> null
    }

    private fun ThemeColor.wireWord(): String = when (this) {
        ThemeColor.System -> "system"
        ThemeColor.Blue -> "blue"
        ThemeColor.Green -> "green"
        ThemeColor.Terracotta -> "terracotta"
    }

    private fun parseThemeColor(word: String): ThemeColor? = when (word) {
        "system" -> ThemeColor.System
        "blue" -> ThemeColor.Blue
        "green" -> ThemeColor.Green
        "terracotta" -> ThemeColor.Terracotta
        else -> null
    }

    private fun Destination.wireWord(): String = when (this) {
        Destination.Environments -> "environments"
        Destination.Sessions -> "sessions"
        Destination.Plugins -> "plugins"
    }

    private fun parseDestination(word: String): Destination? = when (word) {
        "environments" -> Destination.Environments
        "sessions" -> Destination.Sessions
        "plugins" -> Destination.Plugins
        else -> null
    }

    private fun AppLanguage.wireWord(): String = tag ?: "system"

    private fun parseLanguage(word: String): AppLanguage? =
        if (word.equals("system", ignoreCase = true)) {
            AppLanguage.System
        } else {
            AppLanguage.entries.firstOrNull { entry ->
                val tag = entry.tag ?: return@firstOrNull false
                tag.equals(word, ignoreCase = true) ||
                    tag.substringBefore('-').equals(word, ignoreCase = true)
            }
        }

    companion object {
        fun create(context: Context): AppMcpSettingsOps {
            val app = context.applicationContext
            return AppMcpSettingsOps(
                store = AppSettings.store(app),
                currentLanguage = { AppLanguages.current(app) },
                applyLanguage = { language -> AppLanguages.apply(app, language) },
            )
        }
    }
}
