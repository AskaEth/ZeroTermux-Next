package dev.zerotermux.ai.data

import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.ai.AiUsage
import org.json.JSONArray
import org.json.JSONObject

/** What one finished stream adds up to: the reply's text, its tool calls, usage and failure. */
internal data class ChatResult(
    val text: String,
    val calls: List<AiToolCall>,
    val usage: AiUsage?,
    val failure: AiFailure?,
    /** The provider's own end reason (`stop`, `tool_calls`, `end_turn`, `max_tokens`, …). */
    val stopReason: String?,
    /** True once the stream said it was over ([DONE] or `message_stop`). */
    val finished: Boolean,
)

/**
 * Turns the `data:` payloads of one streamed chat reply into a [ChatResult], in either API's
 * event shape. [accept] is fed by `AiHttp.stream` on its worker thread; it returns the text
 * delta that arrived in that event so the caller can show the reply as it grows. Tool-call
 * arguments arrive in fragments and are reassembled here. Events of unknown shape are skipped —
 * a provider may add fields — but malformed JSON, broken fragment structure, duplicate/missing
 * tool IDs, trailing data after the stream end marker, or non-JSON-object arguments fail the
 * stream as [AiFailure.Malformed].
 */
internal class ChatStream(private val format: AiFormat) {
    private val text = StringBuilder()
    private val openAiCalls = sortedMapOf<Int, OpenAiCall>()
    private val anthropicBlocks = linkedMapOf<Int, AnthropicBlock>()
    private var inputTokens = 0
    private var outputTokens = 0
    private var cacheReadTokens = 0
    private var cacheWriteTokens = 0
    private var sawUsage = false
    private var stopReason: String? = null
    private var sawStreamEnd = false

    /** The failure the stream itself reported, if any; set once and kept. */
    var failure: AiFailure? = null
        private set

    private fun fail(kind: AiFailure) {
        if (failure == null) failure = kind
    }

    /** Feed one SSE `data:` payload; returns the new text to append, or null. */
    fun accept(data: String): String? {
        if (sawStreamEnd) {
            fail(AiFailure.Malformed)
            return null
        }
        if (data.trim() == "[DONE]") {
            if (format == AiFormat.OpenAi) {
                sawStreamEnd = true
            } else {
                fail(AiFailure.Malformed)
            }
            return null
        }
        val json = parseStrictJsonObject(data) ?: run {
            fail(AiFailure.Malformed)
            return null
        }
        return when (format) {
            AiFormat.OpenAi -> acceptOpenAi(json)
            AiFormat.Anthropic -> acceptAnthropic(json)
        }
    }

    /** The accumulated reply; call once the stream ends. */
    fun result(): ChatResult {
        val rawCalls = when (format) {
            AiFormat.OpenAi -> buildList {
                for (acc in openAiCalls.values) {
                    val call = acc.toToolCall()
                    if (call == null) {
                        fail(AiFailure.Malformed)
                        break
                    }
                    add(call)
                }
            }
            AiFormat.Anthropic -> buildList {
                val lastBlock = anthropicBlocks.values.lastOrNull()
                val allowFinalOpenTool =
                    failure == null && sawStreamEnd && stopReason == "tool_use"
                for (block in anthropicBlocks.values) {
                    if (block is AnthropicBlock.ToolUse) {
                        val canStayOpen = allowFinalOpenTool && block === lastBlock
                        val call = block.toToolCall(allowOpen = canStayOpen)
                        if (call == null) {
                            fail(AiFailure.Malformed)
                            break
                        }
                        add(call)
                    }
                }
            }
        }
        val seenIds = HashSet<String>(rawCalls.size)
        for (call in rawCalls) {
            if (!seenIds.add(call.id) || call.name != AiApi.TOOL_NAME) {
                fail(AiFailure.Malformed)
                break
            }
        }
        for (call in rawCalls) {
            if (parseStrictJsonObject(call.arguments) == null) {
                fail(AiFailure.Malformed)
                break
            }
        }
        if (sawStreamEnd && failure == null) {
            validateCompletion(rawCalls.isNotEmpty())
        }
        val usage = if (sawUsage) {
            AiUsage(
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cacheReadTokens = cacheReadTokens,
                cacheWriteTokens = cacheWriteTokens,
                // What the conversation occupies after this reply differs per API:
                // OpenAI's prompt count already includes cached tokens, while Anthropic
                // reports input, cache reads and cache writes separately — all of them
                // still occupy the context window.
                contextTokens = when (format) {
                    AiFormat.OpenAi -> inputTokens + outputTokens
                    AiFormat.Anthropic -> inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens
                },
            )
        } else {
            null
        }
        val validCalls = if (failure == null && sawStreamEnd) rawCalls else emptyList()
        return ChatResult(
            text = text.toString(),
            calls = validCalls,
            usage = usage,
            failure = failure,
            stopReason = stopReason,
            finished = sawStreamEnd,
        )
    }

