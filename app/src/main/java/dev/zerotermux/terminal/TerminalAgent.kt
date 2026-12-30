package dev.zerotermux.terminal

import android.util.Log
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiChatOps
import dev.zerotermux.ai.AiChatState
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.ai.AiUsage
import dev.zerotermux.ai.SCRIPT_BEGIN_MARKER_PREFIX
import dev.zerotermux.ai.SCRIPT_CAP_MARKER_PREFIX
import dev.zerotermux.ai.SCRIPT_END_MARKER_PREFIX
import dev.zerotermux.ai.buildPosixScriptFrame
import dev.zerotermux.ai.lastModelSwitch
import dev.zerotermux.ai.requiresScriptSubmission
import dev.zerotermux.ai.unansweredToolCalls
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

internal sealed interface AgentState {
    data object Idle : AgentState
    /** Working out the next step ([step] null) or running [step]. */
    data class Working(val task: String, val step: AgentStep?) : AgentState
    data class Asking(val task: String, val step: AgentStep) : AgentState
    data class Finished(val summary: AgentText) : AgentState
    data class Failed(val failure: AiFailure) : AgentState
    data object Stopped : AgentState
    /** The session ended or its link dropped while the task ran; it did not finish. */
    data object Ended : AgentState
    /**
     * A program holds the terminal's foreground instead of a shell prompt, so the task
     * never started; only the startup probe reached it.
     */
    data object NotAtPrompt : AgentState
}

/**
 * Lets the AI chat inside one terminal session: it keeps the session's conversation as
 * [AgentTurn] entries — what the person asked, what the AI said and called, each command's
 * result — and asks the backend ([next], the app's `aiClient`) for the next reply with all of
 * it. A reply's `run_command` calls are confirmed under [AiApproval], typed and entered on the
 * session's transport, and their output read back off the screen becomes the tool result the
 * next request carries; the loop continues until the AI just talks (the turn ends) or the
 * person stops it. On a real session a command only counts as done once its own end marker
 * comes back on screen — there is no exit status on a terminal — and a session that ends or
 * drops its link stops the task at once instead of typing into the void. Before the first
 * step a probe command proves the session sits at a shell prompt; a program holding the
 * foreground ends the task as [AgentState.NotAtPrompt] rather than receiving the AI's
 * commands. While a command is being typed or run, the person's own input is paused; between
 * turns the terminal is theirs again. The conversation lives only here, in memory, and dies
 * with the session.
 *
 * [chatOps] is the compaction backend: when the reported context use reaches 95% of the
 * model's limit — or [requestCompaction] is called — the entries before a safe boundary are
 * summarized into a [AgentTurn.Compacted] marker and later requests send the summary plus
 * the entries after it. [switchModel] changes the model from the next request on by appending
 * a [AgentTurn.ModelSwitched] entry; the settings default stays untouched.
 */
