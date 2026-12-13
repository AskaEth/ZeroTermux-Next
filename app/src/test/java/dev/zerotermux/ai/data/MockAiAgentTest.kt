package dev.zerotermux.ai.data

import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiSummary
import dev.zerotermux.ai.pendingToolCall
import dev.zerotermux.environment.PackageManager
import dev.zerotermux.environment.Distribution
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scripted package commands follow the environment's distribution through the shared
 * [PackageManager] table; an unknown system keeps the apt fallback. The history is the
 * conversation's entry list: a [AgentTurn.Human] opens the task and each
 * [AgentTurn.Command] counts one scripted step.
 */
class MockAiAgentTest {

    /** A task plus [size] already-run commands — the script's step counter. */
    private fun history(size: Int): List<AgentTurn> =
        listOf(AgentTurn.Human("task")) + (1..size).map {
            AgentTurn.Command(
                AgentStep("true", AgentText.Literal("ok"), toolCallId = "c$it"),
                ran = true,
                output = emptyList(),
            )
        }

    /** The install step's command: two earlier steps (check, refresh) must have happened. */
    private suspend fun installCommand(distribution: Distribution?): String {
        val reply = MockAiAgent.next("安装 git", history(2), distribution)
        return (reply as AgentReply.Run).step.command
    }

    @Test
    fun packageManagerTableCoversEveryBucket() {
        assertEquals(PackageManager.Apt, PackageManager.of(Distribution.Debian))
        assertEquals(PackageManager.Apt, PackageManager.of(Distribution.Ubuntu))
        assertEquals(PackageManager.Apt, PackageManager.of(Distribution.Kali))
        assertEquals(PackageManager.Apk, PackageManager.of(Distribution.Alpine))
        assertEquals(PackageManager.Pkg, PackageManager.of(Distribution.Termux))
        assertEquals(PackageManager.Pacman, PackageManager.of(Distribution.Arch))
        assertEquals(PackageManager.Dnf, PackageManager.of(Distribution.Fedora))
        assertEquals(PackageManager.Dnf, PackageManager.of(Distribution.Rocky))
        assertEquals(PackageManager.Dnf, PackageManager.of(Distribution.OpenEuler))
        assertEquals(PackageManager.Zypper, PackageManager.of(Distribution.OpenSuse))
        assertEquals(PackageManager.XbpsInstall, PackageManager.of(Distribution.Void))
        assertNull(PackageManager.of(Distribution.Other))
        assertNull(PackageManager.of(null))
    }

    @Test
    fun installOnArchUsesPacman() = runBlocking {
        assertTrue(installCommand(Distribution.Arch).contains("pacman"))
    }

    @Test
    fun installOnFedoraUsesDnf() = runBlocking {
        assertTrue(installCommand(Distribution.Fedora).contains("dnf"))
    }

    @Test
    fun installOnOpenSuseUsesZypper() = runBlocking {
        assertTrue(installCommand(Distribution.OpenSuse).contains("zypper"))
    }

    @Test
    fun installOnVoidUsesXbps() = runBlocking {
        assertTrue(installCommand(Distribution.Void).contains("xbps-install"))
    }

    @Test
    fun installOnKaliUsesApt() = runBlocking {
        assertTrue(installCommand(Distribution.Kali).contains("apt"))
    }

    @Test
    fun installOnAnUnknownSystemFallsBackToApt() = runBlocking {
        assertTrue(installCommand(null).contains("apt"))
        assertTrue(installCommand(Distribution.Other).contains("apt"))
    }

    // region conversation shape ----------------------------------------------

    @Test
    fun aCommandReplyCarriesAnAiEntryAndMatchingToolCallId() = runBlocking {
        val reply = MockAiAgent.next("安装 git", history(0), null)
        val run = reply as AgentReply.Run
        val ai = reply.meta.entries.single() as AgentTurn.Ai
        val call = ai.toolCalls.single()
        assertEquals("run_command", call.name)
        assertEquals(run.step.toolCallId, call.id)
        val args = JSONObject(call.arguments)
        assertEquals(run.step.command, args.getString("command"))
    }

    @Test
    fun anUnansweredToolCallIsAnsweredWithoutANewScriptStep() = runBlocking {
        // The first scripted step asks for `command -v git`; leave it unanswered.
        val first = MockAiAgent.next("安装 git", history(0), null) as AgentReply.Run
        val entries = history(0) + first.meta.entries +
            AgentTurn.Command(first.step, ran = true, output = emptyList())
        // That command is answered, so the next turn plans the refresh step — a new request.
        val second = MockAiAgent.next("安装 git", entries, null) as AgentReply.Run
        assertEquals("command -v git", first.step.command)
        assertTrue(second.step.command != first.step.command)

        // Now leave the second call unanswered: the fast path must return it verbatim,
        // not advance the script.
        val pending = entries + second.meta.entries
        assertEquals(second.step.toolCallId, pendingToolCall(pending)?.id)
        val third = MockAiAgent.next("安装 git", pending, null) as AgentReply.Run
        assertEquals(second.step, third.step)
        // And the meta stays empty: the AI entry is already in the conversation.
        assertTrue(third.meta.entries.isEmpty())
    }

    @Test
    fun aFinishedReplyStillRecordsAnAiEntry() = runBlocking {
        val reply = MockAiAgent.next("随便聊聊", history(0), null)
        assertTrue(reply is AgentReply.Finished)
        assertEquals(1, reply.meta.entries.size)
        assertTrue(reply.meta.entries.single() is AgentTurn.Ai)
    }

    @Test
    fun summarizeAnswersDone() = runBlocking {
        val summary = MockAiAgent.summarize(history(3))
        assertTrue(summary is AiSummary.Done)
    }

    // endregion
}
