package dev.zerotermux.server.data

import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What a listener is doing right now; [AccessServer] folds it into the settings status. */
internal data class ListenerRuntime(
    /** The LAN addresses actually accepting connections, sorted; empty while unbound. */
    val boundAddresses: List<String> = emptyList(),
    /** The port the sockets bound — differs from the configured one only for port 0. */
    val boundPort: Int = -1,
    val connectedClients: Int = 0,
    /** Epoch millis of the most recent accepted connection; survives rebinding. */
    val lastConnectedAt: Long? = null,
    /** An accept loop died while the listener should be running. */
    val acceptFailed: Boolean = false,
)

/**
 * One port on every current LAN address at once: [bind] opens a [ServerSocket] per
 * address — plain or TLS depending on the [SSLContext] — and each gets its own accept
 * loop, so a client reaching any of the device's addresses lands on the same route.
 * Rebinding closes the old sockets and every live client: the LAN address set only
 * changes when the network itself does, and a half-dead socket set is worse than a
 * clean reconnect.
 *
 * Connections are capped at [MAX_CLIENTS] globally and [MAX_CLIENTS_PER_ADDRESS] per
 * source address; past either cap new sockets are accepted and closed immediately so
 * a scanner cannot grow memory without bound. Each request's head and body share a
 * [requestTimeoutMs] deadline enforced on every read; an upgraded WebSocket clears
 * the timeout for its own life.
 */
