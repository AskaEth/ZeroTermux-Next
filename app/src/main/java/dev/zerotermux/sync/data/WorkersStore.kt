package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * A [SyncFileStore] over the Cloudflare Worker in `tools/sync-worker`: `GET`/`PUT` on
 * `/v1/config` and `/v1/keys` with a bearer token, version in response headers. HTTPS only
 * for the same reason as WebDAV; [allowInsecureHttp] is for the local test server only.
 */
internal class WorkersStore(
    baseUrl: String,
    private val token: String,
    private val allowInsecureHttp: Boolean = false,
) : SyncFileStore {
    private val base = baseUrl.trimEnd('/')

    private val client = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    init {
        val scheme = java.net.URI(base).scheme
        require(scheme == "https" || (allowInsecureHttp && scheme == "http")) {
            "Workers sync requires an https address"
        }
    }

    override suspend fun makeDirectories() = Unit

    override suspend fun read(obj: SyncObject): SyncFileRead? = withContext(Dispatchers.IO) {
        val response = execute("GET", path(obj), null)
        try {
            when (response.code) {
                // X-Sync-Version is the token a later conditional PUT presents back.
                200 -> SyncFileRead(
                    data = response.body.readSyncBytes(),
                    version = response.header("X-Sync-Version"),
                )
                404 -> null
                401 -> throw SyncException(
                    workerError(response) ?: SyncFailure.Auth,
                    "the Worker refused the token",
                )
                403 -> throw SyncException(
                    workerError(response) ?: SyncFailure.WriteDenied,
                    "the Worker refused the write",
                )
                else -> throw SyncException(
                    workerError(response) ?: SyncFailure.Remote,
                    "GET answered HTTP ${response.code}",
                )
            }
        } finally {
            response.close()
        }
    }

    override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) =
        withContext(Dispatchers.IO) {
            val precondition = when (expect) {
                is SyncExpectation.Absent -> "If-None-Match" to "*"
                is SyncExpectation.Match -> {
                    val version = expect.version
                        ?: throw SyncException(SyncFailure.Unsupported, "the Worker reports no version")
                    "If-Match" to version
                }
            }
            val response = execute("PUT", path(obj), data, extraHeaders = listOf(precondition))
            try {
                when (response.code) {
                    200 -> Unit
                    412 -> throw SyncException(
                        SyncFailure.RemoteChanged,
                        "the remote object changed since it was read",
                    )
                    401 -> throw SyncException(
                        workerError(response) ?: SyncFailure.Auth,
                        "the Worker refused the token",
                    )
                    403 -> throw SyncException(
                        workerError(response) ?: SyncFailure.WriteDenied,
                        "the Worker refused the write",
                    )
                    else -> throw SyncException(
                        workerError(response) ?: SyncFailure.Remote,
                        "PUT answered HTTP ${response.code}",
                    )
                }
            } finally {
                response.close()
            }
        }

    /**
     * The Worker's error kind, when it sent one: the `X-Sync-Error` header and the JSON
     * `{"error": ...}` body carry the same kind. Null for endpoints that do not speak this
     * convention, which then fall back to the status mapping.
     */
    private fun workerError(response: okhttp3.Response): SyncFailure? {
        val kind = response.header("X-Sync-Error") ?: peekErrorKind(response)
        return when (kind) {
            "missing_kv_binding" -> SyncFailure.WorkerNoStorage
            "missing_token" -> SyncFailure.WorkerNoToken
            "unauthorized" -> SyncFailure.WorkerBadToken
            else -> null
        }
    }

    /**
     * The `{"error": ...}` body kind, or null when the body is not that JSON — endpoints
     * that do not speak this convention fall back to the status mapping either way.
     */
    private fun peekErrorKind(response: okhttp3.Response): String? = try {
        // The error kind is a few bytes; peek so an oversized error body is never buffered.
        JSONObject(response.peekBody(ERROR_BODY_LIMIT).string()).optString("error").ifBlank { null }
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }

    private fun path(obj: SyncObject): String = when (obj) {
        SyncObject.Config -> "$base/v1/config"
        SyncObject.Keys -> "$base/v1/keys"
    }

    private fun execute(
        method: String,
        url: String,
        data: ByteArray?,
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ): okhttp3.Response = try {
        val body = data?.toRequestBody("application/octet-stream".toMediaType())
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        client.newCall(builder.method(method, body).build()).execute()
    } catch (e: IOException) {
        throw SyncException(SyncFailure.Network, e.message ?: "the Worker is unreachable", e)
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val ERROR_BODY_LIMIT = 8L * 1024
    }
}
