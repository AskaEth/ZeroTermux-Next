package dev.zerotermux.ai.data

import android.util.Log
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiChatOps
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.ai.isValidAiAddress
import dev.zerotermux.ai.lastModelSwitch
import dev.zerotermux.ai.pendingToolCall
import dev.zerotermux.environment.PackageManager
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONException
import org.json.JSONObject

/**
 * The real assistant: a true multi-turn chat with native tool calling. Each [next] sends the
 * session's whole conversation — the entries after the last compaction mark plus the summary
 * in the system text — as a streamed request carrying the `run_command` tool, and turns the
 * reply into entries the conversation keeps: the AI's text and tool calls, then one
 * [AgentTurn.Command] per executed call. A reply that asked for several commands is worked
 * through one call at a time: the unanswered calls live in the entries, so the next [next]
 * answers the following pending call without a new request — every tool call must get its
 * result before the provider accepts another message. The usage a reply reports feeds the
 * context meter and the 95% auto-compaction check; a reply without a usage block leaves the
 * meter untouched — nothing is estimated. The model's context limit comes from the
 * settings (OpenAI, entered by hand) or the provider's model detail (Anthropic, learned once
 * per model and reported back through [onContextLength]). Requests leave the device only
 * through here, only while the assistant is enabled with a saved connection, and only carry
 * what the task sheet's "includes" line promises.
 */
