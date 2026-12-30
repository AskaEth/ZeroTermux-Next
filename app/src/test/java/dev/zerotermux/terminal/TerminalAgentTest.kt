package dev.zerotermux.terminal

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiChatOps
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.AiToolCall
import dev.zerotermux.ai.pendingToolCall
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The agent loop against a fake transport and a fake screen: what it types, when it sends the
 * next request, when it interrupts, and how it reports a session that ended mid-task.
 */
class TerminalAgentTest {

    private val probeMarkerPattern = Regex("__ZT_AI_PROBE_\\d+_[0-9a-z]+_")

    /** Records everything written; [screenText] is whatever the test last put on screen. */
    private class FakeTransport(
        private val onWrite: (suspend (String, ByteArray) -> Unit)? = null,
    ) : TerminalTransport {
        val input = StringBuffer()
        val exit = MutableStateFlow<Int?>(null)
        override val output: Flow<ByteArray> = MutableSharedFlow()
        override val exitStatus: StateFlow<Int?> = exit
        override suspend fun write(bytes: ByteArray) {
            onWrite?.invoke(input.toString().substringAfterLast('\r').substringAfterLast('\u0003'), bytes)
            input.append(String(bytes, StandardCharsets.UTF_8))
        }
        override fun resize(size: TerminalSize) {}
        override fun close() {}
    }

