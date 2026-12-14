package dev.zerotermux.remote.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessZone
import dev.zerotermux.access.AccessTemplate
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.resolve
import dev.zerotermux.remote.PairingResult
import dev.zerotermux.remote.RemoteAuth
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteErrorKind
import dev.zerotermux.remote.RemoteRequest
import dev.zerotermux.remote.RemoteResponse
import dev.zerotermux.remote.RemoteTerminalAttach
import dev.zerotermux.remote.RemoteToolsCaller
import dev.zerotermux.access.data.RemoteAccessStore
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/**
 * The transport-independent half of remote web access: routing, authentication, permission
 * checks and DTO serialization for every REST endpoint, plus the WebSocket attach decision.
 * The server single owns TLS, HTTP and WebSocket framing — it hands each request here as a
 * [RemoteRequest] and sends back the [RemoteResponse]; on a WebSocket upgrade to
 * `/api/terminal/{id}` it calls [attachTerminal] instead and pumps frames through the
 * returned observer.
 *
 * Authentication is the paired-browser credential the server extracted from the pair cookie
 * or an `Authorization: Bearer` header; [RemoteAccessStore] keeps only its digest. Every
 * authenticated request stamps the browser's last access. Authorization resolves the remote
 * access entry's [dev.zerotermux.access.ServicePermission] against [templates] on each call,
 * so template edits apply without a restart; a dangling template reference denies everything.
 */
