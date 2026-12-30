package dev.zerotermux.ai.data

import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AiApiTest {

    private val openAi = AiConnection(AiFormat.OpenAi, "https://api.example.com/v1/", "gpt-test", apiKeySet = true)
    private val anthropic = AiConnection(AiFormat.Anthropic, "https://api.anthropic.com", "claude-test", apiKeySet = true)

    private fun messages(vararg pairs: Pair<String, String>): JSONArray {
        val array = JSONArray()
        pairs.forEach { (role, content) -> array.put(JSONObject().put("role", role).put("content", content)) }
        return array
    }

    // region request assembly -----------------------------------------------

    @Test
    fun openAiChatCallPostsModelSystemAndMessages() {
        val call = AiApi.chatCall(
            AiFormat.OpenAi, openAi, "sk-test", "SYS",
            messages("user" to "one", "assistant" to "two", "user" to "three"),
        )
        assertEquals("POST", call.method)
        assertEquals("https://api.example.com/v1/chat/completions", call.url)
        assertTrue(call.headers.contains("Authorization" to "Bearer sk-test"))
        val body = JSONObject(call.body!!)
        assertEquals("gpt-test", body.getString("model"))
        val all = body.getJSONArray("messages")
        assertEquals(4, all.length())
        assertEquals("system", all.getJSONObject(0).getString("role"))
        assertEquals("SYS", all.getJSONObject(0).getString("content"))
        assertEquals("user", all.getJSONObject(1).getString("role"))
        assertEquals("one", all.getJSONObject(1).getString("content"))
        assertEquals("assistant", all.getJSONObject(2).getString("role"))
        assertEquals("user", all.getJSONObject(3).getString("role"))
        assertEquals("three", all.getJSONObject(3).getString("content"))
    }

    @Test
    fun openAiChatCallStreamsWithUsageAndOffersTheTool() {
        val call = AiApi.chatCall(AiFormat.OpenAi, openAi, "k", "s", messages("user" to "u"))
        val body = JSONObject(call.body!!)
        assertTrue(body.getBoolean("stream"))
        assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
        val tools = body.getJSONArray("tools")
        assertEquals(1, tools.length())
        val function = tools.getJSONObject(0).getJSONObject("function")
        assertEquals("run_command", function.getString("name"))
        val parameters = function.getJSONObject("parameters")
        assertTrue(parameters.getJSONArray("required").let { it.length() == 2 })
        assertTrue(parameters.getJSONObject("properties").has("command"))
        assertTrue(parameters.getJSONObject("properties").has("purpose"))
    }

    @Test
    fun chatCallWithoutToolsOrStreamOmitsBoth() {
        val call = AiApi.chatCall(
            AiFormat.OpenAi, openAi, "k", "s", messages("user" to "u"),
            stream = false, tools = false,
        )
        val body = JSONObject(call.body!!)
        assertFalse(body.has("tools"))
        assertFalse(body.has("stream"))
        assertFalse(body.has("stream_options"))
    }

    @Test
    fun anthropicChatCallPostsToV1MessagesWithSystemAndMaxTokens() {
        val call = AiApi.chatCall(
            AiFormat.Anthropic, anthropic, "sk-ant", "SYS",
            messages("user" to "one", "assistant" to "two"),
        )
        assertEquals("POST", call.method)
        assertEquals("https://api.anthropic.com/v1/messages", call.url)
        assertTrue(call.headers.contains("x-api-key" to "sk-ant"))
        assertTrue(call.headers.any { it.first == "anthropic-version" })
        val body = JSONObject(call.body!!)
        assertEquals("claude-test", body.getString("model"))
        assertTrue(body.getInt("max_tokens") > 0)
        assertEquals("SYS", body.getString("system"))
        assertTrue(body.getBoolean("stream"))
        val all = body.getJSONArray("messages")
        assertEquals(2, all.length())
        assertEquals("user", all.getJSONObject(0).getString("role"))
        assertEquals("one", all.getJSONObject(0).getString("content"))
        assertEquals("assistant", all.getJSONObject(1).getString("role"))
        val tools = body.getJSONArray("tools")
        assertEquals(1, tools.length())
        assertEquals("run_command", tools.getJSONObject(0).getString("name"))
        assertTrue(tools.getJSONObject(0).has("input_schema"))
    }

    @Test
    fun anthropicAddressEndingInV1IsNotDoubled() {
        val connection = anthropic.copy(address = "https://proxy.local/v1")
        val call = AiApi.chatCall(AiFormat.Anthropic, connection, "k", "s", messages("user" to "u"))
        assertEquals("https://proxy.local/v1/messages", call.url)
    }

    @Test
    fun modelsCallsHitTheListEndpoints() {
        val openAiCall = AiApi.modelsCall(AiFormat.OpenAi, "https://api.example.com/v1", "sk")
        assertEquals("GET", openAiCall.method)
        assertEquals("https://api.example.com/v1/models", openAiCall.url)
        assertNull(openAiCall.body)
        val anthropicCall = AiApi.modelsCall(AiFormat.Anthropic, "https://api.anthropic.com", "sk")
        assertEquals("https://api.anthropic.com/v1/models?limit=100", anthropicCall.url)
        assertTrue(anthropicCall.headers.contains("x-api-key" to "sk"))
    }

    @Test
    fun modelDetailCallHitsTheSingleModelEndpoint() {
        val openAiCall = AiApi.modelDetailCall(AiFormat.OpenAi, "https://api.example.com/v1", "sk", "gpt 4o")
        assertEquals("https://api.example.com/v1/models/gpt+4o", openAiCall.url)
        val anthropicCall = AiApi.modelDetailCall(AiFormat.Anthropic, "https://api.anthropic.com", "sk", "claude-x")
        assertEquals("https://api.anthropic.com/v1/models/claude-x", anthropicCall.url)
    }

    // endregion

    // region error mapping ---------------------------------------------------

    @Test
    fun successStatusesHaveNoFailure() {
        assertNull(AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(200, "{}")))
        assertNull(AiApi.failureFor(AiFormat.Anthropic, AiHttpResponse(204, "")))
    }

    @Test
    fun statusCodesMapToFailureKinds() {
        assertEquals(AiFailure.Unauthorized, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(401, "")))
        assertEquals(AiFailure.Unauthorized, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(403, "")))
        assertEquals(AiFailure.RateLimited, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(429, "")))
        assertEquals(AiFailure.Server, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(503, "")))
        assertEquals(AiFailure.Rejected, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(400, "")))
        assertEquals(AiFailure.Rejected, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(404, "")))
        assertEquals(AiFailure.Rejected, AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(302, "")))
    }

    @Test
    fun providerErrorBodiesNameTheReason() {
        fun failure(body: String) =
            AiApi.failureFor(AiFormat.OpenAi, AiHttpResponse(400, body))
        assertEquals(
            AiFailure.Unauthorized,
            failure("""{"error":{"type":"invalid_api_key","message":"bad key"}}"""),
        )
        assertEquals(
            AiFailure.RateLimited,
            failure("""{"error":{"type":"rate_limit_error"}}"""),
        )
        assertEquals(
            AiFailure.Server,
            failure("""{"error":{"type":"overloaded_error"}}"""),
        )
        // A body that is not JSON falls back to the status code.
        assertEquals(AiFailure.Rejected, failure("<html>bad gateway page</html>"))
    }

    @Test
    fun streamErrorObjectsMapWithoutAnHttpStatus() {
        // Mid-stream errors arrive as events, not statuses; the type alone must name the kind.
        assertEquals(
            AiFailure.Unauthorized,
            AiApi.failureForError(AiFormat.Anthropic, JSONObject("""{"type":"authentication_error"}""")),
        )
        assertEquals(
            AiFailure.RateLimited,
            AiApi.failureForError(AiFormat.Anthropic, JSONObject("""{"type":"rate_limit_error"}""")),
        )
        assertEquals(
            AiFailure.Server,
            AiApi.failureForError(AiFormat.Anthropic, JSONObject("""{"type":"overloaded_error"}""")),
        )
        assertEquals(
            AiFailure.Server,
            AiApi.failureForError(AiFormat.OpenAi, JSONObject("""{"type":"server_error"}""")),
        )
        assertEquals(
            AiFailure.Rejected,
            AiApi.failureForError(AiFormat.Anthropic, JSONObject("""{"type":"invalid_request_error"}""")),
        )
    }

    // endregion

    // region reply parsing ---------------------------------------------------

    @Test
    fun openAiChatTextReadsTheFirstChoice() {
        val body = """{"choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}"""
        assertEquals("hello", AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, body)))
    }

    @Test
    fun openAiContentPartsAreJoined() {
        val body = """{"choices":[{"message":{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}}]}"""
        assertEquals("a\nb", AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, body)))
    }

    @Test
    fun anthropicChatTextReadsTextBlocks() {
        val body = """{"content":[{"type":"text","text":"first"},{"type":"tool_use","id":"x"},{"type":"text","text":"second"}]}"""
        assertEquals("first\nsecond", AiApi.chatText(AiFormat.Anthropic, AiHttpResponse(200, body)))
    }

    @Test
    fun filteredAndRefusedRepliesAreRejected() {
        val filtered = """{"choices":[{"message":{"content":"x"},"finish_reason":"content_filter"}]}"""
        assertFailure(AiFailure.Rejected) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, filtered))
        }
        val refused = """{"content":[{"type":"text","text":"x"}],"stop_reason":"refusal"}"""
        assertFailure(AiFailure.Rejected) {
            AiApi.chatText(AiFormat.Anthropic, AiHttpResponse(200, refused))
        }
    }

    @Test
    fun unreadableChatBodiesAreMalformed() {
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, "not json"))
        }
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, """{"unexpected":true}"""))
        }
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, """{"choices":[]}"""))
        }
        assertFailure(AiFailure.Malformed) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(200, """{"choices":[{"message":{"content":"  "}}]}"""))
        }
    }

    @Test
    fun errorStatusesThrowBeforeParsing() {
        assertFailure(AiFailure.Unauthorized) {
            AiApi.chatText(AiFormat.OpenAi, AiHttpResponse(401, "{}"))
        }
    }

    @Test
    fun modelIdsReadsTheDataArray() {
        val body = """{"data":[{"id":"gpt-a"},{"id":"gpt-b"},{"id":"gpt-a"},{"id":" "}]}"""
        assertEquals(listOf("gpt-a", "gpt-b"), AiApi.modelIds(AiFormat.OpenAi, body))
        assertFailure(AiFailure.Malformed) { AiApi.modelIds(AiFormat.Anthropic, "nope") }
        assertFailure(AiFailure.Malformed) { AiApi.modelIds(AiFormat.Anthropic, """{"data":{}}""") }
    }

    @Test
    fun modelLimitsReadsMaxInputTokens() {
        val body = """{"data":[
            {"id":"claude-a","max_input_tokens":200000},
            {"id":"claude-b"},
            {"id":"claude-c","max_input_tokens":100000}
        ]}"""
        assertEquals(
            mapOf("claude-a" to 200000, "claude-c" to 100000),
            AiApi.modelLimits(AiFormat.Anthropic, body),
        )
        assertFailure(AiFailure.Malformed) { AiApi.modelLimits(AiFormat.Anthropic, "nope") }
    }

    @Test
    fun modelLimitReadsASingleModel() {
        assertEquals(200000, AiApi.modelLimit(AiFormat.Anthropic, """{"id":"m","max_input_tokens":200000}"""))
        assertNull(AiApi.modelLimit(AiFormat.Anthropic, """{"id":"m"}"""))
        assertNull(AiApi.modelLimit(AiFormat.Anthropic, "not json"))
    }

    // endregion

    // region runnable commands ------------------------------------------------

    @Test
    fun runnableCommandsAllowValidSingleAndMultilineScriptsWithinBounds() {
        assertTrue(AiApi.isRunnableCommand("ls -la"))
        assertTrue(AiApi.isRunnableCommand("echo 你好"))
        assertTrue(AiApi.isRunnableCommand("echo 😀"))
        // Bare \r is rejected even on a single line so it can never be forwarded as a key press.
        assertFalse(AiApi.isRunnableCommand("ls\rid_rsa"))
        assertTrue(AiApi.isRunnableCommand("ls\npwd"))
        assertTrue(AiApi.isRunnableCommand("echo\thello"))
        assertEquals("a\nb\n\tc", AiApi.normalizeRunnableCommand("a\r\nb\r\n\tc"))
        assertNull(AiApi.normalizeRunnableCommand("a\rb\nc"))
        assertFalse(AiApi.isRunnableCommand(""))
        assertFalse(AiApi.isRunnableCommand("ls\u200B-la"))
        assertFalse(AiApi.isRunnableCommand("echo\ndone\u202E"))
        assertFalse(AiApi.isRunnableCommand("echo ok\u0085"))
        assertFalse(AiApi.isRunnableCommand("x".repeat(AiApi.MAX_COMMAND_CHARS + 1)))
        assertTrue(AiApi.isRunnableCommand("x".repeat(AiApi.MAX_COMMAND_CHARS)))
        // Script whose encoded POSIX frame exceeds MAX_PTY_SUBMISSION_BYTES is rejected before confirmation.
        val tooManyEncodedBytes = "'".repeat(960) + "\necho end"
        assertNull(AiApi.normalizeRunnableCommand(tooManyEncodedBytes))
        val tooManyUtf8Bytes = "你".repeat(1280) + "\necho end"
        assertNull(AiApi.normalizeRunnableCommand(tooManyUtf8Bytes))
    }

    // endregion

    private fun assertFailure(failure: AiFailure, block: () -> Unit) {
        try {
            block()
            fail("expected AiHttpException($failure)")
        } catch (e: AiHttpException) {
            assertEquals(failure, e.failure)
        }
    }
}
