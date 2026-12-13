package dev.zerotermux.ai.data

import dev.zerotermux.R
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.ai.AiUsage
import dev.zerotermux.ai.pendingToolCall
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.PackageManager
import kotlinx.coroutines.delay
import org.json.JSONException
import org.json.JSONObject

/**
 * Stands in for the AI until requests are sent for real. Like the real backend it is asked for
 * each turn with the whole conversation, and answers in the same shape: an [AgentTurn.Ai]
 * entry carrying the reply — a `run_command` call or plain text — plus the [AgentReply] the
 * agent loop acts on. It follows a script for a few common tasks in Chinese and English:
 * installing a package, updating packages, checking disk space and memory. Commands are
 * counted per task — the entries after the newest [AgentTurn.Human] — so earlier tasks in the
 * same session do not move the script on. When a step the task depends on was skipped, it
 * says the task was not done instead of going on.
 */
internal object MockAiAgent {
    private const val THINKING_MS = 900L
    private const val MOCK_MODEL = "mock-chat-1"
    private const val MOCK_CONTEXT_LIMIT = 24_000
    private const val MOCK_BASE_TOKENS = 4_000
    private const val MOCK_TOKENS_PER_ENTRY = 2_600
    private const val MOCK_REPLY_TOKENS = 120

    /** Debug switch: the example assistant answers something unreadable, as a broken service would. */
    val answersUnreadable = kotlinx.coroutines.flow.MutableStateFlow(false)

    /**
     * Debug switch: while on, replies report no context limit, so the debug conversation can
     * show the "usage without a percentage" state next to the usual limited one.
     */
    val hidesContextLimit = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** [distribution] picks the package commands; an unknown system falls back to apt, the common case. */
    suspend fun next(task: String, history: List<AgentTurn>, distribution: Distribution?): AgentReply {
        delay(THINKING_MS)
        if (answersUnreadable.value) return AgentReply.Failed(AiFailure.Malformed)
        val script = script(task.lowercase(), PackageManager.of(distribution) ?: PackageManager.Apt)
        // The same fast path the real backend takes: an unanswered call is run next, mapped
        // back to its scripted step so the purpose stays a resource and the output stays canned.
        pendingToolCall(history)?.let { pending ->
            val command = try {
                JSONObject(pending.arguments).optString("command")
            } catch (e: JSONException) {
                ""
            }
            val planned = script.steps.firstOrNull { it.step.command == command }
            val step = (planned?.step ?: AgentStep(
                command = command.ifBlank { "true" },
                purpose = AgentText.Literal(command),
            )).copy(toolCallId = pending.id)
            return AgentReply.Run(step)
        }
        val commands = turnCommands(history)
        val skipped = commands.zip(script.steps).firstOrNull { (turn, planned) -> !turn.ran && planned.essential }
        if (skipped != null) return doneReply(skipped.second.skipped ?: script.done, history)
        val planned = script.steps.getOrNull(commands.size) ?: return doneReply(script.done, history)
        return callReply(planned, history)
    }

    /** The mock's compaction answer: a fixed summary, since the mock keeps no real memory. */
    suspend fun summarize(entries: List<AgentTurn>): AiSummary {
        delay(300)
        return if (answersUnreadable.value) {
            AiSummary.Failed(AiFailure.Malformed)
        } else {
            AiSummary.Done("Mock summary: the earlier conversation was compressed.")
        }
    }

    /** The commands run in the newest task's turn — what the script counts its steps by. */
    private fun turnCommands(history: List<AgentTurn>): List<AgentTurn.Command> {
        val lastHuman = history.indexOfLast { it is AgentTurn.Human }
        val turn = if (lastHuman >= 0) history.subList(lastHuman + 1, history.size) else history
        return turn.filterIsInstance<AgentTurn.Command>()
    }

    /** A reply that asks for [planned]'s command through `run_command`, as the real one would. */
    private fun callReply(planned: Planned, history: List<AgentTurn>): AgentReply {
        val callId = "mock-${System.nanoTime().toString(36)}"
        val reply = AgentTurn.Ai()
        reply.finalize("", listOf(AiToolCall(callId, AiApi.TOOL_NAME, argumentsJson(planned.step))))
        return AgentReply.Run(
            planned.step.copy(toolCallId = callId),
            replyMeta(history, reply),
        )
    }

    /** A reply that only talks: the ending the bar shows, plus the empty AI entry for the record. */
    private fun doneReply(finished: AgentReply.Finished, history: List<AgentTurn>): AgentReply {
        val reply = AgentTurn.Ai()
        reply.finalize("", emptyList())
        return AgentReply.Finished(finished.summary, replyMeta(history, reply))
    }

