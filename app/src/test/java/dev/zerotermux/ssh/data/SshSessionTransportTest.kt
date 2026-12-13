package dev.zerotermux.ssh.data

import dev.zerotermux.terminal.SessionObserverEnd
import dev.zerotermux.terminal.TerminalSize
import dev.zerotermux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SshSessionTransport] outlives its channels: the workspace keeps collecting [output] across
 * reconnects, so only [SshSessionTransport.close] may end the collection — a channel swap must
 * not, and a channel whose own output ended must wait for its replacement.
 */
class SshSessionTransportTest {

    /** A channel whose output completes when it closes, like the real SSH channel does. */
    private class FakeChannel : TerminalTransport {
        private val outputChannel = Channel<ByteArray>(Channel.UNLIMITED)
        override val output: Flow<ByteArray> = outputChannel.consumeAsFlow()
        private val _exitStatus = MutableStateFlow<Int?>(null)
        override val exitStatus: StateFlow<Int?> = _exitStatus
        val closes = MutableStateFlow(0)
        val resizes = mutableListOf<TerminalSize>()

        override suspend fun write(bytes: ByteArray) = Unit
        override fun resize(size: TerminalSize) {
            resizes += size
        }
        override fun close() {
            closes.value++
            outputChannel.close()
        }

        fun emit(chunk: ByteArray) {
            outputChannel.trySend(chunk)
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 10_000, ready: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!ready()) delay(25)
        }
    }

    @Test(timeout = 15_000)
    fun `a swapped channel keeps the output flowing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val first = FakeChannel()
            transport.swapChannel(first)
            val collected = mutableListOf<ByteArray>()
            val job = launch { transport.output.collect { collected += it } }

            first.emit(byteArrayOf('a'.code.toByte()))
            awaitTrue { collected.size == 1 }

            val second = FakeChannel()
            transport.swapChannel(second)
            second.emit(byteArrayOf('b'.code.toByte()))
            awaitTrue { collected.size == 2 }
            assertEquals(1, first.closes.value)
            job.cancel()
        } finally {
            scope.cancel()
        }
    }

    /**
     * The size the surface reports must reach the live channel and be replayed onto the
     * channel a reconnect swaps in — with the pixel fields intact.
     */
    @Test(timeout = 15_000)
    fun `the reported size reaches every channel including a swapped one`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val size = TerminalSize(columns = 100, rows = 40, widthPixels = 800, heightPixels = 600)
            transport.resize(size)

            val first = FakeChannel()
            transport.swapChannel(first)
            assertEquals(listOf(size), first.resizes)

            val resized = TerminalSize(columns = 120, rows = 50, widthPixels = 1024, heightPixels = 768)
            transport.resize(resized)
            awaitTrue { first.resizes.size == 2 }
            assertEquals(resized, first.resizes.last())
            assertEquals(resized, transport.reportedSize)

            val second = FakeChannel()
            transport.swapChannel(second)
            assertEquals(listOf(resized), second.resizes)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `closing the transport ends its output`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val channel = FakeChannel()
            transport.swapChannel(channel)
            val job = launch { transport.output.collect { } }

            // Give the collector a moment to attach to the channel's output.
            delay(100)
            transport.close()
            withTimeout(10_000) { job.join() }
        } finally {
            scope.cancel()
        }
    }

    /**
     * An observer on the session transport sees the merged stream across a reconnect —
     * the fan-out publishes where [SshSessionTransport.output] is collected, so the app
     * collector must be running, exactly as the workspace keeps it.
     */
    @Test(timeout = 15_000)
    fun `an observer follows the stream across a channel swap`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val first = FakeChannel()
            transport.swapChannel(first)
            val app = mutableListOf<ByteArray>()
            val appJob = launch { transport.output.collect { app += it } }

            first.emit(byteArrayOf('a'.code.toByte()))
            awaitTrue { app.size == 1 }

            val observer = transport.attachObserver()
            val live = mutableListOf<ByteArray>()
            val observerJob = launch { observer.output.collect { live += it } }

            val second = FakeChannel()
            transport.swapChannel(second)
            second.emit(byteArrayOf('b'.code.toByte()))
            awaitTrue { live.isNotEmpty() }
            observerJob.cancel()

            // The observer's snapshot holds what the first channel printed before the swap.
            val seen = String(observer.snapshot) + live.joinToString("") { String(it) }
            check(seen == "ab") { "observer stream was $seen" }
            appJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `closing the transport ends its observers`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = SshSessionTransport(scope)
            val channel = FakeChannel()
            transport.swapChannel(channel)
            val appJob = launch { transport.output.collect { } }
            channel.emit(byteArrayOf('x'.code.toByte()))
            delay(100)

            val observer = transport.attachObserver()
            val observerJob = launch { observer.output.collect { } }
            transport.close()
            withTimeout(10_000) { observerJob.join() }
            assertEquals(SessionObserverEnd.SessionEnded, observer.endReason.value)
            appJob.cancel()
        } finally {
            scope.cancel()
        }
    }
}
