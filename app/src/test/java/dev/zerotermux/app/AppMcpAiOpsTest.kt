package dev.zerotermux.app

import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentReplyMeta
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.data.AiKeyStore
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.data.FakePreferences
import dev.zerotermux.mcp.McpAiChatEntry
import dev.zerotermux.mcp.McpAiCheckResult
import dev.zerotermux.mcp.McpAiConnectionPatch
import dev.zerotermux.mcp.McpAiSettingsPatch
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.ssh.data.KeyValueStorage
import dev.zerotermux.ssh.data.PrivateKeySealer
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import dev.zerotermux.terminal.TerminalWorkspace
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMcpAiOpsTest {

    private class MemoryStorage : KeyValueStorage {
        val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
        override fun remove(key: String) {
            values.remove(key)
        }
    }

    private class ReversingSealer : PrivateKeySealer {
        override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
        override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
    }

    private class EchoMarkerTransport : TerminalTransport {
        private val out = MutableSharedFlow<ByteArray>(extraBufferCapacity = 32)
        val exit = MutableStateFlow<Int?>(null)
        private val probePattern = Regex("__ZT_AI_PROBE_\\d+_[0-9a-z]+_")
        private val endPattern = Regex("__ZT_AI_END_\\d+_[0-9a-z]+_")
        private val seenMarkers = mutableSetOf<String>()
        private val typed = StringBuilder()
        private val screen = StringBuilder()

        override val output: Flow<ByteArray> = out
        override val exitStatus: StateFlow<Int?> = exit

        fun screenText(): String = synchronized(screen) { screen.toString() }

        override suspend fun write(bytes: ByteArray) {
            val text = String(bytes, StandardCharsets.UTF_8)
            synchronized(typed) {
                typed.append(text)
                for (match in probePattern.findAll(typed)) {
                    val probe = match.value
                    if (seenMarkers.add(probe)) {
                        val line = "\r\n${probe}0\r\n"
                        synchronized(screen) { screen.append(line) }
                        out.tryEmit(line.toByteArray(StandardCharsets.UTF_8))
                    }
                }
                for (match in endPattern.findAll(typed)) {
                    val end = match.value
                    if (seenMarkers.add(end)) {
                        val line = "\r\nok\r\n${end}0\r\n"
                        synchronized(screen) { screen.append(line) }
                        out.tryEmit(line.toByteArray(StandardCharsets.UTF_8))
                    }
                }
            }
        }

        override fun resize(size: TerminalSize) {}
        override fun close() {}
    }

    private val keyStorage = MemoryStorage()
    private val keys = AiKeyStore(keyStorage, ReversingSealer())
    private val store = AiSettingsStore(FakePreferences(emptyMap()), keys)

    private fun ops(
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        check: suspend (AiConnection, String?) -> AiCheck = { _, _ -> AiCheck.Reachable(120) },
        models: suspend (AiFormat, String, String?) -> List<String> = { _, _, _ -> listOf("gpt-5", "gpt-5-mini") },
        next: suspend (String, List<AgentTurn>, AgentContext) -> AgentReply = { _, _, _ ->
            AgentReply.Finished(AgentText.Literal("Done"))
        },
        sessions: Map<String, AppMcpAiOps.SessionBinding> = emptyMap(),
    ): Pair<AppMcpAiOps, TerminalWorkspace> {
        lateinit var workspace: TerminalWorkspace
        workspace = TerminalWorkspace(
            scope = scope,
            screenTextEnabled = { store.settings.value.ready },
            cursorBlinkEnabled = { false },
            scrollbackLines = { 200 },
            readScreen = { key ->
                (workspace.transport(key)?.delegate as? EchoMarkerTransport)?.screenText().orEmpty()
            },
        )
        val aiOps = AppMcpAiOps(
            store = store,
            checkConnection = check,
            listModels = models,
            nextReply = next,
            workspace = workspace,
            resolveSession = { key -> sessions[key] },
            resolveText = { text ->
                when (text) {
                    is AgentText.Literal -> text.text
                    is AgentText.Res -> "res:${text.id}"
                }
            },
            ensureRuntime = {},
        )
        return aiOps to workspace
    }

    private fun <T> ok(result: McpOpResult<T>): T =
        (result as? McpOpResult.Ok)?.value ?: error("expected Ok, got $result")

    @Test
    fun `read and modify manage settings and write-only api key`() = runBlocking {
        val (aiOps, _) = ops()
        val initial = ok(aiOps.read())
        assertFalse(initial.enabled)
        assertNull(initial.connection)

        val updated = ok(
            aiOps.modify(
                McpAiSettingsPatch(
                    enabled = true,
                    sendContext = false,
                    approval = "every",
                    connection = McpAiConnectionPatch(
                        format = "openai",
                        address = "https://api.example.com/v1",
                        model = "gpt-5",
                        apiKey = "sk-secret-key",
                        contextLength = 64000,
                        contextLengthSet = true,
                    ),
                ),
            ),
        )

        assertTrue(updated.enabled)
        assertFalse(updated.sendContext)
        assertEquals("every", updated.approval)
        val conn = updated.connection!!
        assertEquals("openai", conn.format)
        assertEquals("https://api.example.com/v1", conn.address)
        assertEquals("gpt-5", conn.model)
        assertTrue(conn.apiKeySet)
        assertEquals(64000, conn.contextLength)
        assertEquals("sk-secret-key", keys.apiKey())

        // Partial update keeps the stored key and changes only the model.
        val patched = ok(
            aiOps.modify(
                McpAiSettingsPatch(connection = McpAiConnectionPatch(model = "gpt-5-mini")),
            ),
        )
        assertEquals("gpt-5-mini", patched.connection!!.model)
        assertTrue(patched.connection!!.apiKeySet)
        assertEquals("sk-secret-key", keys.apiKey())

        // Clearing the connection removes both connection and key.
        val cleared = ok(aiOps.modify(McpAiSettingsPatch(clearConnection = true)))
        assertNull(cleared.connection)
        assertFalse(keys.hasStoredKey())
    }

    @Test
    fun `modify rejects invalid input atomically without partial writes`() = runBlocking {
        val (aiOps, _) = ops()
        val result = aiOps.modify(
            McpAiSettingsPatch(
                enabled = true,
                connection = McpAiConnectionPatch(
                    format = "openai",
                    address = "http://remote.example.com/v1",
                ),
            ),
        )
        val failed = (result as? McpOpResult.Failed)?.error as? McpToolError.Failed
            ?: error("expected Failed, got $result")
        assertEquals(McpFailReason.InvalidArgument, failed.reason)
        assertFalse(store.settings.value.enabled)
        assertNull(store.settings.value.connection)
    }

    @Test
    fun `check and models use saved or override connection`() = runBlocking {
        var seenKey: String? = null
        val (aiOps, _) = ops(
            check = { conn, key ->
                seenKey = key
                if (conn.address.contains("bad")) AiCheck.Failed(AiFailure.Unreachable)
                else AiCheck.Reachable(85)
            },
            models = { _, _, key ->
                seenKey = key
                listOf("claude-sonnet-4-5")
            },
        )

        val noConn = ok(aiOps.check(null))
        assertEquals(McpAiCheckResult.Failed("no_connection"), noConn)
        assertEquals(emptyList<String>(), ok(aiOps.models(null)))

        ok(
            aiOps.modify(
                McpAiSettingsPatch(
                    connection = McpAiConnectionPatch(
                        format = "anthropic",
                        address = "https://api.anthropic.com",
                        model = "claude-sonnet-4-5",
                        apiKey = "sk-saved",
                    ),
                ),
            ),
        )

        assertEquals(McpAiCheckResult.Ok(85), ok(aiOps.check(null)))
        assertNull(seenKey)

        assertEquals(
            McpAiCheckResult.Failed("unreachable"),
            ok(aiOps.check(McpAiConnectionPatch(address = "https://bad.example.com", apiKey = "sk-override"))),
        )
        assertEquals("sk-override", seenKey)
        assertEquals(listOf("claude-sonnet-4-5"), ok(aiOps.models(null)))
    }

    @Test
    fun `chat send and answer drive TerminalAgent through confirmation to completion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = EchoMarkerTransport()
            val binding = AppMcpAiOps.SessionBinding(
                context = AgentContext("debian", Distribution.Debian),
                alive = true,
                attachTransport = { transport },
            )
            var turn = 0
            val (aiOps, _) = ops(
                scope = scope,
                sessions = mapOf("1" to binding),
                next = { _, _history, _ ->
                    turn++
                    if (turn == 1) {
                        val aiTurn = AgentTurn.Ai().apply {
                            finalize("", listOf(dev.zerotermux.ai.AiToolCall("c1", "run_command", "{}")))
                        }
                        AgentReply.Run(
                            AgentStep("apt update", AgentText.Literal("Update package list"), toolCallId = "c1"),
                            AgentReplyMeta(entries = listOf(aiTurn)),
                        )
                    } else {
                        val aiTurn = AgentTurn.Ai().apply { finalize("All set.", emptyList()) }
                        AgentReply.Finished(AgentText.Literal("All set."), AgentReplyMeta(entries = listOf(aiTurn)))
                    }
                },
            )
            ok(
                aiOps.modify(
                    McpAiSettingsPatch(
                        enabled = true,
                        approval = "read-only",
                        connection = McpAiConnectionPatch(
                            format = "openai",
                            address = "https://api.example.com/v1",
                            model = "gpt-5",
                            apiKey = "sk-chat",
                        ),
                    ),
                ),
            )

            val missing = aiOps.chatHistory("999")
            assertTrue((missing as McpOpResult.Failed).error is McpToolError.NotFound)

            val awaiting = ok(aiOps.chatSend("1", "update packages"))
            assertEquals("awaiting", awaiting.status)
            assertNotNull(awaiting.awaiting)
            assertEquals("apt update", awaiting.awaiting!!.command)

            val done = ok(aiOps.chatAnswer("1", approved = true))
            assertEquals("idle", done.status)
            assertNull(done.awaiting)
            assertTrue(done.entries.any { it is McpAiChatEntry.Command && it.ran })
            assertTrue(done.entries.any { it is McpAiChatEntry.Ai && it.text == "All set." })
            assertEquals(done, ok(aiOps.chatHistory("1")))
        } finally {
            scope.cancel()
        }
    }
}
