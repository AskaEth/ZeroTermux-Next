package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiFormat
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Serializes a session's conversation entries into the message history a chat request carries.
 * Only the entries after the last [AgentTurn.Compacted] become messages; the compaction summary
 * it holds is returned separately so the caller can put it into the system text instead — that
 * keeps "what the model remembers" in one place per API. Entries that carry nothing for the
 * model (the model-switch and inline-failure markers, an untouched streaming placeholder) are
 * skipped, and every command's captured output is tail-truncated under the documented budgets
 * so one step cannot flood the request.
 */
internal object ChatMessages {

    /**
     * The compaction summary in [entries] (null when there is none) and the provider messages
     * for the entries after it. For Anthropic the result is post-processed so consecutive
     * same-role entries merge — the API wants alternating user/assistant turns, and a run of
     * command results is one user turn.
     */
    fun conversation(format: AiFormat, entries: List<AgentTurn>): Pair<String?, JSONArray> {
        val lastCompacted = entries.indexOfLast { it is AgentTurn.Compacted }
        val summary = (entries.getOrNull(lastCompacted) as? AgentTurn.Compacted)?.summary
        val live = if (lastCompacted >= 0) entries.subList(lastCompacted + 1, entries.size) else entries
        return summary to when (format) {
            AiFormat.OpenAi -> openAiMessages(live)
            AiFormat.Anthropic -> anthropicMessages(live)
        }
    }

    // region OpenAI Chat Completions ------------------------------------------

