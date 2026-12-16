package dev.zerotermux.mcp

/**
 * The runtime an environment or profile runs on, in the wire form tools and
 * operation interfaces share. The app layer maps these onto
 * `environment.RuntimeKind`; `Plugin` names a plugin-provided runtime and `Avf`
 * stays listed for completeness even though the app no longer offers it.
 */
internal enum class McpRuntime(val wireName: String) {
    Avf("avf"),
    PRoot("proot"),
    ChrootNg("chroot-ng"),
    Chroot("chroot"),
    Termux("termux"),
    Plugin("plugin"),
    ;

    companion object {
        fun parse(value: String): McpRuntime? = entries.firstOrNull { it.wireName == value }
    }
}

/** One environment as `environments/list` reports it. */
internal data class McpEnvironment(
    val id: Long,
    /** The shown name: the custom name when set, else the distribution's label. */
    val name: String,
    /** Distribution id, e.g. "debian"; "termux" for the native environment. */
    val distribution: String,
    val runtime: String,
    /** "running", "stopped", "ready", "starting" or "failed". */
    val status: String,
    /** Formatted size once measured, or null while unknown. */
    val storage: String?,
    val profileId: String?,
    /** The catalog item the environment downloads; null for imported and example ones. */
    val rootfsItemId: String?,
    /** File-install state word while an install runs or waits; null otherwise. */
    val install: String?,
    /** Why the last start or install failed, as a stable kind word; null when healthy. */
    val failure: String?,
    val lastUsedAt: Long?,
    val sessionCount: Int,
)

/** An open terminal session of an environment, as `environments/details` lists it. */
internal data class McpSessionRef(
    val id: String,
    val number: Int,
    val title: String?,
    val runningProgram: String?,
)

/** `environments/details`: the summary plus the fields only the detail page shows. */
internal data class McpEnvironmentDetails(
    val environment: McpEnvironment,
    /** Runtimes the package declared; empty when it declared none (meaning all). */
    val declaredRuntimes: List<String>,
    /** The guest's os-release `ID`; null until read. */
    val osId: String?,
    val osPrettyName: String?,
    /** The shell new sessions start with; null where the runtime offers no choice. */
    val loginShell: String?,
    /** The shells the picker offers; null like [loginShell]. */
    val availableShells: List<String>?,
    /** Whether the app can pack this environment into a backup file. */
    val exportable: Boolean,
    val sessions: List<McpSessionRef>,
    val startedAt: Long?,
)

/** One installable rootfs entry of `environments/catalog`. */
internal data class McpCatalogEntry(
    val id: String,
    val name: String,
    val summary: String,
    val distribution: String,
    val release: String,
    val sizeBytes: Long,
    val installedSizeBytes: Long,
    val recommended: Boolean,
    /** "official" or "community". */
    val origin: String,
)

/** Where `environments/export` left the backup; retrieval is the server layer's concern. */
internal data class McpEnvironmentExport(
    val fileName: String,
    val sizeBytes: Long,
)

/** One runtime choice `environments/runtimes` reports for the creation flow. */
internal data class McpRuntimeOption(
    val runtime: String,
    /** Built-in runtimes only: the device check result in wire form. */
    val support: String? = null,
    val managerName: String? = null,
    /** Plugin runtimes only: `<plugin id>/<runtime id>`. */
    val ref: String? = null,
    val name: String? = null,
    val pluginName: String? = null,
)

/** `environments/create` parameters, already validated by the tool layer. */
internal data class McpEnvironmentSpec(
    /** Distribution id, e.g. "debian"; "termux" creates the native environment. */
    val distribution: String,
    val name: String?,
    val runtime: McpRuntime?,
    val profileId: String?,
    /** Catalog rootfs item to install from; null lets the app pick the default source. */
    val rootfsItemId: String?,
    /** Plugin runtime reference (`<plugin id>/<runtime id>`) when [runtime] is Plugin. */
    val pluginRuntime: String? = null,
)

/** `environments/edit` parameters; null fields stay unchanged. */
internal data class McpEnvironmentEdit(
    val name: String?,
    val runtime: McpRuntime?,
    val profileId: String?,
)

/**
 * `environments/import` source: a backup archive the server layer staged on
 * device storage (an uploaded file's path under the app's files dir). The app
 * implementation probes the archive the same way the SAF import flow does and
 * picks the distro or Termux restore path from the result.
 */
internal data class McpImportSource(val path: String, val name: String? = null)
