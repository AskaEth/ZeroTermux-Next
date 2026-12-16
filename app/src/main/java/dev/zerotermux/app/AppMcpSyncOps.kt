package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSyncConfiguration
import dev.zerotermux.mcp.McpSyncConfigurePatch
import dev.zerotermux.mcp.McpSyncSettings
import dev.zerotermux.mcp.McpSyncStatus
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpSyncOps
import dev.zerotermux.ssh.SshAuthMethod
import dev.zerotermux.ssh.SshAuthentication
import dev.zerotermux.sync.SYNC_PASSPHRASE_MIN_LENGTH
import dev.zerotermux.sync.SyncConfiguration
import dev.zerotermux.sync.SyncFailure
import dev.zerotermux.sync.SyncMethod
import dev.zerotermux.sync.data.SyncSecrets
import dev.zerotermux.sync.data.SyncService
import dev.zerotermux.sync.syncPassphraseLongEnough
import java.net.URI
import java.net.URISyntaxException

/**
 * The app's [McpSyncOps]: status and the run trigger over the process-wide
 * [SyncService] the settings page shares, so a sync the person starts and one an MCP
 * client starts are the same run on the same engine.
 *
 * [McpSyncStatus.configuration] carries only the non-secret target fields — the WebDAV
 * password, Workers token, key passphrase and SFTP credentials never cross this
 * interface. The outcome, timestamp and skipped-keys flag are the bookkeeping
 * [dev.zerotermux.sync.data.LocalSyncSettings] records when a run finishes, so they keep
 * naming the last finished run while a new one is in flight.
 */