    /**
     * The usage block a real reply would carry: token counts that grow with the conversation
     * so the context meter and the 95% auto-compaction can be watched in the debug build.
     * [hidesContextLimit] on leaves the limit null — the "no percentage" state.
     */
    private fun replyMeta(history: List<AgentTurn>, reply: AgentTurn.Ai): AgentReplyMeta {
        // Only the entries after the last compaction mark are sent, so the meter drops
        // after a Compacted entry lands instead of compacting again on every reply.
        val lastCompacted = history.indexOfLast { it is AgentTurn.Compacted }
        val live = if (lastCompacted >= 0) history.size - lastCompacted - 1 else history.size
        val used = MOCK_BASE_TOKENS + live * MOCK_TOKENS_PER_ENTRY
        return AgentReplyMeta(
            entries = listOf(reply),
            usage = AiUsage(
                inputTokens = used - MOCK_REPLY_TOKENS,
                outputTokens = MOCK_REPLY_TOKENS,
                contextTokens = used,
            ),
            contextUsedTokens = used,
            contextLimitTokens = MOCK_CONTEXT_LIMIT.takeIf { !hidesContextLimit.value },
            model = MOCK_MODEL,
        )
    }

    /**
     * The tool call's arguments as the model would write them: the command always, the purpose
     * only when it is literal text — resource purposes cannot be serialized and stay out.
     */
    private fun argumentsJson(step: AgentStep): String = JSONObject()
        .put("command", step.command)
        .apply { (step.purpose as? AgentText.Literal)?.let { put("purpose", it.text) } }
        .toString()

    private fun res(id: Int, vararg args: String) = AgentText.Res(id, args.toList())
    private fun done(id: Int, vararg args: String) = AgentReply.Finished(res(id, *args))

    private class Planned(
        val step: AgentStep,
        val essential: Boolean,
        /** The ending to report when the person skips this step; every essential step needs one. */
        val skipped: AgentReply.Finished? = null,
    )

    private class Script(val steps: List<Planned>, val done: AgentReply.Finished)

    private fun script(task: String, packages: PackageManager): Script {
        fun has(vararg words: String) = words.any { it in task }
        val target = Regex("""(?:安装|install)\s*([a-z0-9][a-z0-9.+_-]*)""").find(task)?.groupValues?.get(1)
        return when {
            target != null -> {
                val version = if (target == "git") "2.47.1" else "1.0.0"
                Script(
                    listOf(
                        Planned(AgentStep("command -v $target", res(R.string.ai_step_check_installed, target)), essential = false),
                        Planned(
                            AgentStep(
                                packages.refresh, res(R.string.ai_step_refresh),
                                output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "Reading package lists... Done"),
                            ),
                            essential = false,
                        ),
                        Planned(
                            AgentStep(
                                "${packages.install} $target", res(R.string.ai_step_install, target),
                                output = listOf("Reading package lists... Done", "Unpacking $target ($version) ...", "Setting up $target ($version) ..."),
                            ),
                            essential = true,
                            skipped = done(R.string.ai_done_install_skipped, target),
                        ),
                        Planned(
                            AgentStep("$target --version", res(R.string.ai_step_verify, target), listOf("$target version $version")),
                            essential = true,
                            skipped = done(R.string.ai_done_install_unverified, target),
                        ),
                    ),
                    done = done(R.string.ai_done_install, target, version),
                )
            }
            has("更新", "升级", "update", "upgrade") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            packages.refresh, res(R.string.ai_step_refresh),
                            output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "12 packages can be upgraded."),
                        ),
                        essential = false,
                    ),
                    Planned(
                        AgentStep(
                            packages.upgrade, res(R.string.ai_step_upgrade),
                            output = listOf("12 upgraded, 0 newly installed, 0 to remove.", "Setting up libssl3 (3.3.2-1) ..."),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_upgrade_skipped),
                    ),
                ),
                done = done(R.string.ai_done_upgrade),
            )
            has("磁盘", "空间", "disk", "storage") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            "df -h /", res(R.string.ai_step_disk),
                            output = listOf("Filesystem      Size  Used Avail Use% Mounted on", "/dev/vda1        32G   13G   18G  41% /"),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_check_skipped),
                    ),
                    Planned(
                        AgentStep(
                            "du -h -d 1 .", res(R.string.ai_step_largest),
                            output = listOf("2.1G    ./projects", "640M    ./.cache", "180M    ./downloads", "2.9G    ."),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_check_skipped),
                    ),
                ),
                done = done(R.string.ai_done_disk),
            )
            has("内存", "memory", "ram") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            "free -h", res(R.string.ai_step_memory),
                            output = listOf("               total        used        free", "Mem:           3.8Gi       1.2Gi       2.1Gi"),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_check_skipped),
                    ),
                ),
                done = done(R.string.ai_done_memory),
            )
            else -> Script(emptyList(), done(R.string.ai_done_unknown))
        }
    }
}
