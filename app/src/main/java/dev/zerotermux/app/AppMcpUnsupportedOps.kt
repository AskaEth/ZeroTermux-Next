package dev.zerotermux.app

import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileEntry
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpRuntimeOption
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSettingsPatch
import dev.zerotermux.mcp.McpAppSettings
import dev.zerotermux.mcp.McpSyncStatus
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshSession
import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.data.McpEnvironmentOps
import dev.zerotermux.mcp.data.McpFileOps
import dev.zerotermux.mcp.data.McpPluginOps
import dev.zerotermux.mcp.data.McpPluginToolProvider
import dev.zerotermux.mcp.data.McpProfileOps
import dev.zerotermux.mcp.data.McpSessionOps
import dev.zerotermux.mcp.data.McpSettingsOps
import dev.zerotermux.mcp.data.McpSshOps
import dev.zerotermux.mcp.data.McpSyncOps
import org.json.JSONObject

/**
 * The per-zone operations [AppMcpBackend] serves until each zone's real app-layer
 * implementation lands. Every call answers `McpFailReason.Unsupported` — the honest
 * "this build cannot do it yet" the ops contract defines — so a connected client sees
 * a clear tool error instead of a hung request. The plugin-tool provider is the
 * exception the interface itself prescribes: it answers an empty catalog because no
 * plugin declares MCP tools yet.
 */
private fun <T> unsupported(): McpOpResult<T> =
    McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))

internal object AppMcpUnsupportedOps {
    val environments = object : McpEnvironmentOps {
        override suspend fun list() = unsupported<List<McpEnvironment>>()
        override suspend fun details(id: Long) = unsupported<McpEnvironmentDetails>()
        override suspend fun catalog() = unsupported<List<McpCatalogEntry>>()
        override suspend fun runtimes() = unsupported<List<McpRuntimeOption>>()
        override suspend fun start(id: Long) = unsupported<Unit>()
        override suspend fun stop(id: Long) = unsupported<Unit>()
        override suspend fun repair(id: Long) = unsupported<Unit>()
        override suspend fun create(spec: McpEnvironmentSpec) = unsupported<Long>()
        override suspend fun install(id: Long) = unsupported<Unit>()
        override suspend fun cancelInstall(id: Long) = unsupported<Unit>()
        override suspend fun edit(id: Long, edit: McpEnvironmentEdit) = unsupported<Unit>()
        override suspend fun delete(id: Long) = unsupported<Unit>()
        override suspend fun deleteAll(ids: Set<Long>) = unsupported<Unit>()
        override suspend fun clone(id: Long, name: String?) = unsupported<Long>()
        override suspend fun export(id: Long) = unsupported<McpEnvironmentExport>()
        override suspend fun import(source: McpImportSource) = unsupported<Long>()
    }

    val sessions = object : McpSessionOps {
        override suspend fun list() = unsupported<List<McpSession>>()
        override suspend fun open(environmentId: Long, title: String?) = unsupported<McpSession>()
        override suspend fun close(sessionKey: String) = unsupported<Unit>()
        override suspend fun screen(sessionKey: String) = unsupported<String>()
        override suspend fun sendKeys(sessionKey: String, strokes: List<McpKeyStroke>) =
            unsupported<Unit>()
        override suspend fun runCommand(
            sessionKey: String,
            command: String,
            timeoutMs: Long,
            source: McpCommandSource,
            progress: McpProgressSink?,
        ) = unsupported<McpCommandResult>()
    }

    val files = object : McpFileOps {
        override suspend fun list(environmentId: Long, path: String) =
            unsupported<List<McpFileEntry>>()
        override suspend fun read(environmentId: Long, path: String, maxBytes: Int) =
            unsupported<McpFileContent>()
        override suspend fun write(environmentId: Long, path: String, content: McpFileWrite) =
            unsupported<Unit>()
        override suspend fun delete(environmentId: Long, path: String, recursive: Boolean) =
            unsupported<Unit>()
    }

    val ssh = object : McpSshOps {
        override suspend fun listHosts() = unsupported<List<McpSshHost>>()
        override suspend fun connect(hostId: String) = unsupported<McpSshSession>()
    }

    val plugins = object : McpPluginOps {
        override suspend fun list() = unsupported<List<McpPlugin>>()
        override suspend fun catalog() = unsupported<McpPluginCatalogState>()
        override suspend fun install(pluginId: String, progress: McpProgressSink?) =
            unsupported<McpPluginInstallResult>()
        override suspend fun setEnabled(pluginId: String, enabled: Boolean) = unsupported<Unit>()
        override suspend fun uninstall(pluginId: String) = unsupported<Unit>()
        override suspend fun run(
            pluginId: String,
            contributionId: String,
            environmentId: Long,
            values: JSONObject?,
            progress: McpProgressSink?,
        ) = unsupported<McpPluginRunOutcome>()
    }

    val sync = object : McpSyncOps {
        override suspend fun status() = unsupported<McpSyncStatus>()
        override suspend fun syncNow() = unsupported<McpSyncStatus>()
    }

    val profiles = object : McpProfileOps {
        override suspend fun list() = unsupported<List<McpRuntimeProfile>>()
        override suspend fun save(profile: McpRuntimeProfile) = unsupported<Unit>()
    }

    val settings = object : McpSettingsOps {
        override suspend fun read() = unsupported<McpAppSettings>()
        override suspend fun modify(patch: McpSettingsPatch) = unsupported<McpAppSettings>()
    }

    val pluginTools = object : McpPluginToolProvider {
        override suspend fun tools(): List<McpPluginTool> = emptyList()
        override suspend fun call(tool: McpPluginTool, arguments: JSONObject): McpToolResult =
            McpToolResult.Err(McpToolError.Failed(McpFailReason.Unsupported))
    }
}