internal class AppMcpSyncOps(
    private val service: SyncService,
) : McpSyncOps {

    override suspend fun status(): McpOpResult<McpSyncStatus> = McpOpResult.Ok(currentStatus())

    override suspend fun syncNow(): McpOpResult<McpSyncStatus> {
        service.syncNowAwait()
        return status()
    }

    override suspend fun settings(): McpOpResult<McpSyncSettings> =
        McpOpResult.Ok(currentSettings())

    override suspend fun configure(patch: McpSyncConfigurePatch): McpOpResult<McpSyncSettings> {
        if (patch.isEmpty) return invalid("nothing to change")

        val settings = service.settings
        val secrets = service.secrets
        val current = settings.configuration.value

        val touchesConfig = patch.method != null || patch.address != null || patch.username != null ||
            patch.directory != null || patch.port != null || patch.authMethod != null || patch.keyIdSet

        val nextConfig = if (touchesConfig) {
            val method = patch.method?.let { word ->
                parseMethod(word) ?: return invalid("unsupported sync method: $word")
            } ?: current?.method ?: return invalid("method is required")

            val prior = current?.takeIf { it.method == method }
            val address = (patch.address ?: prior?.address)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return invalid("address is required")
            addressProblem(method, address)?.let { return invalid(it) }

            when (method) {
                SyncMethod.Sftp -> {
                    val port = patch.port ?: prior?.port ?: DEFAULT_SFTP_PORT
                    if (port !in 1..65535) return invalid("port must be between 1 and 65535")

                    val username = (patch.username ?: prior?.username)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return invalid("username is required for sftp")
                    if (username.any { it.isWhitespace() || it == '@' }) {
                        return invalid("username must not contain whitespace or @")
                    }

                    val directory = (patch.directory ?: prior?.directory)?.trim().orEmpty()
                    val authMethod = patch.authMethod?.let { word ->
                        parseAuthMethod(word) ?: return invalid("unsupported authMethod: $word")
                    } ?: prior?.authentication?.method ?: SshAuthMethod.Password

                    val keyId = if (authMethod == SshAuthMethod.Key) {
                        val candidate = if (patch.keyIdSet) patch.keyId else prior?.authentication?.keyId
                        candidate?.trim()?.takeIf { it.isNotEmpty() }
                            ?: return invalid("keyId is required when authMethod is \"key\"")
                    } else {
                        null
                    }
                    SyncConfiguration(
                        method = method,
                        address = address,
                        username = username,
                        directory = directory,
                        port = port,
                        authentication = SshAuthentication(method = authMethod, keyId = keyId),
                    )
                }

                SyncMethod.Workers -> {
                    val hasToken = if (patch.workersTokenSet) {
                        !patch.workersToken?.trim().isNullOrEmpty()
                    } else {
                        SyncSecrets.WORKERS_TOKEN in secrets.present.value
                    }
                    if (!hasToken) return invalid("workersToken is required for workers")
                    SyncConfiguration(method = method, address = address)
                }

                SyncMethod.WebDav -> {
                    val username = (patch.username ?: prior?.username)?.trim().orEmpty()
                    val directory = (patch.directory ?: prior?.directory)?.trim().orEmpty()
                    SyncConfiguration(
                        method = method,
                        address = address,
                        username = username,
                        directory = directory,
                    )
                }
            }
        } else {
            null
        }

        if (patch.passphraseSet) {
            val passphrase = patch.passphrase.orEmpty()
            if (passphrase.isEmpty()) {
                if (patch.currentPassphrase != null) {
                    return invalid("cannot pass currentPassphrase when clearing passphrase")
                }
            } else {
                if (!syncPassphraseLongEnough(passphrase)) {
                    return invalid("passphrase must be at least $SYNC_PASSPHRASE_MIN_LENGTH characters")
                }
            }
        } else if (patch.currentPassphrase != null) {
            return invalid("passphrase is required when currentPassphrase is provided")
        }

        // All validation passed; apply configuration and seal secrets before checking passphrase.
        nextConfig?.let { settings.save(it) }
        patch.autoSync?.let { settings.setAutoSyncEnabled(it) }
        if (patch.webdavPasswordSet) {
            val password = patch.webdavPassword.orEmpty()
            if (password.isEmpty()) service.clearWebdavPassword() else service.setWebdavPassword(password)
        }
        if (patch.workersTokenSet) {
            val token = patch.workersToken.orEmpty().trim()
            if (token.isEmpty()) service.clearWorkersToken() else service.setWorkersToken(token)
        }

        if (patch.passphraseSet) {
            val passphrase = patch.passphrase.orEmpty()
            if (passphrase.isEmpty()) {
                service.removeSyncPassphrase()
            } else {
                val failure = if (patch.currentPassphrase != null) {
                    service.changeSyncPassphrase(patch.currentPassphrase, passphrase)
                } else {
                    service.setSyncPassphrase(passphrase)
                }
                if (failure != null) {
                    return McpOpResult.Failed(failure.toMcpError())
                }
            }
        }

        return McpOpResult.Ok(currentSettings())
    }

    private fun currentSettings(): McpSyncSettings {
        val settings = service.settings
        val secrets = service.secrets
        val present = secrets.present.value
        val unreadable = secrets.unreadable.value
        val configuration = settings.configuration.value
        return McpSyncSettings(
            configured = configuration != null,
            method = configuration?.method?.wireName(),
            address = configuration?.address,
            username = configuration?.username,
            directory = configuration?.directory,
            port = configuration?.port,
            authMethod = configuration?.authentication?.method?.wireName(),
            keyId = configuration?.authentication?.keyId,
            autoSync = settings.autoSyncEnabled.value,
            keySyncEnabled = settings.keySyncEnabled.value,
            webdavPasswordSet = SyncSecrets.WEB_DAV_PASSWORD in present,
            webdavPasswordUnreadable = SyncSecrets.WEB_DAV_PASSWORD in unreadable,
            workersTokenSet = SyncSecrets.WORKERS_TOKEN in present,
            workersTokenUnreadable = SyncSecrets.WORKERS_TOKEN in unreadable,
        )
    }

    private fun currentStatus(): McpSyncStatus {
        val settings = service.settings
        val configuration = settings.configuration.value
        return McpSyncStatus(
            configured = configuration != null,
            running = service.status.value.running,
            outcome = settings.lastOutcome,
            at = settings.lastSyncAt.takeIf { it > 0 },
            keysSkippedForPassphrase = settings.lastKeysSkippedForPassphrase,
            configuration = configuration?.toMcp(),
        )
    }

    private fun SyncConfiguration.toMcp() = McpSyncConfiguration(
        method = method.wireName(),
        address = address,
        username = username,
        directory = directory,
        port = port,
    )

    private fun SyncMethod.wireName(): String = name.lowercase()

    private fun SshAuthMethod.wireName(): String = when (this) {
        SshAuthMethod.Password -> "password"
        SshAuthMethod.Key -> "key"
    }

    private fun parseMethod(word: String): SyncMethod? = when (word.trim().lowercase()) {
        "webdav" -> SyncMethod.WebDav
        "workers" -> SyncMethod.Workers
        "sftp" -> SyncMethod.Sftp
        else -> null
    }

    private fun parseAuthMethod(word: String): SshAuthMethod? = when (word.trim().lowercase()) {
        "password" -> SshAuthMethod.Password
        "key" -> SshAuthMethod.Key
        else -> null
    }

    private fun addressProblem(method: SyncMethod, address: String): String? {
        if (method == SyncMethod.Sftp) {
            return if (address.any { it.isWhitespace() || it == '/' || it == '@' }) {
                "invalid SFTP host address"
            } else {
                null
            }
        }
        val uri = try {
            URI(address)
        } catch (e: URISyntaxException) {
            return "invalid URL"
        }
        return when {
            !uri.scheme.equals("https", ignoreCase = true) -> "sync URL must use https"
            uri.userInfo != null -> "sync URL must not embed credentials"
            uri.host.isNullOrEmpty() -> "invalid URL"
            else -> null
        }
    }

    private fun SyncFailure.toMcpError(): McpToolError = when (this) {
        SyncFailure.Passphrase ->
            McpToolError.Failed(McpFailReason.NeedsAuth, "passphrase does not match remote keys")
        SyncFailure.Auth, SyncFailure.WorkerBadToken, SyncFailure.WorkerNoToken, SyncFailure.NeedsInput ->
            McpToolError.Failed(McpFailReason.NeedsAuth, "sync authentication failed")
        SyncFailure.SecretUnreadable ->
            McpToolError.Failed(McpFailReason.Unavailable, "saved sync secret cannot be opened")
        SyncFailure.Missing ->
            McpToolError.Failed(McpFailReason.Unavailable, "remote sync keys not found")
        SyncFailure.WorkerNoStorage, SyncFailure.Unsupported ->
            McpToolError.Failed(McpFailReason.Unavailable, "sync destination is unavailable")
        SyncFailure.Network, SyncFailure.Remote, SyncFailure.Format,
        SyncFailure.RemoteChanged, SyncFailure.WriteDenied, SyncFailure.Local ->
            McpToolError.Failed(McpFailReason.Io, "sync passphrase verification failed: ${name.lowercase()}")
    }

    private fun invalid(detail: String): McpOpResult.Failed =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    companion object {
        private const val DEFAULT_SFTP_PORT = 22

        /** The ops instance [AppMcpBackend] serves; the service is the process-wide one. */
        fun create(context: Context): AppMcpSyncOps =
            AppMcpSyncOps(SyncServices.service(context.applicationContext))
    }
}
