package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.McpToolContribution
import dev.zerotermux.plugins.McpToolPermission
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.ScriptFailureKind
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMcpPluginToolProviderTest {

    private fun env(id: Long, status: EnvironmentStatus = EnvironmentStatus.Stopped) = LinuxEnvironment(
        id = id,
        name = "env-$id",
        distribution = Distribution.Debian,
        release = "trixie",
        runtime = RuntimeKind.PRoot,
        status = status,
        sizeBytes = 0L,
        sessions = 0,
        pinned = false,
        profileId = null,
    )

    private fun plugin(
        id: String = "dev.example.tools",
        enabled: Boolean = true,
        tampered: Boolean = false,
        outdatedSchema: Boolean = false,
        scope: Set<Long>? = null,
        mcpTools: List<McpToolContribution> = emptyList(),
    ) = InstalledPlugin(
        manifest = PluginManifest(
            id = id,
            version = "1.0.0",
            minAppVersion = 1,
            name = LocalizedText(mapOf("en" to "Tools")),
            summary = LocalizedText(mapOf("en" to "Summary")),
            description = LocalizedText(mapOf("en" to "")),
            developer = "dev",
            license = "MIT",
            sourceUrl = "https://example.com",
            environments = null,
            requires = PluginRequires(),
            contributions = PluginContributions(mcpTools = mcpTools),
        ),
        previousVersion = null,
        enabled = enabled,
        environments = scope,
        tampered = tampered,
        outdatedSchema = outdatedSchema,
    )

    private fun toolContribution(
        id: String = "t1",
        name: String = "deploy",
        schema: String = """{"type":"object"}""",
        description: LocalizedText = LocalizedText(mapOf("en" to "Deploy", "zh" to "部署")),
    ) = McpToolContribution(
        id = id,
        name = name,
        description = description,
        inputSchema = schema,
        script = "scripts/deploy.sh",
        permission = McpToolPermission.Operate,
    )

    private fun provider(
        plugins: List<InstalledPlugin>,
        locale: String = "en",
        environments: List<LinuxEnvironment> = listOf(env(1L)),
        supportsScripts: (LinuxEnvironment) -> Boolean = { true },
        callScript: suspend (
            InstalledPlugin,
            LinuxEnvironment,
            RuntimeProfile?,
            McpToolContribution,
            Map<String, Any?>,
        ) -> PluginCallResult = { _, _, _, _, _ -> PluginCallResult.Unsupported },
    ) = AppMcpPluginToolProvider(
        plugins = { plugins },
        locale = { locale },
        environments = { environments },
        profiles = { emptyList() },
        supportsScripts = supportsScripts,
        callScript = callScript,
    )

    @Test
    fun `tools skips disabled, tampered, outdated and malformed schema entries`() = runBlocking {
        val pGood = plugin(
            id = "dev.example.good",
            mcpTools = listOf(
                toolContribution(id = "ok", name = "ping"),
                toolContribution(id = "bad", name = "broken", schema = "not-json"),
            ),
        )
        val pDisabled = plugin(id = "dev.example.disabled", enabled = false, mcpTools = listOf(toolContribution()))
        val pTampered = plugin(id = "dev.example.tampered", tampered = true, mcpTools = listOf(toolContribution()))
        val pOutdated = plugin(id = "dev.example.outdated", outdatedSchema = true, mcpTools = listOf(toolContribution()))

        val tools = provider(listOf(pGood, pDisabled, pTampered, pOutdated), locale = "zh").tools()

        val only = tools.single()
        assertEquals("plugin.dev.example.good.ping", only.qualifiedName)
        assertEquals("部署", only.description)
    }

    @Test
    fun `call routes to compatible running environment and maps response`() = runBlocking {
        val contribution = toolContribution(name = "deploy")
        val p = plugin(id = "dev.example.good", mcpTools = listOf(contribution))
        val stopped = env(1L, EnvironmentStatus.Stopped)
        val running = env(2L, EnvironmentStatus.Running)
        var pickedEnvId: Long? = null
        var capturedArgs: Map<String, Any?>? = null

        val instance = provider(
            plugins = listOf(p),
            environments = listOf(stopped, running),
            callScript = { _, environment, _, _, args ->
                pickedEnvId = environment.id
                capturedArgs = args
                PluginCallResult.Responded(
                    PluginResponse(
                        ok = true,
                        message = "Deployed",
                        values = mapOf("revision" to 3),
                    ),
                )
            },
        )
        val tool = McpPluginTool(
            pluginId = "dev.example.good",
            name = "deploy",
            title = null,
            description = "Deploy",
            inputSchema = JSONObject("""{"type":"object"}"""),
        )

        val result = instance.call(tool, JSONObject().put("target", "prod"))
        assertTrue(result is McpToolResult.Ok)
        val ok = result as McpToolResult.Ok
        assertEquals("Deployed", ok.text)
        assertEquals(3, ok.structured?.getJSONObject("values")?.getInt("revision"))
        assertEquals(2L, pickedEnvId)
        assertEquals(mapOf("target" to "prod"), capturedArgs)
    }

    @Test
    fun `call maps script failures and missing environments to tool errors`() = runBlocking {
        val p = plugin(id = "dev.example.good", mcpTools = listOf(toolContribution(name = "deploy")))
        val tool = McpPluginTool("dev.example.good", "deploy", null, "Deploy", JSONObject())

        val noEnv = provider(listOf(p), environments = emptyList()).call(tool, JSONObject())
        assertEquals(
            McpToolResult.Err(
                McpToolError.Failed(
                    McpFailReason.Unavailable,
                    "no compatible environment is available for plugin.dev.example.good.deploy",
                ),
            ),
            noEnv,
        )

        val timedOut = provider(
            plugins = listOf(p),
            callScript = { _, _, _, _, _ -> PluginCallResult.Failed(ScriptFailureKind.Timeout, "timed out") },
        ).call(tool, JSONObject())
        assertEquals(
            McpToolResult.Err(McpToolError.Failed(McpFailReason.Timeout, "timed out")),
            timedOut,
        )
    }
}
