package dev.zerotermux.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One entry of a session's AI conversation, in the order it happened. The conversation lives
 * only in memory on [dev.zerotermux.terminal.TerminalAgent] and dies with its terminal session;
 * nothing here is persisted. [dev.zerotermux.ai.data.RealAi] turns the entries after the last
 * [Compacted] mark into the provider's message history, so every entry kind must be renderable
 * or explicitly skippable there.
 */
internal sealed interface AgentTurn {
    /** What the person said; each [dev.zerotermux.terminal.TerminalAgent.start] appends one. */
    data class Human(val text: String) : AgentTurn

    /**
     * What the AI said. [text] grows while the reply streams in and [toolCalls] holds the
     * `run_command` calls it asked for; an entry with neither is an untouched streaming
     * placeholder the agent drops again. The same object is the stream's target, so deltas
     * reach the conversation as they arrive.
     */
    class Ai internal constructor() : AgentTurn {
        private val _text = MutableStateFlow("")
        val text: StateFlow<String> = _text.asStateFlow()
        private val calls = mutableListOf<AiToolCall>()

        /** The commands this reply asked for, in order; empty for a plain spoken reply. */
        val toolCalls: List<AiToolCall> get() = calls

        /** True until [finalize]; a placeholder the backend never filled stays true and is dropped. */
        var streaming: Boolean = true
            internal set

        internal fun appendText(delta: String) {
            _text.value += delta
        }

        /** Ends the reply: [text] replaces whatever streamed in, [calls] are the finished tool calls. */
        internal fun finalize(text: String, calls: List<AiToolCall>) {
            _text.value = text
            this.calls.clear()
            this.calls.addAll(calls)
            streaming = false
        }
    }

    /**
     * A command the AI asked to run through `run_command`: [step] is what the terminal typed
     * ([AgentStep.toolCallId] ties it back to the [AiToolCall] it answered), [ran] is false when
     * the person skipped it, and [output] is what the command printed, read off the screen.
     */
    data class Command(val step: AgentStep, val ran: Boolean, val output: List<String>) : AgentTurn

    /**
     * Internal settlement record for a tool call that was cancelled or interrupted before
     * completion (e.g. task stopped, replaced, or session ended). Serialized as a tool
     * result for the provider so the message history stays paired, without appearing as
     * a user-skipped command in the UI or MCP snapshot.
     */
    data class CancelledToolCall(
        val step: AgentStep,
        val stage: CancelStage,
        val output: List<String> = emptyList(),
        val reason: String? = null,
    ) : AgentTurn

    /** Lifecycle stage at which an unanswered tool call was cancelled. */
    enum class CancelStage {
        /** Cancelled before Enter was sent (thinking, awaiting confirmation, or mid-typing). */
        NotSubmitted,
        /** Cancelled while sending Enter; whether the shell started the command is uncertain. */
        SubmissionUncertain,
        /** Cancelled or disconnected after Enter was sent while waiting for completion. */
        Interrupted,
    }

    /**
     * Marks where earlier entries were compressed: requests from here on send "system prompt +
     * [summary] + the entries after this mark" instead of the whole history. The original
     * entries stay in the list for the person to read.
     */
    data class Compacted(val summary: String) : AgentTurn

    /** The conversation's model changed to [model] from the next request on; settings are untouched. */
    data class ModelSwitched(val model: String) : AgentTurn

    /** A failure shown inline in the conversation, e.g. a compaction request that did not work. */
    data class Failed(val failure: AiFailure) : AgentTurn
}

/**
 * One `run_command` call as the model made it: [id] ties the tool result back to it,
 * [name] is the tool's name (`run_command`), and [arguments] is the canonical JSON object
 * holding `command` and `purpose`.
 */
internal data class AiToolCall(val id: String, val name: String, val arguments: String)

/**
 * Token counts of the latest reply that carried a `usage` block. [contextTokens] is the
 * request-side plus reply-side total — what the conversation occupies after this reply —
 * computed per API format because the providers count cached tokens differently.
 */
internal data class AiUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val contextTokens: Int,
)

