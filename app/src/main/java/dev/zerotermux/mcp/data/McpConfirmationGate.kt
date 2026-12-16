package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpPendingConfirmation
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A pending command confirmation exposed to the app layer with its expiration time
 * and a direct verdict callback.
 *
 * @property id Unique confirmation identifier within the current process.
 * @property serviceId Identifier of the MCP or remote-access service requesting execution.
 * @property serviceName Human-readable service name shown in the confirmation UI.
 * @property sessionKey Workspace key of the target terminal session.
 * @property environmentId Local environment ID owning the session, or null for SSH sessions.
 * @property command Exact command text to execute upon approval.
 * @property createdAt Epoch milliseconds when the request entered the gate.
 * @property expiresAt Epoch milliseconds after which the gate automatically denies the request.
 * @property answer Verdict callback: `true` approves execution, `false` denies it.
 */
internal data class McpConfirmationEntry(
    val id: String,
    val serviceId: String,
    val serviceName: String,
    val sessionKey: String,
    val environmentId: Long?,
    val command: String,
    val createdAt: Long,
    val expiresAt: Long,
    val answer: (approved: Boolean) -> Unit,
)

/**
 * The in-memory rendezvous between a `tools/call` waiting on a command
 * confirmation and the person answering it on the device. The app layer
 * collects [entries] into the same confirmation UI the built-in AI uses and
 * invokes each entry's `answer` callback (or [answer]); the waiting call
 * resumes with the verdict.
 *
 * Entries live only in memory: a process death kills both the pending entry
 * and the suspended `tools/call`, so nothing needs restoring. [answer] for an
 * unknown or already-answered id is ignored — the UI only offers answers for
 * what [entries] currently lists.
 */
internal class McpConfirmationGate(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val _pending = MutableStateFlow<List<McpPendingConfirmation>>(emptyList())
    private val _entries = MutableStateFlow<List<McpConfirmationEntry>>(emptyList())

    /** The confirmations currently waiting for the person, oldest first. */
    val pending: StateFlow<List<McpPendingConfirmation>> = _pending.asStateFlow()

    /**
     * Confirmations currently waiting for the person, oldest first, enriched with
     * [McpConfirmationEntry.expiresAt] and an [McpConfirmationEntry.answer] callback.
     */
    val entries: StateFlow<List<McpConfirmationEntry>> = _entries.asStateFlow()

    private val answers = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /**
     * Registers [request] as pending and suspends until [answer] resolves it.
     * Returns the person's verdict; throws [kotlinx.coroutines.CancellationException]
     * when the waiting call is cancelled (client disconnect), which also removes
     * the pending entry.
     */
    suspend fun request(request: McpPendingConfirmation): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val entry = McpConfirmationEntry(
            id = request.id,
            serviceId = request.serviceId,
            serviceName = request.serviceName,
            sessionKey = request.sessionKey,
            environmentId = request.environmentId,
            command = request.command,
            createdAt = request.createdAt,
            expiresAt = now() + timeoutMs,
            answer = { approved -> answer(request.id, run = approved) },
        )
        answers[request.id] = deferred
        _pending.update { it + request }
        _entries.update { it + entry }
        return try {
            coroutineScope {
                val timeoutJob = launch {
                    delayFn(timeoutMs)
                    deferred.complete(false)
                }
                try {
                    deferred.await()
                } finally {
                    timeoutJob.cancel()
                }
            }
        } finally {
            answers.remove(request.id)
            _pending.update { list -> list.filterNot { it.id == request.id } }
            _entries.update { list -> list.filterNot { it.id == request.id } }
        }
    }

    /** The person's verdict for pending confirmation [id]; unknown ids are ignored. */
    fun answer(id: String, run: Boolean) {
        answers[id]?.complete(run)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 120_000L

        /** Fresh confirmation ids; uniqueness only has to hold within this process. */
        fun newId(): String = UUID.randomUUID().toString()
    }
}