    /** The text so far, for keeping a partially streamed reply when the stream dies. */
    fun partialText(): String = text.toString()

    private fun validateCompletion(hasToolCalls: Boolean) {
        val reason = stopReason
        val valid = when (format) {
            AiFormat.OpenAi -> if (hasToolCalls) {
                reason in OPENAI_TOOL_STOP_REASONS
            } else {
                reason == null || reason == "stop"
            }
            AiFormat.Anthropic -> if (hasToolCalls) {
                reason == "tool_use"
            } else {
                reason in ANTHROPIC_TEXT_STOP_REASONS
            }
        }
        if (!valid) fail(AiFailure.Malformed)
    }

    // region OpenAI Chat Completions ------------------------------------------

    private fun acceptOpenAi(json: JSONObject): String? {
        if (json.has("error") && !json.isNull("error")) {
            val errorObj = json.optJSONObject("error")
            fail(if (errorObj != null) AiApi.failureForError(format, errorObj) else AiFailure.Malformed)
            return null
        }
        if (json.has("usage") && !json.isNull("usage")) {
            val usage = json.optJSONObject("usage") ?: run {
                fail(AiFailure.Malformed)
                return null
            }
            sawUsage = true
            usageToken(usage, "prompt_tokens")?.let { inputTokens = it }
            usageToken(usage, "completion_tokens")?.let { outputTokens = it }
            usage.optJSONObject("prompt_tokens_details")
                ?.let { usageToken(it, "cached_tokens") }
                ?.let { cacheReadTokens = it }
        }
        if (json.has("choices") && !json.isNull("choices") && json.optJSONArray("choices") == null) {
            fail(AiFailure.Malformed)
            return null
        }
        val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return null
        if (choice.has("finish_reason") && !choice.isNull("finish_reason")) {
            val rawReason = choice.opt("finish_reason")
            if (rawReason !is String) {
                fail(AiFailure.Malformed)
                return null
            }
            if (rawReason.isNotEmpty()) {
                if (stopReason != null && stopReason != rawReason) {
                    fail(AiFailure.Malformed)
                    return null
                }
                stopReason = rawReason
                if (rawReason == "content_filter") fail(AiFailure.Rejected)
            }
        }
        if (choice.has("delta") && !choice.isNull("delta") && choice.optJSONObject("delta") == null) {
            fail(AiFailure.Malformed)
            return null
        }
        val delta = choice.optJSONObject("delta") ?: return null
        if (delta.has("role") && !delta.isNull("role")) {
            val role = delta.opt("role") as? String
            if (role == null || (role.isNotEmpty() && role != "assistant")) {
                fail(AiFailure.Malformed)
                return null
            }
        }
        // Tool-call fragments first: a chunk can in principle carry both, and the text
        // delta is what the caller shows, so it is returned last.
        if (delta.has("tool_calls") && !delta.isNull("tool_calls")) {
            val calls = delta.opt("tool_calls") as? JSONArray ?: run {
                fail(AiFailure.Malformed)
                return null
            }
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                val index = call.nonNegativeInt("index") ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                if (call.has("type") && !call.isNull("type")) {
                    val callType = call.opt("type") as? String
                    if (callType != "function") {
                        fail(AiFailure.Malformed)
                        return null
                    }
                }
                val acc = openAiCalls.getOrPut(index) { OpenAiCall() }
                if (call.has("id") && !call.isNull("id")) {
                    val id = call.opt("id") as? String ?: run {
                        fail(AiFailure.Malformed)
                        return null
                    }
                    if (id.isNotEmpty()) {
                        if (acc.id.isNotEmpty() && acc.id != id) {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        acc.id = id
                    }
                }
                if (call.has("function") && !call.isNull("function")) {
                    val function = call.optJSONObject("function") ?: run {
                        fail(AiFailure.Malformed)
                        return null
                    }
                    if (function.has("name") && !function.isNull("name")) {
                        val name = function.opt("name") as? String ?: run {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        if (name.isNotEmpty()) {
                            if (acc.name.isNotEmpty() && acc.name != name) {
                                fail(AiFailure.Malformed)
                                return null
                            }
                            acc.name = name
                        }
                    }
                    if (function.has("arguments") && !function.isNull("arguments")) {
                        val argChunk = function.opt("arguments") as? String ?: run {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        acc.arguments.append(argChunk)
                    }
                }
            }
        }
        if (delta.has("content") && !delta.isNull("content") && delta.opt("content") !is String) {
            fail(AiFailure.Malformed)
            return null
        }
        val piece = delta.text("content")
        if (piece.isNotEmpty()) {
            text.append(piece)
            return piece
        }
        return null
    }

    private class OpenAiCall {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()

        fun toToolCall(): AiToolCall? {
            if (id.isBlank() || name.isBlank()) return null
            return AiToolCall(
                id = id,
                name = name,
                arguments = arguments.toString(),
            )
        }
    }

    // endregion

    // region Anthropic Messages ------------------------------------------------

    private fun acceptAnthropic(json: JSONObject): String? {
        val type = json.opt("type") as? String ?: run {
            fail(AiFailure.Malformed)
            return null
        }
        when (type) {
            "error" -> {
                fail(AiApi.failureForError(format, json.optJSONObject("error")))
                return null
            }
            "message_start" -> {
                val message = json.optJSONObject("message")
                if (message != null && message.has("role") && !message.isNull("role")) {
                    val role = message.opt("role") as? String
                    if (role == null || (role.isNotEmpty() && role != "assistant")) {
                        fail(AiFailure.Malformed)
                        return null
                    }
                }
                message?.optJSONObject("usage")?.let { usage ->
                    sawUsage = true
                    usageToken(usage, "input_tokens")?.let { inputTokens = it }
                    usageToken(usage, "cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                    usageToken(usage, "cache_read_input_tokens")?.let { cacheReadTokens = it }
                }
            }
            "content_block_start" -> {
                val index = json.nonNegativeInt("index") ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                if (anthropicBlocks.containsKey(index)) {
                    fail(AiFailure.Malformed)
                    return null
                }
                if (anthropicBlocks.values.any { it is AnthropicBlock.ToolUse && !it.stopped }) {
                    fail(AiFailure.Malformed)
                    return null
                }
                val block = json.optJSONObject("content_block") ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                if (block.text("type") == "tool_use") {
                    val id = (block.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: run {
                        fail(AiFailure.Malformed)
                        return null
                    }
                    val name = (block.opt("name") as? String)?.takeIf { it.isNotBlank() } ?: run {
                        fail(AiFailure.Malformed)
                        return null
                    }
                    val initialInput = if (block.has("input") && !block.isNull("input")) {
                        block.opt("input") as? JSONObject ?: run {
                            fail(AiFailure.Malformed)
                            return null
                        }
                    } else {
                        null
                    }
                    anthropicBlocks[index] = AnthropicBlock.ToolUse(
                        id = id,
                        name = name,
                        initialInput = initialInput,
                    )
                } else {
                    anthropicBlocks[index] = AnthropicBlock.Text()
                }
            }
            "content_block_delta" -> {
                val index = json.nonNegativeInt("index") ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                val block = anthropicBlocks[index]
                if (block == null || block.stopped) {
                    fail(AiFailure.Malformed)
                    return null
                }
                val delta = json.optJSONObject("delta") ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                when (delta.text("type")) {
                    "text_delta" -> {
                        if (block !is AnthropicBlock.Text) {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        if (delta.has("text") && !delta.isNull("text") && delta.opt("text") !is String) {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        val piece = delta.text("text")
                        if (piece.isNotEmpty()) {
                            text.append(piece)
                            return piece
                        }
                    }
                    "input_json_delta" -> {
                        if (block !is AnthropicBlock.ToolUse) {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        if (block.initialInput != null && block.initialInput.length() > 0) {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        val partial = delta.opt("partial_json") as? String ?: run {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        block.json.append(partial)
                    }
                }
            }
            "content_block_stop" -> {
                val index = json.nonNegativeInt("index") ?: run {
                    fail(AiFailure.Malformed)
                    return null
                }
                val block = anthropicBlocks[index]
                if (block == null || block.stopped) {
                    fail(AiFailure.Malformed)
                    return null
                }
                block.stopped = true
            }
            "message_delta" -> {
                json.optJSONObject("usage")?.let { usage ->
                    sawUsage = true
                    usageToken(usage, "output_tokens")?.let { outputTokens = it }
                    usageToken(usage, "cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                    usageToken(usage, "cache_read_input_tokens")?.let { cacheReadTokens = it }
                }
                json.optJSONObject("delta")?.let { delta ->
                    if (delta.has("stop_reason") && !delta.isNull("stop_reason")) {
                        val reason = delta.opt("stop_reason") as? String ?: run {
                            fail(AiFailure.Malformed)
                            return null
                        }
                        if (reason.isNotEmpty()) {
                            if (stopReason != null && stopReason != reason) {
                                fail(AiFailure.Malformed)
                                return null
                            }
                            stopReason = reason
                            if (reason == "refusal") fail(AiFailure.Rejected)
                        }
                    }
                }
            }
            "message_stop" -> sawStreamEnd = true
        }
        return null
    }

    private sealed interface AnthropicBlock {
        var stopped: Boolean

        class Text : AnthropicBlock {
            override var stopped: Boolean = false
        }

        class ToolUse(
            val id: String,
            val name: String,
            val initialInput: JSONObject? = null,
        ) : AnthropicBlock {
            override var stopped: Boolean = false
            val json = StringBuilder()

            fun toToolCall(allowOpen: Boolean = false): AiToolCall? {
                if ((!stopped && !allowOpen) || id.isBlank() || name.isBlank()) return null
                val arguments = when {
                    json.isNotEmpty() -> json.toString()
                    initialInput != null -> initialInput.toString()
                    else -> return null
                }
                return AiToolCall(
                    id = id,
                    name = name,
                    arguments = arguments,
                )
            }
        }
    }

    // endregion

    /** A token count when the field is a real number; absent or non-numeric stays null. */
    private fun usageToken(usage: JSONObject, key: String): Int? =
        if (usage.has(key) && !usage.isNull(key)) usage.optInt(key, -1).takeIf { it >= 0 } else null

    private companion object {
        val OPENAI_TOOL_STOP_REASONS = setOf("tool_calls", "function_call", "stop")
        val ANTHROPIC_TEXT_STOP_REASONS = setOf("end_turn", "stop_sequence")
    }
}