@Stable
internal class TerminalAgent(
    private val scope: CoroutineScope,
    val transport: TerminalTransport,
    private val screenText: () -> String,
    /**
     * False once the session cannot take the AI's input any more: its process exited, or — for
     * a session behind a connection like SSH — the link dropped. The workspace combines the
     * transport's own exit status with the app's link state.
     */
    private val sessionAlive: () -> Boolean,
    /** The compaction backend; null disables both manual and automatic compression. */
    private val chatOps: AiChatOps? = null,
    private val typingDelayMs: Long = AI_TYPING_MS,
    private val pollDelayMs: Long = OUTPUT_POLL_MS,
    private val watchDelayMs: Long = SESSION_WATCH_MS,
    private val stepTimeoutMs: Long = STEP_TIMEOUT_MS,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) {
    var state by mutableStateOf<AgentState>(AgentState.Idle)
        private set
    private val stateLock = Any()
    private val transportMutex = Mutex()
    private var activeTask: TaskHandle? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private var stepStage = StepStage.Idle
    /** A superseded or stopped task left terminal input that still needs ^C before the next task types. */
    private var interruptPending = false
    private var stepSeq = 0
    private var probeSeq = 0
    private var capSeq = 0
    private val markerToken = System.nanoTime().toString(36)
    private var verifiedCapability: ShellScriptCapability? = null

    private enum class ShellScriptCapability {
        PosixEval,
        Incompatible,
    }

    private enum class CapabilityProbe {
        PosixEval,
        Incompatible,
        WriteTimedOut,
        Gone,
        Superseded,
    }

    private class TaskHandle {
        @Volatile
        var job: Job? = null
    }

    private enum class StepStage {
        Idle,
        Typing,
        Submitting,
        Running,
    }

    private sealed interface StepOutcome {
        data class Completed(val output: List<String>) : StepOutcome
        data class Aborted(
            val stage: AgentTurn.CancelStage,
            val reason: String,
            val output: List<String> = emptyList(),
        ) : StepOutcome
        data object Disconnected : StepOutcome
        data object Superseded : StepOutcome
    }

    /**
     * The conversation, in order. Written only from the agent's own coroutine — [start]'s job
     * or a compaction it launched — so the backend can read it as an immutable [List] while
     * [next] is suspended; a copy-on-write list keeps a late mutation from corrupting a read.
     */
    private val entries = CopyOnWriteArrayList<AgentTurn>()

    /** The conversation as the UI sees it: entries, live status and the last reported usage. */
    private val chat = MutableStateFlow(
        AiChatState(emptyList(), AiChatStatus.Idle, null, null, null, null),
    )
    val chatState: StateFlow<AiChatState> = chat.asStateFlow()

    private var chatStatus = AiChatStatus.Idle
    private var lastUsage: AiUsage? = null
    private var lastContextUsed: Int? = null
    private var lastContextLimit: Int? = null
    private var replyModel: String? = null
    /** The command whose `run_command` call is being confirmed or executed; its result is owed. */
    private var pendingStep: AgentStep? = null
    /** Set when a compaction should run before the next request — by hand or at 95% of the limit. */
    @Volatile
    private var compactRequested = false
    /** The usage level the last compaction attempt saw; suppresses re-flagging without progress. */
    private var compactedAtTokens: Int? = null

    val active: Boolean get() = state is AgentState.Working || state is AgentState.Asking

    private fun isOwnerLocked(handle: TaskHandle): Boolean =
        activeTask === handle && handle.job?.isActive != false

    /**
     * Starts a task. [next] is asked for each turn with the conversation so far; [approval]
     * decides which commands wait for the person. The task becomes the newest
     * [AgentTurn.Human] entry — the conversation continues across tasks in the same session.
     */
    fun start(
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        val handle = TaskHandle()
        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            val watcher = launch { watchSession(handle, self) }
            try {
                if (!flushPendingInterrupt(handle)) {
                    synchronized(stateLock) {
                        if (!isOwnerLocked(handle)) return@launch
                        if (!sessionAlive()) {
                            endFromSessionLossLocked()
                        } else {
                            settlePendingBatchLocked(null)
                            state = AgentState.NotAtPrompt
                            chatStatus = AiChatStatus.Idle
                            activeTask = null
                            publishChat()
                        }
                    }
                    return@launch
                }
                run(handle, task, next, approval)
            } finally {
                watcher.cancel()
            }
        }
        // Register the new task handle before scheduling the coroutine so even immediate
        // dispatchers (Main.immediate / Unconfined) see it as the active owner.
        synchronized(stateLock) {
            val prev = activeTask
            if (prev != null) {
                cancelActiveLocked(AgentState.Working(task, null))
            } else {
                settlePendingBatchLocked(null)
            }
            handle.job = newJob
            activeTask = handle
            state = AgentState.Working(task, null)
            chatStatus = AiChatStatus.Thinking
            publishChat()
        }
        newJob.start()
    }

    private suspend fun run(
        handle: TaskHandle,
        task: String,
        next: suspend (task: String, history: List<AgentTurn>) -> AgentReply,
        approval: AiApproval,
    ) {
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return
            settlePendingBatchLocked(null)
            verifiedCapability = null
            state = AgentState.Working(task, null)
            chatStatus = AiChatStatus.Thinking
            entries += AgentTurn.Human(task)
            publishChat()
        }
        when (probePrompt(handle)) {
            PromptProbe.AtPrompt -> Unit
            PromptProbe.Busy -> {
                synchronized(stateLock) {
                    if (!isOwnerLocked(handle)) return
                    state = AgentState.NotAtPrompt
                    chatStatus = AiChatStatus.Idle
                    activeTask = null
                    publishChat()
                }
                return
            }
            PromptProbe.Gone -> {
                synchronized(stateLock) {
                    if (!isOwnerLocked(handle)) return
                    state = AgentState.Ended
                    chatStatus = AiChatStatus.Idle
                    activeTask = null
                    publishChat()
                }
                return
            }
            PromptProbe.Superseded -> return
        }
        while (true) {
            if (sessionEnded(handle)) return
            val shouldCompact = synchronized(stateLock) {
                if (!isOwnerLocked(handle)) return
                val requested = compactRequested
                compactRequested = false
                if (requested) {
                    state = AgentState.Working(task, null)
                }
                requested
            }
            if (shouldCompact) {
                compactEntries(handle)
            }
            val historySnapshot = synchronized(stateLock) {
                if (!isOwnerLocked(handle)) return
                state = AgentState.Working(task, null)
                chatStatus = AiChatStatus.Thinking
                publishChat()
                entries.toList()
            }
            // A backend bug must not leave the bar spinning forever; only cancellation escapes.
            val reply = try {
                next(task, historySnapshot)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("TerminalAgent", "ai backend request failed", e)
                AgentReply.Failed(AiFailure.Unexpected)
            }
            val stepToConfirm: AgentStep?
            val answerDeferred: CompletableDeferred<Boolean>?
            synchronized(stateLock) {
                if (!isOwnerLocked(handle)) return
                reply.meta.entries.forEach { entries += it }
                mergeMeta(reply.meta)
                publishChat()
                when (reply) {
                    is AgentReply.Finished -> {
                        chatStatus = AiChatStatus.Idle
                        state = AgentState.Finished(reply.summary)
                        activeTask = null
                        publishChat()
                        return
                    }
                    is AgentReply.Failed -> {
                        settlePendingBatchLocked(null)
                        chatStatus = AiChatStatus.Idle
                        state = AgentState.Failed(reply.failure)
                        activeTask = null
                        publishChat()
                        return
                    }
                    is AgentReply.Run -> {
                        if (!sessionAlive()) {
                            endFromSessionLossLocked()
                            return
                        }
                        val step = reply.step
                        pendingStep = step
                        stepToConfirm = step
                        if (approval.needsConfirmation(step.command)) {
                            // Publish decision before AwaitingConfirmation so an immediate answer() cannot be lost.
                            val answer = CompletableDeferred<Boolean>().also { decision = it }
                            answerDeferred = answer
                            state = AgentState.Asking(task, step)
                            chatStatus = AiChatStatus.AwaitingConfirmation
                            publishChat()
                        } else {
                            answerDeferred = null
                            state = AgentState.Working(task, step)
                            chatStatus = AiChatStatus.RunningCommand
                            publishChat()
                        }
                    }
                }
            }
            val step = stepToConfirm ?: continue
            if (answerDeferred != null) {
                val run = answerDeferred.await()
                synchronized(stateLock) {
                    if (!isOwnerLocked(handle) || pendingStep !== step) return
                    decision = null
                    if (!run) {
                        entries += AgentTurn.Command(step, ran = false, output = emptyList())
                        pendingStep = null
                        publishChat()
                        return@synchronized
                    }
                    if (!sessionAlive()) {
                        endFromSessionLossLocked()
                        return
                    }
                    state = AgentState.Working(task, step)
                    chatStatus = AiChatStatus.RunningCommand
                    publishChat()
                }
                if (!run) continue
            }
            when (val outcome = runStep(handle, step)) {
                StepOutcome.Superseded -> return
                StepOutcome.Disconnected -> {
                    synchronized(stateLock) {
                        if (!isOwnerLocked(handle)) return
                        endFromSessionLossLocked()
                    }
                    return
                }
                is StepOutcome.Aborted -> {
                    synchronized(stateLock) {
                        if (!isOwnerLocked(handle)) return
                        stepStage = StepStage.Idle
                        if (!sessionAlive()) {
                            endFromSessionLossLocked()
                        } else {
                            settlePendingBatchLocked(
                                outcome.stage,
                                activeReason = outcome.reason,
                                activeOutput = outcome.output,
                            )
                            state = AgentState.Failed(AiFailure.Rejected)
                            activeTask = null
                            settleChat()
                        }
                    }
                    return
                }
                is StepOutcome.Completed -> {
                    synchronized(stateLock) {
                        if (!isOwnerLocked(handle) || pendingStep !== step) return
                        stepStage = StepStage.Idle
                        entries += AgentTurn.Command(step, ran = true, output = outcome.output)
                        pendingStep = null
                        publishChat()
                    }
                }
            }
        }
    }

    /**
     * Folds a reply's token accounting into the chat state and flags auto-compaction once the
     * reported use reaches 95% of the known limit. [AgentReplyMeta] fields are null when the
     * reply carried nothing new, so the last known values carry over — including across the
     * fast-path replies that answer a pending tool call without a new request.
     */
    private fun mergeMeta(meta: AgentReplyMeta) {
        meta.usage?.let { lastUsage = it }
        meta.contextUsedTokens?.let { lastContextUsed = it }
        meta.contextLimitTokens?.let { lastContextLimit = it }
        meta.model?.let { replyModel = it }
        val used = lastContextUsed
        val limit = lastContextLimit
        if (used != null && limit != null && limit > 0 &&
            used * COMPACT_AT_DENOMINATOR >= limit * COMPACT_AT_NUMERATOR && used != compactedAtTokens
        ) {
            compactRequested = true
        }
    }

    /**
     * Compresses the conversation: [chatOps] summarizes the entries before the newest safe
     * boundary and a [AgentTurn.Compacted] marker is inserted there, so later requests send
     * "system prompt + summary + the entries after the mark". A failed summary lands as an
     * inline [AgentTurn.Failed] entry instead — the conversation itself is untouched.
     */
    private suspend fun compactEntries(handle: TaskHandle) {
        val ops = chatOps
        val prepared: Pair<List<AgentTurn>, Int>? = synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return
            val s = if (ops != null) compactionSplit(entries) else null
            if (ops == null || s == null) {
                chatStatus = AiChatStatus.Idle
                publishChat()
                null
            } else {
                val snapshot = entries.subList(0, s).toList()
                chatStatus = AiChatStatus.Compacting
                publishChat()
                snapshot to s
            }
        }
        if (ops == null || prepared == null) return
        val (snapshot, split) = prepared
        val summary = ops.summarize(snapshot)
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return
            when (summary) {
                is AiSummary.Done -> {
                    val safeSplit = minOf(split, entries.size)
                    entries.add(safeSplit, AgentTurn.Compacted(summary.text))
                }
                is AiSummary.Failed -> entries += AgentTurn.Failed(summary.failure)
            }
            compactedAtTokens = lastContextUsed
            chatStatus = AiChatStatus.Idle
            publishChat()
        }
    }

    /**
     * Where the conversation may be cut for compaction: before a [AgentTurn.Human] or
     * [AgentTurn.Ai] entry — never inside a reply's command group, whose tool calls and
     * results must stay together — leaving at least [MIN_LIVE_ENTRIES] entries live and at
     * least [MIN_PREFIX_ENTRIES] to summarize. The newest such boundary wins, so compaction
     * always covers as much of the past as the recency window allows.
     */
    private fun compactionSplit(entries: List<AgentTurn>): Int? {
        val lastCompacted = entries.indexOfLast { it is AgentTurn.Compacted }
        var best = -1
        entries.forEachIndexed { index, entry ->
            if (index <= lastCompacted || entries.size - index < MIN_LIVE_ENTRIES) return@forEachIndexed
            if (entry is AgentTurn.Human || entry is AgentTurn.Ai) best = index
        }
        return best.takeIf { it >= MIN_PREFIX_ENTRIES }
    }

    /**
     * Asks the assistant to compress the conversation. While a task runs the request is
     * honored before the next model request; while idle a standalone pass summarizes the
     * entries as they are. Without a compaction backend it does nothing.
     */
    /**
     * Whether [requestCompaction] would compress anything now: there is a backend for it and
     * the conversation is long enough past its last mark to leave the recency window live.
     * The interface offers compaction only while this holds.
     */
    val canCompact: Boolean get() = chatOps != null && compactionSplit(entries) != null

    fun requestCompaction() {
        if (chatOps == null) return
        val handle = TaskHandle()
        val compactionJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                compactEntries(handle)
            } finally {
                synchronized(stateLock) {
                    if (activeTask === handle) {
                        activeTask = null
                        chatStatus = AiChatStatus.Idle
                        publishChat()
                    }
                }
            }
        }
        synchronized(stateLock) {
            if (active) {
                compactRequested = true
                return
            }
            activeTask?.job?.cancel()
            handle.job = compactionJob
            activeTask = handle
        }
        compactionJob.start()
    }

    /**
     * Switches the conversation's model from the next request on — per session, the settings
     * default is untouched. The newest [AgentTurn.ModelSwitched] entry is what the backend
     * reads; choosing the current model again records nothing.
     */
    fun switchModel(model: String) {
        if (model.isBlank() || entries.lastModelSwitch() == model) return
        entries += AgentTurn.ModelSwitched(model)
        publishChat()
    }

    /**
     * Settles every unanswered tool call in the current user turn's latest AI reply so the
     * protocol history stays paired. [activeCancelStage] describes the real lifecycle stage
     * of [pendingStep] when cancelled or disconnected; any remaining calls never ran.
     * Existing [AgentTurn.Command] and [AgentTurn.CancelledToolCall] entries are untouched.
     */
    private fun settlePendingBatchLocked(
        activeCancelStage: AgentTurn.CancelStage?,
        activeReason: String? = null,
        activeOutput: List<String> = emptyList(),
    ) {
        val pending = unansweredToolCalls(entries)
        if (pending.isEmpty()) {
            pendingStep = null
            return
        }
        val activeStep = pendingStep
        for (call in pending) {
            val isActiveStep = activeStep != null && call.id == activeStep.toolCallId
            val stage = if (isActiveStep && activeCancelStage != null) {
                activeCancelStage
            } else {
                AgentTurn.CancelStage.NotSubmitted
            }
            val step = if (isActiveStep) activeStep!! else stepSummaryFromCall(call)
            val output = if (isActiveStep) activeOutput else emptyList()
            val reason = if (isActiveStep) activeReason else null
            entries += AgentTurn.CancelledToolCall(
                step = step,
                stage = stage,
                output = output,
                reason = reason,
            )
        }
        pendingStep = null
    }

    private fun cancelStageForStepLocked(): AgentTurn.CancelStage = when (stepStage) {
        StepStage.Idle, StepStage.Typing -> AgentTurn.CancelStage.NotSubmitted
        StepStage.Submitting -> AgentTurn.CancelStage.SubmissionUncertain
        StepStage.Running -> AgentTurn.CancelStage.Interrupted
    }

    private fun endFromSessionLossLocked() {
        val stage = cancelStageForStepLocked()
        interruptPending = false
        stepStage = StepStage.Idle
        activeTask = null
        settlePendingBatchLocked(stage)
        state = AgentState.Ended
        settleChat()
    }

    private fun stepSummaryFromCall(call: AiToolCall): AgentStep {
        val args = try {
            JSONObject(call.arguments)
        } catch (_: JSONException) {
            null
        }
        val command = (args?.opt("command") as? String).orEmpty()
        val purpose = (args?.opt("purpose") as? String).orEmpty()
        return AgentStep(
            command = command,
            purpose = AgentText.Literal(purpose.ifBlank { command }),
            toolCallId = call.id,
        )
    }

    private fun publishChat() {
        chat.value = AiChatState(
            entries = entries.filterNot { it is AgentTurn.CancelledToolCall },
            status = chatStatus,
            usage = lastUsage,
            contextUsedTokens = lastContextUsed,
            contextLimitTokens = lastContextLimit,
            model = entries.lastModelSwitch() ?: replyModel,
        )
    }

    /**
     * Types and enters one command (or submits one verified multi-line script as a single
     * encoded input unit) and reads its output back off the screen.
     */
    private suspend fun runStep(handle: TaskHandle, step: AgentStep): StepOutcome {
        if (requiresScriptSubmission(step.command)) {
            return runScriptStep(handle, step)
        }
        if ('\r' in step.command) {
            return StepOutcome.Aborted(AgentTurn.CancelStage.NotSubmitted, FORBIDDEN_CR_OUTPUT)
        }
        val marker = newEndMarker()
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return StepOutcome.Superseded
            stepStage = StepStage.Typing
        }
        if (!typeForAi(handle, step.command)) {
            return synchronized(stateLock) { stepFailureOnWriteLocked(handle) }
        }
        val before = screenText()
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return StepOutcome.Superseded
            stepStage = StepStage.Submitting
        }
        if (!writeOrTimeout(handle, "\r".toByteArray(StandardCharsets.UTF_8))) {
            return synchronized(stateLock) { stepFailureOnWriteLocked(handle) }
        }
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return StepOutcome.Superseded
            stepStage = StepStage.Running
        }
        if (!typeForAi(handle, "echo ${marker}\$?")) {
            return synchronized(stateLock) { stepFailureOnWriteLocked(handle) }
        }
        if (!writeOrTimeout(handle, "\r".toByteArray(StandardCharsets.UTF_8))) {
            return synchronized(stateLock) { stepFailureOnWriteLocked(handle) }
        }
        val output = awaitStepOutput(handle, before, step.command, marker)
        return when {
            !synchronized(stateLock) { isOwnerLocked(handle) } -> StepOutcome.Superseded
            output == null -> StepOutcome.Disconnected
            else -> StepOutcome.Completed(output)
        }
    }

    /**
     * Verifies that the current interactive shell supports POSIX `printf '%b'`, `command eval`,
     * and in-shell state/exit-code preservation, encodes [step.command] into a single bounded
     * input unit with split begin/end markers (so echo never matches the markers and stdin cannot
     * swallow the end marker), and submits it in a single [transport.write].
     */
    private suspend fun runScriptStep(handle: TaskHandle, step: AgentStep): StepOutcome {
        val seq = ++stepSeq
        val suffix = "${seq}_${markerToken}_"
        val beginMarker = "$SCRIPT_BEGIN_MARKER_PREFIX$suffix"
        val endMarker = "$SCRIPT_END_MARKER_PREFIX$suffix"
        val payload = buildPosixScriptFrame(step.command, suffix)
            ?: return StepOutcome.Aborted(AgentTurn.CancelStage.NotSubmitted, SCRIPT_TOO_LONG_OUTPUT)

        when (ensureScriptCapability(handle)) {
            CapabilityProbe.PosixEval -> Unit
            CapabilityProbe.Incompatible ->
                return StepOutcome.Aborted(AgentTurn.CancelStage.NotSubmitted, UNSUPPORTED_SCRIPT_OUTPUT)
            CapabilityProbe.WriteTimedOut ->
                return StepOutcome.Aborted(AgentTurn.CancelStage.NotSubmitted, WRITE_TIMED_OUT_OUTPUT)
            CapabilityProbe.Gone -> return StepOutcome.Disconnected
            CapabilityProbe.Superseded -> return StepOutcome.Superseded
        }

        val before = screenText()
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return StepOutcome.Superseded
            stepStage = StepStage.Submitting
        }
        if (!writeOrTimeout(handle, payload)) {
            return synchronized(stateLock) { stepFailureOnWriteLocked(handle) }
        }
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return StepOutcome.Superseded
            stepStage = StepStage.Running
        }
        return awaitScriptOutput(handle, before, beginMarker, endMarker)
    }

    private fun stepFailureOnWriteLocked(handle: TaskHandle): StepOutcome {
        if (!isOwnerLocked(handle)) return StepOutcome.Superseded
        if (!sessionAlive()) return StepOutcome.Disconnected
        if (stepStage != StepStage.Idle) {
            interruptPending = true
        }
        return StepOutcome.Aborted(cancelStageForStepLocked(), WRITE_TIMED_OUT_OUTPUT)
    }

    private suspend fun ensureScriptCapability(handle: TaskHandle): CapabilityProbe {
        verifiedCapability?.let { cached ->
            return if (cached == ShellScriptCapability.PosixEval) {
                CapabilityProbe.PosixEval
            } else {
                CapabilityProbe.Incompatible
            }
        }
        if (!sessionAlive()) return CapabilityProbe.Gone
        val capId = "${++capSeq}_${markerToken}_"
        val capVar = "__zt_v_$capId"
        val probe = "$capVar=0; command eval \"\$(printf '%b' '$capVar=42\\n')\" && " +
            "printf '%s%s:%s:%s\\n' '$SCRIPT_CAP_MARKER_PREFIX' '$capId' \"\$$capVar\" \"\$?\"; " +
            "unset -v $capVar\r"
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return CapabilityProbe.Superseded
            stepStage = StepStage.Submitting
        }
        if (!writeOrTimeout(handle, probe.toByteArray(StandardCharsets.UTF_8))) {
            return synchronized(stateLock) {
                if (!isOwnerLocked(handle)) return@synchronized CapabilityProbe.Superseded
                stepStage = StepStage.Idle
                if (!sessionAlive()) {
                    CapabilityProbe.Gone
                } else {
                    interruptPending = true
                    CapabilityProbe.WriteTimedOut
                }
            }
        }
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return CapabilityProbe.Superseded
            stepStage = StepStage.Running
        }
        val pattern = Regex("${Regex.escape("$SCRIPT_CAP_MARKER_PREFIX$capId")}:42:0")
        val deadline = System.nanoTime() + probeTimeoutMs * NANOS_PER_MS
        var detected: ShellScriptCapability? = null
        while (true) {
            if (!synchronized(stateLock) { isOwnerLocked(handle) }) return CapabilityProbe.Superseded
            if (!sessionAlive()) {
                synchronized(stateLock) { if (isOwnerLocked(handle)) stepStage = StepStage.Idle }
                return CapabilityProbe.Gone
            }
            if (pattern.containsMatchIn(screenText())) {
                detected = ShellScriptCapability.PosixEval
                break
            }
            if (System.nanoTime() >= deadline) {
                // Incompatible shell (e.g. fish/csh) or unresponsive prompt; interrupt line.
                if (!writeOrTimeout(handle, byteArrayOf(0x03))) {
                    return synchronized(stateLock) {
                        if (!isOwnerLocked(handle)) return@synchronized CapabilityProbe.Superseded
                        stepStage = StepStage.Idle
                        if (!sessionAlive()) {
                            CapabilityProbe.Gone
                        } else {
                            interruptPending = true
                            CapabilityProbe.WriteTimedOut
                        }
                    }
                }
                delay(INTERRUPT_SETTLE_MS)
                if (!sessionAlive()) {
                    synchronized(stateLock) { if (isOwnerLocked(handle)) stepStage = StepStage.Idle }
                    return CapabilityProbe.Gone
                }
                detected = ShellScriptCapability.Incompatible
                break
            }
            delay(pollDelayMs)
        }
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return CapabilityProbe.Superseded
            stepStage = StepStage.Idle
            verifiedCapability = detected
        }
        return if (detected == ShellScriptCapability.PosixEval) {
            CapabilityProbe.PosixEval
        } else {
            CapabilityProbe.Incompatible
        }
    }

    private suspend fun awaitScriptOutput(
        handle: TaskHandle,
        before: String,
        beginMarker: String,
        endMarker: String,
    ): StepOutcome {
        val done = endMarkerPattern(endMarker)
        val deadline = System.nanoTime() + stepTimeoutMs * NANOS_PER_MS
        while (true) {
            if (!synchronized(stateLock) { isOwnerLocked(handle) }) return StepOutcome.Superseded
            if (!sessionAlive()) return StepOutcome.Disconnected
            val text = screenText()
            if (done.containsMatchIn(text)) {
                return StepOutcome.Completed(agentScriptOutputLines(before, text, beginMarker, endMarker))
            }
            if (System.nanoTime() >= deadline) {
                val interrupted = writeOrTimeout(handle, byteArrayOf(0x03))
                if (!interrupted) {
                    val after = screenText()
                    return synchronized(stateLock) {
                        if (!isOwnerLocked(handle)) return@synchronized StepOutcome.Superseded
                        if (!sessionAlive()) return@synchronized StepOutcome.Disconnected
                        interruptPending = true
                        StepOutcome.Aborted(
                            AgentTurn.CancelStage.Interrupted,
                            TIMED_OUT_OUTPUT,
                            agentScriptOutputLines(before, after, beginMarker, endMarker),
                        )
                    }
                }
                delay(INTERRUPT_SETTLE_MS)
                if (!synchronized(stateLock) { isOwnerLocked(handle) }) return StepOutcome.Superseded
                if (!sessionAlive()) return StepOutcome.Disconnected
                val after = screenText()
                return StepOutcome.Aborted(
                    AgentTurn.CancelStage.Interrupted,
                    TIMED_OUT_OUTPUT,
                    agentScriptOutputLines(before, after, beginMarker, endMarker),
                )
            }
            delay(pollDelayMs)
        }
    }


    private suspend fun awaitStepOutput(
        handle: TaskHandle,
        before: String,
        command: String,
        marker: String,
    ): List<String>? {
        val done = endMarkerPattern(marker)
        val deadline = System.nanoTime() + stepTimeoutMs * NANOS_PER_MS
        while (true) {
            if (!synchronized(stateLock) { isOwnerLocked(handle) }) return null
            if (!sessionAlive()) return null
            val text = screenText()
            if (done.containsMatchIn(text)) {
                return agentStepOutputLines(before, text, command, marker)
            }
            if (System.nanoTime() >= deadline) {
                if (!writeOrTimeout(handle, byteArrayOf(0x03))) {
                    val after = screenText()
                    return synchronized(stateLock) {
                        if (!isOwnerLocked(handle)) return@synchronized null
                        if (!sessionAlive()) return@synchronized null
                        interruptPending = true
                        agentStepOutputLines(before, after, command, marker) + TIMED_OUT_OUTPUT
                    }
                }
                delay(INTERRUPT_SETTLE_MS)
                val after = screenText()
                return agentStepOutputLines(before, after, command, marker) + TIMED_OUT_OUTPUT
            }
            delay(pollDelayMs)
        }
    }

    private suspend fun probePrompt(handle: TaskHandle): PromptProbe {
        if (!sessionAlive()) return PromptProbe.Gone
        val marker = newProbeMarker()
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return PromptProbe.Superseded
            stepStage = StepStage.Typing
        }
        if (!typeForAi(handle, "echo $marker\$?")) {
            return synchronized(stateLock) {
                if (!isOwnerLocked(handle)) return@synchronized PromptProbe.Superseded
                stepStage = StepStage.Idle
                if (!sessionAlive()) PromptProbe.Gone else {
                    interruptPending = true
                    PromptProbe.Busy
                }
            }
        }
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return PromptProbe.Superseded
            stepStage = StepStage.Submitting
        }
        if (!writeOrTimeout(handle, "\r".toByteArray(StandardCharsets.UTF_8))) {
            return synchronized(stateLock) {
                if (!isOwnerLocked(handle)) return@synchronized PromptProbe.Superseded
                stepStage = StepStage.Idle
                if (!sessionAlive()) PromptProbe.Gone else {
                    interruptPending = true
                    PromptProbe.Busy
                }
            }
        }
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return PromptProbe.Superseded
            stepStage = StepStage.Running
        }
        val answered = awaitProbeMarker(handle, marker)
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return PromptProbe.Superseded
            stepStage = StepStage.Idle
        }
        return when {
            answered -> PromptProbe.AtPrompt
            sessionAlive() -> PromptProbe.Busy
            else -> PromptProbe.Gone
        }
    }

    private suspend fun awaitProbeMarker(handle: TaskHandle, marker: String): Boolean {
        val done = endMarkerPattern(marker)
        val deadline = System.nanoTime() + probeTimeoutMs * NANOS_PER_MS
        while (true) {
            if (!synchronized(stateLock) { isOwnerLocked(handle) }) return false
            if (!sessionAlive()) return false
            if (done.containsMatchIn(screenText())) return true
            if (System.nanoTime() >= deadline) return false
            delay(pollDelayMs)
        }
    }

    /** Unique per probe like an end marker, under its own prefix and counter. */
    private fun newProbeMarker(): String = "__ZT_AI_PROBE_${++probeSeq}_${markerToken}_"

    /** Unique per step, so a marker still in the scrollback can never pass for this step's. */
    private fun newEndMarker(): String = "__ZT_AI_END_${++stepSeq}_${markerToken}_"

    /** The marker as printed — followed by the exit status digits, unlike the typed `$?`. */
    private fun endMarkerPattern(marker: String): Regex =
        Regex("(" + Regex.escape(marker) + ")(\\d+)")

    /** The AI types a command the way a person would, so its work is visible on the line. */
    private suspend fun typeForAi(handle: TaskHandle, command: String): Boolean {
        var i = 0
        while (i < command.length) {
            val cp = command.codePointAt(i)
            val bytes = String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8)
            if (!writeOrTimeout(handle, bytes)) return false
            delay(typingDelayMs)
            i += Character.charCount(cp)
        }
        return true
    }

    private suspend fun writeOrTimeout(handle: TaskHandle, bytes: ByteArray): Boolean =
        transportMutex.withLock {
            if (!synchronized(stateLock) { isOwnerLocked(handle) } || !sessionAlive()) {
                return@withLock false
            }
            withTimeoutOrNull(writeTimeoutMs) { transport.write(bytes) } != null
        }

    /**
     * Sends the deferred `^C` before a task probes or types. Returns true only when no
     * interrupt remains pending; if the `^C` write times out while the session is still
     * alive, [interruptPending] stays set and the caller must not send probe or tool input.
     */
    private suspend fun flushPendingInterrupt(handle: TaskHandle? = null): Boolean {
        return transportMutex.withLock {
            val pending = synchronized(stateLock) {
                if (handle != null && !isOwnerLocked(handle)) return@withLock false
                if (handle == null && activeTask != null) return@withLock false
                interruptPending
            }
            if (!pending) return@withLock true
            if (!sessionAlive()) {
                synchronized(stateLock) {
                    if (handle == null || isOwnerLocked(handle)) {
                        interruptPending = false
                    }
                }
                return@withLock false
            }
            val written = withTimeoutOrNull(writeTimeoutMs) {
                transport.write(byteArrayOf(0x03))
                true
            } ?: false
            if (written) {
                synchronized(stateLock) {
                    if (handle != null && !isOwnerLocked(handle)) return@withLock false
                    if (handle == null && activeTask != null) return@withLock false
                    interruptPending = false
                }
                return@withLock true
            }
            return@withLock false
        }
    }

    private suspend fun watchSession(owner: TaskHandle, ownerJob: Job) {
        while (true) {
            delay(watchDelayMs)
            if (!sessionAlive() && active && ownerJob.isActive) {
                endSession(owner)
                return
            }
        }
    }

    /** Marks the task as ended by the session and reports whether it can run no more commands. */
    private fun sessionEnded(handle: TaskHandle): Boolean {
        if (sessionAlive()) return false
        synchronized(stateLock) {
            if (!isOwnerLocked(handle)) return true
            endFromSessionLossLocked()
        }
        return true
    }

    /** Nothing is in flight once a task ends, however it ended: the chat bar shows plain entries. */
    private fun settleChat() {
        chatStatus = AiChatStatus.Idle
        publishChat()
    }

    /** The person's answer to [AgentState.Asking]: run the command, or skip it and let the AI go on. */
    fun answer(run: Boolean) {
        decision?.complete(run)
    }

    /** A lost or replaced session ends the task without sending any more input. */
    fun endSession() = endSession(null)

    private fun endSession(owner: TaskHandle?) {
        synchronized(stateLock) {
            if (owner != null && activeTask !== owner) return
            cancelActiveLocked(AgentState.Ended)
        }
    }

    /** Stops only while the AI is operating; a finished or idle agent keeps its state. */
    fun stop() {
        val sendCtrlC = synchronized(stateLock) { cancelActiveLocked(AgentState.Stopped) }
        if (sendCtrlC) scope.launch { flushPendingInterrupt() }
    }

    /** Switching the assistant off ends the task without a "stopped" mark; the line returns to the person. */
    fun stopQuietly() {
        val sendCtrlC = synchronized(stateLock) { cancelActiveLocked(AgentState.Idle) }
        if (sendCtrlC) scope.launch { flushPendingInterrupt() }
    }

    private fun cancelActiveLocked(nextState: AgentState): Boolean {
        if (!active && activeTask == null) return false
        val hasInput = stepStage != StepStage.Idle
        val alive = sessionAlive()
        val sendCtrlC = alive && (hasInput || interruptPending)
        if (sendCtrlC) {
            interruptPending = true
        } else if (!alive) {
            interruptPending = false
        }
        val cancelStage = cancelStageForStepLocked()
        val prevJob = activeTask?.job
        activeTask = null
        prevJob?.cancel()
        decision = null
        stepStage = StepStage.Idle
        settlePendingBatchLocked(cancelStage)
        state = nextState
        settleChat()
        return sendCtrlC
    }

    /** Closes the finished or stopped bar. */
    fun dismiss() {
        synchronized(stateLock) {
            state = AgentState.Idle
            settleChat()
        }
    }

    /** What the startup probe found on the session. */
    private enum class PromptProbe { AtPrompt, Busy, Gone, Superseded }

    private companion object {
        const val TAG = "TerminalAgent"
        const val AI_TYPING_MS = 18L
        const val OUTPUT_POLL_MS = 250L
        const val SESSION_WATCH_MS = 400L
        /** One command gets this long to print its end marker before the AI interrupts it. */
        const val STEP_TIMEOUT_MS = 300_000L
        /** The startup probe's wait for the shell's marker; a program holding the foreground never answers. */
        const val PROBE_TIMEOUT_MS = 3_000L
        /** How long to wait for the shell to show ^C and a fresh prompt after interrupting. */
        const val INTERRUPT_SETTLE_MS = 400L
        /** One write into the session; a channel this quiet is dead for interactive purposes. */
        const val WRITE_TIMEOUT_MS = 10_000L
        const val NANOS_PER_MS = 1_000_000L
        /** Auto-compaction fires once reported use reaches this share of the model's limit. */
        const val COMPACT_AT_NUMERATOR = 19
        const val COMPACT_AT_DENOMINATOR = 20
        /** Entries kept live after a compaction boundary; the rest become the summary. */
        const val MIN_LIVE_ENTRIES = 6
        /** Fewer summarized entries than this is not worth a request. */
        const val MIN_PREFIX_ENTRIES = 2
        /** Appended to a step's output when its command was interrupted for never finishing. */
        const val TIMED_OUT_OUTPUT = "[interrupted: the command did not finish in time]"
        const val UNSUPPORTED_SCRIPT_OUTPUT =
            "[not executed: the current terminal shell does not support verified POSIX multi-line script execution]"
        const val SCRIPT_TOO_LONG_OUTPUT =
            "[not executed: the encoded multi-line script exceeds the safe PTY submission length]"
        const val FORBIDDEN_CR_OUTPUT =
            "[not executed: bare carriage return is not allowed in terminal input]"
        const val WRITE_TIMED_OUT_OUTPUT =
            "[interrupted: terminal input write timed out]"
    }
}

