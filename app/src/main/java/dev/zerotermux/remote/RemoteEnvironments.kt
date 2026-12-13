package dev.zerotermux.remote

/**
 * The remote view of one environment, shaped for the web page: names are already resolved to
 * display text, enums travel as their stable `name` strings, and [failure] is a coarse kind
 * the page maps to its own wording. The app layer builds these from `LinuxEnvironment`; the
 * remote package never sees the environment model itself.
 */
internal data class RemoteEnvironment(
    val id: Long,
    /** Display name: the custom name when set, otherwise the distribution's label. */
    val name: String,
    /** `LinuxEnvironment.distribution.name`, e.g. "Debian". */
    val distribution: String,
    /** `LinuxEnvironment.runtime.name`, e.g. "PRoot". */
    val runtime: String,
    /** `LinuxEnvironment.status.name`: Running, Stopped, Ready, Starting or Failed. */
    val status: String,
    /** Preformatted storage size, e.g. "12.4 GB". */
    val storage: String,
    /** Epoch millis of the last start; null while not running. */
    val startedAt: Long?,
    /** Epoch millis of the last terminal activity. */
    val lastUsedAt: Long?,
    /** Why the last start or install failed; null while healthy or running. */
    val failure: RemoteFailureKind?,
    /** Where the file install stands; null when the environment has none or it finished. */
    val install: RemoteInstall?,
    /**
     * Whether the environment's files are all on the device — the only state in which
     * sessions can attach a real process. False means Start cannot succeed until the
     * install finishes on the phone.
     */
    val filesReady: Boolean,
)

/** Where an environment's file install stands, mirroring `RootfsInstall` without its phases' weight. */
internal data class RemoteInstall(
    val state: RemoteInstallState,
    /** "download", "unpack" or "setup" while installing or after a failure; else null. */
    val phase: String?,
)

internal enum class RemoteInstallState {
    /** The install is running. */
    Installing,

    /** The last process died mid-install; partial progress resumes on the next launch. */
    Interrupted,

    /** The install failed; it waits for an explicit retry on the phone. */
    Failed,
}

/** The failure kinds a remote environment can report; the app maps `EnvironmentFailure` onto these. */
internal enum class RemoteFailureKind {
    /** A runtime probe refused the start (missing root, unsupported device, and so on). */
    RuntimeCheck,

    InstallNoNetwork,
    InstallDownload,
    InstallVerify,
    InstallSpace,
    InstallFiles,

    /** The plugin providing this environment's runtime is disabled or uninstalled. */
    PluginUnavailable,

    /** A plugin `runtime.*` script call failed. */
    PluginScript,

    /** The app could not write the environment's own state files. */
    Storage,

    DeleteSessions,
    DeleteMounts,
    DeleteFiles,
}

/** The remote view of one terminal session record. */
internal data class RemoteSession(
    val id: Long,
    val environmentId: Long,
    val number: Int,
    val directory: String,
    val title: String?,
    val lastCommand: String?,
    val lastActiveAt: Long,
    /** A foreground program still running in the session, such as an editor or a server. */
    val runningProgram: String?,
    /** The exit status the session's process reported; null while it runs. */
    val exitCode: Int?,
)
