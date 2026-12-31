package dev.zerotermux.terminal

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Why an observer's output ended. */
internal enum class SessionObserverEnd {
    /** The session's output stream ended: the program exited or the channel closed. */
    SessionEnded,

    /** The observer fell behind and its bounded buffer overflowed; only it was dropped. */
    Overflowed,

    /** The observer called [SessionObserver.close] or stopped collecting its output. */
    Detached,
}

/**
 * A live view into one terminal session, for consumers outside the app surface — the
 * future web and MCP clients of doc/runtime.md's remote access. Attach returns the
 * pieces a fresh xterm-compatible terminal needs: [snapshot] reproduces the screen the
 * session has reached so far, [output] then carries every later byte in order, and
 * [write]/[resize] feed input and size reports back.
 *
 * Lifecycle: [SessionObserver.close] detaches; [output] also completes on its own when
 * the session ends or the observer overflows — [endReason] says which. Everything is
 * safe to call from any thread; [output] is a single-consumer flow like every transport
 * stream in this codebase.
 */
internal class SessionObserver internal constructor(
    private val fanout: SessionFanout,
    snapshotBytes: ByteArray,
    snapshotIsComplete: Boolean,
) {
    internal val channel = Channel<ByteArray>(Channel.UNLIMITED)
    internal val endReasonFlow = MutableStateFlow<SessionObserverEnd?>(null)
    private val reportedSizeFlow = MutableStateFlow<TerminalSize?>(null)

    /** Bytes queued for [output] but not yet collected; the overflow accounting. */
    @Volatile internal var queuedBytes = 0

    /**
     * Program output covering the screen up to the attach point: feed it to a fresh
     * emulator first, then collect [output] for everything after. It is a suffix of the
     * real byte stream — escape sequences, colors, modes and scrollback all replay
     * exactly — but it starts at the oldest retained byte, not necessarily the session's
     * first, so [snapshotComplete] reports whether it reaches a known-clean point.
     */
    val snapshot: ByteArray = snapshotBytes
    val snapshotComplete: Boolean = snapshotIsComplete

    /** Program output after the snapshot point, in order; completes on end, overflow or detach. */
    val output: Flow<ByteArray> = channel.receiveAsFlow()
        .onEach { fanout.noteConsumed(this@SessionObserver, it.size) }
        .onCompletion { this@SessionObserver.close() }

    /** Null while running; the exit status once the program has ended. */
    val exitStatus: StateFlow<Int?> = fanout.transport.exitStatus

    /** The effective size of the session, including changes made by other clients. */
    val sessionSize: StateFlow<TerminalSize?> = fanout.sessionSize

    /** Why [output] ended; null while the observer is live. */
    val endReason: StateFlow<SessionObserverEnd?> = endReasonFlow

    /** The last report by this observer, which can differ from the effective session size. */
    val reportedSize: StateFlow<TerminalSize?> = reportedSizeFlow

    /**
     * Sends bytes to the program through the session's one ordered write path: while a
     * workspace [OrderedTransport] wraps the session its queue serializes this with the
     * surface's typing and the AI's commands; otherwise writes serialize directly. The
     * call suspends until the bytes reached the transport, like [TerminalTransport.write].
     */
    suspend fun write(bytes: ByteArray) = fanout.writeInput(bytes)

    private val viewports get() = (fanout.transport as? ObservableTransport)?.viewports

    val fitAvailability: Flow<FitAvailability> get() = viewports?.fitAvailability(this) ?: emptyFlow()

    /** Ordinary reports (including plugin reports) never request control of the pty. */
    fun resize(size: TerminalSize, fit: Boolean = false, fitGeneration: Long? = null) {
        if (fit != (fitGeneration != null)) return
        reportedSizeFlow.value = size
        viewports?.report(this, size, fit, fitGeneration)
    }

    /** Detaches the observer; its buffered output still drains before [output] completes. */
    fun close() {
        fanout.detach(this)
        viewports?.release(this)
    }

    /** Marks the observer ended and closes its channel; buffered bytes still drain first. */
    internal fun endLocked(reason: SessionObserverEnd) {
        if (endReasonFlow.value == null) endReasonFlow.value = reason
        channel.close()
    }

    /** Queues [bytes] for this observer; false once it ended, overflowing disconnects it. */
    internal fun offerLocked(bytes: ByteArray): Boolean {
        if (endReasonFlow.value != null) return false
        if (queuedBytes + bytes.size > MAX_OBSERVER_BUFFER_BYTES) {
            endLocked(SessionObserverEnd.Overflowed)
            return false
        }
        queuedBytes += bytes.size
        channel.trySend(bytes)
        return true
    }
}

