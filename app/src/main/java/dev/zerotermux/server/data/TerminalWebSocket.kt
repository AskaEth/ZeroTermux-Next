package dev.zerotermux.server.data

import dev.zerotermux.remote.RemoteFitAvailability
import dev.zerotermux.remote.RemoteObserverEnd
import dev.zerotermux.remote.RemoteTerminalObserver
import dev.zerotermux.remote.RemoteTerminalSize
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

/**
 * The `/api/terminal/{id}` WebSocket session, speaking the wire protocol of
 * doc/remote-access.md: the observer's snapshot goes out as the first binary frame(s),
 * an `attached` control message marks the live stream's start, program output follows as
 * binary frames, and `input`/`resize` JSON messages from the client feed the observer.
 * When the output stream ends the client gets `exit` (when the status is known) and
 * `end` — never both for a client that already left.
 *
 * The session serializes output and fit notifications. A reader coroutine parses client
 * messages. A protocol violation in [WebSocketSession.next] escapes through
 * [coroutineScope] so `HttpConnection` can still answer it with the right close code;
 * every other failure just detaches the observer and lets the socket die.
 */
internal suspend fun pumpTerminalSession(
    ws: WebSocketSession,
    observer: RemoteTerminalObserver,
    sessionId: Long,
) {
    coroutineScope {
        val clientClosed = AtomicBoolean(false)
        val reader = launch {
            try {
                readClientMessages(ws, observer)
            } finally {
                // Whether the client closed cleanly, vanished or broke the protocol, its
                // observer detaches here; the fan-out keeps the session itself alive.
                clientClosed.set(true)
                observer.close()
            }
        }
        try {
            if (observer.snapshot.isNotEmpty()) ws.sendBinary(observer.snapshot)
            ws.sendText(attachedJson(sessionId, observer.snapshotComplete))
            // Start only after "attached" and stop before exit/end. Keep the lifetime
            // of the notification collector tied to this socket, not to the pty.
            coroutineScope {
                val availability = launch {
                    observer.fitAvailability.collect { state ->
                        ws.sendText(fitJson(state))
                    }
                }
                try {
                    observer.output.collect { ws.sendBinary(it) }
                } finally {
                    availability.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: WsException) {
            // Rethrown so HttpConnection sends the matching close code.
            throw e
        } catch (e: IOException) {
            clientClosed.set(true)
        }
        if (!clientClosed.get()) {
            try {
                exitStatusWithin(observer)?.let { ws.sendText(exitJson(it)) }
                endJson(observer.endReason.value)?.let { ws.sendText(it) }
                ws.sendClose()
            } catch (_: IOException) {
                // The client is gone already; nothing left to say.
            }
        }
        reader.cancel()
        observer.close()
    }
}

/** Client → server messages until close, EOF or a protocol error. */
private suspend fun readClientMessages(ws: WebSocketSession, observer: RemoteTerminalObserver) {
    while (true) {
        when (val message = ws.next()) {
            null -> return
            is WsMessage.Close -> return
            is WsMessage.Text -> handleClientText(message.text, observer)
            // The protocol defines no binary client messages; they carry no meaning.
            is WsMessage.Binary -> Unit
        }
    }
}

/** One client JSON message; anything malformed is ignored rather than fatal to the session. */
private suspend fun handleClientText(text: String, observer: RemoteTerminalObserver) {
    val json = try {
        JSONObject(text)
    } catch (e: JSONException) {
        return
    }
    when (json.optString("type")) {
        "input" -> {
            val bytes = try {
                Base64.getDecoder().decode(json.optString("data"))
            } catch (e: IllegalArgumentException) {
                return
            }
            if (bytes.isNotEmpty()) observer.write(bytes)
        }
        "resize" -> {
            // optInt coerces strings, fractions and even overflowing longs. Once a
            // report can resize the pty those must not replace the last usable size.
            val columns = json.opt("columns") as? Int ?: return
            val rows = json.opt("rows") as? Int ?: return
            val fit = if (json.has("fit")) json.opt("fit") as? Boolean ?: return else false
            val generation = when {
                fit -> parseFitGeneration(json.opt("generation")) ?: return
                json.has("generation") -> return
                else -> null
            }
            if (columns in 1..MAX_TERMINAL_DIMENSION && rows in 1..MAX_TERMINAL_DIMENSION) {
                observer.resize(RemoteTerminalSize(columns, rows), fit, generation)
            }
        }
    }
}

/**
 * The exit status for the closing frames. For a session-ended stream the status is
 * normally already set when output completes; the short grace covers the race between
 * the transport's EOF and the process reaper. Overflowed and detached endings skip the
 * wait — the program may still be running.
 */
private suspend fun exitStatusWithin(observer: RemoteTerminalObserver): Int? {
    observer.exitStatus.value?.let { return it }
    if (observer.endReason.value != RemoteObserverEnd.SessionEnded) return null
    return withTimeoutOrNull(EXIT_STATUS_GRACE_MS) {
        observer.exitStatus.first { it != null }
    }
}

private fun attachedJson(sessionId: Long, snapshotComplete: Boolean): String =
    JSONObject()
        .put("type", "attached")
        .put("sessionId", sessionId)
        .put("snapshotComplete", snapshotComplete)
        .toString()

private fun exitJson(status: Int): String =
    JSONObject().put("type", "exit").put("status", status).toString()

private fun endJson(reason: RemoteObserverEnd?): String? = when (reason) {
    RemoteObserverEnd.SessionEnded ->
        JSONObject().put("type", "end").put("reason", "session_ended").toString()
    RemoteObserverEnd.Overflowed ->
        JSONObject().put("type", "end").put("reason", "overflowed").toString()
    // Detached means this side closed first; there is nobody left to tell.
    RemoteObserverEnd.Detached, null -> null
}

private fun fitJson(availability: RemoteFitAvailability): String {
    val json = JSONObject().put("type", "fit")
    when (availability) {
        RemoteFitAvailability.Unavailable -> json.put("available", false)
        is RemoteFitAvailability.Available -> json
            .put("available", true)
            .put("generation", availability.generation)
    }
    return json.toString()
}

/** org.json parses small integers as Int and larger ones as Long; anything else is invalid. */
private fun parseFitGeneration(value: Any?): Long? {
    val generation = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> return null
    }
    return generation.takeIf { it in 0L..MAX_SAFE_GENERATION }
}

private const val EXIT_STATUS_GRACE_MS = 1_500L
private const val MAX_TERMINAL_DIMENSION = 1_000
private const val MAX_SAFE_GENERATION = 9_007_199_254_740_991L
