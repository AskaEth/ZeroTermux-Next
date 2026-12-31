package dev.zerotermux.remote

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** The character-grid size a web terminal reports; pixel dimensions do not apply over the web. */
internal data class RemoteTerminalSize(val columns: Int, val rows: Int)

/** Whether this browser may ask the session to follow its window, and the generation it must echo. */
internal sealed interface RemoteFitAvailability {
    data object Unavailable : RemoteFitAvailability
    data class Available(val generation: Long) : RemoteFitAvailability
}

/** Why a terminal observer's output ended. */
internal enum class RemoteObserverEnd {
    /** The session's output stream ended: the program exited or the channel closed. */
    SessionEnded,

    /** The observer fell behind and its bounded buffer overflowed; only it was dropped. */
    Overflowed,

    /** The observer called [RemoteTerminalObserver.close] or the client disconnected. */
    Detached,
}

/**
 * A live view into one terminal session for a web client — the minimal surface the remote
 * access needs from `r4-session-fanout`'s external observer: `terminal/SessionFanout.kt`'s
 * `SessionObserver` (and the `ObservableTransport.attachObserver` that produces it). The
 * app layer adapts it to this interface; the server single only pumps frames through it.
 *
 * Lifecycle: [close] detaches; [output] also completes on its own when the session ends or
 * the observer overflows — [endReason] says which. Everything is safe to call from any
 * thread; [output] is a single-consumer flow like every transport stream in this codebase.
 */
internal interface RemoteTerminalObserver {
    /**
     * Program output covering the screen up to the attach point: the server sends it as the
     * first binary frames so a fresh xterm lands on the current screen. It is a suffix of the
     * real byte stream — escape sequences, colors, modes and scrollback all replay exactly —
     * but it starts at the oldest retained byte, so [snapshotComplete] reports whether it
     * reaches a known-clean point.
     */
    val snapshot: ByteArray
    val snapshotComplete: Boolean

    /** Program output after the snapshot point, in order; completes on end, overflow or detach. */
    val output: Flow<ByteArray>

    /** Null while running; the exit status once the program has ended. */
    val exitStatus: StateFlow<Int?>

    /** Why [output] ended; null while the observer is live. */
    val endReason: StateFlow<RemoteObserverEnd?>

    /** The effective size of the session, including changes made by other clients. */
    val sessionSize: StateFlow<RemoteTerminalSize?>

    /** Sends bytes to the program through the session's one ordered write path. */
    suspend fun write(bytes: ByteArray)

    /** Whether this browser can ask the session to follow its window, with the current generation. */
    val fitAvailability: Flow<RemoteFitAvailability>

    /** Only an explicit fit request matching the current generation can take over a connection. */
    fun resize(size: RemoteTerminalSize, fit: Boolean, fitGeneration: Long?)

    /** Detaches the observer; its buffered output still drains before [output] completes. */
    fun close()
}

/**
 * The outcome of asking the handler to attach a web terminal to a session. The server
 * upgrades to WebSocket only on [Attached]; every other kind maps to an HTTP error before
 * the handshake completes.
 */
internal sealed interface RemoteTerminalAttach {
    data class Attached(val observer: RemoteTerminalObserver) : RemoteTerminalAttach
    data object Unauthenticated : RemoteTerminalAttach
    data object PermissionDenied : RemoteTerminalAttach
    data object NotFound : RemoteTerminalAttach
    data object Unavailable : RemoteTerminalAttach
}