/** Retained program output per session; covers tens of screenfuls of any app. */
private const val MAX_JOURNAL_BYTES = 1024 * 1024

/** Per-observer queued output before it is disconnected; matches the input cap. */
private const val MAX_OBSERVER_BUFFER_BYTES = 256 * 1024

/**
 * The fan-out point inside a [TerminalTransport]: the transport's single producer calls
 * [publish] with every output chunk, and [SessionFanout] mirrors the stream into a bounded
 * journal — the source of late-joiner snapshots — and into each attached observer's own
 * bounded buffer. Observers are decoupled from the app path: a slow one is disconnected
 * on overflow and can never stall [publish], which is why the transports may call it
 * inline on their read loops.
 *
 * All entry points are thread-safe; the transports' producers are effectively single
 * threaded anyway, but observers attach and write from server threads.
 */
internal class SessionFanout(internal val transport: TerminalTransport) {

    private class JournalEntry(
        val bytes: ByteArray,
        /** Whether the entry's first byte starts a fresh unit — see OutputStreamScanner. */
        val cleanStart: Boolean,
        val startOffset: Long,
    ) {
        val endOffset: Long get() = startOffset + bytes.size
    }

    private val lock = Any()
    private val observerList = mutableListOf<SessionObserver>()
    private val journal = ArrayDeque<JournalEntry>()
    private var journalBytes = 0
    private var ended = false
    private var streamOffset = 0L
    /** Offset just past the last RIS/DECSTR: replaying from here needs no earlier state. */
    private var cleanFloor = 0L
    private val scanner = OutputStreamScanner()
    private val sessionSizeFlow = MutableStateFlow<TerminalSize?>(null)
    private val writeMutex = Mutex()

    /**
     * The session's ordered write path, bound by [OrderedTransport] while it wraps this
     * transport: observer writes then queue behind the surface's and the AI's instead of
     * racing them. Cleared when that wrapper goes away.
     */
    @Volatile var orderedWriter: (suspend (ByteArray) -> Unit)? = null

    /** The size the transport last reported through [resize]; observers read it as [SessionObserver.sessionSize]. */
    val sessionSize: StateFlow<TerminalSize?> = sessionSizeFlow

    /** The observers currently attached, as a snapshot list. */
    val observers: List<SessionObserver>
        get() = synchronized(lock) { observerList.toList() }

