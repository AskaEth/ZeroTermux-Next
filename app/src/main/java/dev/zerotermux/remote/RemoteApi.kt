package dev.zerotermux.remote

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.PairedBrowser
import dev.zerotermux.access.ServicePermission

/**
 * One parsed HTTP request handed to the remote request handler. The server single owns TLS,
 * HTTP and WebSocket framing; it fills [credential] from the pair cookie or an
 * `Authorization: Bearer` header and [userAgent] from the request headers, then calls
 * [dev.zerotermux.remote.data.RemoteRequestHandler]. [path] is the path only — no query
 * string — and [body] is the UTF-8 request body as text, null when the request has none.
 */
internal data class RemoteRequest(
    val method: String,
    val path: String,
    val credential: String? = null,
    val userAgent: String? = null,
    val body: String? = null,
)

/**
 * What the handler asks the server to send back. [body] is UTF-8 text — JSON for the API —
 * and [headers] carries response headers the transport must not drop, like `Set-Cookie`.
 */
internal data class RemoteResponse(
    val status: Int,
    val body: String? = null,
    val contentType: String? = null,
    val headers: List<Pair<String, String>> = emptyList(),
    val bodyBytes: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteResponse) return false
        return status == other.status &&
            body == other.body &&
            contentType == other.contentType &&
            headers == other.headers &&
            bodyBytes.contentEquals(other.bodyBytes)
    }

    override fun hashCode(): Int {
        var result = status
        result = 31 * result + (body?.hashCode() ?: 0)
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + headers.hashCode()
        result = 31 * result + (bodyBytes?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Who a request is, after credential lookup: [Anonymous] for a missing or unknown
 * credential — the handler answers 401 except on the pairing endpoint — and [Paired] for a
 * browser whose credential digest the remote access store knows.
 */
internal sealed interface RemoteAuth {
    data object Anonymous : RemoteAuth
    data class Paired(val browser: PairedBrowser) : RemoteAuth
}

/**
 * Who a `/api/tools/{list,call}` request runs as. [Anonymous] answers 401 like every other
 * authenticated endpoint; [Paired] carries the remote access entry's permission —
 * [servicePermission] as configured, which becomes the caller's service identity,
 * and [permission] resolved against the current templates, null when the referenced
 * template was deleted (the tools layer reads that as deny-everything).
 */
internal sealed interface RemoteToolsCaller {
    data object Anonymous : RemoteToolsCaller

    data class Paired(
        val servicePermission: ServicePermission,
        val permission: AccessPermission?,
    ) : RemoteToolsCaller
}

/**
 * The `error.kind` values the API returns inside `{"error":{"kind": ...}}`. The web page
 * switches on them; they are part of the interface contract in doc/remote-access.md and must
 * not change casually.
 */
internal object RemoteErrorKind {
    /** No or unknown credential on an endpoint that needs one. */
    const val AUTH_REQUIRED = "auth.required"

    /** Authenticated, but the permission does not cover this operation. */
    const val PERMISSION_DENIED = "permission.denied"

    /** The addressed environment, session or route does not exist — also out-of-scope objects. */
    const val NOT_FOUND = "not_found"

    /** The path exists but not for this method. */
    const val METHOD_NOT_ALLOWED = "method.not_allowed"

    /** The request body is not the JSON shape the endpoint takes. */
    const val MALFORMED = "request.malformed"

    /** Pairing code rejected: still valid, attempts remain (see attemptsLeft). */
    const val PAIRING_WRONG_CODE = "pairing.wrong_code"

    /** Pairing code passed its five minutes. */
    const val PAIRING_EXPIRED = "pairing.expired"

    /** No usable pairing code: none active, already consumed, locked by failures or cancelled. */
    const val PAIRING_UNAVAILABLE = "pairing.unavailable"

    /** The browser already holds a paired credential; unpair on the phone first. */
    const val PAIRING_ALREADY_PAIRED = "pairing.already_paired"

    /** The environment cannot open a session right now (not running or still installing). */
    const val ENVIRONMENT_NOT_RUNNING = "environment.not_running"

    /** The session or its environment vanished between lookup and attach. */
    const val SESSION_UNAVAILABLE = "session.unavailable"

    /** Unexpected server or asset read failure. */
    const val INTERNAL_ERROR = "internal_error"
}
