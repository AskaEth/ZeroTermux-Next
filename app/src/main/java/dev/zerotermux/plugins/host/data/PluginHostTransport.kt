package dev.zerotermux.plugins.host.data

import java.io.Closeable

/**
 * One line read from the request side, plus whether it hit the size cap. An
 * [overflowed] line's [HostLine.text] is the truncated prefix — never valid JSON on
 * its own — and the transport has already drained the rest through the newline, so
 * the next [HostTransport.readLine] starts a fresh line.
 */
internal data class HostLine(val text: String, val overflowed: Boolean = false)

/**
 * The byte pipe between one script run and its channel server: request lines in,
 * response lines out. Implementations must be safe for one reader (the serve loop)
 * and many writers (one coroutine per in-flight request); [writeLine] calls are
 * serialized by the channel. [close] is idempotent and must unblock a pending
 * [readLine] — the serve loop relies on it for teardown.
 */
internal interface HostTransport : Closeable {
    /**
     * The next request line without its newline, or null at end of stream or after
     * [close]. Blocks the calling thread; implementations poll with a timeout so
     * [close] is noticed promptly. Lines longer than [maxBytes] are cut at the cap,
     * their tail drained through the newline, and returned with
     * [HostLine.overflowed] set.
     */
    fun readLine(maxBytes: Int): HostLine?

    /** Writes [line] followed by a newline; partial writes are retried inside. */
    fun writeLine(line: String)

    override fun close()
}