    /**
     * Mirrors one output chunk to the journal and every live observer. Called on the
     * transport's read path; it never suspends and never drops the app-facing stream —
     * observers that cannot keep up are disconnected instead.
     */
    fun publish(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (ended) return
            val base = streamOffset
            val cleanStart = scanner.isClean
            scanner.feed(bytes) { resetAt ->
                val floor = base + resetAt
                if (floor > cleanFloor) cleanFloor = floor
            }
            streamOffset += bytes.size
            journal.addLast(JournalEntry(bytes, cleanStart, base))
            journalBytes += bytes.size
            evictLocked()
            val it = observerList.iterator()
            while (it.hasNext()) {
                if (!it.next().offerLocked(bytes)) it.remove()
            }
        }
    }

    /** The output stream ended; every observer sees [SessionObserverEnd.SessionEnded]. */
    fun end() {
        synchronized(lock) {
            if (ended) return
            ended = true
            val all = observerList.toList()
            observerList.clear()
            all.forEach { it.endLocked(SessionObserverEnd.SessionEnded) }
        }
    }

    /** Records the size the transport was just told to run at. */
    fun resize(size: TerminalSize) {
        sessionSizeFlow.value = size
    }

    /**
     * Attaches an observer atomically: the snapshot covers every byte published so far
     * (minus evicted history) and the observer's live stream starts at the next one, so
     * the two never overlap or gap.
     */
    fun attach(): SessionObserver {
        synchronized(lock) {
            val (snapshot, complete) = snapshotLocked()
            val observer = SessionObserver(this, snapshot, complete)
            if (ended) {
                observer.endLocked(SessionObserverEnd.SessionEnded)
            } else {
                observerList.add(observer)
            }
            return observer
        }
    }

    /** Detach [observer] with [reason]; already-ended observers keep their first reason. */
    fun detach(observer: SessionObserver, reason: SessionObserverEnd = SessionObserverEnd.Detached) {
        synchronized(lock) {
            observerList.remove(observer)
            observer.endLocked(reason)
        }
    }

    /**
     * The observer write path: through the bound [OrderedTransport] when one wraps the
     * session, else a direct write serialized against other unbound writers.
     */
    suspend fun writeInput(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val writer = orderedWriter
        if (writer != null) {
            writer(bytes)
            return
        }
        writeMutex.withLock { transport.write(bytes) }
    }

    /** Returns [size] bytes of [observer]'s queued output to the pool once collected. */
    internal fun noteConsumed(observer: SessionObserver, size: Int) {
        synchronized(lock) { observer.queuedBytes -= size }
    }

    /** Drops journal entries that can no longer affect a replayed screen, then size-caps it. */
    private fun evictLocked() {
        while (journal.isNotEmpty() && journal.first().endOffset <= cleanFloor) {
            journalBytes -= journal.removeFirst().bytes.size
        }
        while (journal.size > 1 && journalBytes > MAX_JOURNAL_BYTES) {
            journalBytes -= journal.removeFirst().bytes.size
        }
        // A reset landing inside the head entry splits it, so the floor sits on a boundary.
        val head = journal.firstOrNull()
        if (head != null && head.startOffset < cleanFloor && cleanFloor < head.endOffset) {
            val cut = (cleanFloor - head.startOffset).toInt()
            val tail = JournalEntry(
                bytes = head.bytes.copyOfRange(cut, head.bytes.size),
                cleanStart = true,
                startOffset = cleanFloor,
            )
            journal.removeFirst()
            journal.addFirst(tail)
            journalBytes -= cut
        }
    }

    /**
     * The snapshot bytes: journal entries from the first clean-starting one on. Complete
     * means the replay needs nothing older — the journal reaches the session's first byte
     * or a full reset — so the observer's emulator lands in exactly the session's state.
     */
    private fun snapshotLocked(): Pair<ByteArray, Boolean> {
        if (journal.isEmpty()) return ByteArray(0) to true
        var firstClean = -1
        var index = 0
        for (entry in journal) {
            if (entry.cleanStart) {
                firstClean = index
                break
            }
            index++
        }
        if (firstClean < 0) return ByteArray(0) to false
        val tail = journal.drop(firstClean)
        val head = tail.first()
        val complete = firstClean == 0 && (head.startOffset == 0L || head.startOffset == cleanFloor)
        var total = 0
        tail.forEach { total += it.bytes.size }
        val out = ByteArray(total)
        var pos = 0
        tail.forEach { entry ->
            System.arraycopy(entry.bytes, 0, out, pos, entry.bytes.size)
            pos += entry.bytes.size
        }
        return out to complete
    }
}

/**
 * A [TerminalTransport] whose output [SessionFanout] mirrors to [SessionObserver]s.
 * [OrderedTransport] binds its write queue through [orderedWriter] so observer input
 * serializes with the surface's; transports that cannot fan out simply do not implement
 * this and observers cannot attach to them.
 */
internal interface ObservableTransport : TerminalTransport {
    /** Only transports shared with the web terminal need to select between surfaces. */
    val viewports: TerminalViewports? get() = null

    /** Attaches an observer: snapshot of the retained output, then the live stream. */
    fun attachObserver(): SessionObserver

    /** The observers currently attached. */
    val observers: List<SessionObserver>

    /**
     * The ordered write path observer [SessionObserver.write] calls take; set by
     * [OrderedTransport] while it wraps this transport, null otherwise.
     */
    var orderedWriter: (suspend (ByteArray) -> Unit)?
}
