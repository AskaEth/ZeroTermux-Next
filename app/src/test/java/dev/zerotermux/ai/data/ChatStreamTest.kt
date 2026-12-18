package dev.zerotermux.ai.data

import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChatStream] fed `data:` payloads the way `AiHttp.stream` delivers them: text deltas come
 * back from [ChatStream.accept] for live display, tool calls and usage accumulate for
 * [ChatStream.result]. Unknown event shapes are skipped; a payload that is not JSON fails
 * the stream as [AiFailure.Malformed].
 */
class ChatStreamTest {

    private fun openAiStream(vararg payloads: String): ChatStream {
        val stream = ChatStream(AiFormat.OpenAi)
        payloads.forEach { stream.accept(it) }
        return stream
    }

    // region OpenAI ------------------------------------------------------------

    @Test
    fun openAiTextDeltasAccumulateAndReturn() {
        val stream = openAiStream(
            """{"choices":[{"delta":{"role":"assistant"}}]}""",
            """{"choices":[{"delta":{"content":"Hello"}}]}""",
            """{"choices":[{"delta":{"content":", world"}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        val result = stream.result()
        assertEquals("Hello, world", result.text)
        assertTrue(result.calls.isEmpty())
        assertEquals("stop", result.stopReason)
        assertTrue(result.finished)
        assertNull(result.failure)
    }

    @Test
    fun openAiNullContentAddsNoText() {
        val stream = openAiStream(
            """{"choices":[{"delta":{"role":"assistant","content":null}}]}""",
            """{"choices":[{"delta":{"content":null,"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"run_command","arguments":"{}"}}]}}]}""",
            """{"choices":[{"delta":{"content":null},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals("", stream.result().text)
    }

    @Test
    fun openAiToolCallFragmentsReassemble() {
        val stream = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"run_command","arguments":""}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"comm"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"and\":\"ls\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        val result = stream.result()
        assertEquals(listOf(AiToolCall("call_1", "run_command", "{\"command\":\"ls\"}")), result.calls)
        assertEquals("tool_calls", result.stopReason)
    }

    @Test
    fun openAiUsageArrivesInTheFinalChunk() {
        val stream = openAiStream(
            """{"choices":[{"delta":{"content":"hi"}}]}""",
            """{"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":30,"prompt_tokens_details":{"cached_tokens":100}}}""",
            "[DONE]",
        )
        val usage = stream.result().usage!!
        assertEquals(120, usage.inputTokens)
        assertEquals(30, usage.outputTokens)
        assertEquals(100, usage.cacheReadTokens)
        // OpenAI's prompt count already includes cached tokens.
        assertEquals(150, usage.contextTokens)
    }

    @Test
    fun openAiStreamErrorEventFailsTheResult() {
        val stream = openAiStream(
            """{"choices":[{"delta":{"content":"partial"}}]}""",
            """{"error":{"type":"rate_limit_error","message":"slow down"}}""",
        )
        val result = stream.result()
        assertEquals(AiFailure.RateLimited, result.failure)
        assertEquals("partial", result.text)
    }

    @Test
    fun openAiContentFilterIsARejection() {
        val stream = openAiStream(
            """{"choices":[{"delta":{"content":"x"},"finish_reason":"content_filter"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Rejected, stream.result().failure)
    }

    @Test
    fun unknownEventShapesAreSkipped() {
        val stream = openAiStream(
            """{"unexpected":true}""",
            """{"choices":[{"delta":{"content":"ok"}}]}""",
        )
        assertEquals("ok", stream.result().text)
        assertNull(stream.result().failure)
    }

    @Test
    fun malformedDataFailsTheStream() {
        // A data: payload that is not JSON is a broken stream, not an unknown event:
        // skipping it could silently lose reply text or tool arguments.
        val stream = openAiStream(
            """{"choices":[{"delta":{"content":"partial"}}]}""",
            "not json at all",
            """{"choices":[{"delta":{"content":"more"}}]}""",
            "[DONE]",
        )
        val result = stream.result()
        assertEquals(AiFailure.Malformed, result.failure)
        // What arrived stays; parsing continues so nothing else is lost either.
        assertEquals("partialmore", result.text)
        assertTrue(result.finished)
    }

    @Test
    fun anthropicMalformedDataFailsTheStream() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"message_start","message":{"usage":{"input_tokens":1}}}""")
        stream.accept("not json")
        assertEquals(AiFailure.Malformed, stream.result().failure)
    }

    // endregion

    // region Anthropic ---------------------------------------------------------

    @Test
    fun anthropicTextDeltasAccumulateAcrossBlocks() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"message_start","message":{"usage":{"input_tokens":80,"cache_read_input_tokens":40}}}""")
        stream.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        val first = stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}""")
        val second = stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"lo"}}""")
        assertEquals("Hel", first)
        assertEquals("lo", second)
        stream.accept("""{"type":"content_block_stop","index":0}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":12}}""")
        stream.accept("""{"type":"message_stop"}""")
        val result = stream.result()
        assertEquals("Hello", result.text)
        assertEquals("end_turn", result.stopReason)
        assertTrue(result.finished)
        val usage = result.usage!!
        assertEquals(80, usage.inputTokens)
        assertEquals(12, usage.outputTokens)
        assertEquals(40, usage.cacheReadTokens)
        // Anthropic counts input, output, cache reads and writes separately — all occupy context.
        assertEquals(132, usage.contextTokens)
    }

    @Test
    fun anthropicToolUseAssemblesFromInputJsonDeltas() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"message_start","message":{"usage":{"input_tokens":10}}}""")
        stream.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"run_command"}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"comm"}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"and\":\"ls\"}"}}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""")
        stream.accept("""{"type":"message_stop"}""")
        val result = stream.result()
        assertEquals(listOf(AiToolCall("toolu_1", "run_command", "{\"command\":\"ls\"}")), result.calls)
        assertTrue(result.text.isEmpty())
    }

    @Test
    fun anthropicErrorEventFailsTheResult() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"error","error":{"type":"overloaded_error"}}""")
        assertEquals(AiFailure.Server, stream.result().failure)
    }

    @Test
    fun anthropicRefusalIsARejection() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"refusal"}}""")
        assertEquals(AiFailure.Rejected, stream.result().failure)
    }

    @Test
    fun onlyTheRunCommandToolIsKept() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"a","name":"other_tool"}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}""")
        stream.accept("""{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"b","name":"run_command"}}""")
        stream.accept("""{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\"}"}}""")
        val result = stream.result()
        assertEquals(1, result.calls.size)
        assertEquals("run_command", result.calls[0].name)
    }

    // endregion
}
