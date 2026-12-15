package dev.zerotermux.app

import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.plugins.EnvironmentActionContribution
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.McpToolContribution
import dev.zerotermux.plugins.McpToolPermission
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.host.HostCapability
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMcpPluginOpsTest {

    private fun pluginManifest(
        id: String = "dev.example.tools",
        name: LocalizedText = LocalizedText(mapOf("en" to "Tools")),
        summary: LocalizedText = LocalizedText(mapOf("en" to "Does things")),
        developer: String = "dev",
        capabilities: Set<PluginCapability> = emptySet(),
        modifyEnvironment: Boolean = false,
        hostCapabilities: Set<HostCapability> = emptySet(),
        contributions: PluginContributions = PluginContributions(),
    ) = PluginManifest(
        id = id,
        version = "1.2.3",
        minAppVersion = 1,
        name = name,
        summary = summary,
        description = LocalizedText(mapOf("en" to "")),
        developer = developer,
        license = "MIT",
        sourceUrl = "https://example.com",
        environments = null,
        capabilities = capabilities,
        modifyEnvironment = modifyEnvironment,
        hostCapabilities = hostCapabilities,
        requires = PluginRequires(),
        contributions = contributions,
    )

    private fun plugin(
        id: String = "dev.example.tools",
        enabled: Boolean = true,
        scope: Set<Long>? = null,
        tampered: Boolean = false,
        outdatedSchema: Boolean = false,
        manifest: PluginManifest = pluginManifest(id = id),
    ) = InstalledPlugin(
        manifest = manifest,
        previousVersion = null,
        enabled = enabled,
        environments = scope,
        tampered = tampered,
        outdatedSchema = outdatedSchema,
    )

    private fun ops(
        plugins: List<InstalledPlugin>,
        locale: String = "en",
    ) = AppMcpPluginOps(plugins = { plugins }, locale = { locale })

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    @Test
    fun `list on an empty store answers an empty list`() = runBlocking {
        assertTrue(ok(ops(emptyList()).list()).isEmpty())
    }

    @Test
    fun `list maps every installed plugin field`() = runBlocking {
        val entry = plugin(
            enabled = false,
            scope = setOf(3L, 1L),
            tampered = true,
            outdatedSchema = true,
            manifest = pluginManifest(
                id = "dev.example.tools",
                name = LocalizedText(mapOf("en" to "Tools", "zh" to "工具")),
                summary = LocalizedText(mapOf("en" to "Does things")),
                developer = "dev",
                capabilities = setOf(PluginCapability.Network, PluginCapability.Background),
                modifyEnvironment = true,
                hostCapabilities = setOf(HostCapability.Notify),
            ),
        )

        val list = ok(ops(listOf(entry)).list())

        val mcp = list.single()
        assertEquals("dev.example.tools", mcp.id)
        assertEquals("Tools", mcp.name)
        assertEquals("1.2.3", mcp.version)
        assertEquals("Does things", mcp.summary)
        assertEquals(false, mcp.enabled)
        assertEquals(listOf(1L, 3L), mcp.environments)
        assertEquals(true, mcp.tampered)
        assertEquals(true, mcp.outdatedSchema)
        assertEquals("dev", mcp.developer)
        assertEquals(
            listOf("network", "background", "modify-environment", "notify"),
            mcp.capabilities,
        )
    }

    @Test
    fun `list resolves names and summaries in the UI locale`() = runBlocking {
        val entry = plugin(
            manifest = pluginManifest(
                name = LocalizedText(mapOf("en" to "Tools", "zh" to "工具")),
                summary = LocalizedText(mapOf("en" to "English summary", "zh-CN" to "中文摘要")),
            ),
        )

        val zh = ok(ops(listOf(entry), locale = "zh").list()).single()
        assertEquals("工具", zh.name)
        // zh has no summary entry; the language-part fallback is en.
        assertEquals("English summary", zh.summary)

        val zhCn = ok(ops(listOf(entry), locale = "zh-CN").list()).single()
        assertEquals("中文摘要", zhCn.summary)
    }

    @Test
    fun `list reports contribution kinds as capability words`() = runBlocking {
        val entry = plugin(
            manifest = pluginManifest(
                contributions = PluginContributions(
                    terminalActions = listOf(
                        TerminalActionContribution(
                            id = "a1",
                            title = LocalizedText(mapOf("en" to "Act")),
                            script = "scripts/a.sh",
                            panel = null,
                        ),
                    ),
                    environmentActions = listOf(
                        EnvironmentActionContribution(
                            id = "e1",
                            title = LocalizedText(mapOf("en" to "Env")),
                            script = "scripts/e.sh",
                            panel = null,
                        ),
                    ),
                    panels = listOf(
                        PanelContribution(
                            id = "p1",
                            title = LocalizedText(mapOf("en" to "Panel")),
                            schema = "panels/p.json",
                            script = "scripts/p.sh",
                        ),
                    ),
                    mcpTools = listOf(
                        McpToolContribution(
                            id = "t1",
                            name = "deploy",
                            description = LocalizedText(mapOf("en" to "Deploy")),
                            inputSchema = "{}",
                            script = "scripts/t.sh",
                            permission = McpToolPermission.Read,
                        ),
                    ),
                ),
            ),
        )

        val mcp = ok(ops(listOf(entry)).list()).single()

        assertEquals(
            listOf("terminal-actions", "environment-actions", "panels", "mcp-tools"),
            mcp.capabilities,
        )
    }

    @Test
    fun `list maps an empty summary and developer to null`() = runBlocking {
        val entry = plugin(
            manifest = pluginManifest(
                summary = LocalizedText(mapOf("en" to "")),
                developer = "",
            ),
        )

        val mcp = ok(ops(listOf(entry)).list()).single()

        assertNull(mcp.summary)
        assertNull(mcp.developer)
    }

    @Test
    fun `list reads the plugin list fresh per call`() = runBlocking {
        val plugins = mutableListOf<InstalledPlugin>()
        val ops = AppMcpPluginOps(plugins = { plugins.toList() }, locale = { "en" })

        assertTrue(ok(ops.list()).isEmpty())
        plugins += plugin(id = "dev.example.a")
        assertEquals(listOf("dev.example.a"), ok(ops.list()).map { it.id })
    }
}
