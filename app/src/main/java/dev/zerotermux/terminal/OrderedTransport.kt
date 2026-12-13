package dev.zerotermux.terminal

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * A [TerminalTransport] that serializes input writes. Every [write] and [offer] joins one
 * queue that a single coroutine drains into [delegate], so the bytes reach the session in
 * submission order however the callers interleave — typed input, pasted text, paging keys
 * and the AI's commands all share this one path and none can overtake another. Without it,
 * each caller's own coroutine raced the transport directly and a channel that suspends
 * (an SSH shell waiting for its window) let later bytes land first.
 *
 * The queue is bounded by bytes, not items: input is a trickle compared to what a terminal
 * consumes, and a stalled transport already bounds the agent's writes with its own timeout —
 * but a transport that stops draining entirely must not let the backlog grow without bound,
 * so input past [MAX_QUEUED_INPUT_BYTES] is dropped like a full terminal buffer. Reads,
 * resizes and close pass straight through to [delegate].
 */
internal open class OrderedTransport(
    val delegate: TerminalTransport,
    private val scope: CoroutineScope,
) : TerminalTransport {

    private class Item(val bytes: ByteArray, val done: CompletableDeferred<Unit>) {
        /**
         * Set when the coroutine waiting on [done] is cancelled — the agent's write timeout,
         * a stopped task. The drain then skips the bytes, the same way the cancelled write
         * itself used to abort before reaching the transport.
         */
        @Volatile var abandoned = false
    }

    private val queue = Channel<Item>(Channel.UNLIMITED)
    /** Bytes waiting in [queue]; input past the cap is dropped, like a full terminal buffer. */
    private val queuedBytes = AtomicInteger()
    private val writer: Job = scope.launch { drain() }

    /**
     * This wrapper's write path as offered to the delegate's observers; remembered so
     * [shutdown] only clears the binding while it is still ours — a re-attach wraps the
     * same transport in a new OrderedTransport and must not lose its binding to us.
     */
    private var boundWriter: (suspend (ByteArray) -> Unit)? = null

    init {
        val observable = delegate as? ObservableTransport
        if (observable != null) {
            // Observer input joins this same queue, so it can never interleave with the
            // surface's typing or the AI's commands mid-write.
            val path: suspend (ByteArray) -> Unit = { bytes -> write(bytes) }
            observable.orderedWriter = path
            boundWriter = path
        }
    }

    override val output: Flow<ByteArray> = delegate.output
    override val exitStatus: StateFlow<Int?> = delegate.exitStatus

    private suspend fun drain() {
        for (item in queue) {
            queuedBytes.addAndGet(-item.bytes.size)
            if (item.abandoned) {
                item.done.complete(Unit)
                continue
            }
            try {
                delegate.write(item.bytes)
                item.done.complete(Unit)
            } catch (e: CancellationException) {
                // The session is going away with this write unfinished; release whoever
                // waits on it instead of leaving the await hanging.
                item.done.complete(Unit)
                throw e
            } catch (e: Exception) {
                // One failed write must not stop the ones behind it, matching how each
                // caller's own coroutine used to fail on its own.
                item.done.completeExceptionally(e)
            }
        }
    }

    /**
     * Enqueues [bytes] and suspends until they reached [delegate]. After [close] the write
     * is dropped, the same way the transports themselves drop input on a dead session.
     * Cancelling the wait marks the item abandoned so the drain skips it — a write whose
     * caller gave up must not land later, like the old per-write coroutine being cancelled.
     */
    override suspend fun write(bytes: ByteArray) {
        if (queuedBytes.get().toLong() + bytes.size > MAX_QUEUED_INPUT_BYTES) return
        val item = Item(bytes, CompletableDeferred())
        if (!queue.trySend(item).isSuccess) return
        queuedBytes.addAndGet(bytes.size)
        try {
            item.done.await()
        } catch (e: CancellationException) {
            item.abandoned = true
            throw e
        }
    }

    /**
     * The fire-and-forget half of [write] for callers that cannot suspend: the bytes join
     * the queue in call order right away, and a failed write still surfaces on [scope]
     * through a waiter, like the launch each send used to be.
     */
    fun offer(bytes: ByteArray) {
        if (queuedBytes.get().toLong() + bytes.size > MAX_QUEUED_INPUT_BYTES) return
        val done = CompletableDeferred<Unit>()
        if (queue.trySend(Item(bytes, done)).isSuccess) {
            queuedBytes.addAndGet(bytes.size)
            scope.launch { done.await() }
        }
    }

    override fun resize(size: TerminalSize) = delegate.resize(size)

    /**
     * Stops this wrapper's writer without touching the process-owned [delegate].
     */
    fun discard() = shutdown()

    override fun close() {
        delegate.close()
        shutdown()
    }

    private fun shutdown() {
        queue.close()
        writer.cancel()
        // Whatever is still queued is dropped the way a closed transport drops input;
        // completing the waiters keeps a pending write() from hanging on a gone session.
        while (true) {
            val item = queue.tryReceive().getOrNull() ?: break
            queuedBytes.addAndGet(-item.bytes.size)
            item.done.complete(Unit)
        }
        // Observers fall back to writing the delegate directly once no ordered path binds it.
        val observable = delegate as? ObservableTransport
        if (observable != null && observable.orderedWriter === boundWriter) {
            observable.orderedWriter = null
        }
    }

    private companion object {
        /** Queued input past this is dropped: far beyond any paste, small enough to bound a dead transport's backlog. */
        const val MAX_QUEUED_INPUT_BYTES = 256 * 1024
    }
}

/**
 * Wraps [transport] in an [OrderedTransport]; a scripted transport keeps its script hooks
 * through the subclass so the agent's `as? ScriptedTransport` check still finds them.
 */
internal fun orderedTransport(transport: TerminalTransport, scope: CoroutineScope): OrderedTransport =
    if (transport is ScriptedTransport) {
        OrderedScriptedTransport(transport, scope)
    } else {
        OrderedTransport(transport, scope)
    }

private class OrderedScriptedTransport(
    private val scripted: ScriptedTransport,
    scope: CoroutineScope,
) : OrderedTransport(scripted, scope), ScriptedTransport {
    override fun markAiInput() = scripted.markAiInput()
    override fun programOutput(text: String) = scripted.programOutput(text)
}
