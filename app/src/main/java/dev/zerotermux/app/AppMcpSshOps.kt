package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshHostDraft
import dev.zerotermux.mcp.McpSshKey
import dev.zerotermux.mcp.McpSshKeyDraft
import dev.zerotermux.mcp.McpSshSession
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSshOps
import dev.zerotermux.ssh.KeyImportResult
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.ssh.SshConnectException
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.SshHost
import dev.zerotermux.ssh.SshKey
import dev.zerotermux.ssh.SshKeyOrigin
import dev.zerotermux.ssh.SshKeyType
import dev.zerotermux.ssh.SshPreviewSession
import dev.zerotermux.ssh.data.SshHostStore
import dev.zerotermux.ssh.data.SshKeyStore
import dev.zerotermux.ssh.data.SshSessionHost
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.ssh.hasSameEndpoint
import dev.zerotermux.ssh.hasSameEndpointAs
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app's [McpSshOps]: host CRUD, key management and silent connect over the same
 * process-wide [SshHostStore], [SshKeyStore] and [SshSessions] host that the device UI
 * uses, so edits from either surface stay coherent and sessions opened via `ssh/connect`
 * appear in the app and can be driven by `sessions/` tools.
 *
 * Nothing here ever returns private key material or passphrases: [McpSshHost],
 * [McpSshKey] and [McpSshSession] carry only public metadata and connection state.
 */
