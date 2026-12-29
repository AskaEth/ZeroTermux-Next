package dev.zerotermux.environment.data

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Environment ids whose backup export is running. A session or plugin script
 * launch for one of them would write into the tree tar is reading — for chroot
 * it would also mount the rootfs mid-pack and leak the mounted content into
 * the package — so every launch path — terminal start, session attach, plugin
 * script — refuses while the id is registered. The exporter registers the id
 * for its whole run, plan through pack, and removes it in a finally; every
 * exportable runtime registers, so a hit always means a pack is in flight.
 * An export and a clone pack can hold the same id at once, so holds are
 * counted: the first finisher must not release the other's hold.
 */
internal object ExportGate {
    private val holds = HashMap<Long, Int>()
    private val ids = MutableStateFlow<Set<Long>>(emptySet())

    /** The environments being packed right now; the program host stops and holds their programs. */
    val exportingIds: StateFlow<Set<Long>> = ids.asStateFlow()

    @Synchronized
    fun begin(id: Long) {
        val count = (holds[id] ?: 0) + 1
        holds[id] = count
        if (count == 1) ids.value = ids.value + id
    }

    @Synchronized
    fun end(id: Long) {
        val count = holds[id] ?: return
        if (count > 1) {
            holds[id] = count - 1
        } else {
            holds.remove(id)
            ids.value = ids.value - id
        }
    }

    fun exporting(id: Long): Boolean = id in ids.value

    private val exclusiveHolds = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * True while a full data package is written or restored. It reads and then replaces the whole
     * data directory, so no environment may be created, removed, installed or repaired meanwhile,
     * whoever asks: a person, an MCP client, remote access or a plugin.
     */
    val exclusive: Boolean get() = exclusiveHolds.get() > 0

    fun beginExclusive() {
        exclusiveHolds.incrementAndGet()
    }

    fun endExclusive() {
        exclusiveHolds.decrementAndGet()
    }

    /** Refuses a structural change to the environment list while [exclusive]. */
    fun requireIdle() {
        check(!exclusive) { "a full data package is being written or restored" }
    }

    // -- plugin writers -------------------------------------------------------

    private val writers = HashMap<Long, Int>()
    private val writing = MutableStateFlow<Set<Long>>(emptySet())

    /** Environments a plugin writer may still write into; a pack waits for them to drain. */
    val writingIds: StateFlow<Set<Long>> = writing.asStateFlow()

    /**
     * One plugin writer's hold on an environment; [close] is idempotent so every exit
     * path of the writer (natural exit, kill, spawn failure) can call it safely.
     */
    class WriteHold internal constructor(private val id: Long) {
        private val closed = AtomicBoolean(false)

        fun close() {
            if (closed.compareAndSet(false, true)) endWrite(id)
        }
    }

    /**
     * Registers a plugin writer about to spawn into [id]'s tree — the check and the
     * registration are one atomic step against [begin]/[beginExclusive], so once an
     * export hold lands no new writer can start and the writers counted here are
     * exactly the ones [awaitWrites] waits out. Null while an export or package hold
     * covers [id]; the caller must not spawn then.
     */
    @Synchronized
    fun tryBeginWrite(id: Long): WriteHold? {
        if (holds.containsKey(id) || exclusiveHolds.get() > 0) return null
        val count = (writers[id] ?: 0) + 1
        writers[id] = count
        if (count == 1) writing.value = writing.value + id
        return WriteHold(id)
    }

    @Synchronized
    private fun endWrite(id: Long) {
        val count = writers[id] ?: return
        if (count > 1) {
            writers[id] = count - 1
        } else {
            writers.remove(id)
            writing.value = writing.value - id
        }
    }

    private val writeDrains = CopyOnWriteArrayList<suspend (Set<Long>) -> Unit>()

    /**
     * Registers a drain [awaitWrites] runs before it waits: owners stop or cancel the
     * writers they manage (program instances shut down, background runs get cancelled).
     * Registrations live for the process unless the returned remover runs; each holder's
     * own teardown bounds the wait.
     */
    fun addWriteDrain(drain: suspend (Set<Long>) -> Unit): () -> Unit {
        writeDrains += drain
        return { writeDrains -= drain }
    }

    /**
     * Suspends until no plugin writer holds any of [ids]. Call it after [begin] (or the
     * package holds) covers the same ids: the hold already refuses new writers, the
     * drains stop the managed ones, and the rest finish or are cancelled within their
     * own teardown bounds. The whole drain is bounded by [timeoutMs]: a writer that
     * cannot be confirmed gone — a program whose kill never landed, a run whose spawn
     * never settled — fails the pack with [WritersBusyException] instead of letting
     * tar read a tree it may still be writing. Cancelling the caller propagates
     * [kotlinx.coroutines.CancellationException] and touches no writer hold.
     */
    suspend fun awaitWrites(ids: Set<Long>, timeoutMs: Long = WRITE_DRAIN_TIMEOUT_MS) {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        if (ids.isEmpty()) return
        val drained = withTimeoutOrNull(timeoutMs) {
            for (drain in writeDrains) drain(ids)
            writing.first { present -> ids.none { it in present } }
            true
        }
        if (drained != true) throw WritersBusyException(ids)
    }

    /** The drain bound for [awaitWrites]: past the program and run teardown windows. */
    private const val WRITE_DRAIN_TIMEOUT_MS = 60_000L

    /**
     * [awaitWrites] ran out of its bound with writers still holding the packed
     * environments; the pack fails through the caller's usual I/O path rather than
     * reading a tree a process may still be writing.
     */
    class WritersBusyException internal constructor(ids: Set<Long>) : IOException(
        "plugin writers still hold environment(s) ${ids.sorted().joinToString()}",
    )
}
