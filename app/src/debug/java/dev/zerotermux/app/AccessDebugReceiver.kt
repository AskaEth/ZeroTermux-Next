package dev.zerotermux.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.BuiltInAccessTemplate
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.remote.data.AndroidRemoteKeyPairs
import dev.zerotermux.remote.data.RemoteCertificates
import dev.zerotermux.remote.data.RemoteTls
import dev.zerotermux.server.AccessListenerStatus
import dev.zerotermux.server.AccessServerStatus
import dev.zerotermux.server.data.LanAddresses
import java.io.File
import java.net.InetAddress
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * Debug-build-only hook that drives the access stores and the access server from
 * `adb shell am broadcast`, because the settings pages that will own these switches
 * are built separately. Every call runs one `op` and writes the outcome as JSON to
 * `files/access-debug-result.json`, which `run-as` reads back — broadcast results
 * cannot carry data to the shell. The class exists only in `src/debug`, so release
 * and demo builds contain no trace of it.
 *
 * Ops (`--es op <name>`):
 * - `mcp_add_service` (`name`, `permission`): creates a service, answers id,
 *   pathSegment and the fresh access token — the token is shown once, like the UI will.
 * - `mcp_set_enabled` / `mcp_set_port`, `remote_set_enabled` / `remote_set_port`:
 *   the listener switches (`enabled` = true|false, `port` = int).
 * - `remote_set_permission` (`permission`): `full`, `everyday`, `readonly` or
 *   `template:<id>`.
 * - `remote_generate_cert` (`commonName` optional): self-signed certificate with the
 *   device's current LAN addresses as SANs; answers the metadata fingerprint.
 * - `remote_pair_start`: issues a pairing code the browser redeems at `/api/pairing`.
 * - `remote_tls_selftest`: handshakes the production TLS context on loopback and reports
 *   both sides' errors — the only window into a server-side TLS failure.
 * - `status`: the [dev.zerotermux.server.AccessServerStatus] as JSON.
 */
class AccessDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        thread {
            try {
                val result = run(app, intent)
                File(app.filesDir, RESULT_FILE).writeText(result.toString())
            } catch (e: Exception) {
                File(app.filesDir, RESULT_FILE).writeText(
                    JSONObject().put("error", "${e.javaClass.simpleName}: ${e.message}").toString(),
                )
            } finally {
                pending.finish()
            }
        }
    }

    private fun run(context: Context, intent: Intent): JSONObject {
        // Same entry point MainActivity uses: the server exists and the foreground
        // service mirrors the listeners' enabled switches from here on.
        AccessServers.ensureStarted(context)
        val server = AccessServers.server(context)
        return when (intent.getStringExtra("op")) {
            "mcp_add_service" -> {
                val permission = permissionOf(intent.getStringExtra("permission"))
                val service = server.mcpStore.addService(
                    intent.getStringExtra("name") ?: "debug",
                    permission,
                )
                JSONObject()
                    .put("id", service.id)
                    .put("pathSegment", service.pathSegment)
                    .put("token", server.mcpStore.accessToken(service.id) ?: JSONObject.NULL)
            }
            "mcp_set_enabled" -> {
                server.mcpStore.setEnabled(boolExtra(intent, "enabled"))
                JSONObject().put("enabled", server.mcpStore.settings.value.enabled)
            }
            "mcp_set_port" -> {
                server.mcpStore.setPort(intent.getIntExtra("port", -1))
                JSONObject().put("port", server.mcpStore.settings.value.port)
            }
            "remote_set_enabled" -> {
                server.remoteStore.setEnabled(boolExtra(intent, "enabled"))
                JSONObject().put("enabled", server.remoteStore.config.value.enabled)
            }
            "remote_set_port" -> {
                server.remoteStore.setPort(intent.getIntExtra("port", -1))
                JSONObject().put("port", server.remoteStore.config.value.port)
            }
            "remote_set_permission" -> {
                server.remoteStore.setPermission(permissionOf(intent.getStringExtra("permission")))
                JSONObject().put("ok", true)
            }
            "remote_generate_cert" -> {
                val generated = RemoteCertificates(
                    server.remoteStore,
                    AndroidRemoteKeyPairs(),
                ).generateSelfSigned(
                    commonName = intent.getStringExtra("commonName") ?: "ZeroTermux Next",
                    ipAddresses = LanAddresses.current(context),
                )
                JSONObject()
                    .put("fingerprint", generated.metadata.fingerprint)
                    .put("subject", generated.metadata.subject)
                    .put("issuer", generated.metadata.issuer)
                    .put("notAfter", generated.metadata.notAfter)
            }
            "remote_pair_start" -> {
                val offer = AccessServers.pairing(context).start()
                JSONObject().put("code", offer.code).put("expiresAt", offer.expiresAt)
            }
            "remote_tls_selftest" -> tlsSelftest(server.remoteStore)
            "status" -> statusJson(AccessServers.status(context).value)
            else -> JSONObject().put("error", "unknown op: ${intent.getStringExtra("op")}")
        }
    }

    /**
     * Handshakes the production [RemoteTls] context against a trust-all client on
     * loopback and reports both sides' outcomes — the server-side exception is the
     * only place a keystore-key TLS failure shows its real cause.
     */
    private fun tlsSelftest(store: RemoteAccessStore): JSONObject {
        val serverContext = RemoteTls.sslContext(store, AndroidRemoteKeyPairs())
            ?: return JSONObject().put("error", "RemoteTls.sslContext returned null")
        val loopback = InetAddress.getByName("127.0.0.1")
        val serverSocket = serverContext.serverSocketFactory
            .createServerSocket(0, 1, loopback) as javax.net.ssl.SSLServerSocket
        serverSocket.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
        var serverError: String? = null
        val acceptThread = thread {
            try {
                val serverSide = serverSocket.accept() as SSLSocket
                serverSide.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
                serverSide.startHandshake()
                serverSide.close()
            } catch (e: Exception) {
                serverError = "${e.javaClass.simpleName}: ${e.message}"
            } finally {
                runCatching { serverSocket.close() }
            }
        }
        val trustAll = SSLContext.getInstance("TLS").apply {
            init(
                null,
                arrayOf<TrustManager>(object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }),
                null,
            )
        }
        var clientError: String? = null
        try {
            val client = trustAll.socketFactory
                .createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket
            client.startHandshake()
            client.close()
        } catch (e: Exception) {
            clientError = "${e.javaClass.simpleName}: ${e.message}"
        }
        acceptThread.join(10_000)
        return JSONObject()
            .put("clientError", clientError ?: JSONObject.NULL)
            .put("serverError", serverError ?: JSONObject.NULL)
            .put("handshake", if (serverError == null && clientError == null) "ok" else "failed")
    }

    private fun permissionOf(raw: String?): ServicePermission = when (raw) {
        null, "full" -> ServicePermission.Custom(AccessPermission(fullAccess = true))
        "everyday" -> ServicePermission.TemplateRef(BuiltInAccessTemplate.Everyday.id)
        "readonly" -> ServicePermission.TemplateRef(BuiltInAccessTemplate.ReadOnly.id)
        else -> raw.removePrefix("template:")
            .takeIf { it != raw }
            ?.let { ServicePermission.TemplateRef(it) }
            ?: ServicePermission.Custom(AccessPermission(fullAccess = true))
    }

    private fun boolExtra(intent: Intent, name: String): Boolean =
        intent.getStringExtra(name)?.toBoolean() ?: intent.getBooleanExtra(name, true)

    private fun statusJson(status: AccessServerStatus): JSONObject =
        JSONObject()
            .put("mcp", listenerJson(status.mcp))
            .put("remoteAccess", listenerJson(status.remoteAccess))

    private fun listenerJson(status: AccessListenerStatus): JSONObject = JSONObject()
        .put("enabled", status.enabled)
        .put("running", status.running)
        .put("port", status.port)
        .put("addresses", JSONArray(status.addresses))
        .put("connectedClients", status.connectedClients)
        .put("lastConnectedAt", status.lastConnectedAt ?: JSONObject.NULL)
        .put("error", status.error?.name ?: JSONObject.NULL)

    private companion object {
        const val RESULT_FILE = "access-debug-result.json"
    }
}
