package dev.zerotermux.mcp

/**
 * The AI service connection `ai/read` and `ai/modify` report. [apiKeySet] only records whether
 * a key is stored; the key itself is write-only via [McpAiConnectionPatch.apiKey] and never
 * leaves the keystore in tool responses.
 */
internal data class McpAiConnection(
    val format: String,
    val address: String,
    val model: String,
    val apiKeySet: Boolean,
    val contextLength: Int? = null,
)

/**
 * The AI settings `ai/read` and `ai/modify` report. [approval] is one of
 * `"read-only"`, `"every"`, or `"none"`.
 */
internal data class McpAiSettings(
    val enabled: Boolean,
    val sendContext: Boolean,
    val approval: String,
    val connection: McpAiConnection?,
)

/**
 * Connection patch or override for `ai/modify`, `ai/check`, and `ai/models`.
 * [contextLengthSet] distinguishes "not provided" from "explicitly cleared (`null`)".
 */
internal data class McpAiConnectionPatch(
    val format: String? = null,
    val address: String? = null,
    val model: String? = null,
    val apiKey: String? = null,
    val contextLength: Int? = null,
    val contextLengthSet: Boolean = false,
) {
    val isEmpty: Boolean
        get() = format == null && address == null && model == null &&
            apiKey == null && !contextLengthSet
}

/**
 * `ai/modify` payload. [clearConnection] is true when `connection` was explicitly passed as
 * `null` to remove the saved connection and clear its stored API key.
 */
internal data class McpAiSettingsPatch(
    val enabled: Boolean? = null,
    val sendContext: Boolean? = null,
    val approval: String? = null,
    val connection: McpAiConnectionPatch? = null,
    val clearConnection: Boolean = false,
) {
    val isEmpty: Boolean
        get() = enabled == null && sendContext == null && approval == null &&
            !clearConnection && (connection == null || connection.isEmpty)
}

/** Outcome of `ai/check`. */
internal sealed interface McpAiCheckResult {
    data class Ok(val latencyMs: Int) : McpAiCheckResult
    data class Failed(val failure: String) : McpAiCheckResult
}

/** One command step in `ai/chat-*` responses. */
internal data class McpAiChatStep(
    val command: String,
    val description: String?,
)

/** One entry in `ai/chat-*` responses, matching the remote-web `AiChat` entry shape. */
internal sealed interface McpAiChatEntry {
    data class Human(val text: String) : McpAiChatEntry
    data class Ai(val text: String) : McpAiChatEntry
    data class Command(val step: McpAiChatStep, val ran: Boolean, val output: List<String>) : McpAiChatEntry
    data class Compacted(val summary: String) : McpAiChatEntry
    data class Model(val model: String) : McpAiChatEntry
    data class Failed(val failure: String) : McpAiChatEntry
}

/**
 * A session's AI conversation snapshot returned by `ai/chat-history`, `ai/chat-send`,
 * and `ai/chat-answer`.
 */
internal data class McpAiChat(
    val entries: List<McpAiChatEntry>,
    val status: String,
    val awaiting: McpAiChatStep?,
)
