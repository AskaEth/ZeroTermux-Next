package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.canReadSharedStorage
import dev.zerotermux.environment.sharedStorageNeedsGrant
import dev.zerotermux.environment.data.RuntimeProfileStore
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.data.deleteRuntimeProfile
import dev.zerotermux.environment.defaultProfileId
import dev.zerotermux.environment.isValidBindGuest
import dev.zerotermux.environment.parseDnsServers
import dev.zerotermux.mcp.McpDirectoryBind
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpRuntime
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpProfileOps

/**
 * The app's [McpProfileOps]: lists and saves runtime profiles over the process-wide
 * [RuntimeProfileStore] the profile editor and launch pipeline share, so changes take
 * effect for both the UI and subsequent environment launches.
 *
 * Validation mirrors the profile editor: only rootfs runtimes (`proot`, `chroot-ng`,
 * `chroot`) own profiles, custom profiles require a non-blank name, bind targets must be
 * valid absolute guest paths other than `/`, DNS entries must be IP literals, and memory
 * / CPU limits must stay within the ranges the launch layer accepts.
 */
internal class AppMcpProfileOps(
    private val store: RuntimeProfileStore,
    private val forgetProfile: (String) -> Unit = {},
    /** Whether the app may read the phone's shared storage now ("All files access"). */
    private val storageGranted: () -> Boolean = { true },
) : McpProfileOps {

    override suspend fun list(): McpOpResult<List<McpRuntimeProfile>> =
        McpOpResult.Ok(store.profiles.value.map { it.toMcp() })

    override suspend fun save(profile: McpRuntimeProfile): McpOpResult<McpRuntimeProfile> {
        if (store.storedProfilesUnreadable.value) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Io, "stored runtime profiles are unreadable"),
            )
        }
        val runtime = ROOTFS_RUNTIMES.firstOrNull { it.toMcpRuntime().wireName == profile.runtime }
            ?: return invalid("profiles are only supported for rootfs runtimes")

        val resolvedId = profile.id.trim().ifEmpty { store.newId() }
        val isBuiltIn = resolvedId == defaultProfileId(runtime)
        if (!isBuiltIn && ROOTFS_RUNTIMES.any { defaultProfileId(it) == resolvedId }) {
            return invalid("default profile id does not match runtime ${profile.runtime}")
        }
        val existing = store.profiles.value.firstOrNull { it.id == resolvedId }
        if (existing != null && existing.runtime != runtime) {
            return invalid("profile runtime cannot be changed")
        }

        val resolvedName = if (isBuiltIn) {
            null
        } else {
            profile.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: return invalid("custom profiles require a non-blank name")
        }

        val binds = ArrayList<DirectoryBind>(profile.binds.size)
        for (bind in profile.binds) {
            val host = bind.host.trim()
            val guest = bind.guest.trim()
            if (host.isEmpty()) return invalid("bind host path must not be blank")
            if (!isValidBindGuest(guest)) return invalid("bind guest path is invalid: $guest")
            binds += DirectoryBind(host = host, guest = guest, readOnly = bind.readOnly)
        }

        val dns = ArrayList<String>(profile.dns.size)
        for (entry in profile.dns) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty() || trimmed.any(Char::isWhitespace) || ',' in trimmed ||
                parseDnsServers(trimmed)?.size != 1
            ) {
                return invalid("invalid DNS server address: $entry")
            }
            dns += trimmed
        }

        val memoryLimitMb = profile.memoryLimitMb
        if (memoryLimitMb != null && memoryLimitMb <= 0) {
            return invalid("memoryLimitMb must be positive")
        }

        val cpuLimitPercent = profile.cpuLimitPercent
        if (cpuLimitPercent != null && cpuLimitPercent !in 1..100) {
            return invalid("cpuLimitPercent must be between 1 and 100")
        }

        val saved = RuntimeProfile(
            id = resolvedId,
            runtime = runtime,
            name = resolvedName,
            sharedStorage = profile.sharedStorage,
            binds = binds,
            dns = dns,
            fakeRoot = profile.fakeRoot,
            isolate = profile.isolate,
            memoryLimitMb = memoryLimitMb,
            cpuLimitPercent = cpuLimitPercent,
            hostname = profile.hostname?.trim()?.takeIf { it.isNotEmpty() && profile.isolate },
            readOnlyRoot = profile.readOnlyRoot,
        )
        store.save(saved)
        return McpOpResult.Ok(saved.toMcp())
    }

    override suspend fun delete(profileId: String): McpOpResult<Unit> {
        val id = profileId.trim()
        if (id.isEmpty()) return invalid("profileId is required")
        if (store.storedProfilesUnreadable.value) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Io, "stored runtime profiles are unreadable"),
            )
        }
        if (ROOTFS_RUNTIMES.any { defaultProfileId(it) == id }) {
            return invalid("built-in default profiles cannot be deleted")
        }
        val existing = store.profiles.value.firstOrNull { it.id == id }
            ?: return McpOpResult.Failed(McpToolError.NotFound("profile $id"))
        if (existing.builtIn) {
            return invalid("built-in default profiles cannot be deleted")
        }
        deleteRuntimeProfile(store, forgetProfile, id)
        return McpOpResult.Ok(Unit)
    }

    private fun <T> invalid(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    private fun RuntimeProfile.toMcp() = McpRuntimeProfile(
        id = id,
        runtime = runtime.toMcpRuntime().wireName,
        name = name,
        builtIn = builtIn,
        sharedStorage = sharedStorage,
        binds = binds.map { McpDirectoryBind(host = it.host, guest = it.guest, readOnly = it.readOnly) },
        dns = dns,
        fakeRoot = fakeRoot,
        isolate = isolate,
        memoryLimitMb = memoryLimitMb,
        cpuLimitPercent = cpuLimitPercent,
        hostname = hostname,
        readOnlyRoot = readOnlyRoot,
        sharedStorageReadable = !runtime.sharedStorageNeedsGrant || storageGranted(),
    )

    private fun RuntimeKind.toMcpRuntime(): McpRuntime = when (this) {
        RuntimeKind.Avf -> McpRuntime.Avf
        RuntimeKind.PRoot -> McpRuntime.PRoot
        RuntimeKind.ChrootNg -> McpRuntime.ChrootNg
        RuntimeKind.Chroot -> McpRuntime.Chroot
        RuntimeKind.Termux -> McpRuntime.Termux
        RuntimeKind.Plugin -> McpRuntime.Plugin
    }

    companion object {
        fun create(context: Context): AppMcpProfileOps {
            val app = context.applicationContext
            return AppMcpProfileOps(
                store = RuntimeProfiles.store(app),
                forgetProfile = EnvironmentListing.backend(app)::forgetProfile,
                storageGranted = { canReadSharedStorage(app) },
            )
        }
    }
}
