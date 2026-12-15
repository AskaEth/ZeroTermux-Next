package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.PluginItem
import dev.zerotermux.catalog.data.CatalogRepositories
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogEntry
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpPluginOps
import dev.zerotermux.plugins.ContributionKind
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginCapability
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.declaredChanges
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The app's [McpPluginOps]: installed-plugin listing and the catalog/install/run
 * operations over the same stores the interface uses — [PluginHosts.store] is the
 * process-wide [dev.zerotermux.plugins.data.PluginStore] the view model shares, so an
 * MCP install, enable or uninstall is exactly what the plugin pages see and vice versa.
 *
 * The constructor takes lookups as lambdas so unit tests can point them at plain lists;
 * [create] wires the process-wide instances. Text fields resolve through the UI locale
 * per call, like the interface does.
 */
internal class AppMcpPluginOps(
    private val plugins: () -> List<InstalledPlugin>,
    private val locale: () -> String,
    private val catalogState: () -> CatalogState = { CatalogState.Unconfigured },
    private val setPluginEnabled: (String, Boolean) -> Unit = { _, _ -> },
    private val uninstallPlugin: suspend (String) -> Unit = {},
) : McpPluginOps {

    override suspend fun list(): McpOpResult<List<McpPlugin>> =
        withContext(Dispatchers.IO) {
            val tag = locale()
            McpOpResult.Ok(plugins().map { it.toMcpPlugin(tag) })
        }

    override suspend fun catalog(): McpOpResult<McpPluginCatalogState> =
        withContext(Dispatchers.IO) {
            val state = when (val current = catalogState()) {
                CatalogState.Loading -> McpPluginCatalogState.Loading
                is CatalogState.Ready -> {
                    val tag = locale()
                    val entries = current.catalog.items
                        .filterIsInstance<PluginItem>()
                        .map { item ->
                            McpPluginCatalogEntry(
                                id = item.id,
                                name = item.manifest.name.resolve(tag),
                                version = item.version,
                                summary = item.manifest.summary.resolve(tag).takeIf { it.isNotEmpty() },
                                sizeBytes = item.size,
                            )
                        }
                    McpPluginCatalogState.Ready(entries)
                }
                CatalogState.Unreachable, CatalogState.Unconfigured -> McpPluginCatalogState.Unavailable
            }
            McpOpResult.Ok(state)
        }

    override suspend fun install(pluginId: String, progress: McpProgressSink?): McpOpResult<McpPluginInstallResult> =
        unsupported()

    override suspend fun setEnabled(pluginId: String, enabled: Boolean): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            if (plugins().none { it.id == pluginId }) {
                return@withContext McpOpResult.Failed(McpToolError.NotFound("plugin $pluginId"))
            }
            setPluginEnabled(pluginId, enabled)
            McpOpResult.Ok(Unit)
        }

    override suspend fun uninstall(pluginId: String): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            if (plugins().none { it.id == pluginId }) {
                return@withContext McpOpResult.Failed(McpToolError.NotFound("plugin $pluginId"))
            }
            uninstallPlugin(pluginId)
            if (plugins().any { it.id == pluginId }) {
                return@withContext McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Io, "the plugin directory could not be removed"),
                )
            }
            McpOpResult.Ok(Unit)
        }

    override suspend fun run(
        pluginId: String,
        contributionId: String,
        environmentId: Long,
        values: JSONObject?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginRunOutcome> = unsupported()

    private fun InstalledPlugin.toMcpPlugin(localeTag: String): McpPlugin = McpPlugin(
        id = id,
        name = manifest.name.resolve(localeTag),
        version = manifest.version,
        summary = manifest.summary.resolve(localeTag).takeIf { it.isNotEmpty() },
        enabled = enabled,
        capabilities = manifest.capabilityWords(),
        environments = environments?.sorted().orEmpty(),
        tampered = tampered,
        outdatedSchema = outdatedSchema,
        developer = manifest.developer.takeIf { it.isNotEmpty() },
    )

    /**
     * The capability words [plugins/list] reports: the contribution kinds the manifest
     * declares (kebab-case, e.g. "terminal-actions"), the `capabilities` entries, the
     * `modify-environment` flag and the host-call capabilities — everything the manifest
     * says the plugin can do, in a stable order.
     */
    private fun PluginManifest.capabilityWords(): List<String> {
        val changes = declaredChanges(this)
        return buildList {
            changes.ui.forEach { add(it.wireWord) }
            capabilities.forEach { add(it.wireWord) }
            if (modifyEnvironment) add("modify-environment")
            changes.hostCapabilities.forEach { add(it.wireName) }
        }
    }

    private val ContributionKind.wireWord: String
        get() = when (this) {
            ContributionKind.ColorScheme -> "color-schemes"
            ContributionKind.ExtraKeys -> "extra-keys"
            ContributionKind.TerminalAction -> "terminal-actions"
            ContributionKind.EnvironmentAction -> "environment-actions"
            ContributionKind.Panel -> "panels"
            ContributionKind.Page -> "pages"
            ContributionKind.InfoRow -> "info-rows"
            ContributionKind.Runtime -> "runtimes"
            ContributionKind.BackgroundTask -> "background-tasks"
            ContributionKind.Service -> "services"
            ContributionKind.McpTool -> "mcp-tools"
            ContributionKind.Shortcut -> "shortcuts"
            ContributionKind.OnBoot -> "on-boot"
            ContributionKind.Hook -> "hooks"
            ContributionKind.TerminalStatus -> "terminal-status"
            ContributionKind.Secret -> "secrets"
        }

    private val PluginCapability.wireWord: String
        get() = when (this) {
            PluginCapability.Network -> "network"
            PluginCapability.ModifyFiles -> "modify-files"
            PluginCapability.Background -> "background"
        }

    companion object {
        /** The ops instance [AppMcpBackend] serves; the store is read fresh per call. */
        fun create(context: Context): AppMcpPluginOps {
            val app = context.applicationContext
            val store = PluginHosts.store(app)
            val catalog = CatalogRepositories.repository(app)
            return AppMcpPluginOps(
                plugins = { store.plugins.value },
                locale = { uiLocaleTag(app) },
                catalogState = { catalog.state.value },
                setPluginEnabled = store::setEnabled,
                uninstallPlugin = { id -> store.uninstall(id).join() },
            )
        }
    }
}

private fun <T> unsupported(): McpOpResult<T> =
    McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
