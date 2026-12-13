package dev.zerotermux.ai.data

import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.containsForbiddenCommandChars
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The wire format of the two supported APIs, kept apart from transport ([AiHttp]) and the agent
 * loop ([RealAi]) so request assembly and reply parsing are testable without a server. Only
 * org.json is used; nothing here knows about Android. Chat requests are multi-turn message
 * histories with one `run_command` tool, streamed over SSE; the model list calls stay plain.
 */
internal object AiApi {
    private const val ANTHROPIC_VERSION = "2023-06-01"
    private const val MODELS_PAGE_LIMIT = 100
    private const val MAX_REPLY_TOKENS = 4096

    // region requests ---------------------------------------------------------

    /**
     * A chat request for one turn of the conversation. [system] is the whole system text
     * (prompt, environment details, compaction summary); [messages] is the serialized history
     * from [ChatMessages]. With [stream] the answer arrives as SSE events; [tools] attaches
     * the single `run_command` tool — off for the compaction request, which must only talk.
     */
    fun chatCall(
        format: AiFormat,
        connection: AiConnection,
        apiKey: String,
        system: String,
        messages: JSONArray,
        stream: Boolean = true,
        tools: Boolean = true,
    ): AiHttpCall {
        val base = connection.address.trim().trimEnd('/')
        return when (format) {
            AiFormat.OpenAi -> {
                val all = JSONArray().put(JSONObject().put("role", "system").put("content", system))
                for (i in 0 until messages.length()) all.put(messages.get(i))
                val body = JSONObject()
                    .put("model", connection.model)
                    .put("messages", all)
                if (tools) body.put("tools", JSONArray().put(runCommandToolOpenAi()))
                if (stream) {
                    body.put("stream", true)
                    // include_usage makes the final chunk carry the token counts; servers
                    // that do not know the option simply omit usage, which stays null.
                    body.put("stream_options", JSONObject().put("include_usage", true))
                }
                AiHttpCall(
                    method = "POST",
                    url = "$base/chat/completions",
                    headers = listOf(
                        "Authorization" to "Bearer $apiKey",
                        "Content-Type" to "application/json",
                    ),
                    // Only model and messages are sent: temperature and token caps are optional in the
                    // spec but rejected by reasoning models and some local servers, so they stay out.
                    body = body.toString(),
                )
            }
            AiFormat.Anthropic -> {
                val body = JSONObject()
                    .put("model", connection.model)
                    .put("max_tokens", MAX_REPLY_TOKENS)
                    .put("system", system)
                    .put("messages", messages)
                if (tools) body.put("tools", JSONArray().put(runCommandToolAnthropic()))
                if (stream) body.put("stream", true)
                AiHttpCall(
                    method = "POST",
                    url = "${base.removeSuffix("/v1")}/v1/messages",
                    headers = listOf(
                        "x-api-key" to apiKey,
                        "anthropic-version" to ANTHROPIC_VERSION,
                        "Content-Type" to "application/json",
                    ),
                    body = body.toString(),
                )
            }
        }
    }

    /**
     * The `run_command` tool in OpenAI shape: one function the model may call to run a shell
     * command in the session. The description carries the rules the confirmation gate relies on.
     */
    private fun runCommandToolOpenAi(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", TOOL_NAME)
                .put("description", TOOL_DESCRIPTION)
                .put("parameters", toolParameters()),
        )

    /** The same tool in Anthropic shape: `input_schema` instead of `parameters`. */
    private fun runCommandToolAnthropic(): JSONObject = JSONObject()
        .put("name", TOOL_NAME)
        .put("description", TOOL_DESCRIPTION)
        .put("input_schema", toolParameters())

    private fun toolParameters(): JSONObject = JSONObject()
        .put("type", "object")
        .put(
            "properties",
            JSONObject()
                .put(
                    "command",
                    JSONObject()
                        .put("type", "string")
                        .put("description", "The shell command to run, as one line."),
                )
                .put(
                    "purpose",
                    JSONObject()
                        .put("type", "string")
                        .put("description", "One short line saying what the command does; shown to the user before it runs."),
                ),
        )
        .put("required", JSONArray().put("command").put("purpose"))
        .put("additionalProperties", false)

    /** The model-list request used by "choose from the provider's list" and by the connection test. */
    fun modelsCall(format: AiFormat, address: String, apiKey: String): AiHttpCall {
        val base = address.trim().trimEnd('/')
        return when (format) {
            AiFormat.OpenAi -> AiHttpCall(
                method = "GET",
                url = "$base/models",
                headers = listOf("Authorization" to "Bearer $apiKey"),
                body = null,
            )
            AiFormat.Anthropic -> AiHttpCall(
                method = "GET",
                url = "${base.removeSuffix("/v1")}/v1/models?limit=$MODELS_PAGE_LIMIT",
                headers = listOf("x-api-key" to apiKey, "anthropic-version" to ANTHROPIC_VERSION),
                body = null,
            )
        }
    }

    /**
     * One model's detail request, for formats whose list omits the context length. Only
     * Anthropic is asked for it today; the OpenAI shape is here for completeness.
     */
    fun modelDetailCall(format: AiFormat, address: String, apiKey: String, modelId: String): AiHttpCall {
        val base = address.trim().trimEnd('/')
        val encoded = java.net.URLEncoder.encode(modelId, "UTF-8")
        return when (format) {
            AiFormat.OpenAi -> AiHttpCall(
                method = "GET",
                url = "$base/models/$encoded",
                headers = listOf("Authorization" to "Bearer $apiKey"),
                body = null,
            )
            AiFormat.Anthropic -> AiHttpCall(
                method = "GET",
                url = "${base.removeSuffix("/v1")}/v1/models/$encoded",
                headers = listOf("x-api-key" to apiKey, "anthropic-version" to ANTHROPIC_VERSION),
                body = null,
            )
        }
    }

