package dev.zerotermux.app

import dev.zerotermux.common.ThemeColor
import dev.zerotermux.common.ThemeMode
import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSettingsPatch
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.AppLanguage
import dev.zerotermux.settings.Destination
import dev.zerotermux.settings.data.AppSettingsStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMcpSettingsOpsTest {
    private val store = AppSettingsStore(FakePreferences(emptyMap()))
    private var language = AppLanguage.System

    private fun ops(systemColorsSupported: Boolean = true) = AppMcpSettingsOps(
        store = store,
        currentLanguage = { language },
        applyLanguage = { language = it },
        systemColorsSupported = systemColorsSupported,
    )

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    private fun invalidDetail(result: McpOpResult<*>): String {
        val failed = (result as? McpOpResult.Failed)?.error as? McpToolError.Failed
            ?: error("expected Failed, got $result")
        assertEquals(McpFailReason.InvalidArgument, failed.reason)
        return failed.detail.orEmpty()
    }

    @Test
    fun `read reflects current store and language state`() = runBlocking {
        store.setAppearance(AppearanceSettings(ThemeMode.Dark, ThemeColor.Terracotta))
        store.setMotionScale(1.5f)
        language = AppLanguage.Japanese

        val settings = ok(ops().read())

        assertEquals("dark", settings.appearanceMode)
        assertEquals("terracotta", settings.appearanceColor)
        assertEquals("environments", settings.startPage)
        assertTrue(settings.homeShowLocal)
        assertTrue(settings.homeShowSsh)
        assertFalse(settings.homeSshFirst)
        assertEquals("ja", settings.language)
        assertTrue(settings.bellVibrate)
        assertTrue(settings.keyVibrate)
        assertFalse(settings.gestureMode)
        assertEquals(1.5f, settings.motionScale)
    }

    @Test
    fun `modify updates only specified fields and applies language`() = runBlocking {
        val updated = ok(
            ops().modify(
                McpSettingsPatch(
                    appearanceMode = "light",
                    appearanceColor = "green",
                    startPage = "sessions",
                    homeShowLocal = false,
                    homeSshFirst = true,
                    language = "zh-CN",
                    bellVibrate = false,
                    keyVibrate = false,
                    gestureMode = true,
                    motionScale = 0.75f,
                ),
            ),
        )

        assertEquals("light", updated.appearanceMode)
        assertEquals("green", updated.appearanceColor)
        assertEquals("sessions", updated.startPage)
        assertFalse(updated.homeShowLocal)
        assertTrue(updated.homeShowSsh)
        assertTrue(updated.homeSshFirst)
        assertEquals("zh-CN", updated.language)
        assertEquals(AppLanguage.Chinese, language)
        assertFalse(updated.bellVibrate)
        assertFalse(updated.keyVibrate)
        assertTrue(updated.gestureMode)
        assertEquals(0.75f, updated.motionScale)
        assertEquals(Destination.Sessions, store.navigation.value.startPage)
    }

    @Test
    fun `modify accepts primary language subtag and system`() = runBlocking {
        assertEquals("zh-CN", ok(ops().modify(McpSettingsPatch(language = "zh"))).language)
        assertEquals("system", ok(ops().modify(McpSettingsPatch(language = "system"))).language)
    }

    @Test
    fun `modify is atomic when any field is invalid`() = runBlocking {
        val before = ok(ops().read())

        val failed = ops().modify(
            McpSettingsPatch(
                appearanceMode = "dark",
                bellVibrate = false,
                motionScale = 3.0f,
            ),
        )

        assertTrue(invalidDetail(failed).isNotEmpty())
        assertEquals(before, ok(ops().read()))
    }

    @Test
    fun `modify rejects invalid enum, unsupported system color, empty home and empty patch`() =
        runBlocking {
            assertTrue(invalidDetail(ops().modify(McpSettingsPatch())).isNotEmpty())
            assertTrue(invalidDetail(ops().modify(McpSettingsPatch(appearanceMode = "sepia"))).isNotEmpty())
            assertTrue(
                invalidDetail(
                    ops(systemColorsSupported = false).modify(McpSettingsPatch(appearanceColor = "system")),
                ).isNotEmpty(),
            )
            assertTrue(invalidDetail(ops().modify(McpSettingsPatch(startPage = "settings"))).isNotEmpty())
            assertTrue(
                invalidDetail(
                    ops().modify(McpSettingsPatch(homeShowLocal = false, homeShowSsh = false)),
                ).isNotEmpty(),
            )
            assertTrue(invalidDetail(ops().modify(McpSettingsPatch(language = "xx"))).isNotEmpty())
        }
}