/**
 * The lines a just-entered command added to the screen, for the next request: everything after
 * the line the command echoed on. When that line cannot be found — a cleared screen, the
 * alternate screen — the lines the text gained stand in, and a command that changed nothing
 * reports no output. With [endMarker], the marker line becomes the step's exit status and a
 * wrapped piece of the typed `echo <marker>$?` line drops out — including its first row,
 * which still carries "echo " plus a marker prefix. Capped so one step cannot flood the request.
 */
internal fun agentStepOutputLines(
    before: String,
    after: String,
    command: String,
    endMarker: String? = null,
): List<String> {
    val lines = after.lines()
    // The echoed command line anchors the cut: the last non-blank line before Enter must end the
    // command, so its tail identifies it even when the echo was still arriving at the snapshot.
    val tail = command.takeLast(ECHO_TAIL_CHARS)
    val anchor = before.lines().lastOrNull { it.isNotBlank() && (tail.isEmpty() || it.contains(tail)) }
    val echo = when {
        anchor != null -> lines.indexOfLast { it == anchor }
        tail.length >= MIN_SEARCH_CHARS -> lines.indexOfLast { it.contains(tail) }
        else -> -1
    }
    var output = when {
        echo >= 0 -> lines.drop(echo + 1)
        after == before -> emptyList()
        else -> {
            val gained = lines.size - before.lines().size
            if (gained > 0) lines.takeLast(gained) else lines.takeLast(FALLBACK_TAIL_LINES)
        }
    }
    if (endMarker != null) {
        val done = Regex("(" + Regex.escape(endMarker) + ")(\\d+)")
        output = output.mapNotNull { line ->
            val piece = line.trim()
            // The marker echo's wrapped first row reads "<prompt>echo <marker prefix>":
            // whatever follows the last "echo " and begins the marker is the typed line,
            // not the command's output.
            val echoTail = piece.substringAfterLast("echo ", "")
            when {
                done.containsMatchIn(line) -> done.replace(line) { "[exit code: ${it.groupValues[2]}]" }
                line.contains(endMarker) -> null
                // A wrapped row of the typed `echo <marker>$?` can hold a piece of the marker
                // or end in the literal `$?`; it belongs to the command line, not its output.
                piece.length >= MIN_MARKER_PIECE && endMarker.contains(piece) -> null
                echoTail.length >= MIN_ECHO_FRAGMENT && endMarker.startsWith(echoTail) -> null
                TYPED_MARKER_TAIL.matches(piece) -> null
                else -> line
            }
        }
    }
    return output.takeLast(MAX_STEP_OUTPUT_LINES)
}