internal class RealAi(
    private val keys: AiKeyStore,
    private val settings: StateFlow<AiSettings>,
    /** Called when a model's context limit is learned, so the settings store can keep it. */
    private val onContextLength: ((AiConnection, Int) -> Unit)? = null,
) : AiChatOps {
    /** Learned context limits by `address|model`, so the lookup costs one request per model. */
    private val contextLimits = ConcurrentHashMap<String, Int>()
    private val contextLimitMisses = ConcurrentHashMap.newKeySet<String>()

    /**
     * Times a real model-list request, the cheapest call both APIs offer. [apiKey] overrides the
     * stored key so the settings form can test a key that is not saved yet.
     */
    suspend fun check(connection: AiConnection, apiKey: String? = null): AiCheck {
        val key = apiKey?.takeIf { it.isNotBlank() }
            ?: when (val stored = storedKey()) {
                is StoredKey.Present -> stored.key
                else -> return AiCheck.Failed(stored.failure())
            }
        if (!isValidAiAddress(connection.address)) return AiCheck.Failed(AiFailure.Unreachable)
        val start = System.nanoTime()
        val response = try {
            AiHttp.call(
                AiApi.modelsCall(connection.format, connection.address, key),
                CHECK_TIMEOUT_MS,
                CHECK_TIMEOUT_MS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiHttpException) {
            return AiCheck.Failed(e.failure)
        } catch (e: Exception) {
            return AiCheck.Failed(AiFailure.Unexpected)
        }
        AiApi.failureFor(connection.format, response)?.let { return AiCheck.Failed(it) }
        return try {
            // A 200 that is not a model list is a captive portal or the wrong address, not a pass.
            AiApi.modelIds(connection.format, response.body)
            AiCheck.Reachable(((System.nanoTime() - start) / 1_000_000).toInt())
        } catch (e: AiHttpException) {
            AiCheck.Failed(e.failure)
        }
    }

    /**
     * The ids the service lists for this key; empty when the request fails for any reason —
     * the failure kinds cannot reach the caller through a bare list, so each is logged.
     */
    suspend fun models(format: AiFormat, address: String, apiKey: String? = null): List<String> {
        val key = apiKey?.takeIf { it.isNotBlank() } ?: (storedKey() as? StoredKey.Present)?.key ?: return emptyList()
        if (!isValidAiAddress(address)) return emptyList()
        val response = try {
            AiHttp.call(AiApi.modelsCall(format, address, key), MODEL_TIMEOUT_MS, MODEL_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "model list request failed", e)
            return emptyList()
        }
        AiApi.failureFor(format, response)?.let { failure ->
            Log.w(TAG, "model list request failed: $failure (HTTP ${response.status})")
            return emptyList()
        }
        return try {
            AiApi.modelIds(format, response.body)
        } catch (e: Exception) {
            Log.w(TAG, "model list response could not be read", e)
            emptyList()
        }
    }

    /**
     * One turn of the agent loop: the connection, "environment details" and the default model
     * are read now, so a change mid-conversation applies to the next request instead of the one
     * the task started with. A [AgentTurn.ModelSwitched] entry in the history overrides the
     * settings' model for this session only.
     */
    suspend fun next(task: String, history: List<AgentTurn>, context: AgentContext): AgentReply {
        // The agent always opens a conversation with the person's task; a history without one
        // (a direct call) gets it seeded so the request still has a user turn to answer.
        val entries = if (history.any { it is AgentTurn.Human }) history
        else listOf(AgentTurn.Human(task)) + history
        // A reply that asked for several commands answers them one at a time; an unanswered
        // call in the entries means the next step is already decided — no new request.
        pendingToolCall(entries)?.let { pending ->
            val step = stepFromCall(pending)
                ?: return AgentReply.Failed(AiFailure.Malformed)
            return AgentReply.Run(step)
        }
        val current = settings.value
        val connection = current.connection ?: return AgentReply.Failed(AiFailure.NoConnection)
        // A connection saved before the address rules tightened still gets checked here.
        if (!isValidAiAddress(connection.address)) return AgentReply.Failed(AiFailure.Unreachable)
        val apiKey = when (val stored = storedKey()) {
            is StoredKey.Present -> stored.key
            else -> return AgentReply.Failed(stored.failure())
        }
        val model = entries.lastModelSwitch() ?: connection.model
        val effective = connection.copy(model = model)
        val limit = contextLimit(effective)
        val (summary, messages) = ChatMessages.conversation(connection.format, entries)
        if (messages.length() == 0) return AgentReply.Failed(AiFailure.Malformed)
        val system = systemText(current.sendContext, context, summary)
        val call = AiApi.chatCall(
            connection.format,
            effective,
            apiKey,
            system = system,
            messages = messages,
            stream = true,
            tools = true,
        )
        // The reply entry exists before the stream starts so text deltas land in it live;
        // it is only handed to the conversation (via meta) once the stream ends.
        val reply = AgentTurn.Ai()
        val stream = ChatStream(connection.format)
        try {
            AiHttp.stream(
                call,
                CHAT_CONNECT_TIMEOUT_MS,
                CHAT_STREAM_READ_TIMEOUT_MS,
                CHAT_STREAM_DEADLINE_MS,
                onData = { data -> stream.accept(data)?.let(reply::appendText) },
                failureForStatus = { status, body -> statusFailure(connection.format, status, body) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiHttpException) {
            reply.finalize(stream.partialText(), emptyList())
            return AgentReply.Failed(e.failure, AgentReplyMeta(entries = listOf(reply)))
        } catch (e: Exception) {
            reply.finalize(stream.partialText(), emptyList())
            return AgentReply.Failed(AiFailure.Unexpected, AgentReplyMeta(entries = listOf(reply)))
        }
        val result = stream.result()
        val meta = AgentReplyMeta(
            entries = listOf(reply),
            usage = result.usage,
            contextUsedTokens = result.usage?.contextTokens,
            contextLimitTokens = limit,
            model = model,
        )
        if (result.failure != null) {
            reply.finalize(result.text, emptyList())
            return AgentReply.Failed(result.failure, meta)
        }
        // A stream that ended without its finish signal ([DONE] or message_stop) was cut off
        // mid-reply; what arrived stays in the entries, without any runnable tool calls.
        if (!result.finished) {
            reply.finalize(result.text, emptyList())
            return AgentReply.Failed(AiFailure.Malformed, meta)
        }
        if (result.calls.isNotEmpty()) {
            val steps = validateBatch(result.calls) ?: run {
                reply.finalize(result.text, emptyList())
                return AgentReply.Failed(AiFailure.Malformed, meta)
            }
            reply.finalize(result.text, result.calls)
            return AgentReply.Run(steps.first(), meta)
        }
        reply.finalize(result.text, emptyList())
        return if (result.text.isNotBlank()) {
            AgentReply.Finished(AgentText.Literal(result.text.trim()), meta)
        } else {
            AgentReply.Failed(AiFailure.Malformed, meta)
        }
    }

    /**
     * The compaction request both the manual and the automatic paths share: the conversation
     * prefix becomes a summary the system text can carry. No tools are offered — the model
     * must only talk — and the request is not streamed, since a summary is short.
     */
    override suspend fun summarize(entries: List<AgentTurn>): AiSummary {
        val current = settings.value
        val connection = current.connection ?: return AiSummary.Failed(AiFailure.NoConnection)
        if (!isValidAiAddress(connection.address)) return AiSummary.Failed(AiFailure.Unreachable)
        val apiKey = when (val stored = storedKey()) {
            is StoredKey.Present -> stored.key
            else -> return AiSummary.Failed(stored.failure())
        }
        val model = entries.lastModelSwitch() ?: connection.model
        val effective = connection.copy(model = model)
        val (previous, messages) = ChatMessages.conversation(connection.format, entries)
        if (messages.length() == 0) return AiSummary.Done(SUMMARY_EMPTY)
        val system = buildString {
            append(SUMMARIZE_PROMPT)
            if (!previous.isNullOrBlank()) append("\n\nEarlier summary:\n").append(previous)
        }
        appendSummarizeRequest(connection.format, messages)
        val call = AiApi.chatCall(
            connection.format,
            effective,
            apiKey,
            system = system,
            messages = messages,
            stream = false,
            tools = false,
        )
        val response = try {
            AiHttp.call(call, CHAT_CONNECT_TIMEOUT_MS, CHAT_READ_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiHttpException) {
            return AiSummary.Failed(e.failure)
        } catch (e: Exception) {
            return AiSummary.Failed(AiFailure.Unexpected)
        }
        return try {
            AiSummary.Done(AiApi.chatText(connection.format, response).take(MAX_SUMMARY_CHARS))
        } catch (e: AiHttpException) {
            AiSummary.Failed(e.failure)
        }
    }

    // region request assembly -------------------------------------------------

    /** The stored key for a request, told apart from none and from one that cannot be opened. */
    private sealed interface StoredKey {
        data class Present(val key: String) : StoredKey
        data object Missing : StoredKey
        data object Unreadable : StoredKey
    }

    private fun StoredKey.failure(): AiFailure =
        if (this == StoredKey.Unreadable) AiFailure.KeyUnreadable else AiFailure.NoKey

    /**
     * Reads the stored key. An unreadable one is logged with its cause and answers
     * [StoredKey.Unreadable], so the person is asked to enter it again rather than told
     * there is none.
     */
    private fun storedKey(): StoredKey = try {
        keys.apiKey()?.let(StoredKey::Present) ?: StoredKey.Missing
    } catch (e: AiKeyUnreadable) {
        Log.w(TAG, "stored AI API key cannot be opened", e)
        StoredKey.Unreadable
    }

    /**
     * The system text: the prompt, the environment block (only while "environment details" is
     * on), then the compaction summary when earlier entries were compressed away. There is no
     * working-directory field: the session record never learns the real cwd, so a directory
     * sent to the model would be a claim, not a reading.
     */
    private fun systemText(sendContext: Boolean, context: AgentContext, summary: String?): String =
        buildString {
            append(SYSTEM_PROMPT)
            if (sendContext) {
                append("\n\nEnvironment:")
                val packageManager = PackageManager.of(context.distribution)
                if (context.system == null && packageManager == null) {
                    append(" (unknown)")
                } else {
                    context.system?.let { append("\n- system: ").append(it) }
                    packageManager?.let { append("\n- package manager: ").append(it.tool) }
                }
            }
            if (!summary.isNullOrBlank()) {
                append("\n\nEarlier conversation (compressed):\n").append(summary)
            }
        }

    /** The "write the summary" user turn, merged into a trailing user message when there is one. */
    private fun appendSummarizeRequest(format: AiFormat, messages: org.json.JSONArray) {
        val last = if (messages.length() > 0) messages.optJSONObject(messages.length() - 1) else null
        if (last?.text("role") == "user") {
            when (val content = last.opt("content")) {
                is String -> last.put("content", "$content\n\n$SUMMARIZE_REQUEST")
                is org.json.JSONArray -> content.put(
                    JSONObject().put("type", "text").put("text", SUMMARIZE_REQUEST),
                )
                else -> messages.put(
                    JSONObject().put("role", "user").put("content", SUMMARIZE_REQUEST),
                )
            }
        } else {
            messages.put(JSONObject().put("role", "user").put("content", SUMMARIZE_REQUEST))
        }
    }

    /**
     * Validates an entire batch of tool calls before any call is queued: every call must have
     * a unique non-blank ID, a single complete JSON object for arguments, and a runnable command.
     */
    private fun validateBatch(calls: List<AiToolCall>): List<AgentStep>? {
        val seenIds = HashSet<String>(calls.size)
        val steps = ArrayList<AgentStep>(calls.size)
        for (call in calls) {
            if (call.id.isBlank() || !seenIds.add(call.id)) return null
            val step = stepFromCall(call) ?: return null
            steps += step
        }
        return steps
    }

    /**
     * A `run_command` call as an [AgentStep]: the command must pass the script input contract
     * (single-line command or valid multi-line script within length/UTF-8 limits, no forbidden
     * characters) or the reply is malformed. The normalized verbatim text is kept for
     * confirmation, history, and execution; output is read off the screen after running.
     */
    private fun stepFromCall(call: AiToolCall): AgentStep? {
        if (call.id.isBlank() || call.name != AiApi.TOOL_NAME) return null
        val args = parseStrictJsonObject(call.arguments) ?: return null
        val rawCommand = args.opt("command") as? String ?: return null
        val command = AiApi.normalizeRunnableCommand(rawCommand) ?: return null
        val purpose = args.text("purpose").take(AiApi.MAX_PURPOSE_CHARS)
        return AgentStep(
            command = command,
            purpose = AgentText.Literal(purpose.ifBlank { command }),
            toolCallId = call.id,
        )
    }

    /**
     * The model's context limit in tokens, or null when the format cannot report one and none
     * was entered. OpenAI takes the saved [AiConnection.contextLength]; Anthropic learns
     * `max_input_tokens` from the model detail once per model and reports it through
     * [onContextLength] so the settings store can keep it for next time.
     */
    private suspend fun contextLimit(connection: AiConnection): Int? = when (connection.format) {
        AiFormat.OpenAi -> connection.contextLength
        AiFormat.Anthropic -> connection.contextLength ?: learnContextLimit(connection)
    }

    private suspend fun learnContextLimit(connection: AiConnection): Int? {
        val key = "${connection.address}|${connection.model}"
        contextLimits[key]?.let { return it }
        if (key in contextLimitMisses) return null
        val apiKey = (storedKey() as? StoredKey.Present)?.key ?: return null
        val response = try {
            AiHttp.call(
                AiApi.modelDetailCall(connection.format, connection.address, apiKey, connection.model),
                MODEL_TIMEOUT_MS,
                MODEL_TIMEOUT_MS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            contextLimitMisses += key
            return null
        }
        if (AiApi.failureFor(connection.format, response) != null) {
            contextLimitMisses += key
            return null
        }
        val limit = AiApi.modelLimit(connection.format, response.body)
        if (limit == null) {
            contextLimitMisses += key
            return null
        }
        contextLimits[key] = limit
        onContextLength?.invoke(connection, limit)
        return limit
    }

    /** The failure kind for a non-2xx stream status, mapped like [AiApi.failureFor]. */
    private fun statusFailure(format: AiFormat, status: Int, body: String): AiFailure {
        // A non-2xx body is often a gateway's HTML error page rather than JSON; the status
        // code alone then decides the kind, so an unreadable body is not a failure itself.
        val error = try {
            JSONObject(body).optJSONObject("error")
        } catch (e: JSONException) {
            null
        }
        return AiApi.failureForError(format, error, status)
    }

    // endregion

    private companion object {
        const val TAG = "RealAi"
        const val MAX_SUMMARY_CHARS = 4000
        const val CHAT_CONNECT_TIMEOUT_MS = 15_000
        /** The longest silence a stream may have between events before it counts as dead. */
        const val CHAT_STREAM_READ_TIMEOUT_MS = 60_000
        /** The whole reply may stream this long; a slower one is cut off as timed out. */
        const val CHAT_STREAM_DEADLINE_MS = 300_000L
        const val CHAT_READ_TIMEOUT_MS = 120_000
        const val CHECK_TIMEOUT_MS = 15_000
        const val MODEL_TIMEOUT_MS = 30_000
        const val SUMMARIZE_REQUEST =
            "Write the summary of the conversation so far, following your instructions."
        const val SUMMARY_EMPTY = "(nothing to summarize)"
    }
}

/*
 * Why this prompt: the model sees only this text, the environment block and the serialized
 * conversation, so every rule the loop relies on has to live here. Commands go through the
 * run_command tool because that is the only way the person can confirm each one before it
 * types; "purpose" is shown to the person, so it must be short and in the task's language;
 * interactive or secret-reading commands are banned up front because the on-device approval
 * gate only sees the finished command text.
 */
private const val SYSTEM_PROMPT = """
You are the assistant inside a Linux terminal session on the user's Android device — a phone's own Linux environment or a remote SSH host. You help by talking and by running shell commands through the run_command tool; each command runs as if the user typed it, and its output comes back to you as the tool result.

Rules:
- Reply in the same language the user writes in. Keep spoken replies short; put what you need to say before or after a tool call in the same reply.
- Use run_command for anything that needs the shell. Give each call a "command" (a single shell command line or a multi-line script) and a "purpose" (one short line saying what it does, shown to the user before it runs).
- Look before you change: prefer read-only commands such as ls, cat, df, free and package queries until you know what the task needs.
- A command must not wait for input: no editors, pagers or programs that stay running, and nothing that asks for a password — if a step needs the user's password, say so and stop.
- The user confirms commands before they run. If the user skips one, do not just repeat it; work around it or say honestly that the task is not done.
- Command output may be cut off; when you need more, run a narrower command such as head, tail or grep instead of repeating the same one.
- When the task is done — or cannot be done — just say so in plain text without calling the tool.
- Never put passwords, keys or tokens into a command.
"""

private const val SUMMARIZE_PROMPT = """
You compress a conversation between a user and an assistant that operates a Linux terminal. Write a summary that lets the conversation continue as if nothing was lost. Keep, in this order:
- the user's goal or goals and any constraints they gave;
- what was decided and why;
- the commands that ran and the key facts in their output (versions, paths, errors, exit codes);
- commands the user skipped, and anything still unfinished or next.
Write it as compact plain text in the conversation's language. Do not add commentary about the summary itself.
"""
