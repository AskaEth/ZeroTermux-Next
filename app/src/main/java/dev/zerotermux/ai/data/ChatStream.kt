package dev.zerotermux.ai.data

import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.ai.AiUsage
import org.json.JSONException
import org.json.JSONObject

/** What one finished stream adds up to: the reply's text, its tool calls, usage and failure. */
internal data class ChatResult(
    val text: String,
    val calls: List<AiToolCall>,
    val usage: AiUsage?,
    val failure: AiFailure?,
    /** The provider's own end reason (`stop`, `tool_calls`, `end_turn`, `max_tokens`, …). */
    val stopReason: String?,
    /** True once the stream said it was over ([DONE], `message_stop`, or a finish reason). */
    val finished: Boolean,
)

/**
 * Turns the `data:` payloads of one streamed chat reply into a [ChatResult], in either API's
 * event shape. [accept] is fed by `AiHttp.stream` on its worker thread; it returns the text
 * delta that arrived in that event so the caller can show the reply as it grows. Tool-call
 * arguments arrive in fragments and are reassembled here. Events of unknown shape are skipped —
 * a provider may add fields — but a `data:` payload that is not JSON fails the stream as
 * [AiFailure.Malformed]: skipping it could silently lose reply text or tool arguments.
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
    private var sawFinish = false

    /** The failure the stream itself reported, if any; set once and kept. */
    var failure: AiFailure? = null
        private set

    /** Feed one SSE `data:` payload; returns the new text to append, or null. */
    fun accept(data: String): String? {
        if (data.trim() == "[DONE]") {
            sawFinish = true
            return null
        }
        val json = try {
            JSONObject(data)
        } catch (e: JSONException) {
            failure = AiFailure.Malformed
            return null
        }
        return when (format) {
            AiFormat.OpenAi -> acceptOpenAi(json)
            AiFormat.Anthropic -> acceptAnthropic(json)
        }
    }

    /** The accumulated reply; call once the stream ends. */
    fun result(): ChatResult {
        val calls = when (format) {
            AiFormat.OpenAi -> openAiCalls.values.mapNotNull { it.toToolCall() }
            AiFormat.Anthropic -> anthropicBlocks.values
                .filterIsInstance<AnthropicBlock.ToolUse>()
                .map { it.toToolCall() }
        }.filter { it.name == AiApi.TOOL_NAME }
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
        return ChatResult(
            text = text.toString(),
            calls = calls,
            usage = usage,
            failure = failure,
            stopReason = stopReason,
            finished = sawFinish,
        )
    }

    /** The text so far, for keeping a partially streamed reply when the stream dies. */
    fun partialText(): String = text.toString()

    // region OpenAI Chat Completions ------------------------------------------

    private fun acceptOpenAi(json: JSONObject): String? {
        json.optJSONObject("error")?.let {
            failure = AiApi.failureForError(format, it)
            return null
        }
        json.optJSONObject("usage")?.let { usage ->
            sawUsage = true
            usageToken(usage, "prompt_tokens")?.let { inputTokens = it }
            usageToken(usage, "completion_tokens")?.let { outputTokens = it }
            usage.optJSONObject("prompt_tokens_details")
                ?.let { usageToken(it, "cached_tokens") }
                ?.let { cacheReadTokens = it }
        }
        val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return null
        choice.optString("finish_reason").takeIf { it.isNotEmpty() }?.let { reason ->
            stopReason = reason
            sawFinish = true
            if (reason == "content_filter") failure = AiFailure.Rejected
        }
        val delta = choice.optJSONObject("delta") ?: return null
        // Tool-call fragments first: a chunk can in principle carry both, and the text
        // delta is what the caller shows, so it is returned last.
        delta.optJSONArray("tool_calls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val index = call.optInt("index", 0)
                val acc = openAiCalls.getOrPut(index) { OpenAiCall(index) }
                call.optString("id").takeIf { it.isNotEmpty() }?.let { acc.id = it }
                call.optJSONObject("function")?.let { function ->
                    function.optString("name").takeIf { it.isNotEmpty() }?.let { acc.name = it }
                    function.optString("arguments").takeIf { it.isNotEmpty() }
                        ?.let { acc.arguments.append(it) }
                }
            }
        }
        val piece = delta.optString("content")
        if (piece.isNotEmpty()) {
            text.append(piece)
            return piece
        }
        return null
    }

    private class OpenAiCall(private val index: Int) {
        var id: String = ""
        var name: String = ""
        val arguments = StringBuilder()

        fun toToolCall(): AiToolCall? {
            if (name.isEmpty()) return null
            return AiToolCall(
                id = id.ifEmpty { "zt-call-$index" },
                name = name,
                arguments = arguments.toString(),
            )
        }
    }

    // endregion

    // region Anthropic Messages ------------------------------------------------

    private fun acceptAnthropic(json: JSONObject): String? {
        when (json.optString("type")) {
            "error" -> {
                failure = AiApi.failureForError(format, json.optJSONObject("error"))
                return null
            }
            "message_start" -> {
                json.optJSONObject("message")?.optJSONObject("usage")?.let { usage ->
                    sawUsage = true
                    usageToken(usage, "input_tokens")?.let { inputTokens = it }
                    usageToken(usage, "cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                    usageToken(usage, "cache_read_input_tokens")?.let { cacheReadTokens = it }
                }
            }
            "content_block_start" -> {
                val index = json.optInt("index", 0)
                val block = json.optJSONObject("content_block") ?: return null
                if (block.optString("type") == "tool_use") {
                    anthropicBlocks[index] = AnthropicBlock.ToolUse(
                        id = block.optString("id"),
                        name = block.optString("name"),
                    )
                } else {
                    // Text and other block kinds need no state: their deltas append to [text].
                    anthropicBlocks.getOrPut(index) { AnthropicBlock.Text }
                }
            }
            "content_block_delta" -> {
                val index = json.optInt("index", 0)
                val delta = json.optJSONObject("delta") ?: return null
                when (delta.optString("type")) {
                    "text_delta" -> {
                        val piece = delta.optString("text")
                        if (piece.isNotEmpty()) {
                            text.append(piece)
                            return piece
                        }
                    }
                    "input_json_delta" -> {
                        (anthropicBlocks[index] as? AnthropicBlock.ToolUse)
                            ?.let { it.json.append(delta.optString("partial_json")) }
                    }
                }
            }
            "message_delta" -> {
                json.optJSONObject("usage")?.let { usage ->
                    sawUsage = true
                    usageToken(usage, "output_tokens")?.let { outputTokens = it }
                    usageToken(usage, "cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                    usageToken(usage, "cache_read_input_tokens")?.let { cacheReadTokens = it }
                }
                json.optJSONObject("delta")?.optString("stop_reason")?.takeIf { it.isNotEmpty() }
                    ?.let {
                        stopReason = it
                        sawFinish = true
                        if (it == "refusal") failure = AiFailure.Rejected
                    }
            }
            "message_stop" -> sawFinish = true
        }
        return null
    }

    private sealed interface AnthropicBlock {
        data object Text : AnthropicBlock

        class ToolUse(val id: String, val name: String) : AnthropicBlock {
            val json = StringBuilder()

            fun toToolCall() = AiToolCall(
                id = id.ifEmpty { "zt-tool" },
                name = name,
                arguments = json.toString().ifEmpty { "{}" },
            )
        }
    }

    // endregion

    /** A token count when the field is a real number; absent or non-numeric stays null. */
    private fun usageToken(usage: JSONObject, key: String): Int? =
        if (usage.has(key) && !usage.isNull(key)) usage.optInt(key, -1).takeIf { it >= 0 } else null
}