internal class AppMcpSshOps(
    private val sessions: SshSessionHost,
    private val hostStore: SshHostStore,
    private val keyStore: SshKeyStore,
) : McpSshOps {

    override suspend fun listHosts(): McpOpResult<List<McpSshHost>> =
        withContext(Dispatchers.IO) {
            if (hostStore.storedHostsUnreadable.value) {
                return@withContext unavailable("saved SSH hosts cannot be read")
            }
            McpOpResult.Ok(hostStore.hosts.value.map { it.toMcpSshHost() })
        }

    override suspend fun connect(hostId: String): McpOpResult<McpSshSession> {
        val host = withContext(Dispatchers.IO) {
            hostStore.hosts.value.firstOrNull { it.id == hostId }
        } ?: return McpOpResult.Failed(McpToolError.NotFound("host $hostId"))
        // SshConnectException is the connect layer's failure vocabulary; anything else —
        // a bug, a cancelled call — propagates to the dispatcher like everywhere else.
        val sessionId = try {
            sessions.openOrThrow(host, sessions.rememberedPassword(hostId), keyStore)
        } catch (e: SshConnectException) {
            return McpOpResult.Failed(e.kind.toToolError())
        }
        // adopt publishes the record before openOrThrow returns, so the session is there.
        val record = sessions.records.value.first { it.id == sessionId }
        return McpOpResult.Ok(record.toMcpSshSession())
    }

    override suspend fun saveHost(draft: McpSshHostDraft): McpOpResult<McpSshHost> =
        withContext(Dispatchers.IO) {
            if (hostStore.storedHostsUnreadable.value) {
                return@withContext unavailable("saved SSH hosts cannot be read")
            }
            val address = draft.address.trim()
            val username = draft.username.trim()
            val port = draft.port
            if (address.isEmpty()) return@withContext invalid("address is required")
            if (username.isEmpty()) return@withContext invalid("username is required")
            if (port !in 1..65535) return@withContext invalid("port must be between 1 and 65535")

            val authMethod = when (draft.authMethod.trim().lowercase()) {
                "", "password" -> SshAuthMethod.Password
                "key" -> SshAuthMethod.Key
                else -> return@withContext invalid("unsupported authMethod: ${draft.authMethod}")
            }
            val keyId = if (authMethod == SshAuthMethod.Key) {
                val requested = draft.keyId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@withContext invalid("keyId is required when authMethod is \"key\"")
                if (keyStore.storedKeysUnreadable.value) {
                    return@withContext unavailable("saved SSH keys cannot be read")
                }
                if (keyStore.find(requested) == null) {
                    return@withContext invalid("unknown SSH key $requested")
                }
                requested
            } else {
                null
            }

            val editedId = draft.id?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedName = draft.name?.trim()?.takeIf { it.isNotEmpty() } ?: address
            val authentication = SshAuthentication(method = authMethod, keyId = keyId)

            var result: McpOpResult<McpSshHost>? = null
            var invalidateCredentials = false
            hostStore.update { current ->
                if (editedId != null && current.none { it.id == editedId }) {
                    result = McpOpResult.Failed(McpToolError.NotFound("host $editedId"))
                    return@update current
                }
                if (current.hasSameEndpoint(editedId, address, username, port)) {
                    result = invalid("a host with the same address, username and port already exists")
                    return@update current
                }
                val previous = editedId?.let { id -> current.find { it.id == id } }
                val sameTarget = previous != null &&
                    previous.address.equals(address, ignoreCase = true) &&
                    previous.port == port
                val sameEndpoint = previous != null &&
                    previous.hasSameEndpointAs(address, username, port)
                if (editedId != null && previous != null &&
                    (!sameEndpoint || authentication.method != SshAuthMethod.Password)
                ) {
                    invalidateCredentials = true
                }
                val host = SshHost(
                    id = editedId ?: UUID.randomUUID().toString(),
                    name = resolvedName,
                    address = address,
                    username = username,
                    port = port,
                    authentication = authentication,
                    system = previous?.system.takeIf { sameTarget },
                    lastConnectedAt = previous?.lastConnectedAt.takeIf { sameTarget },
                    hostKey = previous?.hostKey.takeIf { sameTarget },
                )
                result = McpOpResult.Ok(host.toMcpSshHost())
                if (editedId == null) current + host
                else current.map { if (it.id == editedId) host else it }
            }
            if (invalidateCredentials && editedId != null) {
                sessions.forgetPassword(editedId)
            }
            result ?: unavailable("could not save SSH host")
        }

    override suspend fun deleteHost(hostId: String): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            if (hostStore.storedHostsUnreadable.value) {
                return@withContext unavailable("saved SSH hosts cannot be read")
            }
            var found = false
            hostStore.update { current ->
                if (current.any { it.id == hostId }) {
                    found = true
                    current.filterNot { it.id == hostId }
                } else {
                    current
                }
            }
            if (!found) {
                return@withContext McpOpResult.Failed(McpToolError.NotFound("host $hostId"))
            }
            sessions.records.value.filter { it.hostId == hostId }.forEach { sessions.close(it.id) }
            sessions.forgetPassword(hostId)
            McpOpResult.Ok(Unit)
        }

    override suspend fun listKeys(): McpOpResult<List<McpSshKey>> =
        withContext(Dispatchers.IO) {
            if (keyStore.storedKeysUnreadable.value) {
                return@withContext unavailable("saved SSH keys cannot be read")
            }
            val usedByKey = usedByMap()
            McpOpResult.Ok(keyStore.keys.value.map { it.toMcpSshKey(usedByKey[it.id].orEmpty()) })
        }

    override suspend fun saveKey(draft: McpSshKeyDraft): McpOpResult<McpSshKey> {
        val name = draft.name.trim()
        if (name.isEmpty()) return invalid("name is required")
        if (keyStore.storedKeysUnreadable.value) {
            return unavailable("saved SSH keys cannot be read")
        }

        val existingId = draft.id?.trim()?.takeIf { it.isNotEmpty() }
        if (existingId != null) {
            val existing = keyStore.find(existingId)
                ?: return McpOpResult.Failed(McpToolError.NotFound("key $existingId"))
            keyStore.rename(existing.id, name)
            val updated = keyStore.find(existing.id) ?: existing.copy(name = name)
            return McpOpResult.Ok(updated.toMcpSshKey(usedByMap()[updated.id].orEmpty()))
        }

        val privateKey = draft.privateKey
        if (privateKey != null) {
            return when (val result = keyStore.importKey(name, privateKey.toByteArray(Charsets.UTF_8), draft.passphrase)) {
                is KeyImportResult.Imported -> McpOpResult.Ok(result.key.toMcpSshKey(emptyList()))
                KeyImportResult.WrongPassphrase -> invalid("passphrase is required or incorrect")
                KeyImportResult.UnsupportedCurve -> invalid("unsupported ECDSA curve; only P-384 is supported")
                KeyImportResult.Unsupported -> invalid("unsupported SSH key type")
                KeyImportResult.Unreadable -> invalid("could not read private key")
            }
        }

        val keyType = when (draft.type?.trim()?.lowercase()) {
            null, "", "ed25519" -> SshKeyType.Ed25519
            "ecdsa-p384", "ecdsa" -> SshKeyType.EcdsaP384
            "rsa" -> SshKeyType.Rsa
            else -> return invalid("unsupported SSH key type: ${draft.type}")
        }
        val key = keyStore.generateKey(name, keyType, draft.passphrase)
        return McpOpResult.Ok(key.toMcpSshKey(emptyList()))
    }

    override suspend fun deleteKey(keyId: String): McpOpResult<Unit> =
        withContext(Dispatchers.IO) {
            if (keyStore.storedKeysUnreadable.value) {
                return@withContext unavailable("saved SSH keys cannot be read")
            }
            if (hostStore.storedHostsUnreadable.value) {
                return@withContext unavailable("saved SSH hosts cannot be read")
            }
            if (keyStore.find(keyId) == null) {
                return@withContext McpOpResult.Failed(McpToolError.NotFound("key $keyId"))
            }
            keyStore.delete(keyId)
            hostStore.update { list ->
                list.map {
                    if (it.authentication.keyId == keyId) {
                        it.copy(authentication = it.authentication.copy(keyId = null))
                    } else {
                        it
                    }
                }
            }
            McpOpResult.Ok(Unit)
        }

    private fun usedByMap(): Map<String, List<String>> =
        hostStore.hosts.value
            .filter { it.authentication.method == SshAuthMethod.Key && it.authentication.keyId != null }
            .groupBy({ it.authentication.keyId!! }, { it.id })

    private fun <T> invalid(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    private fun <T> unavailable(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable, detail))

    private fun SshHost.toMcpSshHost() = McpSshHost(
        id = id,
        name = name,
        address = address,
        username = username,
        port = port,
        authMethod = when (authentication.method) {
            SshAuthMethod.Password -> "password"
            SshAuthMethod.Key -> "key"
        },
        keyId = if (authentication.method == SshAuthMethod.Key) authentication.keyId else null,
        systemPrettyName = system?.prettyName,
        lastConnectedAt = lastConnectedAt,
    )

    private fun SshKey.toMcpSshKey(usedBy: List<String>) = McpSshKey(
        id = id,
        name = name,
        type = when (type) {
            SshKeyType.Ed25519 -> "ed25519"
            SshKeyType.EcdsaP384 -> "ecdsa-p384"
            SshKeyType.Rsa -> "rsa"
        },
        origin = when (origin) {
            SshKeyOrigin.Generated -> "generated"
            SshKeyOrigin.Imported -> "imported"
        },
        hasPassphrase = passphrase,
        publicKey = publicKey,
        fingerprint = sha256Fingerprint(blob),
        usedBy = usedBy,
        createdAt = createdAt,
    )

    private fun sha256Fingerprint(blob: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(Base64.getMimeDecoder().decode(blob))
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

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
        /** The ops instance [AppMcpBackend] serves; shares the process-wide host and key stores. */
        fun create(context: Context): AppMcpSshOps {
            val app = context.applicationContext
            return AppMcpSshOps(
                sessions = SshSessions.host(app),
                hostStore = SshHostStore.shared(app),
                keyStore = SshKeyStore.shared(app),
            )
        }
    }
}