    private fun openAiMessages(entries: List<AgentTurn>): JSONArray {
        val contents = renderedOutputs(entries)
        val messages = JSONArray()
        entries.forEachIndexed { index, entry ->
            when (entry) {
                is AgentTurn.Human -> messages.put(
                    JSONObject().put("role", "user").put("content", entry.text.take(MAX_ENTRY_CHARS)),
                )
                is AgentTurn.Ai -> {
                    if (entry.streaming) return@forEachIndexed
                    val text = entry.text.value
                    val calls = entry.toolCalls
                    if (text.isEmpty() && calls.isEmpty()) return@forEachIndexed
                    val message = JSONObject().put("role", "assistant")
                    if (calls.isEmpty()) {
                        message.put("content", text)
                    } else {
                        // Every tool call needs its tool result afterwards; content may be
                        // null when the reply was calls only.
                        message.put("content", if (text.isEmpty()) JSONObject.NULL else text)
                        message.put("tool_calls", JSONArray().also { array ->
                            calls.forEach { call ->
                                array.put(
                                    JSONObject()
                                        .put("id", call.id)
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", call.name)
                                                .put("arguments", call.arguments),
                                        ),
                                )
                            }
                        })
                    }
                    messages.put(message)
                }
                is AgentTurn.Command -> {
                    val toolCallId = entry.step.toolCallId ?: return@forEachIndexed
                    messages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", toolCallId)
                            .put("content", contents.getValue(index)),
                    )
                }
                is AgentTurn.CancelledToolCall -> {
                    val toolCallId = entry.step.toolCallId ?: return@forEachIndexed
                    messages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", toolCallId)
                            .put("content", contents.getValue(index)),
                    )
                }
                // Compacted is consumed by [conversation]; the rest are UI markers.
                is AgentTurn.Compacted, is AgentTurn.ModelSwitched, is AgentTurn.Failed -> Unit
            }
        }
        return messages
    }

    // endregion

    // region Anthropic Messages ------------------------------------------------

    private fun anthropicMessages(entries: List<AgentTurn>): JSONArray {
        val contents = renderedOutputs(entries)
        // (role, content blocks) pairs; consecutive same-role entries merge into one message,
        // which is how a run of command results becomes a single tool_result turn.
        val messages = mutableListOf<Pair<String, MutableList<JSONObject>>>()
        fun append(role: String, block: JSONObject) {
            val last = messages.lastOrNull()
            if (last != null && last.first == role) last.second += block
            else messages += role to mutableListOf(block)
        }
        entries.forEachIndexed { index, entry ->
            when (entry) {
                is AgentTurn.Human -> append(
                    "user",
                    JSONObject().put("type", "text").put("text", entry.text.take(MAX_ENTRY_CHARS)),
                )
                is AgentTurn.Ai -> {
                    if (entry.streaming) return@forEachIndexed
                    val text = entry.text.value
                    val calls = entry.toolCalls
                    if (text.isEmpty() && calls.isEmpty()) return@forEachIndexed
                    if (text.isNotEmpty()) {
                        append("assistant", JSONObject().put("type", "text").put("text", text))
                    }
                    calls.forEach { call ->
                        append(
                            "assistant",
                            JSONObject()
                                .put("type", "tool_use")
                                .put("id", call.id)
                                .put("name", call.name)
                                .put("input", toolInput(call.arguments)),
                        )
                    }
                }
                is AgentTurn.Command -> {
                    val toolCallId = entry.step.toolCallId ?: return@forEachIndexed
                    append(
                        "user",
                        JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", toolCallId)
                            .put("content", contents.getValue(index)),
                    )
                }
                is AgentTurn.CancelledToolCall -> {
                    val toolCallId = entry.step.toolCallId ?: return@forEachIndexed
                    append(
                        "user",
                        JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", toolCallId)
                            .put("content", contents.getValue(index)),
                    )
                }
                is AgentTurn.Compacted, is AgentTurn.ModelSwitched, is AgentTurn.Failed -> Unit
            }
        }
        val array = JSONArray()
        // Anthropic requires the first message to be a user turn; a compaction boundary can
        // leave an assistant reply first, so a minimal user turn is prepended for it.
        var first = true
        messages.forEach { (role, blocks) ->
            if (first && role != "user") {
                array.put(messageJson("user", listOf(textBlock("(continue)"))))
            }
            first = false
            array.put(messageJson(role, blocks))
        }
        return array
    }

    private fun messageJson(role: String, blocks: List<JSONObject>) =
        JSONObject().put("role", role).put(
            "content",
            JSONArray().also { array -> blocks.forEach(array::put) },
        )

    private fun textBlock(text: String) = JSONObject().put("type", "text").put("text", text)

    /**
     * The tool call's `input` must be a JSON object. Calls reach the history only after the
     * backend validated their arguments, so an unreadable string here is a bug, not reply
     * data to soften into an empty object.
     */
    private fun toolInput(arguments: String): JSONObject =
        parseStrictJsonObject(arguments) ?: throw JSONException("invalid tool arguments")

    // endregion

    // region command output ----------------------------------------------------

    /**
     * The rendered tool result for every [AgentTurn.Command] in [entries], keyed by entry index.
     * Per command the output keeps the documented tail budget; across the whole request the
     * newest outputs may use at most [MAX_TOTAL_OUTPUT_CHARS] characters before older ones are
     * replaced by [OMITTED_OUTPUT] — the model sees the tail of long output, which is where
     * results and errors are.
     */
    private fun renderedOutputs(entries: List<AgentTurn>): Map<Int, String> {
        val toolEntries = entries.mapIndexedNotNull { index, entry ->
            when (entry) {
                is AgentTurn.Command, is AgentTurn.CancelledToolCall -> index to entry
                else -> null
            }
        }
        val rendered = toolEntries.associate { (index, entry) ->
            index to when (entry) {
                is AgentTurn.Command -> when {
                    !entry.ran -> SKIPPED_OUTPUT
                    entry.output.isEmpty() -> NO_OUTPUT
                    else -> truncateOutput(entry.output)
                }
                is AgentTurn.CancelledToolCall -> when (entry.stage) {
                    AgentTurn.CancelStage.NotSubmitted -> entry.reason ?: CANCELLED_BEFORE_RUN_OUTPUT
                    AgentTurn.CancelStage.SubmissionUncertain -> entry.reason ?: SUBMISSION_UNCERTAIN_OUTPUT
                    AgentTurn.CancelStage.Interrupted -> {
                        val suffix = entry.reason ?: INTERRUPTED_NO_OUTPUT
                        if (entry.output.isEmpty()) suffix
                        else truncateOutput(entry.output) + "\n" + suffix
                    }
                }
                else -> ""
            }
        }
        // The total budget only counts real output; markers cost nothing.
        val real = toolEntries.map { (_, entry) ->
            when (entry) {
                is AgentTurn.Command -> entry.ran && entry.output.isNotEmpty()
                is AgentTurn.CancelledToolCall ->
                    entry.stage == AgentTurn.CancelStage.Interrupted && entry.output.isNotEmpty()
                else -> false
            }
        }
        val shown = withinBudget(rendered.values.filterIndexed { i, _ -> real[i] })
        var cursor = 0
        return rendered.mapValues { (index, content) ->
            val isReal = when (val entry = entries[index]) {
                is AgentTurn.Command -> entry.ran && entry.output.isNotEmpty()
                is AgentTurn.CancelledToolCall ->
                    entry.stage == AgentTurn.CancelStage.Interrupted && entry.output.isNotEmpty()
                else -> false
            }
            if (isReal && !shown[cursor++]) OMITTED_OUTPUT else content
        }
    }

    /** The newest-first budget: outputs fit while the running total stays under the cap. */
    private fun withinBudget(contents: List<String>): List<Boolean> {
        val shown = BooleanArray(contents.size)
        var budget = MAX_TOTAL_OUTPUT_CHARS
        for (i in contents.indices.reversed()) {
            val cost = contents[i].length + 1
            if (cost > budget) break
            budget -= cost
            shown[i] = true
        }
        return shown.toList()
    }

    /**
     * One command's output: each line keeps at most [MAX_LINE_CHARS] tail characters (long
     * lines are tail-cut first), then at most the last [MAX_OUTPUT_LINES] lines and
     * [MAX_OUTPUT_CHARS] characters; a cut is marked so the model knows it sees a tail.
     */
    private fun truncateOutput(output: List<String>): String {
        val lineCut = output.any { it.length > MAX_LINE_CHARS }
        val capped = output.map { tailChars(it, MAX_LINE_CHARS) }
        val tail = capped.takeLast(MAX_OUTPUT_LINES)
        var lines = tail
        var chars = lines.sumOf { it.length + 1 }
        while (lines.size > 1 && chars > MAX_OUTPUT_CHARS) {
            chars -= lines.first().length + 1
            lines = lines.drop(1)
        }
        val cut = lineCut || capped.size > MAX_OUTPUT_LINES || lines.size < tail.size
        return ((if (cut) listOf(TRUNCATED_OUTPUT) else emptyList()) + lines).joinToString("\n")
    }

    /** The last [max] characters of [text], never splitting a surrogate pair. */
    private fun tailChars(text: String, max: Int): String {
        if (text.length <= max) return text
        var start = text.length - max
        // A low surrogate at the cut means its high half sits just before it; step back one
        // so the substring opens on the pair, not on a dangling half.
        if (start > 0 && Character.isLowSurrogate(text[start])) start--
        return text.substring(start)
    }

    // endregion

    private const val MAX_ENTRY_CHARS = 2000
    private const val MAX_OUTPUT_LINES = 60
    private const val MAX_OUTPUT_CHARS = 4000
    private const val MAX_TOTAL_OUTPUT_CHARS = 48000
    private const val MAX_LINE_CHARS = 500
    private const val TRUNCATED_OUTPUT = "[output truncated]"
    private const val OMITTED_OUTPUT = "[earlier output omitted]"
    private const val SKIPPED_OUTPUT = "[The user skipped this command.]"
    private const val CANCELLED_BEFORE_RUN_OUTPUT = "[Cancelled before running: the task was stopped or replaced.]"
    private const val SUBMISSION_UNCERTAIN_OUTPUT = "[Cancelled while submitting command; execution status unknown.]"
    private const val INTERRUPTED_NO_OUTPUT = "[Interrupted while running before completion.]"
    private const val NO_OUTPUT = "[no output]"
}
