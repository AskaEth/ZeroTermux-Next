package dev.zerotermux.terminal

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ordered write path against a transport whose every write stalls for a random span —
 * the SSH channel case that used to scramble input. Chunks submitted in order must reach
 * the transport in exactly that order however the writes interleave.
 */
class OrderedTransportTest {

    /** Parks each write for a random short span, like a channel waiting on the network. */
    private class StallingTransport : TerminalTransport {
        val received = CopyOnWriteArrayList<String>()
        val resizes = CopyOnWriteArrayList<TerminalSize>()
        override val output: Flow<ByteArray> = emptyFlow()
        override val exitStatus: StateFlow<Int?> = MutableStateFlow(null)
        override suspend fun write(bytes: ByteArray) {
            delay(Random.nextLong(1, STALL_MAX_MS))
            received += String(bytes, Charsets.UTF_8)
        }
        override fun resize(size: TerminalSize) {
            resizes += size
        }
        override fun close() = Unit
    }

    private fun await(timeoutMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    private fun chunk(index: Int) = index.toString().toByteArray(Charsets.UTF_8)

    private fun expected() = (0 until CHUNKS).map(Int::toString)

    @Test
    fun offeredWritesArriveInSubmissionOrder() = runBlocking {
        val delegate = StallingTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OrderedTransport(delegate, scope)
        try {
            // What TerminalRuntime.send does per keystroke: enqueue synchronously, in order.
            repeat(CHUNKS) { transport.offer(chunk(it)) }
            assertTrue(await { delegate.received.size == CHUNKS })
            assertEquals(expected(), delegate.received.toList())
        } finally {
            transport.close()
            scope.cancel()
        }
    }

    @Test
    fun writesFromManyCallersArriveInSubmissionOrder() = runBlocking {
        val delegate = StallingTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OrderedTransport(delegate, scope)
        // One thread submits the writes: coroutine start order is launch order, so the
        // queue sees chunks 0..N-1 in order even though the writes themselves interleave.
        val single = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val callers = CoroutineScope(SupervisorJob() + single)
        try {
            repeat(CHUNKS) { callers.launch { transport.write(chunk(it)) } }
            assertTrue(await { delegate.received.size == CHUNKS })
            assertEquals(expected(), delegate.received.toList())
        } finally {
            transport.close()
            callers.cancel()
            scope.cancel()
            single.close()
        }
    }

    /** A resize carries the whole reported size — characters and pixels — to the delegate. */
    @Test
    fun resizeReachesTheDelegateUnchanged() = runBlocking {
        val delegate = StallingTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OrderedTransport(delegate, scope)
        try {
            val size = TerminalSize(columns = 100, rows = 40, widthPixels = 800, heightPixels = 600)
            transport.resize(size)
            assertEquals(listOf(size), delegate.resizes.toList())
        } finally {
            transport.close()
            scope.cancel()
        }
    }

    /**
     * A transport that stops draining must not let the queue grow without bound: input
     * past the byte cap is dropped like a full terminal buffer, and what was accepted
     * still arrives in order once the delegate frees up.
     */
    @Test
    fun inputBacklogBeyondTheCapIsDropped() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val delegate = object : TerminalTransport {
            val received = CopyOnWriteArrayList<Int>()
            val entered = CompletableDeferred<Unit>()
            override val output: Flow<ByteArray> = emptyFlow()
            override val exitStatus: StateFlow<Int?> = MutableStateFlow(null)
            override suspend fun write(bytes: ByteArray) {
                entered.complete(Unit)
                gate.await()
                received += bytes.size
            }
            override fun resize(size: TerminalSize) = Unit
            override fun close() = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OrderedTransport(delegate, scope)
        try {
            val size = 8 * 1024
            transport.offer(ByteArray(size))
            // The first write is in flight and parked; everything offered now is backlog.
            delegate.entered.await()
            // Far more than any sane cap: 300 × 8 KiB ≈ 2.4 MiB against a 256 KiB budget.
            repeat(300) { transport.offer(ByteArray(size)) }
            gate.complete(Unit)
            assertTrue(await { delegate.received.size >= 2 })
            delay(300)
            // The accepted prefix drains; the rest was dropped at the door.
            assertTrue(delegate.received.size <= 40)
        } finally {
            transport.close()
            scope.cancel()
        }
    }

    /** A write whose waiter is cancelled — the agent's timeout — is skipped, not sent late. */
    @Test
    fun cancelledWriteIsAbandonedNotDelivered() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val delegate = object : TerminalTransport {
            val received = CopyOnWriteArrayList<String>()
            override val output: Flow<ByteArray> = emptyFlow()
            override val exitStatus: StateFlow<Int?> = MutableStateFlow(null)
            override suspend fun write(bytes: ByteArray) {
                gate.await()
                received += String(bytes, Charsets.UTF_8)
            }
            override fun resize(size: TerminalSize) = Unit
            override fun close() = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = OrderedTransport(delegate, scope)
        try {
            transport.offer(chunk(0))
            // Let the first write reach the gated delegate and the queue back up behind it.
            delay(100)
            val abandoned = scope.launch { transport.write(chunk(1)) }
            delay(100)
            abandoned.cancel()
            // join() returns only after the cancelled write marked its item abandoned,
            // so the gate cannot release the drain before the skip is in place.
            abandoned.join()
            val after = scope.launch { transport.write(chunk(2)) }
            gate.complete(Unit)
            after.join()
            assertEquals(listOf("0", "2"), delegate.received.toList())
        } finally {
            transport.close()
            scope.cancel()
        }
    }

    private companion object {
        const val CHUNKS = 1_000
        const val STALL_MAX_MS = 4L
    }
}
