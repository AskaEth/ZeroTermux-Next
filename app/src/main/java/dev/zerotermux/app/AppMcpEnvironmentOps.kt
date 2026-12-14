package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.catalog.data.CatalogRepositories
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.label
import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpSessionRef
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpEnvironmentOps

/**
 * The environment operations MCP exposes, read from and applied to the same
 * [EnvironmentBackend] the home page uses. Operation implementations stay thin here:
 * lifecycle rules belong to the backend so the interface and MCP cannot diverge.
 */
internal class AppMcpEnvironmentOps(
    private val backend: EnvironmentBackend,
    private val distributionName: (Distribution) -> String,
    private val catalogState: () -> CatalogState,
    private val localeTag: String,
) : McpEnvironmentOps {

    override suspend fun list(): McpOpResult<List<McpEnvironment>> {
        val snapshot = backend.snapshot.value
        return McpOpResult.Ok(
            snapshot.environments.map { environment ->
                environment.toMcp(sessionCount = snapshot.terminalsOf(environment.id).size)
            },
        )
    }

    override suspend fun details(id: Long): McpOpResult<McpEnvironmentDetails> {
        val snapshot = backend.snapshot.value
        val environment = snapshot.environments.firstOrNull { it.id == id }
            ?: return notFound(id)
        val sessions = snapshot.terminalsOf(id).map { session ->
            McpSessionRef(
                id = session.id.toString(),
                number = session.number,
                title = session.title,
                runningProgram = session.runningProgram,
            )
        }
        return McpOpResult.Ok(
            McpEnvironmentDetails(
                environment = environment.toMcp(sessionCount = sessions.size),
                declaredRuntimes = environment.declaredRuntimes
                    ?.sortedBy { it.ordinal }
                    ?.map { it.wireName }
                    .orEmpty(),
                osId = environment.osRelease?.id?.ifEmpty { null },
                osPrettyName = null,
                loginShell = backend.loginShell(id),
                availableShells = backend.availableShells(id),
                exportable = environment.runtime.exportable,
                sessions = sessions,
                startedAt = environment.startedAt,
            ),
        )
    }

    override suspend fun catalog(): McpOpResult<List<McpCatalogEntry>> {
        val ready = catalogState() as? CatalogState.Ready
            ?: return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable))
        return McpOpResult.Ok(
            ready.catalog.items
                .filterIsInstance<RootfsItem>()
                .filter { DEVICE_ARCH in it.arch }
                .map { item ->
                    McpCatalogEntry(
                        id = item.id,
                        name = item.name.resolve(localeTag),
                        summary = item.summary.resolve(localeTag),
                        distribution = item.distribution,
                        release = item.release,
                        sizeBytes = item.size,
                        installedSizeBytes = item.installedSize,
                        recommended = item.recommended,
                        origin = when (item.origin) {
                            CatalogOrigin.Official -> "official"
                            CatalogOrigin.Community -> "community"
                        },
                    )
                },
        )
    }

    override suspend fun start(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.start(id)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun stop(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.stop(id)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun repair(id: Long): McpOpResult<Unit> =
        AppMcpUnsupportedOps.environments.repair(id)

    override suspend fun create(spec: McpEnvironmentSpec): McpOpResult<Long> =
        AppMcpUnsupportedOps.environments.create(spec)

    override suspend fun install(id: Long): McpOpResult<Unit> =
        AppMcpUnsupportedOps.environments.install(id)

    override suspend fun cancelInstall(id: Long): McpOpResult<Unit> =
        AppMcpUnsupportedOps.environments.cancelInstall(id)

    override suspend fun edit(id: Long, edit: McpEnvironmentEdit): McpOpResult<Unit> =
        AppMcpUnsupportedOps.environments.edit(id, edit)

    override suspend fun delete(id: Long): McpOpResult<Unit> =
        AppMcpUnsupportedOps.environments.delete(id)

    override suspend fun deleteAll(ids: Set<Long>): McpOpResult<Unit> =
        AppMcpUnsupportedOps.environments.deleteAll(ids)

    override suspend fun clone(id: Long, name: String?): McpOpResult<Long> =
        AppMcpUnsupportedOps.environments.clone(id, name)

    override suspend fun export(id: Long): McpOpResult<McpEnvironmentExport> =
        AppMcpUnsupportedOps.environments.export(id)

    override suspend fun import(source: McpImportSource): McpOpResult<Long> =
        AppMcpUnsupportedOps.environments.import(source)

    private fun environment(id: Long): LinuxEnvironment? =
        backend.snapshot.value.environments.firstOrNull { it.id == id }

    private fun LinuxEnvironment.toMcp(sessionCount: Int): McpEnvironment = McpEnvironment(
        id = id,
        name = customName ?: distributionName(distribution),
        distribution = rootfs?.distribution ?: distribution.wireName,
        runtime = runtime.wireName,
        status = status.wireName,
        storage = storage,
        profileId = profileId,
        rootfsItemId = rootfs?.itemId,
        install = install?.wireName,
        failure = failure?.wireName,
        lastUsedAt = lastUsedAt,
        sessionCount = sessionCount,
    )

    private fun <T> notFound(id: Long): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.NotFound("environment $id"))

    companion object {
        /** The process-wide implementation over the one backend the interface uses. */
        fun create(context: Context): AppMcpEnvironmentOps {
            val app = context.applicationContext
            return AppMcpEnvironmentOps(
                backend = EnvironmentListing.backend(app),
                distributionName = { distribution -> app.getString(distribution.label) },
                catalogState = { CatalogRepositories.repository(app).state.value },
                localeTag = app.resources.configuration.locales[0]?.toLanguageTag() ?: "en",
            )
        }
    }
}

private const val DEVICE_ARCH = "arm64"

private val RuntimeKind.wireName: String
    get() = when (this) {
        RuntimeKind.Avf -> "avf"
        RuntimeKind.PRoot -> "proot"
        RuntimeKind.ChrootNg -> "chroot-ng"
        RuntimeKind.Chroot -> "chroot"
        RuntimeKind.Termux -> "termux"
        RuntimeKind.Plugin -> "plugin"
    }

private val Distribution.wireName: String
    get() = when (this) {
        Distribution.OpenSuse -> "opensuse"
        Distribution.OpenEuler -> "openeuler"
        else -> name.lowercase()
    }

private val EnvironmentStatus.wireName: String get() = name.lowercase()

private val RootfsInstall.wireName: String?
    get() = when (this) {
        RootfsInstall.Idle, RootfsInstall.Installed -> null
        is RootfsInstall.Installing -> "installing"
        is RootfsInstall.Interrupted -> "interrupted"
        is RootfsInstall.Failed -> "failed"
    }

private val EnvironmentFailure.wireName: String
    get() = when (this) {
        is EnvironmentFailure.RuntimeCheck -> "runtime_check"
        EnvironmentFailure.Install.NoNetwork -> "install_no_network"
        EnvironmentFailure.Install.Download -> "install_download"
        EnvironmentFailure.Install.Verify -> "install_verify"
        EnvironmentFailure.Install.Space -> "install_space"
        EnvironmentFailure.Install.Files -> "install_files"
        EnvironmentFailure.PluginUnavailable -> "plugin_unavailable"
        is EnvironmentFailure.PluginScript -> "plugin_script"
        EnvironmentFailure.Storage -> "storage"
        EnvironmentFailure.Delete.Sessions -> "delete_sessions"
        EnvironmentFailure.Delete.Mounts -> "delete_mounts"
        EnvironmentFailure.Delete.Files -> "delete_files"
    }