/**
 * Extracts output for a single-unit multi-line script submission using split [beginMarker] and
 * [endMarker] anchors so echoed command fragments never leak into output and large scrollback
 * outputs never fall back to pre-existing screen lines.
 */
internal fun agentScriptOutputLines(
    before: String,
    after: String,
    beginMarker: String,
    endMarker: String,
): List<String> {
    val lines = after.lines()
    val done = Regex("(" + Regex.escape(endMarker) + ")(\\d+)")
    val beginIdx = lines.indexOfLast { it.trim() == beginMarker }
    val endIdx = lines.indexOfLast { done.containsMatchIn(it) }
    val rawSlice = when {
        beginIdx >= 0 && endIdx > beginIdx -> lines.subList(beginIdx + 1, endIdx + 1)
        // An interrupted step has no end marker to delimit the unused rows below its output.
        beginIdx >= 0 && endIdx < 0 -> lines.drop(beginIdx + 1).dropLastWhile(String::isBlank)
        endIdx >= 0 -> {
            // Large output scrolled beginMarker off screen while endMarker confirms execution:
            // never include lines that already existed in `before`, and drop residual echo lines.
            val beforeAnchor = before.lines().lastOrNull { it.isNotBlank() }
            val anchorIdx = if (beforeAnchor != null) lines.indexOfLast { it == beforeAnchor } else -1
            val endCut = endIdx + 1
            val startCut = if (anchorIdx >= 0 && anchorIdx + 1 <= endCut) {
                anchorIdx + 1
            } else {
                maxOf(0, endCut - MAX_STEP_OUTPUT_LINES)
            }
            lines.subList(startCut, endCut)
                .filterNot { line ->
                    line.contains(SCRIPT_BEGIN_MARKER_PREFIX) ||
                        (line.contains(SCRIPT_END_MARKER_PREFIX) && !done.containsMatchIn(line))
                }
        }
        // Neither beginMarker nor endMarker was observed: never pull unrelated old screen lines.
        else -> return emptyList()
    }
    val cleaned = rawSlice.toMutableList()
    // Strip the single leading newline emitted by `printf '\n%s%s%d\n'` right before endMarker
    // when the script's own output already ended with a newline.
    val endPosInSlice = cleaned.indexOfLast { done.containsMatchIn(it) }
    if (endPosInSlice > 0 && cleaned[endPosInSlice - 1].isEmpty()) {
        cleaned.removeAt(endPosInSlice - 1)
    }
    return cleaned.map { line ->
        if (done.containsMatchIn(line)) done.replace(line) { "[exit code: ${it.groupValues[2]}]" }
        else line
    }.takeLast(MAX_STEP_OUTPUT_LINES)
}


private const val MAX_STEP_OUTPUT_LINES = 120
private const val FALLBACK_TAIL_LINES = 40
private const val ECHO_TAIL_CHARS = 24
/** Shorter tails match too many unrelated lines to search for safely. */
private const val MIN_SEARCH_CHARS = 12
/** Shorter pieces could be ordinary output that happens to sit inside the marker. */
private const val MIN_MARKER_PIECE = 6
/** Shorter "echo "-tails could be ordinary output; "__ZT" already cannot. */
private const val MIN_ECHO_FRAGMENT = 4
/** The typed suffix's tail: word characters closed by a literal `$?`. */
private val TYPED_MARKER_TAIL = Regex("[A-Za-z0-9_]*\\$\\?$")
