package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiToolCall
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [ChatMessages.conversation] turns the conversation's entries into provider messages:
 * roles and blocks per format, compaction boundaries, skipped commands and the output
 * budgets that keep one step from flooding the request.
 */
class ChatMessagesTest {

    private fun ai(text: String = "", vararg calls: AiToolCall): AgentTurn.Ai =
        AgentTurn.Ai().also { it.finalize(text, calls.toList()) }

    private fun command(
        command: String = "ls",
        ran: Boolean = true,
        output: List<String> = listOf("file.txt"),
        toolCallId: String? = "call-1",
    ) = AgentTurn.Command(
        AgentStep(command, AgentText.Literal("look"), toolCallId = toolCallId),
        ran = ran,
        output = output,
    )

    private fun call(id: String = "call-1", command: String = "ls") =
        AiToolCall(id, "run_command", """{"command":"$command","purpose":"look"}""")

    private fun openAi(entries: List<AgentTurn>) =
        ChatMessages.conversation(AiFormat.OpenAi, entries).second

    private fun anthropic(entries: List<AgentTurn>) =
        ChatMessages.conversation(AiFormat.Anthropic, entries).second

    // region OpenAI shape ------------------------------------------------------

    @Test
    fun openAiMapsHumanAiAndCommandToRoles() {
        val messages = openAi(
            listOf(
                AgentTurn.Human("list files"),
                ai("let me look", call()),
                command(),
                ai("there is file.txt"),
            ),
        )
        assertEquals(4, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("list files", messages.getJSONObject(0).getString("content"))
        val assistant = messages.getJSONObject(1)
        assertEquals("assistant", assistant.getString("role"))
        assertEquals("let me look", assistant.getString("content"))
        val toolCalls = assistant.getJSONArray("tool_calls")
        assertEquals("call-1", toolCalls.getJSONObject(0).getString("id"))
        assertEquals(
            "run_command",
            toolCalls.getJSONObject(0).getJSONObject("function").getString("name"),
        )
        val tool = messages.getJSONObject(2)
        assertEquals("tool", tool.getString("role"))
        assertEquals("call-1", tool.getString("tool_call_id"))
        assertEquals("file.txt", tool.getString("content"))
        assertEquals("assistant", messages.getJSONObject(3).getString("role"))
    }

    @Test
    fun openAiToolOnlyReplyHasNullContent() {
        val messages = openAi(listOf(AgentTurn.Human("t"), ai("", call()), command()))
        val assistant = messages.getJSONObject(1)
        assertTrue(assistant.isNull("content"))
        assertEquals(1, assistant.getJSONArray("tool_calls").length())
    }

    @Test
    fun openAiSkippedAndEmptyCommandsStillAnswerTheCall() {
        val messages = openAi(
            listOf(
                AgentTurn.Human("t"),
                ai("", call("a"), call("b")),
                command(ran = false, output = emptyList(), toolCallId = "a"),
                command(output = emptyList(), toolCallId = "b"),
            ),
        )
        // Both calls get a tool result — the API refuses a request with an unanswered call.
        assertEquals("[The user skipped this command.]", messages.getJSONObject(2).getString("content"))
        assertEquals("[no output]", messages.getJSONObject(3).getString("content"))
    }

    @Test
    fun cancelledToolCallDistinguishesNeverRunUncertainAndInterrupted() {
        val stepA = AgentStep("echo a", AgentText.Literal("a"), toolCallId = "a")
        val stepB = AgentStep("echo b", AgentText.Literal("b"), toolCallId = "b")
        val stepC = AgentStep("echo c", AgentText.Literal("c"), toolCallId = "c")
        val entries = listOf(
            AgentTurn.Human("t"),
            ai("", call("a", "echo a"), call("b", "echo b"), call("c", "echo c")),
            AgentTurn.CancelledToolCall(stepA, AgentTurn.CancelStage.Interrupted, output = listOf("part")),
            AgentTurn.CancelledToolCall(stepB, AgentTurn.CancelStage.SubmissionUncertain),
            AgentTurn.CancelledToolCall(stepC, AgentTurn.CancelStage.NotSubmitted),
        )
        val openAiMessages = openAi(entries)
        assertTrue(openAiMessages.getJSONObject(2).getString("content").contains("part"))
        assertTrue(openAiMessages.getJSONObject(2).getString("content").contains("Interrupted"))
        assertTrue(openAiMessages.getJSONObject(3).getString("content").contains("submitting"))
        assertTrue(openAiMessages.getJSONObject(4).getString("content").contains("Cancelled before running"))

        val anthropicMessages = anthropic(entries)
        val results = anthropicMessages.getJSONObject(2).getJSONArray("content")
        assertEquals("a", results.getJSONObject(0).getString("tool_use_id"))
        assertEquals("b", results.getJSONObject(1).getString("tool_use_id"))
        assertEquals("c", results.getJSONObject(2).getString("tool_use_id"))
        assertTrue(results.getJSONObject(1).getString("content").contains("submitting"))
        assertTrue(results.getJSONObject(2).getString("content").contains("Cancelled before running"))
    }

    @Test
    fun openAiSkipsMarkersAndStreamingPlaceholders() {
        val streaming = AgentTurn.Ai() // never finalized
        val messages = openAi(
            listOf(
                AgentTurn.Human("t"),
                streaming,
                AgentTurn.ModelSwitched("other-model"),
                AgentTurn.Failed(AiFailure.Server),
                ai("done"),
            ),
        )
        assertEquals(2, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("done", messages.getJSONObject(1).getString("content"))
    }

    // endregion

    // region Anthropic shape ---------------------------------------------------

    @Test
    fun anthropicMergesConsecutiveSameRoleEntries() {
        val messages = anthropic(
            listOf(
                AgentTurn.Human("t"),
                ai("", call("a"), call("b")),
                command(output = listOf("one"), toolCallId = "a"),
                command(output = listOf("two"), toolCallId = "b"),
                ai("both done"),
            ),
        )
        // user, assistant(tool_use x2), user(tool_result x2), assistant(text) — 4 turns.
        assertEquals(4, messages.length())
        val results = messages.getJSONObject(2)
        assertEquals("user", results.getString("role"))
        val blocks = results.getJSONArray("content")
        assertEquals(2, blocks.length())
        assertEquals("tool_result", blocks.getJSONObject(0).getString("type"))
        assertEquals("a", blocks.getJSONObject(0).getString("tool_use_id"))
        assertEquals("b", blocks.getJSONObject(1).getString("tool_use_id"))
        val assistant = messages.getJSONObject(1)
        val toolUses = assistant.getJSONArray("content")
        assertEquals(2, toolUses.length())
        assertEquals("tool_use", toolUses.getJSONObject(0).getString("type"))
        assertEquals("a", toolUses.getJSONObject(0).getString("id"))
        assertEquals("run_command", toolUses.getJSONObject(0).getString("name"))
        assertEquals("ls", toolUses.getJSONObject(0).getJSONObject("input").getString("command"))
    }

    @Test
    fun anthropicPrependsAUserTurnWhenThePrefixEndsOnAssistant() {
        // A compaction boundary can leave an assistant reply first; Anthropic wants user first.
        val messages = anthropic(listOf(ai("earlier reply"), AgentTurn.Human("next")))
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("assistant", messages.getJSONObject(1).getString("role"))
    }

    @Test
    fun anthropicToolInputRejectsUnreadableArguments() {
        // Calls enter the history only after the backend validated their arguments, so an
        // unreadable arguments string is a bug — it must surface, not become an empty input.
        try {
            anthropic(listOf(AgentTurn.Human("t"), ai("", call().copy(arguments = "not json"))))
            fail("expected JSONException")
        } catch (e: JSONException) {
            // expected
        }
    }

    // endregion

    // region compaction ----------------------------------------------------------

    @Test
    fun compactionKeepsOnlyEntriesAfterTheLastMark() {
        val (summary, messages) = ChatMessages.conversation(
            AiFormat.OpenAi,
            listOf(
                AgentTurn.Human("old task"),
                ai("old reply"),
                AgentTurn.Compacted("the old task installed git"),
                AgentTurn.Human("new task"),
                ai("new reply"),
            ),
        )
        assertEquals("the old task installed git", summary)
        assertEquals(2, messages.length())
        assertEquals("new task", messages.getJSONObject(0).getString("content"))
        assertEquals("new reply", messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun noCompactionMeansNoSummaryAndEverythingSerializes() {
        val (summary, messages) = ChatMessages.conversation(
            AiFormat.OpenAi,
            listOf(AgentTurn.Human("t"), ai("r")),
        )
        assertNull(summary)
        assertEquals(2, messages.length())
    }

    // endregion

    // region output budgets -----------------------------------------------------

    @Test
    fun longLinesAreTailCutAndMarked() {
        val long = "x".repeat(600)
        val messages = openAi(
            listOf(AgentTurn.Human("t"), ai("", call()), command(output = listOf(long))),
        )
        val content = messages.getJSONObject(2).getString("content")
        assertTrue(content.startsWith("[output truncated]"))
        assertFalse(content.contains(long))
        assertEquals(500, content.lines().last().length)
    }

    @Test
    fun outputKeepsOnlyTheLastLines() {
        val output = (1..100).map { "line $it" }
        val messages = openAi(
            listOf(AgentTurn.Human("t"), ai("", call()), command(output = output)),
        )
        val content = messages.getJSONObject(2).getString("content")
        assertTrue(content.startsWith("[output truncated]"))
        assertTrue(content.contains("line 100"))
        assertFalse(content.contains("line 1\n"))
        assertFalse(content.contains("line 40\n"))
    }

    @Test
    fun totalOutputBudgetOmitsTheOldestCommands() {
        // Each command's rendered output is capped near 4000 chars; three of them exceed
        // the 48000-char total only with bigger budgets — use outputs sized to force it.
        val big = "y".repeat(500) // one line, tail-cut to 500
        val commands = (1..14).map { i ->
            ai("", call("c$i", "cmd$i")) to command(
                command = "cmd$i", output = List(9) { big }, toolCallId = "c$i",
            )
        }.flatMap { listOf(it.first, it.second) }
        val messages = openAi(listOf(AgentTurn.Human("t")) + commands)
        val toolMessages = (0 until messages.length()).map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
        val contents = toolMessages.map { it.getString("content") }
        // The newest outputs are kept; the oldest ones the budget cannot fit collapse
        // to the omitted marker — here exactly the first command's.
        assertEquals(1, contents.count { it.contains("[earlier output omitted]") })
        assertTrue(contents.first().contains("[earlier output omitted]"))
        assertTrue(contents.last().contains("y".repeat(100)))
    }

    // endregion
}
