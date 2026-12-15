package dev.zerotermux.app

import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.RootfsFormat
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.plugins.EnvironmentActionContribution
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.McpToolContribution
import dev.zerotermux.plugins.McpToolPermission
import dev.zerotermux.plugins.PanelContribution
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.TerminalActionContribution
import dev.zerotermux.plugins.host.HostCapability
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
        catalogState: CatalogState = CatalogState.Unconfigured,
        setPluginEnabled: (String, Boolean) -> Unit = { _, _ -> },
        uninstallPlugin: suspend (String) -> Unit = {},
        installCatalogItem: suspend (PluginItem, McpProgressSink?) -> McpOpResult<McpPluginInstallResult> = { _, _ ->
            McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
        },
        environments: List<LinuxEnvironment> = emptyList(),
        profiles: List<RuntimeProfile> = emptyList(),
        runContribution: suspend (
            InstalledPlugin,
            LinuxEnvironment,
            RuntimeProfile?,
            AppMcpPluginOps.ContributionTarget,
            Map<String, Any?>,
            McpProgressSink?,
        ) -> McpOpResult<McpPluginRunOutcome> = { _, _, _, _, _, _ ->
            McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
        },
    ) = AppMcpPluginOps(
        plugins = { plugins },
        locale = { locale },
        catalogState = { catalogState },
        setPluginEnabled = setPluginEnabled,
        uninstallPlugin = uninstallPlugin,
        installCatalogItem = installCatalogItem,
        environments = { environments },
        profiles = { profiles },
        runContribution = runContribution,
    )

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    private fun failed(result: McpOpResult<*>): McpToolError =
        (result as? McpOpResult.Failed)?.error ?: error("expected Failed, got $result")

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

    @Test
    fun `catalog maps loading, unreachable and unconfigured states`() = runBlocking {
        assertEquals(
            McpPluginCatalogState.Loading,
            ok(ops(emptyList(), catalogState = CatalogState.Loading).catalog()),
        )
        assertEquals(
            McpPluginCatalogState.Unavailable,
            ok(ops(emptyList(), catalogState = CatalogState.Unreachable).catalog()),
        )
        assertEquals(
            McpPluginCatalogState.Unavailable,
            ok(ops(emptyList(), catalogState = CatalogState.Unconfigured).catalog()),
        )
    }

    @Test
    fun `catalog filters plugin entries and resolves localized text`() = runBlocking {
        val pluginEntry = PluginItem(
            id = "dev.example.net",
            origin = CatalogOrigin.Official,
            version = "2.0.0",
            url = "plugins/net.ztplugin",
            sha256 = "0".repeat(64),
            size = 4096L,
            chunks = null,
            sharedBy = null,
            publishedAt = null,
            runtimes = null,
            manifest = pluginManifest(
                id = "dev.example.net",
                name = LocalizedText(mapOf("en" to "Net", "zh" to "网络")),
                summary = LocalizedText(mapOf("en" to "")),
            ),
            developerVerified = true,
            installs = 12L,
        )
        val rootfsEntry = RootfsItem(
            id = "debian-trixie",
            origin = CatalogOrigin.Official,
            version = "13",
            url = "rootfs/debian.tar.zst",
            sha256 = "1".repeat(64),
            size = 1024L,
            chunks = null,
            sharedBy = null,
            publishedAt = null,
            runtimes = null,
            name = LocalizedText(mapOf("en" to "Debian")),
            summary = LocalizedText(mapOf("en" to "Debian rootfs")),
            distribution = "debian",
            release = "trixie",
            arch = listOf("arm64"),
            format = RootfsFormat.RootfsTar,
            compression = "zst",
            installedSize = 2048L,
            recommended = true,
        )
        val ready = CatalogState.Ready(
            catalog = Catalog(
                schema = 1,
                generatedAt = 100L,
                items = listOf(rootfsEntry, pluginEntry),
                skipped = emptyList(),
            ),
            cachedAt = null,
        )

        val state = ok(ops(emptyList(), locale = "zh", catalogState = ready).catalog())
            as McpPluginCatalogState.Ready
        val entry = state.entries.single()
        assertEquals("dev.example.net", entry.id)
        assertEquals("网络", entry.name)
        assertEquals("2.0.0", entry.version)
        assertNull(entry.summary)
        assertEquals(4096L, entry.sizeBytes)
    }

    @Test
    fun `setEnabled forwards to store and rejects unknown plugins`() = runBlocking {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val instance = ops(
            plugins = listOf(plugin(id = "dev.example.a")),
            setPluginEnabled = { id, enabled -> calls += id to enabled },
        )

        assertEquals(
            McpToolError.NotFound("plugin dev.example.missing"),
            failed(instance.setEnabled("dev.example.missing", false)),
        )
        assertTrue(calls.isEmpty())

        ok(instance.setEnabled("dev.example.a", false))
        ok(instance.setEnabled("dev.example.a", true))
        assertEquals(listOf("dev.example.a" to false, "dev.example.a" to true), calls)
    }

    @Test
    fun `uninstall removes known plugin and surfaces Io when directory survives`() = runBlocking {
        val installed = mutableListOf(plugin(id = "dev.example.a"), plugin(id = "dev.example.b"))
        val instance = AppMcpPluginOps(
            plugins = { installed.toList() },
            locale = { "en" },
            uninstallPlugin = { id ->
                if (id == "dev.example.a") installed.removeAll { it.id == id }
            },
        )

        assertEquals(
            McpToolError.NotFound("plugin dev.example.missing"),
            failed(instance.uninstall("dev.example.missing")),
        )

        ok(instance.uninstall("dev.example.a"))
        assertEquals(listOf("dev.example.b"), installed.map { it.id })

        val error = failed(instance.uninstall("dev.example.b")) as McpToolError.Failed
        assertEquals(McpFailReason.Io, error.reason)
    }

    @Test
    fun `install checks catalog state and forwards matching catalog item`() = runBlocking {
        val unavailable = failed(ops(emptyList(), catalogState = CatalogState.Unreachable).install("dev.example.a", null))
            as McpToolError.Failed
        assertEquals(McpFailReason.Unavailable, unavailable.reason)

        val item = PluginItem(
            id = "dev.example.net",
            origin = CatalogOrigin.Official,
            version = "1.0.0",
            url = "plugins/net.ztplugin",
            sha256 = "0".repeat(64),
            size = 100L,
            chunks = null,
            sharedBy = null,
            publishedAt = null,
            runtimes = null,
            manifest = pluginManifest(id = "dev.example.net"),
            developerVerified = true,
            installs = 1L,
        )
        val ready = CatalogState.Ready(
            catalog = Catalog(schema = 1, generatedAt = 100L, items = listOf(item), skipped = emptyList()),
            cachedAt = null,
        )
        val installed = mutableListOf<String>()
        val instance = ops(
            plugins = emptyList(),
            catalogState = ready,
            installCatalogItem = { picked, _ ->
                installed += picked.id
                McpOpResult.Ok(McpPluginInstallResult(picked.id, "Tools", "Installed Tools"))
            },
        )

        assertEquals(
            McpToolError.NotFound("catalog plugin dev.example.missing"),
            failed(instance.install("dev.example.missing", null)),
        )
        val result = ok(instance.install("dev.example.net", null))
        assertEquals("dev.example.net", result.pluginId)
        assertEquals(listOf("dev.example.net"), installed)
    }

    @Test
    fun `run validates plugin state, environment, scope and contribution before launching`() = runBlocking {
        val env = LinuxEnvironment(
            id = 7L,
            name = "debian",
            distribution = Distribution.Debian,
            release = "trixie",
            runtime = RuntimeKind.PRoot,
            status = EnvironmentStatus.Stopped,
            sizeBytes = 0L,
            sessions = 0,
            pinned = false,
            profileId = null,
        )
        val actionManifest = pluginManifest(
            id = "dev.example.tools",
            contributions = PluginContributions(
                terminalActions = listOf(
                    TerminalActionContribution(
                        id = "act",
                        title = LocalizedText(mapOf("en" to "Act")),
                        script = "scripts/act.sh",
                        panel = null,
                        run = PluginRunMode.Session,
                    ),
                ),
                panels = listOf(
                    PanelContribution(
                        id = "pan",
                        title = LocalizedText(mapOf("en" to "Panel")),
                        schema = "panels/p.json",
                        script = "scripts/pan.sh",
                    ),
                ),
            ),
        )
        assertEquals(
            McpToolError.NotFound("plugin dev.example.missing"),
            failed(ops(emptyList(), environments = listOf(env)).run("dev.example.missing", "act", 7L, null, null)),
        )
        val disabled = ops(listOf(plugin(enabled = false, manifest = actionManifest)), environments = listOf(env))
        assertEquals(
            McpFailReason.Unavailable,
            (failed(disabled.run("dev.example.tools", "act", 7L, null, null)) as McpToolError.Failed).reason,
        )
        val tampered = ops(listOf(plugin(tampered = true, manifest = actionManifest)), environments = listOf(env))
        assertEquals(
            McpFailReason.Unavailable,
            (failed(tampered.run("dev.example.tools", "act", 7L, null, null)) as McpToolError.Failed).reason,
        )
        val scoped = ops(listOf(plugin(scope = setOf(1L), manifest = actionManifest)), environments = listOf(env))
        assertEquals(
            McpFailReason.Unavailable,
            (failed(scoped.run("dev.example.tools", "act", 7L, null, null)) as McpToolError.Failed).reason,
        )
        assertEquals(
            McpToolError.NotFound("environment 99"),
            failed(ops(listOf(plugin(manifest = actionManifest)), environments = listOf(env)).run("dev.example.tools", "act", 99L, null, null)),
        )
        assertEquals(
            McpToolError.NotFound("contribution missing in plugin dev.example.tools"),
            failed(ops(listOf(plugin(manifest = actionManifest)), environments = listOf(env)).run("dev.example.tools", "missing", 7L, null, null)),
        )

        var capturedTarget: AppMcpPluginOps.ContributionTarget? = null
        var capturedValues: Map<String, Any?>? = null
        val runner = ops(
            plugins = listOf(plugin(manifest = actionManifest)),
            environments = listOf(env),
            runContribution = { _, _, _, target, values, _ ->
                capturedTarget = target
                capturedValues = values
                McpOpResult.Ok(McpPluginRunOutcome(status = "succeeded", message = "ok", sessionKey = "12", exitCode = null))
            },
        )
        val values = JSONObject()
            .put("branch", "main")
            .put("tags", JSONArray().put("a").put("b"))
            .put("empty", JSONObject.NULL)
        val outcome = ok(runner.run("dev.example.tools", "pan", 7L, values, null))
        assertEquals("succeeded", outcome.status)
        assertEquals(PluginKind.PanelSubmit, capturedTarget?.kind)
        assertEquals(PluginRunMode.Background, capturedTarget?.mode)
        assertEquals(mapOf("branch" to "main", "tags" to listOf("a", "b"), "empty" to null), capturedValues)
    }
}
