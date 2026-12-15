package dev.zerotermux.app

import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpRuntimeOption
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpEnvironmentOps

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
        override suspend fun export(id: Long, progress: McpProgressSink?) = unsupported<McpEnvironmentExport>()
        override suspend fun import(source: McpImportSource, progress: McpProgressSink?) = unsupported<Long>()
    }
}
