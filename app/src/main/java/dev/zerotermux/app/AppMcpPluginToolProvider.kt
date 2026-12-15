package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.environment.profileFor
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import dev.zerotermux.mcp.data.McpPluginToolProvider
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.McpToolContribution
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginResponse
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.data.PluginRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The app's [McpPluginToolProvider]: exposes `mcpTools` contributions from enabled,
 * intact installed plugins and routes `tools/call` through [PluginRuntime.call] with
 * [PluginKind.McpCall].
 *
 * Listing is total: a malformed `inputSchema` on one plugin tool skips only that tool
 * so one broken plugin never hides built-in tools or other plugins.
 */
internal class AppMcpPluginToolProvider(
    private val plugins: () -> List<InstalledPlugin>,
    private val locale: () -> String,
    private val environments: () -> List<LinuxEnvironment>,
    private val profiles: () -> List<RuntimeProfile>,
    private val supportsScripts: (LinuxEnvironment) -> Boolean,
    private val callScript: suspend (
        InstalledPlugin,
        LinuxEnvironment,
        RuntimeProfile?,
        McpToolContribution,
        Map<String, Any?>,
    ) -> PluginCallResult,
) : McpPluginToolProvider {

    override suspend fun tools(): List<McpPluginTool> = withContext(Dispatchers.IO) {
        val tag = locale()
        plugins()
            .asSequence()
            .filter { it.enabled && !it.tampered && !it.outdatedSchema }
            .flatMap { plugin ->
                plugin.manifest.contributions.mcpTools.asSequence().mapNotNull { contribution ->
                    val schema = try {
                        JSONObject(contribution.inputSchema)
                    } catch (e: JSONException) {
                        return@mapNotNull null
                    }
                    McpPluginTool(
                        pluginId = plugin.id,
                        name = contribution.name,
                        title = null,
                        description = contribution.description.resolve(tag),
                        inputSchema = schema,
                    )
                }
            }
            .toList()
    }

    override suspend fun call(tool: McpPluginTool, arguments: JSONObject): McpToolResult {
        val plugin = plugins().firstOrNull { it.id == tool.pluginId }
            ?: return McpToolResult.Err(McpToolError.NotFound("plugin ${tool.pluginId}"))
        if (!plugin.enabled) {
            return McpToolResult.Err(
                McpToolError.Failed(McpFailReason.Unavailable, "plugin ${tool.pluginId} is disabled"),
            )
        }
        if (plugin.tampered) {
            return McpToolResult.Err(
                McpToolError.Failed(McpFailReason.Unavailable, "plugin ${tool.pluginId} failed integrity check"),
            )
        }
        if (plugin.outdatedSchema) {
            return McpToolResult.Err(
                McpToolError.Failed(McpFailReason.Unsupported, "plugin ${tool.pluginId} uses an outdated manifest schema"),
            )
        }
        val contribution = plugin.manifest.contributions.mcpTools.firstOrNull { it.name == tool.name }
            ?: return McpToolResult.Err(McpToolError.NotFound("tool ${tool.qualifiedName}"))
        val environment = pickEnvironment(plugin, arguments)
            ?: return McpToolResult.Err(
                McpToolError.Failed(
                    McpFailReason.Unavailable,
                    "no compatible environment is available for ${tool.qualifiedName}",
                ),
            )
        val profile = profiles().profileFor(environment)
        val values = jsonObjectToMap(arguments)
        return when (val result = callScript(plugin, environment, profile, contribution, values)) {
            PluginCallResult.Unsupported -> McpToolResult.Err(
                McpToolError.Failed(McpFailReason.Unsupported, "this environment cannot run plugin MCP tools"),
            )
            is PluginCallResult.Failed -> McpToolResult.Err(
                McpToolError.Failed(
                    result.kind.toMcpFailReason(),
                    result.message ?: "plugin tool failed",
                ),
            )
            is PluginCallResult.Responded -> {
                val response = result.response
                if (!response.ok) {
                    McpToolResult.Err(
                        McpToolError.Failed(
                            McpFailReason.Unknown,
                            response.error ?: response.message ?: "plugin tool returned an error",
                        ),
                    )
                } else {
                    McpToolResult.Ok(
                        text = response.message ?: "Done",
                        structured = response.toStructuredJson(),
                    )
                }
            }
        }
    }

    private fun pickEnvironment(plugin: InstalledPlugin, arguments: JSONObject): LinuxEnvironment? {
        val eligible = environments().filter { env ->
            (plugin.environments == null || env.id in plugin.environments) && supportsScripts(env)
        }
        val requestedId = arguments.opt("environmentId")?.let { raw ->
            (raw as? Number)?.toLong()
        }
        if (requestedId != null) {
            return eligible.firstOrNull { it.id == requestedId }
        }
        return eligible.firstOrNull { it.status == EnvironmentStatus.Running } ?: eligible.firstOrNull()
    }

    companion object {
        fun create(context: Context): AppMcpPluginToolProvider {
            val app = context.applicationContext
            val store = PluginHosts.store(app)
            val backend = EnvironmentListing.backend(app)
            val profilesStore = RuntimeProfiles.store(app)
            val runtime = PluginRuntime(app)
            return AppMcpPluginToolProvider(
                plugins = { store.plugins.value },
                locale = { uiLocaleTag(app) },
                environments = { backend.snapshot.value.environments },
                profiles = { profilesStore.profiles.value },
                supportsScripts = runtime::supportsScripts,
                callScript = { plugin, environment, profile, contribution, values ->
                    runtime.call(
                        plugin = plugin,
                        environment = environment,
                        profile = profile,
                        kind = PluginKind.McpCall,
                        script = contribution.script,
                        values = values,
                        contributionId = contribution.id,
                    )
                },
            )
        }
    }
}

private fun ScriptFailureKind?.toMcpFailReason(): McpFailReason = when (this) {
    ScriptFailureKind.Timeout -> McpFailReason.Timeout
    ScriptFailureKind.Cancelled, ScriptFailureKind.Crashed, ScriptFailureKind.InvalidJson, null ->
        McpFailReason.Unknown
}

private fun PluginResponse.toStructuredJson(): JSONObject? {
    val root = JSONObject()
    message?.let { root.put("message", it) }
    values?.let { root.put("values", kotlinMapToJsonObject(it)) }
    items?.let { root.put("items", kotlinListToJsonArray(it)) }
    options?.let { root.put("options", kotlinMapToJsonObject(it)) }
    return if (root.length() == 0) null else root
}

private fun kotlinMapToJsonObject(map: Map<String, Any?>): JSONObject =
    JSONObject().apply {
        map.forEach { (k, v) -> put(k, kotlinValueToJson(v)) }
    }

private fun kotlinListToJsonArray(list: List<Any?>): JSONArray =
    JSONArray().apply {
        list.forEach { put(kotlinValueToJson(it)) }
    }

private fun kotlinValueToJson(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is Map<*, *> -> JSONObject().apply {
        value.forEach { (k, v) -> if (k != null) put(k.toString(), kotlinValueToJson(v)) }
    }
    is List<*> -> kotlinListToJsonArray(value)
    else -> value
}