    // endregion

    // region responses --------------------------------------------------------

    /**
     * Maps an HTTP response to a failure kind, or null on success. The provider's own error body
     * names the reason more precisely than the status does, so it is read first; the status is
     * the fallback for bodies that are not JSON.
     */
    fun failureFor(format: AiFormat, response: AiHttpResponse): AiFailure? {
        if (response.status in 200..299) return null
        val error = runCatching { JSONObject(response.body).optJSONObject("error") }.getOrNull()
        return failureKind(format, response.status, error)
    }

    /** The same mapping for an `error` object that arrived inside a stream event. */
    fun failureForError(format: AiFormat, error: JSONObject?, status: Int = 0): AiFailure =
        failureKind(format, status, error)

    private fun failureKind(format: AiFormat, status: Int, error: JSONObject?): AiFailure {
        val kind = (error?.optString("type") ?: error?.optString("code").orEmpty()).lowercase()
        return when {
            kind.contains("auth") || kind.contains("permission") || kind.contains("key") -> AiFailure.Unauthorized
            kind.contains("rate") || kind.contains("quota") || kind.contains("limit") -> AiFailure.RateLimited
            kind.contains("overload") || kind.contains("api_error") ||
                kind.contains("internal") || kind.contains("server") -> AiFailure.Server
            status == 401 || status == 403 -> AiFailure.Unauthorized
            status == 429 -> AiFailure.RateLimited
            status in 500..599 -> AiFailure.Server
            else -> AiFailure.Rejected
        }
    }

    /**
     * The assistant text of a successful non-streaming chat response — used by the compaction
     * request, which asks for plain text. Throws [AiHttpException] for a failed status, an
     * unreadable body, or a reply the model itself refused.
     */
    fun chatText(format: AiFormat, response: AiHttpResponse): String {
        failureFor(format, response)?.let { throw AiHttpException(it) }
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw AiHttpException(AiFailure.Malformed)
        val text = when (format) {
            AiFormat.OpenAi -> {
                val choice = json.optJSONArray("choices")?.optJSONObject(0)
                    ?: throw AiHttpException(AiFailure.Malformed)
                if (choice.optString("finish_reason") == "content_filter") {
                    throw AiHttpException(AiFailure.Rejected)
                }
                textParts(choice.optJSONObject("message")?.opt("content"))
            }
            AiFormat.Anthropic -> {
                if (json.optString("stop_reason") == "refusal") {
                    throw AiHttpException(AiFailure.Rejected)
                }
                textParts(json.opt("content"))
            }
        }
        return text?.takeIf { it.isNotBlank() } ?: throw AiHttpException(AiFailure.Malformed)
    }

    /** `content` is a plain string for OpenAI chat models, or an array of typed blocks for Anthropic. */
    private fun textParts(content: Any?): String? = when (content) {
        is String -> content
        is JSONArray -> (0 until content.length()).mapNotNull { index ->
            content.optJSONObject(index)
                ?.takeIf { it.optString("type") == "text" }
                ?.optString("text")
        }.joinToString("\n").ifEmpty { null }
        else -> null
    }

    /** The `id`s of a model-list response; throws [AiHttpException] when the body is not that shape. */
    fun modelIds(format: AiFormat, body: String): List<String> {
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: throw AiHttpException(AiFailure.Malformed)
        val data = json.optJSONArray("data") ?: throw AiHttpException(AiFailure.Malformed)
        return (0 until data.length()).mapNotNull {
            data.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank)
        }.distinct()
    }

    /**
     * `id` → `max_input_tokens` from a model-list response, for formats that report a context
     * length (Anthropic). Models without the field are simply absent from the map.
     */
    fun modelLimits(format: AiFormat, body: String): Map<String, Int> {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw AiHttpException(AiFailure.Malformed)
        }
        val data = json.optJSONArray("data") ?: throw AiHttpException(AiFailure.Malformed)
        val limits = LinkedHashMap<String, Int>()
        for (i in 0 until data.length()) {
            val model = data.optJSONObject(i) ?: continue
            val id = model.optString("id").takeIf { it.isNotBlank() } ?: continue
            val limit = model.optInt("max_input_tokens", 0)
            if (limit > 0) limits[id] = limit
        }
        return limits
    }

    /** `max_input_tokens` of a single-model response; null when absent or unreadable. */
    fun modelLimit(format: AiFormat, body: String): Int? {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return null
        }
        val limit = json.optInt("max_input_tokens", 0)
        return limit.takeIf { it > 0 }
    }

    // endregion

    // region tool calls -------------------------------------------------------

    internal const val TOOL_NAME = "run_command"
    internal const val MAX_COMMAND_CHARS = 2000
    internal const val MAX_PURPOSE_CHARS = 200

    /**
     * A command is runnable when it is one line the terminal can type: no forbidden characters
     * ([containsForbiddenCommandChars] — a newline would submit it halfway, a bidi override
     * would show a different command than the one typed) — a carriage return is let through so
     * the confirmation bar can show it — and short enough to be a command, not a payload.
     */
    internal fun isRunnableCommand(command: String): Boolean =
        command.isNotEmpty() && command.length <= MAX_COMMAND_CHARS &&
            !containsForbiddenCommandChars(command)

    private const val TOOL_DESCRIPTION =
        "Run one shell command in the user's terminal session and get its output back. " +
            "The command runs as if the user typed it, in the session's current directory. " +
            "It must be a single non-interactive command line: no editors, pagers, or programs " +
            "that wait for input or a password. The user confirms sensitive commands before they run."

    // endregion
}
