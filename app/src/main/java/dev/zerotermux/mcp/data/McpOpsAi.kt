package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpAiChat
import dev.zerotermux.mcp.McpAiCheckResult
import dev.zerotermux.mcp.McpAiConnectionPatch
import dev.zerotermux.mcp.McpAiSettings
import dev.zerotermux.mcp.McpAiSettingsPatch
import dev.zerotermux.mcp.McpOpResult

/**
 * The AI assistant operations exposed to MCP and remote-web callers: settings, connection
 * verification, model listing, and per-session AI chat over the same stores and terminal
 * agents the app UI drives.
 */
internal interface McpAiOps {
    suspend fun read(): McpOpResult<McpAiSettings>

    suspend fun modify(patch: McpAiSettingsPatch): McpOpResult<McpAiSettings>

    suspend fun check(connection: McpAiConnectionPatch?): McpOpResult<McpAiCheckResult>

    suspend fun models(connection: McpAiConnectionPatch?): McpOpResult<List<String>>

    suspend fun chatHistory(sessionKey: String): McpOpResult<McpAiChat>

    suspend fun chatSend(sessionKey: String, text: String): McpOpResult<McpAiChat>

    suspend fun chatAnswer(sessionKey: String, approved: Boolean): McpOpResult<McpAiChat>
}