internal class RemoteRequestHandler(
    private val store: RemoteAccessStore,
    private val pairing: PairingManager,
    private val backend: RemoteBackend,
    private val templates: () -> List<AccessTemplate>,
    private val assets: RemoteAssets,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** Handles one HTTP request; [RemoteRequest.path] carries no query string. */
    suspend fun handle(request: RemoteRequest): RemoteResponse {
        val segments = request.path.split('/').filter(String::isNotEmpty)
        return when {
            request.method == "POST" && segments == API_PAIRING -> pair(request)
            segments.firstOrNull() == API_ROOT -> api(request, segments.drop(1))
            request.method == "GET" -> try {
                assets.serve(request.path)
            } catch (_: IOException) {
                error(500, RemoteErrorKind.INTERNAL_ERROR)
            }
            else -> error(404, RemoteErrorKind.NOT_FOUND)
        }
    }

    /**
     * The WebSocket upgrade decision for `/api/terminal/{sessionId}`: authenticate, check the
     * Sessions permission against the session's environment, then ask the backend for the
     * live observer. Every non-[RemoteTerminalAttach.Attached] outcome maps to an HTTP error
     * before the handshake completes.
     */
    fun attachTerminal(request: RemoteRequest): RemoteTerminalAttach {
        val segments = request.path.split('/').filter(String::isNotEmpty)
        val sessionId = segments.getOrNull(2)?.toLongOrNull()
            ?.takeIf { segments.size == 3 && segments[0] == API_ROOT && segments[1] == "terminal" }
            ?: return RemoteTerminalAttach.NotFound
        val browser = authenticate(request) as? RemoteAuth.Paired ?: return RemoteTerminalAttach.Unauthenticated
        val permission = currentPermission() ?: return RemoteTerminalAttach.PermissionDenied
        val session = backend.sessions().firstOrNull { it.id == sessionId }
            ?: return RemoteTerminalAttach.NotFound
        if (!allowsOn(
                permission,
                AccessZone.Sessions,
                AccessLevel.Operate,
                session.environmentId,
            )
        ) {
            return RemoteTerminalAttach.PermissionDenied
        }
        return backend.attachTerminal(sessionId)
            ?.let(RemoteTerminalAttach::Attached)
            ?: RemoteTerminalAttach.Unavailable
    }

    /**
     * Whether [credential] — the opaque string the transport already extracted from the
     * request headers — resolves to a paired browser. The HTTP layer asks before reading
     * the body to size its budget; authentication itself still runs per request in
     * [handle] and [attachTerminal], which also stamp the browser's last access.
     */
    fun isPairedCredential(credential: String?): Boolean {
        val value = credential?.takeIf { it.isNotBlank() } ?: return false
        return store.pairedBrowserForCredential(value) != null
    }

    /**
     * Whether [request] carries a paired credential — the events stream's only gate.
     * Runs the same [authenticate] as [handle], so the connection stamps last access once.
     */
    fun isPairedRequest(request: RemoteRequest): Boolean =
        authenticate(request) is RemoteAuth.Paired

    /**
     * The caller for the MCP-shaped `/api/tools/{list,call}` endpoints: the same authentication
     * [handle] runs — credential lookup plus the last-access stamp — and the remote
     * access entry's permission resolved against the current templates in one snapshot.
     * The route maps [RemoteToolsCaller.Anonymous] to 401 and hands
     * [RemoteToolsCaller.Paired] to the MCP endpoint handler.
     */
    fun toolsCaller(request: RemoteRequest): RemoteToolsCaller {
        if (authenticate(request) !is RemoteAuth.Paired) return RemoteToolsCaller.Anonymous
        val servicePermission = store.config.value.permission
        return RemoteToolsCaller.Paired(servicePermission, servicePermission.resolve(templates()))
    }

    // --- pairing ------------------------------------------------------------

    private fun pair(request: RemoteRequest): RemoteResponse {
        if (authenticate(request) is RemoteAuth.Paired) {
            return error(409, RemoteErrorKind.PAIRING_ALREADY_PAIRED)
        }
        val code = request.body?.let { body ->
            try {
                JSONObject(body).optString("code").takeIf { it.isNotBlank() }
            } catch (e: JSONException) {
                null
            }
        } ?: return error(400, RemoteErrorKind.MALFORMED)
        return when (val result = pairing.submit(code, request.userAgent)) {
            is PairingResult.Paired -> json(
                200,
                JSONObject()
                    .put("credential", result.credential)
                    .put("browser", RemoteJson.browser(result.browser)),
                "Set-Cookie" to
                    "zt_remote=${result.credential}; Path=/; HttpOnly; Secure; SameSite=Strict",
            )
            is PairingResult.WrongCode -> error(
                400,
                RemoteErrorKind.PAIRING_WRONG_CODE,
            ) { put("attemptsLeft", result.attemptsLeft) }
            PairingResult.Expired -> error(400, RemoteErrorKind.PAIRING_EXPIRED)
            PairingResult.Unavailable -> error(400, RemoteErrorKind.PAIRING_UNAVAILABLE)
        }
    }

    // --- authenticated API ----------------------------------------------------

    private suspend fun api(request: RemoteRequest, rest: List<String>): RemoteResponse {
        val browser = authenticate(request) as? RemoteAuth.Paired
            ?: return error(401, RemoteErrorKind.AUTH_REQUIRED)
        val permission = currentPermission() ?: return error(403, RemoteErrorKind.PERMISSION_DENIED)
        val id = rest.getOrNull(1)?.toLongOrNull()
        val methodNotAllowed = error(405, RemoteErrorKind.METHOD_NOT_ALLOWED)
        return when {
            rest == listOf("environments") ->
                if (request.method == "GET") listEnvironments(permission) else methodNotAllowed
            rest.size == 2 && rest[0] == "environments" && id != null ->
                if (request.method == "GET") environmentDetail(permission, id) else methodNotAllowed
            rest.size == 3 && rest[0] == "environments" && id != null &&
                (rest[2] == "start" || rest[2] == "stop") ->
                if (request.method == "POST") {
                    environmentAction(permission, id, start = rest[2] == "start")
                } else {
                    methodNotAllowed
                }
            rest == listOf("sessions") -> when (request.method) {
                "GET" -> listSessions(permission)
                "POST" -> openSession(permission, request)
                else -> methodNotAllowed
            }
            rest.size == 2 && rest[0] == "sessions" && id != null ->
                if (request.method == "GET") sessionDetail(permission, id) else methodNotAllowed
            // The terminal endpoint exists only as a WebSocket upgrade; plain HTTP gets 405.
            rest.firstOrNull() == "terminal" -> methodNotAllowed
            else -> error(404, RemoteErrorKind.NOT_FOUND)
        }
    }

    private fun listEnvironments(permission: AccessPermission): RemoteResponse {
        if (!permission.allows(AccessZone.Environments, AccessLevel.ReadOnly)) {
            return error(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        val environments = backend.environments()
            .filter { environmentInScope(permission, it.id) }
        return json(
            200,
            JSONObject().put(
                "environments",
                JSONArray().also { array ->
                    environments.forEach { array.put(RemoteJson.environment(it)) }
                },
            ),
        )
    }

    private fun environmentDetail(permission: AccessPermission, id: Long): RemoteResponse {
        if (!allowsOn(permission, AccessZone.Environments, AccessLevel.ReadOnly, id)) {
            return error(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        val environment = backend.environment(id) ?: return error(404, RemoteErrorKind.NOT_FOUND)
        return json(200, RemoteJson.environment(environment))
    }

    private suspend fun environmentAction(
        permission: AccessPermission,
        id: Long,
        start: Boolean,
    ): RemoteResponse {
        if (!allowsOn(permission, AccessZone.Environments, AccessLevel.Operate, id)) {
            return error(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        if (backend.environment(id) == null) return error(404, RemoteErrorKind.NOT_FOUND)
        if (start) backend.startEnvironment(id) else backend.stopEnvironment(id)
        val environment = backend.environment(id) ?: return error(404, RemoteErrorKind.NOT_FOUND)
        return json(200, RemoteJson.environment(environment))
    }

    private fun listSessions(permission: AccessPermission): RemoteResponse {
        if (!permission.allows(AccessZone.Sessions, AccessLevel.ReadOnly)) {
            return error(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        val sessions = backend.sessions()
            .filter { environmentInScope(permission, it.environmentId) }
        return json(
            200,
            JSONObject().put(
                "sessions",
                JSONArray().also { array ->
                    sessions.forEach { array.put(RemoteJson.session(it)) }
                },
            ),
        )
    }

    private fun openSession(permission: AccessPermission, request: RemoteRequest): RemoteResponse {
        val body = request.body?.let { text ->
            try {
                JSONObject(text)
            } catch (e: JSONException) {
                null
            }
        } ?: return error(400, RemoteErrorKind.MALFORMED)
        val environmentId = body.optLong("environmentId", Long.MIN_VALUE)
        if (environmentId == Long.MIN_VALUE) return error(400, RemoteErrorKind.MALFORMED)
        if (!allowsOn(permission, AccessZone.Sessions, AccessLevel.Operate, environmentId)) {
            return error(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        if (backend.environment(environmentId) == null) {
            return error(404, RemoteErrorKind.NOT_FOUND)
        }
        val session = if (body.optBoolean("new", false)) {
            backend.newSession(environmentId)
        } else {
            backend.openSession(environmentId)
        } ?: return error(409, RemoteErrorKind.ENVIRONMENT_NOT_RUNNING)
        return json(200, JSONObject().put("session", RemoteJson.session(session)))
    }

    private fun sessionDetail(permission: AccessPermission, id: Long): RemoteResponse {
        val session = backend.sessions().firstOrNull { it.id == id }
            ?: return error(404, RemoteErrorKind.NOT_FOUND)
        if (!allowsOn(permission, AccessZone.Sessions, AccessLevel.ReadOnly, session.environmentId)) {
            return error(403, RemoteErrorKind.PERMISSION_DENIED)
        }
        return json(200, RemoteJson.session(session))
    }

    /**
     * Zone level plus environment-object scope for one environment — the same answer
     * `AccessPermission.allows(zone, level, AccessTarget.Environment(id))` gives. It is
     * spelled out here because `AccessScope.All.allows` crashes on the first real id (its
     * `Nothing` type argument erases to `Void` in the generated bridge); `allows` without a
     * target and the scope fields themselves are unaffected. Switch back to the canonical
     * call once `access` fixes `AccessScope.allows`.
     */
    private fun allowsOn(
        permission: AccessPermission,
        zone: AccessZone,
        required: AccessLevel,
        environmentId: Long,
    ): Boolean = permission.allows(zone, required) && environmentInScope(permission, environmentId)

    /** `AccessPermission.allowsTarget(AccessTarget.Environment(id))`, minus the broken bridge. */
    private fun environmentInScope(permission: AccessPermission, environmentId: Long): Boolean {
        if (permission.fullAccess) return true
        return when (val scope = permission.environments) {
            AccessScope.All -> true
            is AccessScope.Selected<Long> -> scope.ids.contains(environmentId)
        }
    }

    // --- shared ---------------------------------------------------------------

    /** Credential → paired browser, stamping last access; anonymous for missing or unknown credentials. */
    private fun authenticate(request: RemoteRequest): RemoteAuth {
        val credential = request.credential?.takeIf { it.isNotBlank() }
            ?: return RemoteAuth.Anonymous
        val browser = store.pairedBrowserForCredential(credential)
            ?: return RemoteAuth.Anonymous
        store.recordBrowserAccess(browser.id, now())
        return RemoteAuth.Paired(browser)
    }

    /** The remote access entry's permission resolved against current templates; null when dangling. */
    private fun currentPermission(): AccessPermission? =
        store.config.value.permission.resolve(templates())

    private fun json(status: Int, body: JSONObject, vararg headers: Pair<String, String>): RemoteResponse =
        RemoteResponse(status, body.toString(), "application/json; charset=utf-8", headers.toList())

    private fun error(
        status: Int,
        kind: String,
        detail: JSONObject.() -> Unit = {},
    ): RemoteResponse = json(status, RemoteJson.error(kind, detail))

    private companion object {
        const val API_ROOT = "api"
        val API_PAIRING = listOf(API_ROOT, "pairing")
    }
}