    private fun agent(
        transport: FakeTransport,
        screen: () -> String,
        alive: () -> Boolean = { true },
        stepTimeoutMs: Long = 300_000,
        probeTimeoutMs: Long = 500,
        writeTimeoutMs: Long = 10_000,
        answerProbe: Boolean = true,
        chatOps: AiChatOps? = null,
    ): Pair<TerminalAgent, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Same combination the workspace makes: the transport's exit status plus the app's link state.
        // A real shell answers every startup probe with marker+digit on screen; the fake does
        // the same, once per marker, so step tests and restarted tasks run unchanged —
        // answerProbe = false leaves the foreground "busy".
        val answeredProbes = mutableSetOf<String>()
        val screenText = {
            val base = screen()
            if (!answerProbe) {
                base
            } else {
                val marker = probeMarkerPattern.findAll(transport.input)
                    .map { it.value }
                    .lastOrNull { it !in answeredProbes }
                if (marker == null) {
                    base
                } else {
                    answeredProbes += marker
                    "$base\n$marker" + "0\n"
                }
            }
        }
        val agent = TerminalAgent(
            scope, transport, screenText, { transport.exitStatus.value == null && alive() },
            chatOps = chatOps,
            typingDelayMs = 1, pollDelayMs = 10, watchDelayMs = 20,
            stepTimeoutMs = stepTimeoutMs, probeTimeoutMs = probeTimeoutMs,
            writeTimeoutMs = writeTimeoutMs,
        )
        return agent to scope
    }

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun markerOf(input: String, step: Int): String =
        Regex("__ZT_AI_END_${step}_[0-9a-z]+_").find(input)!!.value

    /**
     * True once step [step]'s marker echo was typed AND submitted: the input holds
     * `<marker>$?` followed by its own Enter. Waiting on this — not on a trailing `\r` —
     * is what keeps the flaky window between the command's Enter and the marker line shut.
     */
    private fun markerTyped(input: String, step: Int): Boolean {
        val marker = Regex("__ZT_AI_END_${step}_[0-9a-z]+_").find(input)?.value ?: return false
        return input.contains(marker + "\$?\r")
    }

    /**
     * The screen after a step: the command's echo, its output, then the marker echo typed
     * as its own input line and the shell's marker+status answer.
     */
    private fun finishedScreen(command: String, outputLine: String, marker: String, code: Int = 0) =
        "user@host:~$ $command\n$outputLine\nuser@host:~$ echo ${marker}\$?\n$marker$code\nuser@host:~$ "

    @Test
    fun aStartedTaskIsActiveBeforeItsCoroutineRuns() = runBlocking {
        val transport = FakeTransport()
        val (agent, scope) = agent(transport, { "" })
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            assertFalse(agent.active)
            agent.start("task", { _, _ -> gate.await(); AgentReply.Finished(AgentText.Literal("done")) }, AiApproval.None)
            // No wait in between: a caller checking right after start must not see the idle agent.
            assertTrue(agent.active)
            assertEquals(AiChatStatus.Thinking, agent.chatState.value.status)
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    // region step sequencing ---------------------------------------------------

    @Test
    fun nextStepWaitsForTheCommandsEndMarker() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val replies = ArrayDeque(
            listOf(
                AgentReply.Run(AgentStep("echo one", AgentText.Literal("first"))),
                AgentReply.Run(AgentStep("echo two", AgentText.Literal("second"))),
                AgentReply.Finished(AgentText.Literal("done")),
            ),
        )
        val calls = mutableListOf<List<AgentTurn>>()
        agent.start("task", { _, history -> calls += history.toList(); replies.removeFirst() }, AiApproval.None)
        try {
            // The first command is typed with its marker suffix and entered. The suffix must
            // reach the shell as a bare `$?` — a `\$?` would print a literal `?` that zsh reads
            // as a glob and refuses with "no matches found". Wait for the marker line's own
            // Enter: between the command's Enter and the marker typing there is a window where
            // input merely ends with "\r", which used to end the wait too early.
            assertTrue(await {
                transport.input.contains("echo one") && markerTyped(transport.input.toString(), 1)
            })
            val markerEarly = markerOf(transport.input.toString(), 1)
            assertTrue(transport.input.contains("${markerEarly}\$?"))
            assertFalse(transport.input.contains("\\\$?"))
            // No marker answer yet: the AI must not be asked for a second step.
            Thread.sleep(150)
            assertEquals(1, calls.size)

            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo one", "output one", marker)
            assertTrue(await { calls.size == 2 })
            val first = calls[1].filterIsInstance<AgentTurn.Command>().single()
            assertEquals("echo one", first.step.command)
            assertTrue(first.output.any { it.contains("output one") })
            assertTrue(first.output.any { it.contains("[exit code: 0]") })
            assertTrue(first.output.none { it.contains("__ZT_AI_END") })

            // The second step gets its own marker; only its marker completes it.
            assertTrue(await {
                transport.input.contains("echo two") && markerTyped(transport.input.toString(), 2)
            })
            val marker2 = markerOf(transport.input.toString(), 2)
            screen = finishedScreen("echo two", "output two", marker2, code = 1)
            assertTrue(await { calls.size == 3 })
            assertTrue(await { agent.state is AgentState.Finished })
            assertTrue(calls[2].filterIsInstance<AgentTurn.Command>().last().output.any { it.contains("[exit code: 1]") })
            // Nothing was interrupted along the way.
            assertFalse(transport.input.contains(Char(3)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun theEndMarkerRidesItsOwnLineSoShellSyntaxCannotSwallowIt() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val replies = ArrayDeque(
            listOf(
                AgentReply.Run(AgentStep("echo done # trailing comment", AgentText.Literal("x"))),
                AgentReply.Run(AgentStep("sleep 0.01 &", AgentText.Literal("y"))),
                AgentReply.Finished(AgentText.Literal("done")),
            ),
        )
        agent.start("task", { _, _ -> replies.removeFirst() }, AiApproval.None)
        try {
            // The command is submitted alone; the marker echo is a second input line of
            // its own, so a `#` comment, a trailing `&` or an unclosed quote cannot
            // comment it out or turn it into a syntax error.
            assertTrue(await { transport.input.contains("echo done # trailing comment") })
            var marker = ""
            assertTrue(await {
                marker = Regex("__ZT_AI_END_1_[0-9a-z]+_").find(transport.input)?.value ?: ""
                marker.isNotEmpty() && transport.input.contains("$marker\$?\r")
            })
            assertFalse(transport.input.contains("; echo $marker"))
            screen = finishedScreen("echo done # trailing comment", "done", marker)
            assertTrue(await { transport.input.contains("sleep 0.01 &\r") })
            var marker2 = ""
            assertTrue(await {
                marker2 = Regex("__ZT_AI_END_2_[0-9a-z]+_").find(transport.input)?.value ?: ""
                marker2.isNotEmpty() && transport.input.contains("$marker2\$?\r")
            })
            screen = finishedScreen("sleep 0.01 &", "", marker2)
            assertTrue(await { agent.state is AgentState.Finished })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sessionExitStopsTheTaskAndReports() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val gate = CompletableDeferred<AgentReply>()
        var calls = 0
        agent.start(
            "task",
            next = { _, _ ->
                calls++
                if (calls == 1) AgentReply.Run(AgentStep("echo hi", AgentText.Literal("say hi")))
                else gate.await()
            },
            approval = AiApproval.None,
        )
        try {
            // The first command finishes; the second request is in flight when the session exits.
            assertTrue(await {
                transport.input.contains("echo hi") && markerTyped(transport.input.toString(), 1)
            })
            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo hi", "hi", marker)
            assertTrue(await { calls == 2 })
            transport.exit.value = 0
            assertTrue(await { agent.state is AgentState.Ended })
            gate.complete(AgentReply.Finished(AgentText.Literal("done")))
            Thread.sleep(100)
            // The task reported the ended session, not a finish it never reached.
            assertEquals(AgentState.Ended, agent.state)
            assertEquals(2, calls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun droppedLinkStopsTheTaskAndReports() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        var alive = true
        val (agent, scope) = agent(transport, { screen }, { alive })
        agent.start(
            "task",
            next = { _, _ -> AgentReply.Run(AgentStep("sleep 100", AgentText.Literal("wait"))) },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { transport.input.endsWith("\r") })
            alive = false
            assertTrue(await { agent.state is AgentState.Ended })
        } finally {
            scope.cancel()
        }
    }

    // endregion

    // region prompt probe -----------------------------------------------------

    @Test
    fun aProgramHoldingTheForegroundEndsTheTaskAsNotAtPrompt() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        var calls = 0
        val histories = mutableListOf<List<AgentTurn>>()
        val (agent, scope) = agent(
            transport, { screen },
            probeTimeoutMs = 80, answerProbe = false,
        )
        agent.start(
            "task",
            next = { _, history ->
                calls++
                histories += history.toList()
                AgentReply.Finished(AgentText.Literal("done"))
            },
            approval = AiApproval.None,
        )
        try {
            // vim, python or a password prompt never answers the probe: the task ends fast.
            assertTrue(await(2_000) { agent.state is AgentState.NotAtPrompt })
            // The probe was the only input — no AI command, no interrupt, no AI request.
            assertEquals(0, calls)
            assertTrue(histories.isEmpty())
            assertTrue(transport.input.contains("__ZT_AI_PROBE_"))
            assertFalse(transport.input.contains(Char(3)))
            assertTrue(
                Regex("""echo __ZT_AI_PROBE_\d+_[0-9a-z]+_\$\?""" + "\r")
                    .matches(transport.input.toString()),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun theStartupProbeNeverEntersTheStepHistory() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val replies = ArrayDeque(
            listOf(
                AgentReply.Run(AgentStep("echo hi", AgentText.Literal("say hi"))),
                AgentReply.Finished(AgentText.Literal("done")),
            ),
        )
        val calls = mutableListOf<List<AgentTurn>>()
        agent.start("task", { _, history -> calls += history.toList(); replies.removeFirst() }, AiApproval.None)
        try {
            // The probe answered itself; the AI's first request sees only the task entry —
            // the probe never became a turn.
            assertTrue(await { calls.size == 1 })
            assertEquals(listOf(AgentTurn.Human("task")), calls[0])
            // The real step then runs to completion as usual.
            assertTrue(await { transport.input.contains("echo hi") && markerTyped(transport.input.toString(), 1) })
            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo hi", "hi", marker)
            assertTrue(await { agent.state is AgentState.Finished })
            // The probe reached the terminal but never became a turn.
            assertTrue(transport.input.contains("__ZT_AI_PROBE_"))
            calls.forEach { history ->
                history.filterIsInstance<AgentTurn.Command>().forEach {
                    assertFalse(it.step.command.contains("__ZT_AI_PROBE"))
                }
            }
        } finally {
            scope.cancel()
        }
    }

    // endregion

    // region interrupts --------------------------------------------------------

    @Test
    fun stopWhileAskingSendsNoInterrupt() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        agent.start(
            "task",
            next = { _, _ -> AgentReply.Run(AgentStep("echo hi", AgentText.Literal("say hi"))) },
            approval = AiApproval.Every,
        )
        try {
            assertTrue(await { agent.state is AgentState.Asking })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            // Nothing was typed and nothing runs: an idle prompt gets no ^C.
            assertFalse(transport.input.contains(Char(3)))
            assertFalse(transport.input.contains("echo hi"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileACommandRunsInterruptsIt() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        agent.start(
            "task",
            next = { _, _ -> AgentReply.Run(AgentStep("sleep 100", AgentText.Literal("wait"))) },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { transport.input.contains("sleep 100") && transport.input.endsWith("\r") })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            assertTrue(await { transport.input.contains(Char(3)) })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aCommandThatNeverEndsIsInterruptedAndReported() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen }, stepTimeoutMs = 120)
        val replies = ArrayDeque(
            listOf(
                AgentReply.Run(AgentStep("sleep 100", AgentText.Literal("wait"))),
                AgentReply.Finished(AgentText.Literal("gave up")),
            ),
        )
        val calls = mutableListOf<List<AgentTurn>>()
        agent.start("task", { _, history -> calls += history.toList(); replies.removeFirst() }, AiApproval.None)
        try {
            assertTrue(await { agent.state is AgentState.Finished })
            assertTrue(transport.input.contains(Char(3)))
            val timedOut = calls[1].filterIsInstance<AgentTurn.Command>().single()
            assertTrue(timedOut.output.any { it.contains("interrupted") })
        } finally {
            scope.cancel()
        }
    }

    // endregion

    // region session watcher --------------------------------------------------

    @Test
    fun aRestartedTasksWatcherSurvivesTheOldTasksFinally() = runBlocking {
        val transport = FakeTransport()
        // Answer every probe marker exactly once, however many tasks ask.
        val answered = mutableSetOf<String>()
        val screenText = {
            val marker = probeMarkerPattern.findAll(transport.input).map { it.value }
                .lastOrNull { it !in answered }
            if (marker == null) {
                ""
            } else {
                answered += marker
                "\n$marker" + "0\n"
            }
        }
        // One thread runs the agent's coroutines in launch order, so the old job's
        // finally is guaranteed to run before the new task's watcher gets to poll —
        // the interleaving the shared watchJob field used to lose.
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val alive = AtomicBoolean(true)
        val agent = TerminalAgent(
            scope, transport, screenText,
            { transport.exitStatus.value == null && alive.get() },
            typingDelayMs = 1, pollDelayMs = 10, watchDelayMs = 20, probeTimeoutMs = 2_000,
        )
        val calls = AtomicInteger()
        try {
            agent.start("first", { _, _ -> calls.incrementAndGet(); awaitCancellation() }, AiApproval.None)
            assertTrue(await { calls.get() == 1 })
            agent.start("second", { _, _ -> calls.incrementAndGet(); awaitCancellation() }, AiApproval.None)
            assertTrue(await { calls.get() == 2 })
            // The session dies while the second task waits on the AI: only its own
            // watcher can end it — the first task's finally must not have cancelled it.
            alive.set(false)
            assertTrue(await(3_000) { agent.state is AgentState.Ended })
        } finally {
            scope.cancel()
            dispatcher.close()
        }
    }

    // endregion

    // region output extraction -------------------------------------------------

    @Test
    fun markerLineBecomesTheExitStatus() {
        // The marker echo is its own input line after the command's Enter.
        val before = "user@host:~$ echo hi"
        val after = "user@host:~$ echo hi\nhi there\nuser@host:~$ echo __ZT_AI_END_1_x_\$?\n__ZT_AI_END_1_x_0\nuser@host:~$ "
        val out = agentStepOutputLines(before, after, "echo hi", "__ZT_AI_END_1_x_")
        assertTrue(out.contains("hi there"))
        assertTrue(out.contains("[exit code: 0]"))
        assertTrue(out.none { it.contains("__ZT_AI_END") })
    }

    @Test
    fun wrappedMarkerEchoIsNotOutput() {
        // The typed `echo <marker>$?` wraps on a narrow screen; its first row still
        // carries "echo " plus a marker prefix and must not leak into the output.
        val before = "user@host:~$ echo hi"
        val after = before + "\nout\nuser@host:~$ echo __ZT_AI_END_1\n_x_\$?\n__ZT_AI_END_1_x_130\nuser@host:~$ "
        val out = agentStepOutputLines(before, after, "echo hi", "__ZT_AI_END_1_x_")
        assertTrue(out.contains("out"))
        assertTrue(out.contains("[exit code: 130]"))
        assertEquals(3, out.size)
    }

    @Test
    fun markerSplitAcrossWrappedRowsIsNotOutput() {
        // A long command wraps the typed `echo <marker>$?` over several rows; the pieces —
        // one holding marker text, one ending in the literal `$?` — are not command output.
        val marker = "__ZT_AI_END_1_abc123_"
        val before = "u@h:~$ looooooong"
        val after = before + "\nok\nu@h:~$ echo __ZT\n_AI_END_1_abc\nc123_\$?\n$marker" + "0\nu@h:~$ "
        val out = agentStepOutputLines(before, after, "looooooong", marker)
        assertTrue(out.contains("ok"))
        assertTrue(out.contains("[exit code: 0]"))
        assertEquals(3, out.size)
    }

    // endregion

    // region chat state ---------------------------------------------------------

    /** An [AgentTurn.Ai] entry as a finished reply would leave it. */
    private fun aiEntry(text: String): AgentTurn.Ai =
        AgentTurn.Ai().also { it.finalize(text, emptyList()) }

    /** A Run reply that also records its AI entry, like the real backend does. */
    private fun runReply(step: AgentStep, text: String = ""): AgentReply =
        AgentReply.Run(step, AgentReplyMeta(entries = listOf(aiEntry(text))))

    @Test
    fun chatStateMirrorsTheConversationAndItsStatus() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val replies = ArrayDeque(
            listOf(
                runReply(AgentStep("echo hi", AgentText.Literal("say hi")), "on it"),
                AgentReply.Finished(AgentText.Literal("done"),
                    AgentReplyMeta(entries = listOf(aiEntry("all done")), model = "test-model")),
            ),
        )
        agent.start("task", { _, _ -> replies.removeFirst() }, AiApproval.None)
        try {
            // While the command is in flight the chat reports RunningCommand.
            assertTrue(await { agent.chatState.value.status == AiChatStatus.RunningCommand })
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo hi", "hi", marker)
            assertTrue(await { agent.state is AgentState.Finished })
            val chat = agent.chatState.value
            assertEquals(AiChatStatus.Idle, chat.status)
            assertEquals("test-model", chat.model)
            assertTrue(chat.entries.first() is AgentTurn.Human)
            assertTrue(chat.entries.any { it is AgentTurn.Ai })
            assertTrue(chat.entries.any { it is AgentTurn.Command })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun requestCompactionSummarizesThePrefixIntoAMarker() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val ops = FakeChatOps()
        val (agent, scope) = agent(transport, { screen }, chatOps = ops)
        // Four commands make nine entries — enough for a compaction boundary.
        val replies = ArrayDeque(
            (1..4).map { i ->
                runReply(AgentStep("echo $i", AgentText.Literal("s$i")), "step $i")
            } + AgentReply.Finished(AgentText.Literal("done")),
        )
        agent.start("task", { _, _ -> replies.removeFirst() }, AiApproval.None)
        try {
            for (i in 1..4) {
                assertTrue(await { markerTyped(transport.input.toString(), i) })
                screen = finishedScreen("echo $i", "out $i", markerOf(transport.input.toString(), i))
            }
            assertTrue(await { agent.state is AgentState.Finished })
            assertTrue(ops.summarized.isEmpty())

            agent.requestCompaction()
            assertTrue(await {
                agent.chatState.value.entries.any { it is AgentTurn.Compacted }
            })
            assertEquals(1, ops.summarized.size)
            val marker = agent.chatState.value.entries.filterIsInstance<AgentTurn.Compacted>().single()
            assertEquals("summary text", marker.summary)
            // The summarized prefix went to the backend; the live tail stayed entries.
            assertTrue(ops.summarized[0].isNotEmpty())
            assertTrue(ops.summarized[0].none { it is AgentTurn.Compacted })
            assertEquals(AiChatStatus.Idle, agent.chatState.value.status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun usageNearTheLimitCompactsBeforeTheNextRequest() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val ops = FakeChatOps()
        val (agent, scope) = agent(transport, { screen }, chatOps = ops)
        // Three ordinary steps, then a reply reporting 96% of the model's context.
        val hot = AgentReply.Run(
            AgentStep("echo 4", AgentText.Literal("s")),
            AgentReplyMeta(
                entries = listOf(aiEntry("checking")),
                contextUsedTokens = 960,
                contextLimitTokens = 1_000,
            ),
        )
        val replies = ArrayDeque(
            (1..3).map { i -> runReply(AgentStep("echo $i", AgentText.Literal("s$i")), "r$i") } +
                listOf(hot, AgentReply.Finished(AgentText.Literal("done"))),
        )
        val requestCount = mutableListOf<Int>()
        agent.start("task", { _, _ -> requestCount += 1; replies.removeFirst() }, AiApproval.None)
        try {
            for (i in 1..4) {
                assertTrue(await { markerTyped(transport.input.toString(), i) })
                screen = finishedScreen("echo $i", "out $i", markerOf(transport.input.toString(), i))
            }
            assertTrue(await { agent.state is AgentState.Finished })
            // The 95% rule fired between the hot step and the next request.
            assertEquals(1, ops.summarized.size)
            assertTrue(agent.chatState.value.entries.any { it is AgentTurn.Compacted })
            assertEquals(5, requestCount.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun switchModelRecordsTheChoiceOnce() = runBlocking {
        val transport = FakeTransport()
        val (agent, scope) = agent(transport, { "" })
        try {
            agent.switchModel("other-model")
            agent.switchModel("other-model")
            agent.switchModel("  ")
            val switches = agent.chatState.value.entries.filterIsInstance<AgentTurn.ModelSwitched>()
            assertEquals(listOf("other-model"), switches.map { it.model })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stoppingMidCommandRecordsTheSkippedToolResult() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val step = AgentStep("sleep 100", AgentText.Literal("wait"), toolCallId = "call_1")
        val ai = AgentTurn.Ai().also {
            it.finalize(
                "",
                listOf(AiToolCall("call_1", "run_command", """{"command":"sleep 100","purpose":"wait"}""")),
            )
        }
        agent.start(
            "first",
            next = { _, _ -> AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))) },
            approval = AiApproval.None,
        )
        try {
            // The command is typed and its marker line sent; it is still running.
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)

            val histories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "second",
                next = { _, history -> histories += history.toList(); AgentReply.Finished(AgentText.Literal("done")) },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val history = histories.single()
            // The interrupted tool call was settled as CancelledToolCall(interrupted = true)
            // without masquerading as a user-skipped Command.
            assertTrue(history.none { it is AgentTurn.Command })
            val cancelled = history.filterIsInstance<AgentTurn.CancelledToolCall>().single()
            assertEquals("sleep 100", cancelled.step.command)
            assertEquals(AgentTurn.CancelStage.Interrupted, cancelled.stage)
            assertTrue(agent.chatState.value.entries.none { it is AgentTurn.CancelledToolCall })
            assertTrue(
                history.indexOfFirst { it is AgentTurn.CancelledToolCall } <
                    history.indexOfLast { it is AgentTurn.Human },
            )
            assertTrue(history.any { it is AgentTurn.Human && it.text == "second" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileAskingFirstBatchCommandDoesNotRunSecondOnNewTask() = runBlocking {
        // Reproduction: A and B arrive in one batch; stopping while A awaits confirmation must
        // settle the batch so a new task hits the backend instead of executing B.
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val stepA = AgentStep("echo a", AgentText.Literal("first"), toolCallId = "call_a")
        val stepB = AgentStep("echo b", AgentText.Literal("second"), toolCallId = "call_b")
        val batchAi = AgentTurn.Ai().also {
            it.finalize(
                "",
                listOf(
                    AiToolCall("call_a", "run_command", """{"command":"echo a","purpose":"first"}"""),
                    AiToolCall("call_b", "run_command", """{"command":"echo b","purpose":"second"}"""),
                ),
            )
        }
        val realNext: suspend (String, List<AgentTurn>) -> AgentReply = next@{ _, history ->
            pendingToolCall(history)?.let { pending ->
                val step = if (pending.id == "call_a") stepA else stepB
                return@next AgentReply.Run(step)
            }
            if (history.lastOrNull() == AgentTurn.Human("first")) {
                AgentReply.Run(stepA, AgentReplyMeta(entries = listOf(batchAi)))
            } else {
                AgentReply.Finished(AgentText.Literal("new task done"))
            }
        }
        agent.start("first", realNext, AiApproval.Every)
        try {
            assertTrue(await { agent.state is AgentState.Asking })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            assertTrue(agent.chatState.value.entries.none { it is AgentTurn.CancelledToolCall })

            val newTaskHistories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "second",
                next = { task, history ->
                    newTaskHistories += history.toList()
                    realNext(task, history)
                },
                approval = AiApproval.Every,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            assertEquals(1, newTaskHistories.size)
            val settled = newTaskHistories.single().filterIsInstance<AgentTurn.CancelledToolCall>()
            assertEquals(listOf("call_a", "call_b"), settled.map { it.step.toolCallId })
            assertTrue(settled.all { it.stage == AgentTurn.CancelStage.NotSubmitted })
            assertFalse(transport.input.contains("echo b"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileRunningBatchSettlesInterruptedAndNeverRunInOrder() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val stepA = AgentStep("echo a", AgentText.Literal("first"), toolCallId = "call_a")
        val stepB = AgentStep("sleep 100", AgentText.Literal("second"), toolCallId = "call_b")
        val stepC = AgentStep("echo c", AgentText.Literal("third"), toolCallId = "call_c")
        val batchAi = AgentTurn.Ai().also {
            it.finalize(
                "",
                listOf(
                    AiToolCall("call_a", "run_command", """{"command":"echo a","purpose":"first"}"""),
                    AiToolCall("call_b", "run_command", """{"command":"sleep 100","purpose":"second"}"""),
                    AiToolCall("call_c", "run_command", """{"command":"echo c","purpose":"third"}"""),
                ),
            )
        }
        val next: suspend (String, List<AgentTurn>) -> AgentReply = next@{ _, history ->
            pendingToolCall(history)?.let { pending ->
                val step = when (pending.id) {
                    "call_a" -> stepA
                    "call_b" -> stepB
                    else -> stepC
                }
                return@next AgentReply.Run(step)
            }
            AgentReply.Run(stepA, AgentReplyMeta(entries = listOf(batchAi)))
        }
        agent.start("batch", next, AiApproval.None)
        try {
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            screen = finishedScreen("echo a", "a", markerOf(transport.input.toString(), 1))
            assertTrue(await { markerTyped(transport.input.toString(), 2) })
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            assertTrue(agent.chatState.value.entries.none { it is AgentTurn.CancelledToolCall })

            val entries = agent.chatState.value.entries
            val completed = entries.filterIsInstance<AgentTurn.Command>().single()
            assertEquals("call_a", completed.step.toolCallId)

            val nextHistories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "after",
                next = { _, history ->
                    nextHistories += history.toList()
                    AgentReply.Finished(AgentText.Literal("ok"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val cancelled = nextHistories.single().filterIsInstance<AgentTurn.CancelledToolCall>()
            assertEquals(listOf("call_b", "call_c"), cancelled.map { it.step.toolCallId })
            assertEquals(AgentTurn.CancelStage.Interrupted, cancelled[0].stage)
            assertEquals(AgentTurn.CancelStage.NotSubmitted, cancelled[1].stage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun manualSkipPreservesBatchOrderForRemainingCalls() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val stepA = AgentStep("echo a", AgentText.Literal("first"), toolCallId = "call_a")
        val stepB = AgentStep("echo b", AgentText.Literal("second"), toolCallId = "call_b")
        val batchAi = AgentTurn.Ai().also {
            it.finalize(
                "",
                listOf(
                    AiToolCall("call_a", "run_command", """{"command":"echo a","purpose":"first"}"""),
                    AiToolCall("call_b", "run_command", """{"command":"echo b","purpose":"second"}"""),
                ),
            )
        }
        var round = 0
        val next: suspend (String, List<AgentTurn>) -> AgentReply = next@{ _, history ->
            pendingToolCall(history)?.let { pending ->
                val step = if (pending.id == "call_a") stepA else stepB
                return@next AgentReply.Run(step)
            }
            if (round++ == 0) {
                AgentReply.Run(stepA, AgentReplyMeta(entries = listOf(batchAi)))
            } else {
                AgentReply.Finished(AgentText.Literal("done"))
            }
        }
        agent.start("batch", next, AiApproval.Every)
        try {
            assertTrue(await { (agent.state as? AgentState.Asking)?.step?.toolCallId == "call_a" })
            agent.answer(false)
            assertTrue(await { (agent.state as? AgentState.Asking)?.step?.toolCallId == "call_b" })
            agent.answer(true)
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            screen = finishedScreen("echo b", "b", markerOf(transport.input.toString(), 1))
            assertTrue(await { agent.state is AgentState.Finished })

            val commands = agent.chatState.value.entries.filterIsInstance<AgentTurn.Command>()
            assertEquals(listOf("call_a", "call_b"), commands.map { it.step.toolCallId })
            assertFalse(commands[0].ran)
            assertTrue(commands[1].ran)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun closeAndDisconnectSettlePendingBatch() = runBlocking {
        val transport = FakeTransport()
        var alive = true
        val (agent, scope) = agent(transport, { "" }, { alive })
        val stepA = AgentStep("echo a", AgentText.Literal("first"), toolCallId = "call_a")
        val batchAi = AgentTurn.Ai().also {
            it.finalize(
                "",
                listOf(
                    AiToolCall("call_a", "run_command", """{"command":"echo a","purpose":"first"}"""),
                    AiToolCall("call_b", "run_command", """{"command":"echo b","purpose":"second"}"""),
                ),
            )
        }
        agent.start(
            "batch",
            next = { _, _ -> AgentReply.Run(stepA, AgentReplyMeta(entries = listOf(batchAi))) },
            approval = AiApproval.Every,
        )
        try {
            assertTrue(await { agent.state is AgentState.Asking })
            alive = false
            assertTrue(await { agent.state is AgentState.Ended })
            assertTrue(agent.chatState.value.entries.none { it is AgentTurn.CancelledToolCall })

            alive = true
            val nextHistories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "recover",
                next = { _, history ->
                    nextHistories += history.toList()
                    AgentReply.Finished(AgentText.Literal("ok"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val cancelled = nextHistories.single().filterIsInstance<AgentTurn.CancelledToolCall>()
            assertEquals(listOf("call_a", "call_b"), cancelled.map { it.step.toolCallId })
            assertTrue(cancelled.all { it.stage == AgentTurn.CancelStage.NotSubmitted })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lateReplyFromCancelledBackendDoesNotPolluteNewTask() = runBlocking {
        val transport = FakeTransport()
        val (agent, scope) = agent(transport, { "" })
        val oldEntered = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val newEntered = CompletableDeferred<Unit>()
        val releaseNew = CompletableDeferred<Unit>()
        val staleAi = aiEntry("stale reply")
        val freshAi = aiEntry("fresh reply")
        try {
            agent.start(
                "old",
                next = { _, _ ->
                    oldEntered.complete(Unit)
                    // Resist coroutine cancellation and still return a Run reply with meta.entries.
                    try {
                        releaseOld.await()
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        releaseOld.await()
                    }
                    AgentReply.Run(
                        AgentStep("rm -rf /tmp/bad", AgentText.Literal("bad"), toolCallId = "stale_call"),
                        AgentReplyMeta(entries = listOf(staleAi)),
                    )
                },
                approval = AiApproval.None,
            )
            oldEntered.await()
            agent.start(
                "new",
                next = { _, _ ->
                    newEntered.complete(Unit)
                    releaseNew.await()
                    AgentReply.Finished(AgentText.Literal("done"), AgentReplyMeta(entries = listOf(freshAi)))
                },
                approval = AiApproval.None,
            )
            newEntered.await()
            // Unblock the superseded backend first while the new task is still thinking.
            releaseOld.complete(Unit)
            releaseNew.complete(Unit)
            assertTrue(await { agent.state is AgentState.Finished })
            val entries = agent.chatState.value.entries
            assertFalse(entries.contains(staleAi))
            assertTrue(entries.contains(freshAi))
            assertFalse(transport.input.contains("rm -rf"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unconfinedDispatcherRegistersOwnerBeforeScheduling() = runBlocking {
        val transport = FakeTransport()
        val answered = mutableSetOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val agent = TerminalAgent(
            scope,
            transport,
            screenText = {
                val m = probeMarkerPattern.findAll(transport.input).map { it.value }.lastOrNull { it !in answered }
                if (m != null) {
                    answered += m
                    "\n$m" + "0\n"
                } else {
                    ""
                }
            },
            sessionAlive = { true },
            typingDelayMs = 0,
            pollDelayMs = 5,
            watchDelayMs = 50,
        )
        try {
            val okEntry = aiEntry("ok")
            agent.start(
                "instant",
                next = { _, _ -> AgentReply.Finished(AgentText.Literal("ok"), AgentReplyMeta(entries = listOf(okEntry))) },
                approval = AiApproval.None,
            )
            assertTrue(agent.state is AgentState.Finished)
            assertEquals(listOf(AgentTurn.Human("instant"), okEntry), agent.chatState.value.entries)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopImmediatelyFollowedByStartWritesCtrlCBeforeNewProbe() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        agent.start(
            "first",
            next = { _, _ -> runReply(AgentStep("sleep 100", AgentText.Literal("wait"))) },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            val beforeStopLength = transport.input.length
            agent.stop()
            agent.start(
                "second",
                next = { _, _ -> AgentReply.Finished(AgentText.Literal("ok")) },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val afterStop = transport.input.substring(beforeStopLength)
            assertTrue("Expected ^C before new probe, got: $afterStop", afterStop.startsWith("\u0003"))
            assertEquals(1, afterStop.count { it == '\u0003' })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileTypingCommandSendsCtrlCButMarksNotSubmitted() = runBlocking {
        val typedFirstChar = CompletableDeferred<Unit>()
        val releaseTyping = CompletableDeferred<Unit>()
        var hitStepTyping = false
        val transport = FakeTransport(onWrite = { line, bytes ->
            val s = String(bytes, StandardCharsets.UTF_8)
            if (line.isEmpty() && s == "p" && !hitStepTyping) {
                hitStepTyping = true
                typedFirstChar.complete(Unit)
                releaseTyping.await()
            }
        })
        val (agent, scope) = agent(transport, { "" })
        val step = AgentStep("pwd", AgentText.Literal("dir"), toolCallId = "call_typing")
        val ai = AgentTurn.Ai().also {
            it.finalize("", listOf(AiToolCall("call_typing", "run_command", """{"command":"pwd","purpose":"dir"}""")))
        }
        agent.start(
            "typing",
            next = { _, _ -> AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))) },
            approval = AiApproval.None,
        )
        try {
            typedFirstChar.await()
            agent.stop()
            releaseTyping.complete(Unit)
            assertEquals(AgentState.Stopped, agent.state)
            assertTrue(await { transport.input.toString().contains('\u0003') })

            val histories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "next",
                next = { _, history ->
                    histories += history.toList()
                    AgentReply.Finished(AgentText.Literal("ok"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val cancelled = histories.single().filterIsInstance<AgentTurn.CancelledToolCall>().single()
            assertEquals(AgentTurn.CancelStage.NotSubmitted, cancelled.stage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopWhileSubmittingEnterMarksSubmissionUncertain() = runBlocking {
        val sendingEnter = CompletableDeferred<Unit>()
        val releaseEnter = CompletableDeferred<Unit>()
        val transport = FakeTransport(onWrite = { line, bytes ->
            val s = String(bytes, StandardCharsets.UTF_8)
            if (line == "x" && s == "\r") {
                sendingEnter.complete(Unit)
                releaseEnter.await()
            }
        })
        val (agent, scope) = agent(transport, { "" })
        val step = AgentStep("x", AgentText.Literal("run"), toolCallId = "call_submit")
        val ai = AgentTurn.Ai().also {
            it.finalize("", listOf(AiToolCall("call_submit", "run_command", """{"command":"x","purpose":"run"}""")))
        }
        agent.start(
            "submit",
            next = { _, _ -> AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))) },
            approval = AiApproval.None,
        )
        try {
            sendingEnter.await()
            agent.stop()
            releaseEnter.complete(Unit)
            assertEquals(AgentState.Stopped, agent.state)

            val histories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "next",
                next = { _, history ->
                    histories += history.toList()
                    AgentReply.Finished(AgentText.Literal("ok"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val cancelled = histories.single().filterIsInstance<AgentTurn.CancelledToolCall>().single()
            assertEquals(AgentTurn.CancelStage.SubmissionUncertain, cancelled.stage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun completedStepBeforeStopIsNotResettled() = runBlocking {
        val transport = FakeTransport()
        var screen = ""
        val (agent, scope) = agent(transport, { screen })
        val stepA = AgentStep("echo a", AgentText.Literal("first"), toolCallId = "call_a")
        val batchAi = AgentTurn.Ai().also {
            it.finalize("", listOf(AiToolCall("call_a", "run_command", """{"command":"echo a","purpose":"first"}""")))
        }
        val secondNextEntered = CompletableDeferred<Unit>()
        val releaseSecondNext = CompletableDeferred<Unit>()
        var round = 0
        agent.start(
            "done-before-stop",
            next = { _, _ ->
                if (round++ == 0) {
                    AgentReply.Run(stepA, AgentReplyMeta(entries = listOf(batchAi)))
                } else {
                    secondNextEntered.complete(Unit)
                    releaseSecondNext.await()
                    AgentReply.Finished(AgentText.Literal("ok"))
                }
            },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            screen = finishedScreen("echo a", "a", markerOf(transport.input.toString(), 1))
            secondNextEntered.await()
            agent.stop()
            releaseSecondNext.complete(Unit)

            val histories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "next",
                next = { _, history ->
                    histories += history.toList()
                    AgentReply.Finished(AgentText.Literal("ok"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val history = histories.single()
            assertEquals(1, history.filterIsInstance<AgentTurn.Command>().size)
            assertTrue(history.none { it is AgentTurn.CancelledToolCall })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopAfterDisconnectDoesNotWriteCtrlC() = runBlocking {
        val transport = FakeTransport()
        var alive = true
        val (agent, scope) = agent(transport, { "" }, { alive })
        agent.start(
            "disconnect",
            next = { _, _ -> runReply(AgentStep("sleep 100", AgentText.Literal("wait"))) },
            approval = AiApproval.None,
        )
        try {
            assertTrue(await { markerTyped(transport.input.toString(), 1) })
            val beforeDisconnect = transport.input.length
            alive = false
            agent.stop()
            assertEquals(AgentState.Stopped, agent.state)
            assertFalse(transport.input.substring(beforeDisconnect).contains('\u0003'))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelledInterruptCoroutineDoesNotLoseCtrlCForNextTask() = runBlocking {
        val typingStarted = CompletableDeferred<Unit>()
        val releaseTyping = CompletableDeferred<Unit>()
        val ctrlCWriteEntered = CompletableDeferred<Unit>()
        val releaseCtrlCWrite = CompletableDeferred<Unit>()
        var interceptedTyping = false
        var interceptedCtrlC = false
        val transport = FakeTransport(onWrite = { line, bytes ->
            val s = String(bytes, StandardCharsets.UTF_8)
            if (line.isEmpty() && s == "s" && !interceptedTyping) {
                interceptedTyping = true
                typingStarted.complete(Unit)
                releaseTyping.await()
            } else if (bytes.size == 1 && bytes[0] == 0x03.toByte() && !interceptedCtrlC) {
                interceptedCtrlC = true
                ctrlCWriteEntered.complete(Unit)
                releaseCtrlCWrite.await()
            }
        })
        val (agent, scope) = agent(transport, { "" })
        val step = AgentStep("sleep 100", AgentText.Literal("wait"), toolCallId = "call_1")
        val ai = AgentTurn.Ai().also {
            it.finalize("", listOf(AiToolCall("call_1", "run_command", """{"command":"sleep 100","purpose":"wait"}""")))
        }
        agent.start(
            "first",
            next = { _, _ -> AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))) },
            approval = AiApproval.None,
        )
        try {
            typingStarted.await()
            // Supersede task 1; task 2 starts flushPendingInterrupt() and suspends inside transport.write(0x03).
            agent.start(
                "second",
                next = { _, _ -> AgentReply.Finished(AgentText.Literal("two")) },
                approval = AiApproval.None,
            )
            releaseTyping.complete(Unit)
            ctrlCWriteEntered.await()

            val beforeTask3Length = transport.input.length
            // Supersede task 2 while its CTRL-C write is suspended (cancelled before completion).
            agent.start(
                "third",
                next = { _, _ -> AgentReply.Finished(AgentText.Literal("three")) },
                approval = AiApproval.None,
            )
            releaseCtrlCWrite.complete(Unit)

            assertTrue(await { agent.state is AgentState.Finished })
            val writtenByTask3 = transport.input.substring(beforeTask3Length)
            assertTrue("Expected ^C before task 3 probe, got: $writtenByTask3", writtenByTask3.startsWith("\u0003"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun flushPendingInterruptDoesNotWriteAfterDisconnect() = runBlocking {
        val typingStarted = CompletableDeferred<Unit>()
        val releaseTyping = CompletableDeferred<Unit>()
        var hitTyping = false
        var alive = true
        val transport = FakeTransport(onWrite = { line, bytes ->
            val s = String(bytes, StandardCharsets.UTF_8)
            if (line.isEmpty() && s == "p" && !hitTyping) {
                hitTyping = true
                typingStarted.complete(Unit)
                releaseTyping.await()
            }
        })
        val (agent, scope) = agent(transport, { "" }, { alive })
        val step = AgentStep("pwd", AgentText.Literal("dir"), toolCallId = "call_dc")
        val ai = AgentTurn.Ai().also {
            it.finalize("", listOf(AiToolCall("call_dc", "run_command", """{"command":"pwd","purpose":"dir"}""")))
        }
        agent.start(
            "disconnect-before-flush",
            next = { _, _ -> AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))) },
            approval = AiApproval.None,
        )
        try {
            typingStarted.await()
            // Start task 2 while session is still alive, so interruptPending stays true,
            // then drop the session before task 2 flushes CTRL-C.
            agent.start(
                "next",
                next = { _, _ -> AgentReply.Finished(AgentText.Literal("ok")) },
                approval = AiApproval.None,
            )
            val beforeFlushLength = transport.input.length
            alive = false
            releaseTyping.complete(Unit)
            assertTrue(await { agent.state is AgentState.Ended })
            assertFalse(transport.input.substring(beforeFlushLength).contains('\u0003'))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun flushPendingInterruptTimeoutBlocksProbeAndPreservesPendingInterrupt() = runBlocking {
        val typingStarted = CompletableDeferred<Unit>()
        val releaseTyping = CompletableDeferred<Unit>()
        val firstCtrlCEntered = CompletableDeferred<Unit>()
        val releaseTimedOutCtrlC = CompletableDeferred<Unit>()
        var hitTyping = false
        var blockNextCtrlC = true
        val transport = FakeTransport(onWrite = { line, bytes ->
            val s = String(bytes, StandardCharsets.UTF_8)
            if (line.isEmpty() && s == "s" && !hitTyping) {
                hitTyping = true
                typingStarted.complete(Unit)
                releaseTyping.await()
            } else if (bytes.size == 1 && bytes[0] == 0x03.toByte() && blockNextCtrlC) {
                blockNextCtrlC = false
                firstCtrlCEntered.complete(Unit)
                releaseTimedOutCtrlC.await()
            }
        })
        val (agent, scope) = agent(transport, { "" }, writeTimeoutMs = 50)
        val step = AgentStep("sleep 100", AgentText.Literal("wait"), toolCallId = "call_1")
        val ai = AgentTurn.Ai().also {
            it.finalize("", listOf(AiToolCall("call_1", "run_command", """{"command":"sleep 100","purpose":"wait"}""")))
        }
        agent.start(
            "first",
            next = { _, _ -> AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))) },
            approval = AiApproval.None,
        )
        try {
            typingStarted.await()
            val beforeTask2Length = transport.input.length
            val task2NextCalled = AtomicBoolean(false)
            // Supersede task 1 while it is typing; task 2's ^C write times out.
            agent.start(
                "second",
                next = { _, _ ->
                    task2NextCalled.set(true)
                    AgentReply.Finished(AgentText.Literal("two"))
                },
                approval = AiApproval.None,
            )
            releaseTyping.complete(Unit)
            firstCtrlCEntered.await()

            assertTrue(await { agent.state is AgentState.NotAtPrompt })
            assertFalse(task2NextCalled.get())
            val writtenDuringTask2 = transport.input.substring(beforeTask2Length)
            assertFalse(
                "Timed-out interrupt must not send a probe after partial input: $writtenDuringTask2",
                writtenDuringTask2.contains("__ZT_AI_PROBE_"),
            )

            // Unblock the timed-out write and verify a subsequent safe start still flushes ^C and succeeds.
            releaseTimedOutCtrlC.complete(Unit)
            val beforeTask3Length = transport.input.length
            agent.start(
                "third",
                next = { _, _ -> AgentReply.Finished(AgentText.Literal("three")) },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val writtenByTask3 = transport.input.substring(beforeTask3Length)
            assertTrue("Expected ^C before task 3 probe, got: $writtenByTask3", writtenByTask3.startsWith("\u0003"))
            assertTrue(writtenByTask3.contains("__ZT_AI_PROBE_"))
        } finally {
            releaseTimedOutCtrlC.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun multilineHeredocScriptAwaitsConfirmationAcrossAllApprovalModesAndWritesNothingOnDeclineOrStop() = runBlocking {
        val script = "cat <<'EOF'\n你好 世界\nsingle ' double \" backslash \\ dollar \$HOME\nEOF"
        for (approval in listOf(AiApproval.ReadOnly, AiApproval.Every, AiApproval.None)) {
            for (action in listOf("decline", "stop")) {
                val transport = FakeTransport()
                val (agent, scope) = agent(transport, { "" })
                try {
                    val step = AgentStep(script, AgentText.Literal("write script"), toolCallId = "call_ml")
                    val ai = AgentTurn.Ai().also {
                        it.finalize(
                            "",
                            listOf(
                                AiToolCall(
                                    "call_ml",
                                    "run_command",
                                    JSONObject().put("command", script).put("purpose", "write script").toString(),
                                ),
                            ),
                        )
                    }
                    val replies = ArrayDeque(
                        listOf(
                            AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))),
                            AgentReply.Finished(AgentText.Literal("done")),
                        ),
                    )
                    agent.start("run script", next = { _, _ -> replies.removeFirst() }, approval = approval)
                    assertTrue(
                        "Expected Asking for $approval/$action, got ${agent.state}",
                        await { agent.state is AgentState.Asking },
                    )
                    val asking = agent.state as AgentState.Asking
                    assertEquals(script, asking.step.command)

                    val inputWhileAsking = transport.input.toString()
                    assertFalse("No script content may enter PTY before confirmation", inputWhileAsking.contains("cat <<"))
                    assertFalse("No script wrapper prefix may enter PTY before confirmation", inputWhileAsking.contains("__ZT_AI_BEGIN_"))
                    assertFalse("No end marker may enter PTY before confirmation", inputWhileAsking.contains("__ZT_AI_END_"))
                    assertFalse("No command eval may enter PTY before confirmation", inputWhileAsking.contains("command eval"))

                    val beforeDecisionLen = transport.input.length
                    if (action == "decline") {
                        agent.answer(false)
                        assertTrue(await { agent.state is AgentState.Finished })
                    } else {
                        agent.stop()
                        assertTrue(await { agent.state is AgentState.Stopped })
                    }
                    val afterDecision = transport.input.substring(beforeDecisionLen)
                    assertFalse("Decline/stop must not submit script", afterDecision.contains("cat <<"))
                    assertFalse("Decline/stop must not submit encoded script", afterDecision.contains("command eval"))
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun approvedMultilineScriptSubmitsSingleEncodedUnitAndPreservesVerbatimHistory() = runBlocking {
        val script = "cat <<'EOF'\n你好 世界\nsingle ' double \" backslash \\ dollar \$HOME\nEOF"
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val screen = "user@host:~$ "
        val capPattern = Regex("'__ZT_AI_CAP_' '(\\d+_[0-9a-z]+_)'")
        val suffixPattern = Regex("'__ZT_AI_BEGIN_' '(\\d+_[0-9a-z]+_)'")
        val screenProvider = {
            val raw = transport.input.toString()
            val capMatch = capPattern.findAll(raw).lastOrNull()
            val suffixMatch = suffixPattern.findAll(raw).lastOrNull()
            buildString {
                append(screen)
                if (capMatch != null) {
                    append("\n__ZT_AI_CAP_${capMatch.groupValues[1]}:42:0\n")
                }
                if (suffixMatch != null) {
                    val s = suffixMatch.groupValues[1]
                    append("\n__ZT_AI_BEGIN_$s\n你好 世界\nsingle ' double \" backslash \\ dollar \$HOME\n\n__ZT_AI_END_${s}0\nuser@host:~$ ")
                }
            }
        }
        val (agent, scope) = agent(transport, screenProvider)
        try {
            val step = AgentStep(script, AgentText.Literal("run heredoc"), toolCallId = "call_run")
            val ai = AgentTurn.Ai().also {
                it.finalize(
                    "",
                    listOf(
                        AiToolCall(
                            "call_run",
                            "run_command",
                            JSONObject().put("command", script).put("purpose", "run heredoc").toString(),
                        ),
                    ),
                )
            }
            val replies = ArrayDeque(
                listOf(
                    AgentReply.Run(step, AgentReplyMeta(entries = listOf(ai))),
                    AgentReply.Finished(AgentText.Literal("done")),
                ),
            )
            agent.start("run", next = { _, _ -> replies.removeFirst() }, approval = AiApproval.None)
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Finished })

            val scriptWrites = writes.filter { it.contains("printf '%s%s\\n' '__ZT_AI_BEGIN_'") }
            assertEquals("Script must be submitted in a single write", 1, scriptWrites.size)
            val submitted = scriptWrites.single()
            assertFalse("Encoded submission must not contain literal LF", submitted.contains('\n'))
            assertFalse("Encoded submission must not contain literal TAB", submitted.contains('\t'))
            assertFalse("Encoded submission must not depend on base64", submitted.contains("base64"))
            assertTrue("Encoded submission must end with CR", submitted.endsWith("\r"))

            val commandTurn = agent.chatState.value.entries.filterIsInstance<AgentTurn.Command>().single()
            assertTrue(commandTurn.ran)
            assertEquals(script, commandTurn.step.command)
            assertEquals(
                listOf("你好 世界", "single ' double \" backslash \\ dollar \$HOME", "[exit code: 0]"),
                commandTurn.output,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tabOnlyCommandUsesEncodedScriptSubmissionWithoutLiteralTab() = runBlocking {
        val script = "printf '%s\\t%s\\n' a\tb"
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val capPattern = Regex("'__ZT_AI_CAP_' '(\\d+_[0-9a-z]+_)'")
        val suffixPattern = Regex("'__ZT_AI_BEGIN_' '(\\d+_[0-9a-z]+_)'")
        val screenProvider = {
            val raw = transport.input.toString()
            val capMatch = capPattern.findAll(raw).lastOrNull()
            val suffixMatch = suffixPattern.findAll(raw).lastOrNull()
            buildString {
                append("user@host:~$ ")
                if (capMatch != null) append("\n__ZT_AI_CAP_${capMatch.groupValues[1]}:42:0\n")
                if (suffixMatch != null) {
                    val s = suffixMatch.groupValues[1]
                    append("\n__ZT_AI_BEGIN_$s\na\tb\n\n__ZT_AI_END_${s}0\n")
                }
            }
        }
        val (agent, scope) = agent(transport, screenProvider)
        try {
            val step = AgentStep(script, AgentText.Literal("tab cmd"), toolCallId = "call_tab")
            val replies = ArrayDeque(
                listOf(
                    AgentReply.Run(step),
                    AgentReply.Finished(AgentText.Literal("done")),
                ),
            )
            agent.start("run", next = { _, _ -> replies.removeFirst() }, approval = AiApproval.Every)
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Finished })

            assertFalse("Literal TAB must never be written to PTY", writes.any { '\t' in it })
            assertEquals(1, writes.count { it.contains("printf '%b'") && it.contains("__ZT_AI_BEGIN_") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bareCrCommandIsRejectedWithoutForwardingToPty() = runBlocking {
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val (agent, scope) = agent(transport, {
            val marker = probeMarkerPattern.findAll(transport.input).map { it.value }.lastOrNull()
            if (marker == null) "" else "\n${marker}0\n"
        })
        try {
            val step = AgentStep("ls\rid_rsa", AgentText.Literal("bad"), toolCallId = "c_cr")
            agent.start("run", next = { _, _ -> AgentReply.Run(step) }, approval = AiApproval.Every)
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Failed })
            assertFalse("Bare CR command must not be typed to PTY", writes.any { it.contains("id_rsa") })
            assertTrue(agent.chatState.value.entries.filterIsInstance<AgentTurn.Command>().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun incompatibleShellAbortsWithoutRanTrueOrSubsequentBatchCalls() = runBlocking {
        val script = "echo one\necho two"
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answeredProbes = mutableSetOf<String>()
        val screenProvider = {
            // Answer startup prompt probe, but never answer the POSIX capability probe (simulates fish/csh).
            val marker = probeMarkerPattern.findAll(transport.input)
                .map { it.value }
                .lastOrNull { it !in answeredProbes }
            if (marker == null) "" else {
                answeredProbes += marker
                "\n${marker}0\n"
            }
        }
        val agent = TerminalAgent(
            scope, transport, screenProvider, { true },
            typingDelayMs = 1, pollDelayMs = 10, watchDelayMs = 20, probeTimeoutMs = 80,
        )
        try {
            val step1 = AgentStep(script, AgentText.Literal("run 1"), toolCallId = "c1")
            val step2 = AgentStep("echo after", AgentText.Literal("run 2"), toolCallId = "c2")
            val ai = AgentTurn.Ai().also {
                it.finalize(
                    "",
                    listOf(
                        AiToolCall("c1", "run_command", JSONObject().put("command", script).put("purpose", "run 1").toString()),
                        AiToolCall("c2", "run_command", JSONObject().put("command", "echo after").put("purpose", "run 2").toString()),
                    ),
                )
            }
            var nextCalls = 0
            agent.start(
                "run",
                next = { _, _ ->
                    nextCalls++
                    AgentReply.Run(step1, AgentReplyMeta(entries = listOf(ai)))
                },
                approval = AiApproval.Every,
            )
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Failed })
            assertEquals("Must not continue batch after capability failure", 1, nextCalls)
            assertFalse("Incompatible shell must not receive script submission", writes.any { it.contains("__ZT_AI_BEGIN_") })
            assertFalse("Subsequent batch call must not be written", writes.any { it.contains("echo after") })
            assertTrue(
                "Must not record ran=true Command on capability failure",
                agent.chatState.value.entries.filterIsInstance<AgentTurn.Command>().isEmpty(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun oversizedScriptAbortsWithoutProbingOrRunningBatch() = runBlocking {
        val oversized = "'".repeat(1000) + "\necho end"
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val (agent, scope) = agent(transport, {
            val marker = probeMarkerPattern.findAll(transport.input).map { it.value }.lastOrNull()
            if (marker == null) "" else "\n${marker}0\n"
        })
        try {
            val step = AgentStep(oversized, AgentText.Literal("too big"), toolCallId = "c_big")
            agent.start("run", next = { _, _ -> AgentReply.Run(step) }, approval = AiApproval.Every)
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Failed })
            assertFalse("Oversized script must abort before capability probe", writes.any { it.contains("__ZT_AI_CAP_") })
            assertTrue(agent.chatState.value.entries.filterIsInstance<AgentTurn.Command>().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun scriptOutputExtractionCoversEdgeCases() {
        val begin = "__ZT_AI_BEGIN_1_t_"
        val end = "__ZT_AI_END_1_t_"

        // 1. Script with no output (empty line from trailing printf '\n' stripped).
        val noOutputAfter = "prompt$ \n$begin\n\n${end}0\nprompt$ "
        assertEquals(listOf("[exit code: 0]"), agentScriptOutputLines("prompt$ ", noOutputAfter, begin, end))

        // 2. Output without trailing LF vs with trailing LF, plus non-zero exit code.
        val noTrailLf = "$begin\npartial${end}2\n"
        assertEquals(listOf("partial[exit code: 2]"), agentScriptOutputLines("", noTrailLf, begin, end))
        val withTrailLf = "$begin\nline1\n\n${end}7\n"
        assertEquals(listOf("line1", "[exit code: 7]"), agentScriptOutputLines("", withTrailLf, begin, end))

        // 3. No begin and no end anchor (e.g. unchanged screen on timeout): never return old screen lines.
        val oldScreen = (1..20).joinToString("\n") { "old-$it" }
        assertEquals(emptyList<String>(), agentScriptOutputLines(oldScreen, oldScreen, begin, end))
        assertEquals(emptyList<String>(), agentScriptOutputLines(oldScreen, "$oldScreen\n^C\nprompt$ ", begin, end))

        // 4. Begin anchor present but timed out before end anchor.
        assertEquals(listOf("step1", "step2"), agentScriptOutputLines(oldScreen, "$oldScreen\n$begin\nstep1\nstep2", begin, end))

        // 5. Large output scrolled beginMarker off screen while endMarker confirms execution.
        val before = "old prompt line 1\nold prompt line 2\nuser@host:~$ "
        val newLines = (1..150).map { "line-$it" }
        val after = (listOf("wrapped echo '__ZT_AI_BEGIN_' '1_t_'") + newLines + listOf("", "${end}0")).joinToString("\n")
        val extracted = agentScriptOutputLines(before, after, begin, end)
        assertFalse(extracted.any { it.contains("old prompt line") })
        assertFalse(extracted.contains(begin))
        assertTrue(extracted.contains("line-150"))
        assertEquals("[exit code: 0]", extracted.last())
    }

    @Test
    fun timedOutScriptAbortsBatchWithInterruptedStageAndNeverSubmitsSubsequentToolCall() = runBlocking {
        val script = "echo step1\nsleep 100"
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val capPattern = Regex("'__ZT_AI_CAP_' '(\\d+_[0-9a-z]+_)'")
        val suffixPattern = Regex("'__ZT_AI_BEGIN_' '(\\d+_[0-9a-z]+_)'")
        val answeredProbes = mutableSetOf<String>()
        val screenProvider = {
            val raw = transport.input.toString()
            val probeMarker = probeMarkerPattern.findAll(raw).map { it.value }.lastOrNull { it !in answeredProbes }
            if (probeMarker != null) answeredProbes += probeMarker
            val capMatch = capPattern.findAll(raw).lastOrNull()
            val suffixMatch = suffixPattern.findAll(raw).lastOrNull()
            buildString {
                append("user@host:~$ ")
                answeredProbes.forEach { append("\n${it}0\n") }
                if (capMatch != null) {
                    append("\n__ZT_AI_CAP_${capMatch.groupValues[1]}:42:0\n")
                }
                if (suffixMatch != null) {
                    // Emit begin marker and partial output, but never emit end marker so stepTimeoutMs fires.
                    append("\n__ZT_AI_BEGIN_${suffixMatch.groupValues[1]}\nstep1\n")
                }
            }
        }
        val agent = TerminalAgent(
            scope, transport, screenProvider, { true },
            typingDelayMs = 1, pollDelayMs = 10, watchDelayMs = 20, stepTimeoutMs = 90, probeTimeoutMs = 150,
        )
        try {
            val step1 = AgentStep(script, AgentText.Literal("run script"), toolCallId = "c1")
            val ai = AgentTurn.Ai().also {
                it.finalize(
                    "",
                    listOf(
                        AiToolCall("c1", "run_command", JSONObject().put("command", script).put("purpose", "run script").toString()),
                        AiToolCall("c2", "run_command", JSONObject().put("command", "echo dependent_after").put("purpose", "next").toString()),
                    ),
                )
            }
            var nextCalls = 0
            agent.start(
                "run batch",
                next = { _, _ ->
                    nextCalls++
                    AgentReply.Run(step1, AgentReplyMeta(entries = listOf(ai)))
                },
                approval = AiApproval.Every,
            )
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Failed })

            assertEquals("Timed-out script must stop the batch without requesting next tool", 1, nextCalls)
            assertTrue("Timed-out script must send Ctrl-C", writes.any { it == "\u0003" })
            assertFalse("Subsequent dependent command must never be submitted", writes.any { it.contains("dependent_after") })
            assertTrue(
                "Timed-out script must not be recorded as ran=true Command",
                agent.chatState.value.entries.filterIsInstance<AgentTurn.Command>().isEmpty(),
            )

            // Verify settled CancelledToolCall entries via next task history.
            val nextHistories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "follow-up",
                next = { _, history ->
                    nextHistories += history
                    AgentReply.Finished(AgentText.Literal("done"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val settled = nextHistories.single().filterIsInstance<AgentTurn.CancelledToolCall>()
            assertEquals(2, settled.size)
            assertEquals("c1", settled[0].step.toolCallId)
            assertEquals(AgentTurn.CancelStage.Interrupted, settled[0].stage)
            assertEquals(listOf("step1"), settled[0].output)
            assertTrue(settled[0].reason?.contains("did not finish in time") == true)
            assertEquals("c2", settled[1].step.toolCallId)
            assertEquals(AgentTurn.CancelStage.NotSubmitted, settled[1].stage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun scriptWriteTimeoutOnLiveSessionKeepsPendingCtrlCAndDoesNotMarkDisconnected() = runBlocking {
        val script = "echo one\necho two"
        val blockScriptWrite = CompletableDeferred<Unit>()
        val scriptWriteEntered = CompletableDeferred<Unit>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            val s = String(bytes, StandardCharsets.UTF_8)
            if (s.contains("__ZT_AI_BEGIN_")) {
                scriptWriteEntered.complete(Unit)
                blockScriptWrite.await()
            }
        })
        val capPattern = Regex("'__ZT_AI_CAP_' '(\\d+_[0-9a-z]+_)'")
        val answeredProbes = mutableSetOf<String>()
        val screenProvider = {
            val raw = transport.input.toString()
            val probeMarker = probeMarkerPattern.findAll(raw).map { it.value }.lastOrNull { it !in answeredProbes }
            if (probeMarker != null) answeredProbes += probeMarker
            val capMatch = capPattern.findAll(raw).lastOrNull()
            buildString {
                append("user@host:~$ ")
                answeredProbes.forEach { append("\n${it}0\n") }
                if (capMatch != null) append("\n__ZT_AI_CAP_${capMatch.groupValues[1]}:42:0\n")
            }
        }
        val (agent, scope) = agent(transport, screenProvider, writeTimeoutMs = 60)
        try {
            val step1 = AgentStep(script, AgentText.Literal("run"), toolCallId = "c1")
            val ai = AgentTurn.Ai().also {
                it.finalize(
                    "",
                    listOf(
                        AiToolCall("c1", "run_command", JSONObject().put("command", script).put("purpose", "run").toString()),
                        AiToolCall("c2", "run_command", JSONObject().put("command", "echo dependent").put("purpose", "next").toString()),
                    ),
                )
            }
            agent.start(
                "run",
                next = { _, _ -> AgentReply.Run(step1, AgentReplyMeta(entries = listOf(ai))) },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            scriptWriteEntered.await()

            assertTrue(await { agent.state is AgentState.Failed })
            assertFalse("Live terminal with timed-out write must not be treated as Ended", agent.state is AgentState.Ended)
            assertFalse("Subsequent batch call must not be written", transport.input.contains("dependent"))

            blockScriptWrite.complete(Unit)
            val beforeNextTask = transport.input.length
            val nextHistories = mutableListOf<List<AgentTurn>>()
            agent.start(
                "recover",
                next = { _, history ->
                    nextHistories += history
                    AgentReply.Finished(AgentText.Literal("ok"))
                },
                approval = AiApproval.None,
            )
            assertTrue(await { agent.state is AgentState.Finished })
            val writtenOnNext = transport.input.substring(beforeNextTask)
            assertTrue("Expected pending ^C before next task probe, got: $writtenOnNext", writtenOnNext.startsWith("\u0003"))

            val settled = nextHistories.single().filterIsInstance<AgentTurn.CancelledToolCall>()
            assertEquals(AgentTurn.CancelStage.SubmissionUncertain, settled[0].stage)
            assertEquals(AgentTurn.CancelStage.NotSubmitted, settled[1].stage)
        } finally {
            blockScriptWrite.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun capabilityProbeUsesUniqueVariableAndCleansUpWithoutClobbering() = runBlocking {
        val writes = CopyOnWriteArrayList<String>()
        val transport = FakeTransport(onWrite = { _, bytes ->
            writes += String(bytes, StandardCharsets.UTF_8)
        })
        val capPattern = Regex("'__ZT_AI_CAP_' '(\\d+_[0-9a-z]+_)'")
        val suffixPattern = Regex("'__ZT_AI_BEGIN_' '(\\d+_[0-9a-z]+_)'")
        val answeredProbes = mutableSetOf<String>()
        val screenProvider = {
            val raw = transport.input.toString()
            val probeMarker = probeMarkerPattern.findAll(raw).map { it.value }.lastOrNull { it !in answeredProbes }
            if (probeMarker != null) answeredProbes += probeMarker
            val capMatch = capPattern.findAll(raw).lastOrNull()
            val suffixMatch = suffixPattern.findAll(raw).lastOrNull()
            buildString {
                append("user@host:~$ ")
                answeredProbes.forEach { append("\n${it}0\n") }
                if (capMatch != null) append("\n__ZT_AI_CAP_${capMatch.groupValues[1]}:42:0\n")
                if (suffixMatch != null) append("\n__ZT_AI_BEGIN_${suffixMatch.groupValues[1]}\nok\n\n__ZT_AI_END_${suffixMatch.groupValues[1]}0\n")
            }
        }
        val (agent, scope) = agent(transport, screenProvider)
        try {
            val step = AgentStep("echo ok\necho done", AgentText.Literal("script"), toolCallId = "c_cap")
            val replies = ArrayDeque(
                listOf(
                    AgentReply.Run(step),
                    AgentReply.Finished(AgentText.Literal("done")),
                ),
            )
            agent.start("run", next = { _, _ -> replies.removeFirst() }, approval = AiApproval.None)
            assertTrue(await { agent.state is AgentState.Asking })
            agent.answer(true)
            assertTrue(await { agent.state is AgentState.Finished })

            val probeWrite = writes.first { it.contains("__ZT_AI_CAP_") }
            assertFalse("Probe must not clobber fixed __zt_v", probeWrite.startsWith("__zt_v="))
            val capId = capPattern.find(probeWrite)!!.groupValues[1]
            assertTrue(probeWrite.contains("__zt_v_${capId}=0"))
            assertTrue(probeWrite.contains("unset -v __zt_v_${capId}"))
        } finally {
            scope.cancel()
        }
    }

    // endregion

    /** Records what the compaction backend was asked to summarize and answers with a fixed summary. */
    private class FakeChatOps : AiChatOps {
        val summarized = mutableListOf<List<AgentTurn>>()
        override suspend fun summarize(entries: List<AgentTurn>): AiSummary {
            summarized += entries.toList()
            return AiSummary.Done("summary text")
        }
    }
}
