package dev.zerotermux.terminal

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
    private class FakeTransport : TerminalTransport {
        val input = StringBuilder()
        val exit = MutableStateFlow<Int?>(null)
        override val output: Flow<ByteArray> = MutableSharedFlow()
        override val exitStatus: StateFlow<Int?> = exit
        override suspend fun write(bytes: ByteArray) {
            input.append(String(bytes, StandardCharsets.UTF_8))
        }
        override fun resize(columns: Int, rows: Int) {}
        override fun close() {}
    }

    private fun agent(
        transport: FakeTransport,
        screen: () -> String,
        alive: () -> Boolean = { true },
        stepTimeoutMs: Long = 300_000,
        probeTimeoutMs: Long = 500,
        answerProbe: Boolean = true,
    ): Pair<TerminalAgent, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Same combination the workspace makes: the transport's exit status plus the app's link state.
        // A real shell answers the startup probe with marker+digit on screen; the fake does the
        // same so step tests run unchanged — answerProbe = false leaves the foreground "busy".
        var probeAnswered = false
        val screenText = {
            val base = screen()
            if (!answerProbe || probeAnswered) {
                base
            } else {
                val marker = probeMarkerPattern.findAll(transport.input).lastOrNull()?.value
                if (marker == null) {
                    base
                } else {
                    probeAnswered = true
                    "$base\n$marker" + "0\n"
                }
            }
        }
        val agent = TerminalAgent(
            scope, transport, screenText, { transport.exitStatus.value == null && alive() },
            typingDelayMs = 1, pollDelayMs = 10, watchDelayMs = 20,
            stepTimeoutMs = stepTimeoutMs, probeTimeoutMs = probeTimeoutMs,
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
     * The screen after a step: the command's echo, its output, then the marker echo typed
     * as its own input line and the shell's marker+status answer.
     */
    private fun finishedScreen(command: String, outputLine: String, marker: String, code: Int = 0) =
        "user@host:~$ $command\n$outputLine\nuser@host:~$ echo ${marker}\$?\n$marker$code\nuser@host:~$ "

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
            // as a glob and refuses with "no matches found".
            assertTrue(await { transport.input.contains("echo one") && transport.input.endsWith("\r") })
            val markerEarly = markerOf(transport.input.toString(), 1)
            assertTrue(transport.input.contains("${markerEarly}\$?"))
            assertFalse(transport.input.contains("\\\$?"))
            // No marker yet: the AI must not be asked for a second step.
            Thread.sleep(150)
            assertEquals(1, calls.size)

            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo one", "output one", marker)
            assertTrue(await { calls.size == 2 })
            val first = calls[1].single()
            assertEquals("echo one", first.step.command)
            assertTrue(first.output.any { it.contains("output one") })
            assertTrue(first.output.any { it.contains("[exit code: 0]") })
            assertTrue(first.output.none { it.contains("__ZT_AI_END") })

            // The second step gets its own marker; only its marker completes it.
            assertTrue(await { transport.input.contains("echo two") && transport.input.endsWith("\r") })
            val marker2 = markerOf(transport.input.toString(), 2)
            screen = finishedScreen("echo two", "output two", marker2, code = 1)
            assertTrue(await { calls.size == 3 })
            assertTrue(await { agent.state is AgentState.Finished })
            assertTrue(calls[2].last().output.any { it.contains("[exit code: 1]") })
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
            assertTrue(await { transport.input.contains("echo hi") && transport.input.endsWith("\r") })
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
            // The probe answered itself; the AI's first request sees an empty history.
            assertTrue(await { calls.size == 1 })
            assertTrue(calls[0].isEmpty())
            // The real step then runs to completion as usual.
            assertTrue(await { transport.input.contains("echo hi") && transport.input.endsWith("\r") })
            val marker = markerOf(transport.input.toString(), 1)
            screen = finishedScreen("echo hi", "hi", marker)
            assertTrue(await { agent.state is AgentState.Finished })
            // The probe reached the terminal but never became a turn.
            assertTrue(transport.input.contains("__ZT_AI_PROBE_"))
            calls.forEach { history ->
                history.forEach { assertFalse(it.step.command.contains("__ZT_AI_PROBE")) }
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
            val timedOut = calls[1].single()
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
}
