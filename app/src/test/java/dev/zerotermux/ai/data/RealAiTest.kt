package dev.zerotermux.ai.data

import com.sun.net.httpserver.HttpServer
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.environment.Distribution
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The real backend against a fake server: request paths, headers and bodies are recorded,
 * and each test scripts the status/body the server answers with. Chat replies arrive as
 * SSE `data:` payloads, the way the providers stream them.
 */
class RealAiTest {

    private lateinit var server: HttpServer
    private lateinit var keys: AiKeyStore
    private lateinit var settings: MutableStateFlow<AiSettings>
    private var responder: (RecordedRequest) -> Pair<Int, String> = { 404 to "{}" }
    private var learnedLimit: Pair<AiConnection, Int>? = null
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: String,
    )

    private val address get() = "http://127.0.0.1:${server.address.port}/v1"

    private fun connection(
        apiKeySet: Boolean = true,
        format: AiFormat = AiFormat.OpenAi,
        contextLength: Int? = null,
    ) = AiConnection(format, address, "test-model", apiKeySet, contextLength)

    private fun ai() = RealAi(
        keys = keys,
        settings = settings,
    ) { connection, limit ->
        learnedLimit = connection to limit
    }

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            val request = RecordedRequest(
                method = exchange.requestMethod,
                path = exchange.requestURI.path +
                    (exchange.requestURI.rawQuery?.let { "?$it" } ?: ""),
                headers = exchange.requestHeaders.mapValues { it.value.toList() },
                body = body,
            )
            requests += request
            val (status, text) = responder(request)
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        keys = AiKeyStore(MemoryStorage(), MemorySealer())
        keys.save("sk-test-key")
        settings = MutableStateFlow(
            AiSettings(
                enabled = true,
                connection = connection(),
                sendContext = true,
                approval = AiApproval.None,
            ),
        )
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    // region SSE helpers -------------------------------------------------------

    /** OpenAI-flavoured stream: `data:` events, a final usage chunk, then [DONE]. */
    private fun openAiSse(vararg payloads: String): String =
        payloads.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun anthropicSse(vararg payloads: String): String =
        payloads.joinToString("") { "data: $it\n\n" }

    private fun textReply(text: String, finish: String = "stop") = openAiSse(
        """{"choices":[{"delta":{"content":${JSONObject.quote(text)}}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"$finish"}]}""",
    )

    private fun toolReply(
        id: String,
        command: String,
        purpose: String = "look",
        finish: String = "tool_calls",
    ) = openAiSse(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"$command\",\"purpose\":\"$purpose\"}"}}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"$finish"}]}""",
    )

    private fun aiEntry(text: String, vararg calls: AiToolCall): AgentTurn.Ai =
        AgentTurn.Ai().also { it.finalize(text, calls.toList()) }

    private fun callEntry(
        command: String,
        output: List<String> = emptyList(),
        toolCallId: String? = "c1",
    ) = AgentTurn.Command(
        AgentStep(command, AgentText.Literal("step"), toolCallId = toolCallId),
        ran = true,
        output = output,
    )

    /** The request's message list (system included for OpenAI). */
    private fun requestMessages(index: Int = 0): JSONArray =
        JSONObject(requests[index].body).getJSONArray("messages")

    // endregion

    // region check -------------------------------------------------------------

    @Test
    fun checkWithoutAKeyFailsBeforeAnyRequest() = runBlocking {
        keys.clear()
        val result = ai().check(connection())
        assertEquals(AiCheck.Failed(AiFailure.NoKey), result)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun checkTimesTheModelList() = runBlocking {
        responder = { 200 to """{"data":[{"id":"m1"}]}""" }
        val result = ai().check(connection())
        assertTrue(result is AiCheck.Reachable)
        assertEquals(1, requests.size)
        assertEquals("GET", requests[0].method)
        assertEquals("/v1/models", requests[0].path)
        assertEquals("Bearer sk-test-key", requests[0].headers["Authorization"]?.first())
    }

    @Test
    fun checkMapsHttpFailures() = runBlocking {
        responder = { 401 to """{"error":{"message":"bad key"}}""" }
        assertEquals(AiCheck.Failed(AiFailure.Unauthorized), ai().check(connection()))
        responder = { 429 to "{}" }
        assertEquals(AiCheck.Failed(AiFailure.RateLimited), ai().check(connection()))
        responder = { 200 to "<html>captive portal</html>" }
        assertEquals(AiCheck.Failed(AiFailure.Malformed), ai().check(connection()))
    }

    @Test
    fun checkOnAnUnreachableAddressFails() = runBlocking {
        val dead = AiConnection(AiFormat.OpenAi, "http://127.0.0.1:1/v1", "m", apiKeySet = true)
        assertEquals(AiCheck.Failed(AiFailure.Unreachable), ai().check(dead))
    }

    // endregion

    // region models ------------------------------------------------------------

    @Test
    fun modelsReturnsTheListedIds() = runBlocking {
        responder = { 200 to """{"data":[{"id":"a"},{"id":"b"}]}""" }
        assertEquals(listOf("a", "b"), ai().models(AiFormat.OpenAi, address))
    }

    @Test
    fun modelsIsEmptyOnFailure() = runBlocking {
        responder = { 500 to "{}" }
        assertEquals(emptyList<String>(), ai().models(AiFormat.OpenAi, address))
        keys.clear()
        assertEquals(emptyList<String>(), ai().models(AiFormat.OpenAi, address))
    }

    // endregion

    // region agent loop --------------------------------------------------------

    @Test
    fun nextWithoutAConnectionFails() = runBlocking {
        settings.value = settings.value.copy(connection = null)
        assertEquals(AgentReply.Failed(AiFailure.NoConnection), ai().next("task", emptyList(), AgentContext(null)))
    }

    @Test
    fun nextWithoutAKeyFails() = runBlocking {
        keys.clear()
        assertEquals(AgentReply.Failed(AiFailure.NoKey), ai().next("task", emptyList(), AgentContext(null)))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun nextSendsTheWholeConversationAsMessages() = runBlocking {
        responder = { _ -> 200 to textReply("all done") }
        val history = listOf(
            AgentTurn.Human("first task"),
            aiEntry("checking", AiToolCall("c1", "run_command", """{"command":"uname -a","purpose":"info"}""")),
            callEntry("uname -a", output = listOf("Linux test 6.1")),
            aiEntry("it is Linux"),
            AgentTurn.Human("second task"),
        )
        val reply = ai().next("second task", history, AgentContext("debian", Distribution.Debian))
        assertTrue(reply is AgentReply.Finished)

        assertEquals(1, requests.size)
        val request = requests[0]
        assertEquals("POST", request.method)
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("Bearer sk-test-key", request.headers["Authorization"]?.first())
        val body = JSONObject(request.body)
        assertEquals("test-model", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        assertTrue(body.has("tools"))
        val messages = body.getJSONArray("messages")
        // OpenAI takes the system text as the first message; the environment block lives there.
        val system = messages.getJSONObject(0)
        assertEquals("system", system.getString("role"))
        assertTrue(system.getString("content").contains("- system: debian"))
        assertTrue(system.getString("content").contains("- package manager: apt"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("first task", messages.getJSONObject(1).getString("content"))
        val assistant = messages.getJSONObject(2)
        assertEquals("assistant", assistant.getString("role"))
        assertEquals("checking", assistant.getString("content"))
        assertEquals(
            "c1",
            assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id"),
        )
        val tool = messages.getJSONObject(3)
        assertEquals("tool", tool.getString("role"))
        assertEquals("c1", tool.getString("tool_call_id"))
        assertTrue(tool.getString("content").contains("Linux test 6.1"))
        assertEquals("it is Linux", messages.getJSONObject(4).getString("content"))
        assertEquals("second task", messages.getJSONObject(5).getString("content"))
    }

    @Test
    fun nextSeedsTheTaskWhenHistoryHasNoHumanEntry() = runBlocking {
        responder = { _ -> 200 to textReply("hi") }
        ai().next("do the thing", emptyList(), AgentContext(null))
        val messages = requestMessages()
        assertEquals("do the thing", messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun nextOmitsTheEnvironmentWhenContextIsOff() = runBlocking {
        settings.value = settings.value.copy(sendContext = false)
        responder = { _ -> 200 to textReply("hi") }
        ai().next("task", emptyList(), AgentContext("debian"))
        val system = requestMessages().getJSONObject(0).getString("content")
        assertTrue(!system.contains("debian"))
        assertTrue(!system.contains("package manager"))
    }

    @Test
    fun nextNeverSendsADirectoryItCannotKnow() = runBlocking {
        responder = { _ -> 200 to textReply("hi") }
        ai().next("task", emptyList(), AgentContext("debian"))
        // Only the system text is checked: the tool schema legitimately mentions directories.
        val system = requestMessages().getJSONObject(0).getString("content")
        assertTrue(!system.contains("directory"))
        assertTrue(!system.contains("/root"))
    }

    @Test
    fun nextReturnsTheCommandStepTheModelCalled() = runBlocking {
        responder = { _ -> 200 to toolReply("call_9", "df -h", "disk usage") }
        val reply = ai().next("task", emptyList(), AgentContext(null)) as AgentReply.Run
        assertEquals("df -h", reply.step.command)
        assertEquals(AgentText.Literal("disk usage"), reply.step.purpose)
        assertEquals("call_9", reply.step.toolCallId)
        // The reply entry carries the same call, so the conversation records both sides.
        val ai = reply.meta.entries.single() as AgentTurn.Ai
        assertEquals("call_9", ai.toolCalls.single().id)
        assertEquals("df -h", JSONObject(ai.toolCalls.single().arguments).getString("command"))
    }

    @Test
    fun nextRejectsAnUnrunnableCommand() = runBlocking {
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","function":{"name":"run_command","arguments":"{\"command\":\"ls\\nrm -rf /\",\"purpose\":\"x\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val reply = ai().next("t", emptyList(), AgentContext(null))
        assertEquals(AiFailure.Malformed, (reply as AgentReply.Failed).failure)
    }

    @Test
    fun nextFinishesOnPlainText() = runBlocking {
        responder = { _ -> 200 to textReply("  all done  ") }
        val reply = ai().next("t", emptyList(), AgentContext(null)) as AgentReply.Finished
        assertEquals(AgentText.Literal("all done"), reply.summary)
        assertTrue(reply.meta.entries.single() is AgentTurn.Ai)
        assertEquals("test-model", reply.meta.model)
    }

    @Test
    fun nextAnswersPendingToolCallsWithoutANewRequest() = runBlocking {
        // The last AI entry asked for two commands; the first already has its result.
        val history = listOf(
            AgentTurn.Human("task"),
            aiEntry(
                "",
                AiToolCall("c1", "run_command", """{"command":"ls","purpose":"a"}"""),
                AiToolCall("c2", "run_command", """{"command":"pwd","purpose":"b"}"""),
            ),
            callEntry("ls", toolCallId = "c1"),
        )
        val reply = ai().next("task", history, AgentContext(null)) as AgentReply.Run
        assertEquals("pwd", reply.step.command)
        assertEquals("c2", reply.step.toolCallId)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun nextMapsHttpAndStreamFailures() = runBlocking {
        suspend fun failureOf(): AiFailure =
            (ai().next("t", emptyList(), AgentContext(null)) as AgentReply.Failed).failure
        responder = { 500 to "{}" }
        assertEquals(AiFailure.Server, failureOf())
        // A stream that ends with nothing usable is malformed.
        responder = { 200 to "" }
        assertEquals(AiFailure.Malformed, failureOf())
        // An error event mid-stream maps like an HTTP failure would.
        responder = { _ -> 200 to openAiSse("""{"error":{"type":"rate_limit_error"}}""") }
        assertEquals(AiFailure.RateLimited, failureOf())
    }

    @Test
    fun nextKeepsThePartialReplyWhenTheStreamDies() = runBlocking {
        // The server drops mid-reply: the text already streamed stays in the entries.
        responder = { _ ->
            200 to "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
        }
        val reply = ai().next("t", emptyList(), AgentContext(null))
        assertTrue(reply is AgentReply.Failed)
        val ai = reply.meta.entries.single() as AgentTurn.Ai
        assertEquals("partial", ai.text.value)
    }

    @Test
    fun nextOnAnUnreachableAddressFails() = runBlocking {
        settings.value = settings.value.copy(
            connection = AiConnection(AiFormat.OpenAi, "http://127.0.0.1:1/v1", "m", apiKeySet = true),
        )
        val reply = ai().next("t", emptyList(), AgentContext(null))
        assertEquals(AiFailure.Unreachable, (reply as AgentReply.Failed).failure)
    }

    @Test
    fun usageAndContextLengthFeedTheReplyMeta() = runBlocking {
        settings.value = settings.value.copy(
            connection = connection(contextLength = 128_000),
        )
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"content":"hi"}}]}""",
                """{"choices":[],"usage":{"prompt_tokens":1000,"completion_tokens":50,"prompt_tokens_details":{"cached_tokens":400}}}""",
            )
        }
        val reply = ai().next("t", emptyList(), AgentContext(null)) as AgentReply.Finished
        val usage = reply.meta.usage!!
        assertEquals(1000, usage.inputTokens)
        assertEquals(50, usage.outputTokens)
        assertEquals(400, usage.cacheReadTokens)
        assertEquals(1050, reply.meta.contextUsedTokens)
        assertEquals(128_000, reply.meta.contextLimitTokens)
    }

    @Test
    fun contextUseStaysUnknownWhenTheStreamHasNoUsage() = runBlocking {
        // Usage is the provider's own count; a reply without a usage block reports
        // nothing, and nothing is estimated in its place.
        responder = { _ -> 200 to textReply("hi") }
        val reply = ai().next("t", emptyList(), AgentContext(null)) as AgentReply.Finished
        assertNull(reply.meta.usage)
        assertNull(reply.meta.contextUsedTokens)
        assertNull(reply.meta.contextLimitTokens)
    }

    @Test
    fun nextFailsMalformedOnABrokenDataPayload() = runBlocking {
        // A data: payload that is not JSON ends the request as malformed instead of
        // being skipped; the text that did arrive stays in the reply entry.
        responder = { _ ->
            200 to "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n" +
                "data: this is not json\n\n" +
                "data: [DONE]\n\n"
        }
        val reply = ai().next("t", emptyList(), AgentContext(null))
        val failed = reply as AgentReply.Failed
        assertEquals(AiFailure.Malformed, failed.failure)
        val ai = failed.meta.entries.single() as AgentTurn.Ai
        assertEquals("partial", ai.text.value)
    }

    @Test
    fun nextFailsMalformedOnToolArgumentsThatAreNotJson() = runBlocking {
        // The streamed call's arguments never became a JSON object, so there is no
        // command to confirm — the reply is malformed, not runnable.
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","function":{"name":"run_command","arguments":"not json"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val reply = ai().next("t", emptyList(), AgentContext(null))
        assertEquals(AiFailure.Malformed, (reply as AgentReply.Failed).failure)
    }

    @Test
    fun nextFailsMalformedOnAnUndecodablePendingToolCall() = runBlocking {
        // A pending call whose recorded arguments are not JSON cannot become a step;
        // the fast path reports malformed without sending a new request.
        val history = listOf(
            AgentTurn.Human("task"),
            aiEntry("", AiToolCall("c1", "run_command", "not json")),
        )
        val reply = ai().next("task", history, AgentContext(null))
        assertEquals(AiFailure.Malformed, (reply as AgentReply.Failed).failure)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun failedStreamToolCallsAreNeverRetainedForNextRequest() = runBlocking {
        // Reproduction: a stream carrying a tool call that fails (malformed SSE or missing end
        // marker) must not leave runnable toolCalls in the recorded Ai entry for the next turn.
        responder = { _ ->
            200 to "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"run_command\",\"arguments\":\"{\\\"command\\\":\\\"ls\\\",\\\"purpose\\\":\\\"list\\\"}\"}}]}}]}\n\n" +
                "data: not json\n\n"
        }
        val first = ai().next("first", emptyList(), AgentContext(null)) as AgentReply.Failed
        assertEquals(AiFailure.Malformed, first.failure)
        val history = listOf(AgentTurn.Human("first")) + first.meta.entries + AgentTurn.Human("second")

        responder = { _ -> 200 to textReply("fresh answer") }
        val second = ai().next("second", history, AgentContext(null))
        assertTrue(second is AgentReply.Finished)
        assertEquals(2, requests.size)
    }

    @Test
    fun batchWithOneInvalidToolCallRejectsWholeBatch() = runBlocking {
        // Reproduction: when a batch contains a valid call followed by an invalid one, the whole
        // batch must fail before the first valid call is queued for execution.
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\",\"purpose\":\"ok\"}"}},{"index":1,"id":"c2","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\\nrm -rf /\",\"purpose\":\"bad\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val reply = ai().next("task", emptyList(), AgentContext(null))
        assertTrue(reply is AgentReply.Failed)
        assertEquals(AiFailure.Malformed, (reply as AgentReply.Failed).failure)
        val aiTurn = reply.meta.entries.single() as AgentTurn.Ai
        assertTrue(aiTurn.toolCalls.isEmpty())
    }

    @Test
    fun nextRejectsConcatenatedJsonToolArguments() = runBlocking {
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\",\"purpose\":\"ok\"}{\"command\":\"pwd\",\"purpose\":\"extra\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val reply = ai().next("task", emptyList(), AgentContext(null)) as AgentReply.Failed
        assertEquals(AiFailure.Malformed, reply.failure)
        assertTrue((reply.meta.entries.single() as AgentTurn.Ai).toolCalls.isEmpty())
    }

    @Test
    fun nextDoesNotCrossHumanTurnForPendingBatchCalls() = runBlocking {
        responder = { _ -> 200 to textReply("new turn") }
        val history = listOf(
            AgentTurn.Human("first"),
            aiEntry(
                "",
                AiToolCall("c1", "run_command", """{"command":"ls","purpose":"a"}"""),
                AiToolCall("c2", "run_command", """{"command":"pwd","purpose":"b"}"""),
            ),
            callEntry("ls", toolCallId = "c1"),
            AgentTurn.Human("second"),
        )
        val reply = ai().next("second", history, AgentContext(null))
        assertTrue(reply is AgentReply.Finished)
        assertEquals(1, requests.size)
    }

    @Test
    fun nextPairsReusedToolCallIdPerResponse() = runBlocking {
        val history = listOf(
            AgentTurn.Human("first"),
            aiEntry("", AiToolCall("same_id", "run_command", """{"command":"ls","purpose":"a"}""")),
            callEntry("ls", toolCallId = "same_id"),
            AgentTurn.Human("second"),
            aiEntry("", AiToolCall("same_id", "run_command", """{"command":"pwd","purpose":"b"}""")),
        )
        val reply = ai().next("second", history, AgentContext(null)) as AgentReply.Run
        assertEquals("pwd", reply.step.command)
        assertEquals("same_id", reply.step.toolCallId)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun anthropicBatchStreamsAndExecutesInOrder() = runBlocking {
        settings.value = settings.value.copy(
            connection = connection(format = AiFormat.Anthropic, contextLength = 200000),
        )
        responder = { _ ->
            200 to anthropicSse(
                """{"type":"message_start","message":{"usage":{"input_tokens":100}}}""",
                """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":{}}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\",\"purpose\":\"list\"}"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"tu_2","name":"run_command","input":{}}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"pwd\",\"purpose\":\"dir\"}"}}""",
                """{"type":"content_block_stop","index":1}""",
                """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}""",
                """{"type":"message_stop"}""",
            )
        }
        val first = ai().next("t", emptyList(), AgentContext(null)) as AgentReply.Run
        assertEquals("ls", first.step.command)
        assertEquals("tu_1", first.step.toolCallId)

        val history = listOf(AgentTurn.Human("t")) + first.meta.entries + callEntry("ls", toolCallId = "tu_1")
        val second = ai().next("t", history, AgentContext(null)) as AgentReply.Run
        assertEquals("pwd", second.step.command)
        assertEquals("tu_2", second.step.toolCallId)
        assertEquals(1, requests.size)
    }

    @Test
    fun batchWithUnknownToolOrForbiddenCharsRejectsWholeBatch() = runBlocking {
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\",\"purpose\":\"ok\"}"}},{"index":1,"id":"c2","type":"function","function":{"name":"unknown_tool","arguments":"{}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val unknownReply = ai().next("task", emptyList(), AgentContext(null)) as AgentReply.Failed
        assertEquals(AiFailure.Malformed, unknownReply.failure)
        assertTrue((unknownReply.meta.entries.single() as AgentTurn.Ai).toolCalls.isEmpty())

        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\",\"purpose\":\"ok\"}"}},{"index":1,"id":"c2","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\\u001b[2J\",\"purpose\":\"c0\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val c0Reply = ai().next("task", emptyList(), AgentContext(null)) as AgentReply.Failed
        assertEquals(AiFailure.Malformed, c0Reply.failure)
        assertTrue((c0Reply.meta.entries.single() as AgentTurn.Ai).toolCalls.isEmpty())

        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\\u200b\",\"purpose\":\"cf\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val cfReply = ai().next("task", emptyList(), AgentContext(null)) as AgentReply.Failed
        assertEquals(AiFailure.Malformed, cfReply.failure)
        assertTrue((cfReply.meta.entries.single() as AgentTurn.Ai).toolCalls.isEmpty())

        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"ls\\u0000\",\"purpose\":\"nul\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val nulReply = ai().next("task", emptyList(), AgentContext(null)) as AgentReply.Failed
        assertEquals(AiFailure.Malformed, nulReply.failure)
        assertTrue((nulReply.meta.entries.single() as AgentTurn.Ai).toolCalls.isEmpty())
    }

    @Test
    fun modelSwitchOverridesTheRequestModel() = runBlocking {
        responder = { _ -> 200 to textReply("ok") }
        val history = listOf(
            AgentTurn.Human("task"),
            AgentTurn.ModelSwitched("other-model"),
        )
        ai().next("task", history, AgentContext(null))
        assertEquals("other-model", JSONObject(requests[0].body).getString("model"))
    }

    @Test
    fun anthropicStreamsToolCallsAndLearnsTheContextLimit() = runBlocking {
        settings.value = settings.value.copy(
            connection = connection(format = AiFormat.Anthropic),
        )
        responder = { request ->
            when {
                request.path.startsWith("/v1/models/") ->
                    200 to """{"id":"test-model","max_input_tokens":200000}"""
                request.path == "/v1/messages" -> 200 to anthropicSse(
                    """{"type":"message_start","message":{"usage":{"input_tokens":500,"cache_read_input_tokens":100}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"run_command","input":{}}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":20}}""",
                    """{"type":"message_stop"}""",
                )
                else -> 404 to "{}"
            }
        }
        val reply = ai().next("t", emptyList(), AgentContext(null)) as AgentReply.Run
        assertEquals("ls", reply.step.command)
        assertEquals("tu_1", reply.step.toolCallId)
        // The model detail call learned the limit once and reported it back.
        assertEquals(200000, reply.meta.contextLimitTokens)
        assertEquals("test-model", learnedLimit?.first?.model)
        assertEquals(200000, learnedLimit?.second)
        val usage = reply.meta.usage!!
        // input + output + cache read + cache write all occupy the context window.
        assertEquals(620, usage.contextTokens)
        assertEquals(620, reply.meta.contextUsedTokens)
    }

    @Test
    fun multilineHeredocScriptWithUnicodePassesBatchAdmissionVerbatim() = runBlocking {
        val script = "cat <<'EOF'\n你好 世界\nsingle ' double \" backslash \\ dollar \$HOME\nEOF"
        val argsJson = JSONObject()
            .put("command", script)
            .put("purpose", "write greeting")
            .toString()
        responder = { _ ->
            200 to openAiSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c_ml","type":"function","function":{"name":"run_command","arguments":${JSONObject.quote(argsJson)}}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        }
        val reply = ai().next("write file", emptyList(), AgentContext(null)) as AgentReply.Run
        assertEquals(script, reply.step.command)
        assertEquals("c_ml", reply.step.toolCallId)
        val entries = reply.meta.entries
        assertEquals(1, entries.size)
        val aiTurn = entries.single() as AgentTurn.Ai
        assertEquals(1, aiTurn.toolCalls.size)
        assertEquals(script, JSONObject(aiTurn.toolCalls.single().arguments).getString("command"))
    }

    @Test
    fun oversizedScriptAndBareCrAreRejectedBeforeConfirmation() = runBlocking {
        for (badCommand in listOf("ls\rid_rsa", "'".repeat(960) + "\necho end")) {
            val argsJson = JSONObject()
                .put("command", badCommand)
                .put("purpose", "bad")
                .toString()
            responder = { _ ->
                200 to openAiSse(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c_bad","type":"function","function":{"name":"run_command","arguments":${JSONObject.quote(argsJson)}}}]}}]}""",
                    """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                )
            }
            val reply = ai().next("task", emptyList(), AgentContext(null))
            assertTrue("Expected Malformed for $badCommand", reply is AgentReply.Failed)
            assertEquals(AiFailure.Malformed, (reply as AgentReply.Failed).failure)
        }
    }

    @Test
    fun cancelledToolCallReasonIsReportedToModel() = runBlocking {
        responder = { _ -> 200 to textReply("ok") }
        val step = AgentStep("echo 1\necho 2", AgentText.Literal("run"), toolCallId = "c1")
        val history = listOf(
            AgentTurn.Human("task"),
            aiEntry("", AiToolCall("c1", "run_command", """{"command":"echo 1\necho 2","purpose":"run"}""")),
            AgentTurn.CancelledToolCall(
                step = step,
                stage = AgentTurn.CancelStage.NotSubmitted,
                reason = "[not executed: unsupported shell]",
            ),
        )
        ai().next("task", history, AgentContext(null))
        val tool = requestMessages().let { messages ->
            (0 until messages.length()).map { messages.getJSONObject(it) }
                .first { it.optString("role") == "tool" }
        }
        assertEquals("[not executed: unsupported shell]", tool.getString("content"))
    }

    @Test
    fun longOutputsAreTruncatedBeforeSending() = runBlocking {
        responder = { _ -> 200 to textReply("ok") }
        val longLine = "x".repeat(600)
        val history = listOf(
            AgentTurn.Human("task"),
            aiEntry("", AiToolCall("c1", "run_command", """{"command":"cat big","purpose":"read"}""")),
            callEntry(
                "cat big",
                output = (1..200).map { "line $it" } + longLine,
            ),
        )
        ai().next("task", history, AgentContext(null))
        val tool = requestMessages().let { messages ->
            (0 until messages.length()).map { messages.getJSONObject(it) }
                .first { it.optString("role") == "tool" }
        }
        val content = tool.getString("content")
        assertTrue(content.contains("[output truncated]"))
        assertTrue(!content.contains(longLine))
        assertTrue(content.contains("line 200"))
    }

    // endregion

    // region compaction ----------------------------------------------------------

    @Test
    fun summarizeSendsThePrefixWithoutToolsAndReturnsTheText() = runBlocking {
        responder = { _ ->
            200 to """{"choices":[{"message":{"content":"the summary"}}]}"""
        }
        val entries = listOf(
            AgentTurn.Human("task"),
            aiEntry("a reply"),
        )
        val summary = ai().summarize(entries)
        assertEquals(AiSummary.Done("the summary"), summary)
        val body = JSONObject(requests[0].body)
        assertTrue(!body.has("tools"))
        assertTrue(!body.has("stream"))
        // The summary request carries the conversation plus the "write the summary" turn.
        val messages = body.getJSONArray("messages")
        val last = messages.getJSONObject(messages.length() - 1)
        assertEquals("user", last.getString("role"))
        assertTrue(last.getString("content").contains("summary"))
    }

    @Test
    fun summarizeMapsFailures() = runBlocking {
        responder = { 401 to "{}" }
        assertEquals(
            AiSummary.Failed(AiFailure.Unauthorized),
            ai().summarize(listOf(AgentTurn.Human("t"))),
        )
    }

    // endregion

    private class MemoryStorage : KeyValueStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    /** Identity sealer: JVM tests have no Android Keystore; the real one is covered on device. */
    private class MemorySealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
    }
}