/** What a backend reports next to each [AgentReply]: entries it produced, usage, limits, model. */
internal data class AgentReplyMeta(
    /** Entries the backend wants appended — normally the finalized [AgentTurn.Ai] reply. */
    val entries: List<AgentTurn> = emptyList(),
    /** The reply's token usage, when the service reported one. */
    val usage: AiUsage? = null,
    /**
     * Tokens the conversation occupies after this reply, taken from the reply's usage
     * block; null when the reply reported none — nothing is estimated.
     */
    val contextUsedTokens: Int? = null,
    /** The model's context limit when known; null shows usage without a percentage. */
    val contextLimitTokens: Int? = null,
    /** The model this reply used — the conversation's own choice or the settings default. */
    val model: String? = null,
)

/** What the conversation is doing right now; [AiChatState.status] carries it to the UI. */
internal enum class AiChatStatus {
    /** Nothing in flight: waiting for the person, or no conversation yet. */
    Idle,

    /** A model request is in flight (the AI is thinking or writing). */
    Thinking,

    /** A `run_command` call waits for the person's confirmation decision. */
    AwaitingConfirmation,

    /**
     * The AI's command is being typed, running, or waiting for its end marker — the only
     * window in which the terminal page must keep input paused; between turns the person
     * can type as usual.
     */
    RunningCommand,

    /** A compaction request is in flight. */
    Compacting,
}

/**
 * The conversation as the UI sees it: every [AgentTurn] so far plus what the backend last
 * reported. [model] is null until the first reply names it; [contextUsedTokens] stays null
 * while no reply has reported usage; [contextLimitTokens] stays null for formats that
 * cannot report one and connections without a manual length.
 */
internal data class AiChatState(
    val entries: List<AgentTurn>,
    val status: AiChatStatus,
    val usage: AiUsage?,
    val contextUsedTokens: Int?,
    val contextLimitTokens: Int?,
    val model: String?,
)

/**
 * The compaction backend the agent calls for both manual and automatic compression. The app
 * layer supplies it (the same object as the chat backend), so [dev.zerotermux.ai.data.RealAi]
 * stays the only place that knows how to reach the service.
 */
internal fun interface AiChatOps {
    /**
     * Asks the model to write [entries] — always a prefix of the conversation — as a summary
     * the conversation can continue from. Implementations must not call tools.
     */
    suspend fun summarize(entries: List<AgentTurn>): AiSummary
}

/** The outcome of [AiChatOps.summarize]: the summary text, or the failure kind to show inline. */
internal sealed interface AiSummary {
    data class Done(val text: String) : AiSummary
    data class Failed(val failure: AiFailure) : AiSummary
}

/**
 * All `run_command` calls of the newest [AgentTurn.Ai] entry after the last [AgentTurn.Human]
 * that no later [AgentTurn.Command] or [AgentTurn.CancelledToolCall] has answered yet, in
 * their original order. Scoping to the current human turn prevents an abandoned batch from
 * crossing into a newer user task, and scoping to entries after that [AgentTurn.Ai] avoids
 * colliding with identical tool call IDs from earlier replies.
 */
internal fun unansweredToolCalls(entries: List<AgentTurn>): List<AiToolCall> {
    val lastHuman = entries.indexOfLast { it is AgentTurn.Human }
    val index = entries.indexOfLast { it is AgentTurn.Ai }
    if (index < 0 || index < lastHuman) return emptyList()
    val ai = entries[index] as AgentTurn.Ai
    if (ai.streaming || ai.toolCalls.isEmpty()) return emptyList()
    val answered = entries.subList(index + 1, entries.size)
        .mapNotNullTo(mutableSetOf()) { entry ->
            when (entry) {
                is AgentTurn.Command -> entry.step.toolCallId
                is AgentTurn.CancelledToolCall -> entry.step.toolCallId
                else -> null
            }
        }
    return ai.toolCalls.filter { it.id !in answered }
}

/**
 * The first `run_command` call of the newest [AgentTurn.Ai] entry in the current user turn
 * that no later [AgentTurn.Command] or [AgentTurn.CancelledToolCall] has answered yet —
 * the call a backend must run next without asking the model again.
 */
internal fun pendingToolCall(entries: List<AgentTurn>): AiToolCall? =
    unansweredToolCalls(entries).firstOrNull()

/** The model the newest [AgentTurn.ModelSwitched] entry chose, or null while none was picked. */
internal fun List<AgentTurn>.lastModelSwitch(): String? =
    lastOrNull { it is AgentTurn.ModelSwitched }?.let { (it as AgentTurn.ModelSwitched).model }
