package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshSession
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSshOps
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.ssh.data.PreferencesKeyValueStorage
import dev.zerotermux.ssh.data.SshHostStore
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.SshSessionHost
import dev.zerotermux.ssh.data.SshSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app's [McpSshOps]: host listing and silent connect over the same pieces the
 * interface's SSH page uses, so a session `ssh/connect` opens is the session the person
 * sees in the app and the `sessions/` tools can drive.
 *
 * Real hosts resolve through a fresh [SshHostStore] read per call — the view model's
 * instance is unreachable from here and the store has no refresh, so rebuilding it is
 * what makes a host added or a key trusted moments ago visible. The connect itself
 * goes through the process-wide [SshSessions] host, which is also where the remembered
 * sign-in passwords and the live session records live; [SshKeyStore] is rebuilt per
 * connect over the same `ssh_keys` preferences so keys imported after startup still
 * resolve, while unlocked identities stay shared through the store's companion cache.
 *
 * Nothing here ever returns private key material or passphrases: [McpSshHost] and
 * [McpSshSession] carry only what the wire types define.
 */
internal class AppMcpSshOps(
    private val sessions: SshSessionHost,
    private val realHosts: () -> List<SshHost>,
    private val keyStore: () -> SshKeyStore,
) : McpSshOps {

    override suspend fun listHosts(): McpOpResult<List<McpSshHost>> =
        withContext(Dispatchers.IO) {
            McpOpResult.Ok(realHosts().map { it.toMcpSshHost() })
        }

    override suspend fun connect(hostId: String): McpOpResult<McpSshSession> {
        val host = withContext(Dispatchers.IO) {
            realHosts().firstOrNull { it.id == hostId }
        } ?: return McpOpResult.Failed(McpToolError.NotFound("host $hostId"))
        // SshConnectException is the connect layer's failure vocabulary; anything else —
        // a bug, a cancelled call — propagates to the dispatcher like everywhere else.
        val sessionId = try {
            sessions.openOrThrow(host, sessions.rememberedPassword(hostId), keyStore())
        } catch (e: SshConnectException) {
            return McpOpResult.Failed(e.kind.toToolError())
        }
        // adopt publishes the record before openOrThrow returns, so the session is there.
        val record = sessions.records.value.first { it.id == sessionId }
        return McpOpResult.Ok(record.toMcpSshSession())
    }

    private fun SshHost.toMcpSshHost() = McpSshHost(
        id = id,
        name = name,
        address = address,
        username = username,
        port = port,
        systemPrettyName = system?.prettyName,
        lastConnectedAt = lastConnectedAt,
    )

    private fun SshPreviewSession.toMcpSshSession() = McpSshSession(
        sessionKey = id,
        hostId = hostId,
        number = number,
        connection = when (connection) {
            SshConnection.Connected -> "connected"
            is SshConnection.Reconnecting -> "reconnecting"
            SshConnection.Disconnected -> "disconnected"
            SshConnection.Ended -> "ended"
        },
        openedAt = openedAt,
    )

    private fun SshConnectException.Kind.toToolError(): McpToolError = when (this) {
        // A refused password, passphrase or host key all need the person on the device.
        SshConnectException.Kind.AuthFailed, SshConnectException.Kind.HostKeyRefused ->
            McpToolError.Failed(
                McpFailReason.NeedsAuth,
                "the host needs a sign-in only the person can complete on the device",
            )
        SshConnectException.Kind.Connect ->
            McpToolError.Failed(McpFailReason.Unavailable, "the host could not be reached")
        // A connect never reaches session-scoped refusals; map them honestly if it ever does.
        SshConnectException.Kind.Session, SshConnectException.Kind.PermissionDenied ->
            McpToolError.Failed(McpFailReason.Unknown)
    }

    companion object {
        /** The ops instance [AppMcpBackend] serves; the stores are read fresh per call. */
        fun create(context: Context): AppMcpSshOps {
            val app = context.applicationContext
            return AppMcpSshOps(
                sessions = SshSessions.host(app),
                realHosts = { sshHostStore(app).hosts.value },
                keyStore = {
                    SshKeyStore(app.getSharedPreferences("ssh_keys", Context.MODE_PRIVATE))
                },
            )
        }

        /**
         * A fresh read of the persisted host list: [SshHostStore] loads its state once at
         * construction and never refreshes, so each call builds one over the same
         * preferences the view model's store writes — a host added or a host key trusted
         * moments ago is visible immediately.
         */
        private fun sshHostStore(context: Context): SshHostStore = SshHostStore(
            PreferencesKeyValueStorage(
                context.getSharedPreferences(SshHostStore.PREFERENCES_NAME, Context.MODE_PRIVATE),
            ),
            PreferencesKeyValueStorage(
                context.getSharedPreferences(SshHostStore.LEGACY_PREFERENCES, Context.MODE_PRIVATE),
            ),
        )
    }
}
