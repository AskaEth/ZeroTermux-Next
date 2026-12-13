package dev.zerotermux.terminal.data

import dev.zerotermux.terminal.SessionObserverEnd
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.orderedTransport
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mock shell through the fan-out: an observer attached mid-session replays the same
 * bytes the surface collected, types through the same line editor, and sees the session
 * end — the contract the real pty and SSH transports now share.
 */
class MockShellFanoutTest {

    private fun bytes(text: String) = text.toByteArray(StandardCharsets.UTF_8)

    private suspend fun awaitTrue(timeoutMs: Long = 10_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(10)
        }
    }

    @Test(timeout = 15_000)
    fun observerReplaysEverythingTheSurfaceSaw() = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev")
        val surface = StringBuilder()
        val surfaceJob = launch {
            transport.output.collect { surface.append(String(it, StandardCharsets.UTF_8)) }
        }
        try {
            transport.resize(TerminalSize(80, 24))
            transport.write(bytes("ls\r"))
            // Let the echo land before the observer joins mid-session.
            awaitTrue { surface.contains("$ ls") }

            val observer = transport.attachObserver()
            val live = StringBuilder()
            val observerJob = launch {
                observer.output.collect { live.append(String(it, StandardCharsets.UTF_8)) }
            }
            transport.write(bytes("pwd\r"))
            awaitTrue { live.contains("pwd") && surface.contains("pwd") }
            // The collector shares this dispatcher; a few yields drain what is left.
            repeat(5) { yield() }
            observerJob.cancel()
            surfaceJob.cancel()

            val replayed = String(observer.snapshot, StandardCharsets.UTF_8) + live
            assertEquals(surface.toString(), replayed)
            assertTrue(observer.snapshotComplete)
        } finally {
            surfaceJob.cancel()
            transport.close()
        }
    }

    @Test(timeout = 15_000)
    fun observerInputTypesIntoTheSameShell() = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev")
        val surfaceJob = launch { transport.output.collect { } }
        try {
            // Attached before the first resize, so the whole session start is live output.
            val observer = transport.attachObserver()
            transport.resize(TerminalSize(80, 24))
            val live = StringBuilder()
            val observerJob = launch {
                observer.output.collect { live.append(String(it, StandardCharsets.UTF_8)) }
            }
            awaitTrue { live.contains("$ ") }
            observer.write(bytes("whoami\r"))
            awaitTrue { live.contains("whoami") }
            observerJob.cancel()
            surfaceJob.cancel()

            assertTrue(live.contains("dev@host"))
        } finally {
            surfaceJob.cancel()
            transport.close()
        }
    }

    @Test(timeout = 15_000)
    fun closingTheShellEndsItsObservers() = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev")
        val surfaceJob = launch { transport.output.collect { } }
        try {
            transport.resize(TerminalSize(80, 24))
            val observer = transport.attachObserver()
            val observerJob = launch { observer.output.collect { } }
            transport.close()
            withTimeout(10_000) { observerJob.join() }
            assertEquals(SessionObserverEnd.SessionEnded, observer.endReason.value)
            surfaceJob.cancel()
        } finally {
            surfaceJob.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun orderedWritesKeepSurfaceAndObserverInputInSequence() = runBlocking {
        val transport = MockShellTransport("dev", "host", "/home/dev")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ordered = orderedTransport(transport, scope)
        val surfaceJob = launch { ordered.output.collect { } }
        try {
            // The observer joins before the first resize so its live stream sees the shell.
            val observer = transport.attachObserver()
            ordered.resize(TerminalSize(80, 24))
            val live = StringBuilder()
            val observerJob = launch {
                observer.output.collect { live.append(String(it, StandardCharsets.UTF_8)) }
            }
            awaitTrue { live.contains("$ ") }

            // Interleaved writes must land in submission order: the line editor sees
            // "abcd" as typed, never a permutation of it.
            ordered.offer(bytes("a"))
            observer.write(bytes("b"))
            ordered.offer(bytes("c"))
            observer.write(bytes("d"))
            awaitTrue { live.contains("abcd") }
            observerJob.cancel()
            surfaceJob.cancel()
        } finally {
            surfaceJob.cancel()
            ordered.close()
            scope.cancel()
        }
    }
}
