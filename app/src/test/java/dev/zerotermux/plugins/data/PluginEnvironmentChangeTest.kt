package dev.zerotermux.plugins.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.canModifyEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `environment` response gate and the `data.load` answer cache: which plugins may ask
 * to change an environment, and how generated data survives until its key changes.
 */
class PluginEnvironmentChangeTest {

    private fun environment(id: Long = 7) = LinuxEnvironment(
        id = id,
        distribution = Distribution.Debian,
        runtime = RuntimeKind.PRoot,
        storageBytes = null,
        status = EnvironmentStatus.Stopped,
        osRelease = OsReleaseInfo("debian"),
    )

    private fun plugin(
        enabled: Boolean = true,
        scope: Set<Long>? = null,
        capabilities: Set<PluginCapability> = emptySet(),
        modifyEnvironment: Boolean = false,
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = "dev.example.tools",
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "Tools")),
            summary = LocalizedText(mapOf("en" to "")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = null,
            capabilities = capabilities,
            modifyEnvironment = modifyEnvironment,
            requires = PluginRequires(),
            contributions = PluginContributions(),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = scope,
    )

    @Test
    fun environmentChangeRefusalAllowsAnEnabledApplicableCapablePlugin() {
        assertNull(environmentChangeRefusal(plugin(), environment(), hasCapability = true))
    }

    @Test
    fun environmentChangeRefusalReportsEachMissingCondition() {
        assertEquals(
            "plugin is disabled",
            environmentChangeRefusal(plugin(enabled = false), environment(), hasCapability = true),
        )
        assertEquals(
            "plugin does not apply to environment 7",
            environmentChangeRefusal(plugin(scope = setOf(9L)), environment(), hasCapability = true),
        )
        assertEquals(
            "plugin lacks the modify-environment capability",
            environmentChangeRefusal(plugin(), environment(), hasCapability = false),
        )
    }

    @Test
    fun environmentChangeRefusalChecksInOrder() {
        // A disabled plugin is reported as disabled even when it also lacks the
        // capability and applies nowhere — the first failing condition names the fix.
        val plugin = plugin(enabled = false, scope = setOf(9L))
        assertEquals(
            "plugin is disabled",
            environmentChangeRefusal(plugin, environment(), hasCapability = false),
        )
        assertEquals(
            "plugin does not apply to environment 7",
            environmentChangeRefusal(
                plugin(enabled = true, scope = setOf(9L)),
                environment(),
                hasCapability = false,
            ),
        )
    }

    @Test
    fun canModifyEnvironmentFollowsTheManifestFlag() {
        assertTrue(plugin(modifyEnvironment = true).canModifyEnvironment())
        assertFalse(plugin().canModifyEnvironment())
        // No ordinary capability grants it: only the manifest's own flag does.
        for (capability in PluginCapability.entries) {
            assertFalse(
                "$capability must not grant modify-environment",
                plugin(capabilities = setOf(capability)).canModifyEnvironment(),
            )
        }
    }

    @Test
    fun dataCacheReplaysEntriesPerKey() {
        val cache = PluginDataCache()
        val response = PluginResponse(ok = true, data = mapOf("foreground" to "#EEEEEE"))
        cache.put("plugin|1.0.0|scheme|7|fp|{}", response)
        assertEquals(response, cache.get("plugin|1.0.0|scheme|7|fp|{}"))
        // A different key — another environment, version, contribution or values — misses.
        assertNull(cache.get("plugin|1.0.0|scheme|8|fp|{}"))
        assertNull(cache.get("plugin|1.0.1|scheme|7|fp|{}"))
        assertNull(cache.get("plugin|1.0.0|keys|7|fp|{}"))
        cache.clear()
        assertNull(cache.get("plugin|1.0.0|scheme|7|fp|{}"))
    }
}