internal class SocketListener(
    private val scope: CoroutineScope,
    private val route: suspend (HttpRequestHead, HttpBodyReader) -> HttpReply,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Where an exception that escapes [HttpConnection.serve] is reported. A bug in the
     * HTTP phase must cost one connection, never the process — the default logs to
     * Logcat; tests inject a recorder.
     */
    private val onConnectionError: (Throwable) -> Unit = { error ->
        Log.e(TAG, "connection failed", error)
    },
    /** Head+body budget per request; tests shrink it to watch stalled reads die. */
    private val requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
    private val sseKeepaliveMs: Long = SSE_KEEPALIVE_MS,
    private val wsPingIntervalMs: Long = WS_PING_INTERVAL_MS,
    private val wsPongTimeoutMs: Long = WS_PONG_TIMEOUT_MS,
    private val routeDisconnectPollMs: Long = ROUTE_DISCONNECT_POLL_MS,
    private val uploadIdleTimeoutMs: Long = HTTP_READ_TIMEOUT_MS,
    private val maxContentLength: (String) -> Long = { HttpLimits.MAX_BODY_BYTES },
) {
    private val lock = Any()
    private var servers = emptyList<ServerSocket>()
    private var acceptJobs = emptyList<Job>()
    private var clients = ConcurrentHashMap.newKeySet<Socket>()
    /** Live clients per remote address; guarded by [lock] like [clients]. */
    private val clientsPerAddress = HashMap<InetAddress, Int>()
    private var boundPort = -1
    private var boundTls: SSLContext? = null
    private var bound = false
    /** The address set the current bind was asked for; partial binds still count as bound. */
    private var desiredAddresses = emptySet<String>()

    private val _runtime = MutableStateFlow(ListenerRuntime())
    val runtime: StateFlow<ListenerRuntime> = _runtime.asStateFlow()

    /**
     * (Re)binds [port] on every address in [addresses]. [sslContext] null means plain
     * HTTP; a non-null one wraps every accepted socket in TLS. Returns how many
     * addresses accepted the bind — zero means nothing is listening and the caller
     * should report the failure.
     */
    fun bind(
        addresses: List<InetAddress>,
        port: Int,
        sslContext: SSLContext?,
    ): Int {
        synchronized(lock) {
            val wanted = addresses.mapTo(HashSet()) { it.hostAddress }
            if (bound && boundPort == port && boundTls === sslContext &&
                desiredAddresses == wanted
            ) {
                return servers.size
            }
            closeLocked()
            val opened = mutableListOf<ServerSocket>()
            for (address in addresses) {
                try {
                    val server = newServerSocket(sslContext)
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(address, port), BACKLOG)
                    opened += server
                } catch (e: IOException) {
                    // One refused address does not sink the rest; the runtime reports
                    // which addresses actually bound.
                }
            }
            if (opened.isEmpty()) {
                _runtime.value = _runtime.value.copy(boundAddresses = emptyList(), boundPort = -1)
                return 0
            }
            servers = opened
            // The requested port stays the rebind key — port 0 would otherwise compare
            // unequal to itself through the ephemeral port the OS picked.
            boundPort = port
            boundTls = sslContext
            bound = true
            desiredAddresses = wanted
            acceptJobs = opened.map { server -> acceptLoop(server) }
            _runtime.update {
                it.copy(
                    boundAddresses = opened.mapNotNull { s -> s.inetAddress.hostAddress }.sorted(),
                    boundPort = boundPort,
                    acceptFailed = false,
                )
            }
            return opened.size
        }
    }

    /** Stops accepting and drops every client; the runtime keeps lastConnectedAt. */
    fun close() = synchronized(lock) { closeLocked() }

    private fun closeLocked() {
        acceptJobs.forEach { it.cancel() }
        acceptJobs = emptyList()
        servers.forEach(::closeQuietly)
        servers = emptyList()
        clients.forEach(::closeQuietly)
        clients.clear()
        clientsPerAddress.clear()
        bound = false
        boundPort = -1
        boundTls = null
        desiredAddresses = emptySet()
        _runtime.update {
            it.copy(boundAddresses = emptyList(), boundPort = -1, connectedClients = 0, acceptFailed = false)
        }
    }

    private fun newServerSocket(sslContext: SSLContext?): ServerSocket =
        if (sslContext != null) {
            (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                // TLS 1.2+ only; the certificate's key type decides what 1.3 can sign.
                enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
            }
        } else {
            ServerSocket()
        }

    private fun acceptLoop(server: ServerSocket): Job = scope.launch(Dispatchers.IO) {
        while (true) {
            val client = try {
                server.accept()
            } catch (e: SocketException) {
                // Our own close() is the expected SocketException; anything else means
                // the accept loop itself died and the listener is half-dead.
                val ours = synchronized(lock) { !bound || server !in servers }
                if (!ours) _runtime.update { it.copy(acceptFailed = true) }
                return@launch
            } catch (e: IOException) {
                _runtime.update { it.copy(acceptFailed = true) }
                return@launch
            }
            // Over-cap sockets are closed and skipped outright: counting them or
            // handing the closed socket to serve() would leak connectedClients and
            // report a spurious connection error.
            val admitted = synchronized(lock) {
                val address = client.inetAddress
                val perAddress = if (address == null) {
                    0
                } else {
                    clientsPerAddress[address] ?: 0
                }
                if (clients.size >= MAX_CLIENTS || perAddress >= MAX_CLIENTS_PER_ADDRESS) {
                    // Accept-then-close keeps the backlog honest without letting a
                    // scanner pin memory.
                    closeQuietly(client)
                    false
                } else {
                    clients += client
                    if (address != null) clientsPerAddress[address] = perAddress + 1
                    true
                }
            }
            if (!admitted) continue
            _runtime.update {
                it.copy(
                    connectedClients = it.connectedClients + 1,
                    lastConnectedAt = now(),
                )
            }
            scope.launch(Dispatchers.IO) {
                try {
                    client.soTimeout = HTTP_READ_TIMEOUT_MS.toInt()
                    HttpConnection(
                        client,
                        route,
                        requestTimeoutMs,
                        sseKeepaliveMs = sseKeepaliveMs,
                        wsPingIntervalMs = wsPingIntervalMs,
                        wsPongTimeoutMs = wsPongTimeoutMs,
                        routeDisconnectPollMs = routeDisconnectPollMs,
                        uploadIdleTimeoutMs = uploadIdleTimeoutMs,
                        maxContentLength = maxContentLength,
                    ).serve()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // serve() answers the failures it knows; anything else is a bug —
                    // record it and let finally close this one connection.
                    onConnectionError(e)
                } finally {
                    val removed = synchronized(lock) {
                        val wasClient = clients.remove(client)
                        if (wasClient) {
                            client.inetAddress?.let { address ->
                                val left = (clientsPerAddress[address] ?: 1) - 1
                                if (left <= 0) {
                                    clientsPerAddress.remove(address)
                                } else {
                                    clientsPerAddress[address] = left
                                }
                            }
                        }
                        wasClient
                    }
                    if (removed) {
                        _runtime.update { it.copy(connectedClients = it.connectedClients - 1) }
                    }
                    closeQuietly(client)
                }
            }
        }
    }

    private fun closeQuietly(closeable: Closeable) {
        try {
            closeable.close()
        } catch (_: IOException) {
            // Closing a listener or client socket on shutdown/rejection can fail if the
            // peer already reset or the descriptor was closed concurrently; safe to ignore.
        }
    }

    private companion object {
        const val TAG = "SocketListener"
        const val BACKLOG = 32
        const val MAX_CLIENTS = 64
        const val MAX_CLIENTS_PER_ADDRESS = 8
        const val REQUEST_TIMEOUT_MS = 30_000L
        const val SSE_KEEPALIVE_MS = 15_000L
        const val WS_PING_INTERVAL_MS = 15_000L
        const val WS_PONG_TIMEOUT_MS = 15_000L
        const val ROUTE_DISCONNECT_POLL_MS = 200L
    }
}
