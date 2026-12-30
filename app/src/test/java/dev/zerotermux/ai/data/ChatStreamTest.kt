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
        stream.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"run_command","input":{}}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"comm"}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"and\":\"ls\"}"}}""")
        stream.accept("""{"type":"content_block_stop","index":0}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""")
        stream.accept("""{"type":"message_stop"}""")
        val result = stream.result()
        assertNull(result.failure)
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
    fun unknownToolInBatchFailsWholeBatch() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"a","name":"other_tool","input":{}}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}""")
        stream.accept("""{"type":"content_block_stop","index":0}""")
        stream.accept("""{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"b","name":"run_command","input":{}}}""")
        stream.accept("""{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\"}"}}""")
        stream.accept("""{"type":"content_block_stop","index":1}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""")
        stream.accept("""{"type":"message_stop"}""")
        val result = stream.result()
        assertEquals(AiFailure.Malformed, result.failure)
        assertTrue(result.calls.isEmpty())
    }

    @Test
    fun anthropicAllowsFinalToolUseWithoutContentBlockStopWhenProperlyEnded() {
        val stream = ChatStream(AiFormat.Anthropic)
        stream.accept("""{"type":"message_start","message":{"usage":{"input_tokens":10}}}""")
        stream.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_0","name":"run_command","input":{}}}""")
        stream.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\"}"}}""")
        stream.accept("""{"type":"content_block_stop","index":0}""")
        stream.accept("""{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":{}}}""")
        stream.accept("""{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}""")
        stream.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":5}}""")
        stream.accept("""{"type":"message_stop"}""")
        val result = stream.result()
        assertNull(result.failure)
        assertEquals(
            listOf(
                AiToolCall("tu_0", "run_command", "{\"command\":\"pwd\"}"),
                AiToolCall("tu_1", "run_command", "{\"command\":\"ls\"}"),
            ),
            result.calls,
        )
    }

    @Test
    fun anthropicRejectsOpenToolUseFollowedByAnotherBlockOrBadEnding() {
        // Open tool block followed by another tool block fails the batch.
        val anotherTool = ChatStream(AiFormat.Anthropic)
        anotherTool.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_0","name":"run_command","input":{}}}""")
        anotherTool.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\"}"}}""")
        anotherTool.accept("""{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":{}}}""")
        anotherTool.accept("""{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}""")
        anotherTool.accept("""{"type":"content_block_stop","index":1}""")
        anotherTool.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")
        anotherTool.accept("""{"type":"message_stop"}""")
        assertEquals(AiFailure.Malformed, anotherTool.result().failure)
        assertTrue(anotherTool.result().calls.isEmpty())

        // Open tool block followed by a text block fails the batch.
        val followedByText = ChatStream(AiFormat.Anthropic)
        followedByText.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_0","name":"run_command","input":{}}}""")
        followedByText.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\"}"}}""")
        followedByText.accept("""{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""")
        followedByText.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")
        followedByText.accept("""{"type":"message_stop"}""")
        assertEquals(AiFailure.Malformed, followedByText.result().failure)
        assertTrue(followedByText.result().calls.isEmpty())

        // Open tool block with unclosed JSON arguments cannot execute.
        val unclosedArgs = ChatStream(AiFormat.Anthropic)
        unclosedArgs.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_0","name":"run_command","input":{}}}""")
        unclosedArgs.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\""}}""")
        unclosedArgs.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")
        unclosedArgs.accept("""{"type":"message_stop"}""")
        assertEquals(AiFailure.Malformed, unclosedArgs.result().failure)
        assertTrue(unclosedArgs.result().calls.isEmpty())

        // Open tool block with non-tool_use stop_reason cannot execute.
        val wrongReason = ChatStream(AiFormat.Anthropic)
        wrongReason.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_0","name":"run_command","input":{}}}""")
        wrongReason.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}""")
        wrongReason.accept("""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""")
        wrongReason.accept("""{"type":"message_stop"}""")
        assertEquals(AiFailure.Malformed, wrongReason.result().failure)
        assertTrue(wrongReason.result().calls.isEmpty())
    }

    @Test
    fun anthropicHandlesInitialInputObjectAndRejectsInvalidInput() {
        // Complete initial input object without deltas succeeds once stopped.
        val directInput = ChatStream(AiFormat.Anthropic)
        directInput.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":{"command":"ls"}}}""")
        directInput.accept("""{"type":"content_block_stop","index":0}""")
        directInput.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")
        directInput.accept("""{"type":"message_stop"}""")
        val ok = directInput.result()
        assertNull(ok.failure)
        assertEquals(1, ok.calls.size)

        // Non-object initial input fails immediately.
        val badInput = ChatStream(AiFormat.Anthropic)
        badInput.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":"not-an-object"}}""")
        assertEquals(AiFailure.Malformed, badInput.result().failure)

        // Non-empty initial input mixed with input_json_delta fails.
        val conflicting = ChatStream(AiFormat.Anthropic)
        conflicting.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":{"command":"ls"}}}""")
        conflicting.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\"}"}}""")
        assertEquals(AiFailure.Malformed, conflicting.result().failure)
    }

    @Test
    fun openAiRejectsConcatenatedJsonArgumentsAndTrailingData() {
        val concatenated = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}{\"command\":\"pwd\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, concatenated.result().failure)
        assertTrue(concatenated.result().calls.isEmpty())

        val trailing = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"} garbage"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, trailing.result().failure)

        val trailingComment = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"} // comment"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, trailingComment.result().failure)

        val trailingNul = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}\u0000"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, trailingNul.result().failure)

        val nulWithSuffix = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}\u0000suffix"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, nulWithSuffix.result().failure)

        val nulBetweenObjects = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}\u0000{\"command\":\"pwd\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, nulBetweenObjects.result().failure)

        val escapedNulIsValidJson = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\\u0000\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertNull(escapedNulIsValidJson.result().failure)
        assertEquals(1, escapedNulIsValidJson.result().calls.size)

        val nonObjectArgs = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"[\"ls\"]"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, nonObjectArgs.result().failure)

        val jsonWhitespaceOnly = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":" \t\n\r{\"command\":\"ls\"}\r\n\t "}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertNull(jsonWhitespaceOnly.result().failure)
        assertEquals(1, jsonWhitespaceOnly.result().calls.size)
    }

    @Test
    fun openAiRejectsMissingIdsDuplicateIdsAndBrokenFragments() {
        val missingId = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, missingId.result().failure)

        val duplicateId = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"dup","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}"}},{"index":1,"id":"dup","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"pwd\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, duplicateId.result().failure)

        val missingIndex = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, missingIndex.result().failure)
    }

    @Test
    fun openAiRejectsLengthAndUnknownStopReasonsAndDataAfterDone() {
        val length = openAiStream(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"length"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, length.result().failure)

        val unknownReason = openAiStream(
            """{"choices":[{"delta":{"content":"hi"},"finish_reason":"paused"}]}""",
            "[DONE]",
        )
        assertEquals(AiFailure.Malformed, unknownReason.result().failure)
        assertEquals("hi", unknownReason.result().text)

        val afterDone = openAiStream(
            """{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
            "[DONE]",
            """{"choices":[{"delta":{"content":"extra"}}]}""",
        )
        assertEquals(AiFailure.Malformed, afterDone.result().failure)
        assertEquals("ok", afterDone.result().text)
    }

    @Test
    fun anthropicRejectsEarlyEofBadFragmentsMaxTokensAndDataAfterStop() {
        // Missing message_stop is early EOF even if stop_reason arrived.
        val earlyEof = ChatStream(AiFormat.Anthropic)
        earlyEof.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command"}}""")
        earlyEof.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}""")
        earlyEof.accept("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")
        assertTrue(!earlyEof.result().finished)
        assertTrue(earlyEof.result().calls.isEmpty())

        // max_tokens cannot execute tool calls.
        val maxTokens = ChatStream(AiFormat.Anthropic)
        maxTokens.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command"}}""")
        maxTokens.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}""")
        maxTokens.accept("""{"type":"message_delta","delta":{"stop_reason":"max_tokens"}}""")
        maxTokens.accept("""{"type":"message_stop"}""")
        assertEquals(AiFailure.Malformed, maxTokens.result().failure)

        // Trailing data after message_stop fails the stream.
        val afterStop = ChatStream(AiFormat.Anthropic)
        afterStop.accept("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        afterStop.accept("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}""")
        afterStop.accept("""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""")
        afterStop.accept("""{"type":"message_stop"}""")
        afterStop.accept("""{"type":"ping"}""")
        assertEquals(AiFailure.Malformed, afterStop.result().failure)
        assertEquals("hi", afterStop.result().text)
    }

    // endregion
}
