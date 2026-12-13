package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpPendingConfirmation
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The in-memory rendezvous between a `tools/call` waiting on a command
 * confirmation and the person answering it on the device. The app layer
 * collects [pending] into the same confirmation UI the built-in AI uses and
 * calls [answer]; the waiting call resumes with the verdict.
 *
 * Entries live only in memory: a process death kills both the pending entry
 * and the suspended `tools/call`, so nothing needs restoring. [answer] for an
 * unknown or already-answered id is ignored — the UI only offers answers for
 * what [pending] currently lists.
 */
internal class McpConfirmationGate {
    private val _pending = MutableStateFlow<List<McpPendingConfirmation>>(emptyList())

    /** The confirmations currently waiting for the person, oldest first. */
    val pending: StateFlow<List<McpPendingConfirmation>> = _pending.asStateFlow()

    private val answers = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /**
     * Registers [request] as pending and suspends until [answer] resolves it.
     * Returns the person's verdict; throws [kotlinx.coroutines.CancellationException]
     * when the waiting call is cancelled (client disconnect), which also removes
     * the pending entry.
     */
    suspend fun request(request: McpPendingConfirmation): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        answers[request.id] = deferred
        _pending.update { it + request }
        return try {
            deferred.await()
        } finally {
            answers.remove(request.id)
            _pending.update { list -> list.filterNot { it.id == request.id } }
        }
    }

    /** The person's verdict for pending confirmation [id]; unknown ids are ignored. */
    fun answer(id: String, run: Boolean) {
        answers[id]?.complete(run)
    }

    companion object {
        /** Fresh confirmation ids; uniqueness only has to hold within this process. */
        fun newId(): String = UUID.randomUUID().toString()
    }
}
