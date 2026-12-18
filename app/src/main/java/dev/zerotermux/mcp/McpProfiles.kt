package dev.zerotermux.mcp

/** One directory bind of a runtime profile: a host path mounted into the guest. */
internal data class McpDirectoryBind(
    val host: String,
    val guest: String,
    val readOnly: Boolean,
)

/** One runtime profile as `profiles/list` reports it. */
internal data class McpRuntimeProfile(
    val id: String,
    /** "proot", "chroot-ng", "chroot", "termux" or "plugin". */
    val runtime: String,
    val name: String?,
    /** Built-in default profiles can be edited, but cannot be deleted or renamed. */
    val builtIn: Boolean,
    val sharedStorage: Boolean,
    val binds: List<McpDirectoryBind>,
    val dns: List<String>,
    val fakeRoot: Boolean,
    val isolate: Boolean,
    val memoryLimitMb: Int?,
    val cpuLimitPercent: Int?,
    val hostname: String?,
    val readOnlyRoot: Boolean,
    /**
     * Reported, never saved: false while PRoot or chroot-ng cannot read the phone's storage
     * because "All files access" is not granted. The phone storage switch and binds from
     * storage are then left out of launches, and editors do not offer them.
     */
    val sharedStorageReadable: Boolean = true,
)
