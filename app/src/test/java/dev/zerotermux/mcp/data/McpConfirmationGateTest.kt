package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessZone
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.mcp.McpPendingConfirmation
import dev.zerotermux.mcp.McpReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [McpConfirmationGate]: state-flow exposure via [McpConfirmationGate.entries],
 * verdict callbacks, and timeout handling.
 */
class McpConfirmationGateTest {

    @Test
    fun entryApprovalExecutesCommandAndClearsPending() = runBlocking {
        var clock = 1_000L
        val gate = McpConfirmationGate(timeoutMs = 30_000L, now = { clock })
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "apt update")

        val deferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val entry = withTimeout(5_000) { gate.entries.first { it.isNotEmpty() } }.single()
        assertEquals("svc1", entry.serviceId)
        assertEquals("Test Service", entry.serviceName)
        assertEquals("7", entry.sessionKey)
        assertEquals(1L, entry.environmentId)
        assertEquals("apt update", entry.command)
        assertEquals(31_000L, entry.expiresAt)

        entry.answer(true)
        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertFalse(result.getBoolean("isError"))
        assertTrue(sessions.calls.any { it.startsWith("sessions.runCommand:7:apt update") })
        assertTrue(gate.entries.value.isEmpty())
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun entryDenialReturnsUserDeniedWithoutExecutingCommand() = runBlocking {
        val gate = McpConfirmationGate(timeoutMs = 30_000L, now = { 2_000L })
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "rm -rf /tmp/x")

        val deferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val entry = withTimeout(5_000) { gate.entries.first { it.isNotEmpty() } }.single()
        entry.answer(false)

        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertTrue(result.getBoolean("isError"))
        assertEquals("user_denied", result.getJSONObject("structuredContent").getJSONObject("error").getString("kind"))
        assertFalse(sessions.calls.any { it.startsWith("sessions.runCommand") })
        assertTrue(gate.entries.value.isEmpty())
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun unknownConfirmationIdIsIgnored() = runBlocking {
        val gate = McpConfirmationGate()
        gate.answer("missing-id", run = true)
        val deferred = async {
            gate.request(
                McpPendingConfirmation(
                    id = "req-1",
                    serviceId = "svc1",
                    serviceName = "Service",
                    sessionKey = "7",
                    environmentId = 1L,
                    command = "echo hi",
                    createdAt = 100L,
                ),
            )
        }
        val entry = withTimeout(5_000) { gate.entries.first { it.isNotEmpty() } }.single()
        gate.answer("other-id", run = false)
        assertTrue(deferred.isActive)

        entry.answer(true)
        assertTrue(deferred.await())
    }

    @Test
    fun timedOutRequestReturnsDeniedAndClearsPending() = runBlocking {
        val delayStarted = CompletableDeferred<Unit>()
        val delayTrigger = CompletableDeferred<Unit>()
        var observedDelayMs = -1L
        val gate = McpConfirmationGate(
            timeoutMs = 60_000L,
            now = { 10_000L },
            delayFn = { ms ->
                observedDelayMs = ms
                delayStarted.complete(Unit)
                delayTrigger.await()
            },
        )
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "apt upgrade")

        val deferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val entry = withTimeout(5_000) { gate.entries.first { it.isNotEmpty() } }.single()
        withTimeout(5_000) { delayStarted.await() }
        assertEquals(70_000L, entry.expiresAt)
        assertEquals(60_000L, observedDelayMs)

        delayTrigger.complete(Unit)

        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertTrue(result.getBoolean("isError"))
        assertEquals("user_denied", result.getJSONObject("structuredContent").getJSONObject("error").getString("kind"))
        assertFalse(sessions.calls.any { it.startsWith("sessions.runCommand") })
        assertTrue(gate.entries.value.isEmpty())
        assertTrue(gate.pending.value.isEmpty())

        // Late answer after timeout must be ignored.
        entry.answer(true)
        assertTrue(gate.entries.value.isEmpty())
    }

    @Test
    fun answeredRequestBeforeTimeoutCancelsTimerAndExecutesCommand() = runBlocking {
        val delayStarted = CompletableDeferred<Unit>()
        val delayTrigger = CompletableDeferred<Unit>()
        var delayCancelled = false
        val gate = McpConfirmationGate(
            timeoutMs = 60_000L,
            now = { 5_000L },
            delayFn = {
                delayStarted.complete(Unit)
                try {
                    delayTrigger.await()
                } catch (e: CancellationException) {
                    delayCancelled = true
                    throw e
                }
            },
        )
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "ls -la")

        val deferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val entry = withTimeout(5_000) { gate.entries.first { it.isNotEmpty() } }.single()
        withTimeout(5_000) { delayStarted.await() }

        entry.answer(true)
        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertFalse(result.getBoolean("isError"))
        assertTrue(sessions.calls.any { it.startsWith("sessions.runCommand:7:ls -la") })
        assertTrue(delayCancelled)
    }
}
