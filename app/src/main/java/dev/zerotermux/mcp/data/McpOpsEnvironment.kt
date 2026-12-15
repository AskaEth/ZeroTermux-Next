package dev.zerotermux.mcp.data

import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpRuntimeOption

/**
 * The environment-side operations the `environments/` tools call. Implemented in
 * the `app` layer over `environment/data/EnvironmentBackend`, the catalog and the
 * SAF-free backup helpers; every method answers in [McpOpResult] so failures keep
 * the wire error vocabulary.
 *
 * Implementations return unfiltered data: which environments a service may see
 * is the tool layer's permission decision, applied per item through
 * `AccessPermission.allowsTarget`. Object-bound methods ([details], [start], …)
 * still return [McpOpResult.Failed] with `McpToolError.NotFound` for unknown ids —
 * the tool layer checks scope before calling, so an out-of-scope id never reaches
 * here.
 */
internal interface McpEnvironmentOps {
    /** Every environment, running or not, including Termux and plugin runtimes. */
    suspend fun list(): McpOpResult<List<McpEnvironment>>

    /** One environment plus the fields only its detail page shows. */
    suspend fun details(id: Long): McpOpResult<McpEnvironmentDetails>

    /** Downloadable rootfs entries, mapped from the app's catalog repository. */
    suspend fun catalog(): McpOpResult<List<McpCatalogEntry>>

    /** Runtime choices the creation flow can offer on this device, built-in and plugin-provided. */
    suspend fun runtimes(): McpOpResult<List<McpRuntimeOption>>

    suspend fun start(id: Long): McpOpResult<Unit>
    suspend fun stop(id: Long): McpOpResult<Unit>

    /** Re-runs a failed or interrupted install/setup for the environment. */
    suspend fun repair(id: Long): McpOpResult<Unit>

    /** Creates an environment record; returns its id. Install of the rootfs is separate. */
    suspend fun create(spec: McpEnvironmentSpec): McpOpResult<Long>

    /** Starts the environment's pending rootfs download and install. */
    suspend fun install(id: Long): McpOpResult<Unit>
    suspend fun cancelInstall(id: Long): McpOpResult<Unit>

    /** Name, runtime and profile edits; [McpEnvironmentEdit] nulls mean "unchanged". */
    suspend fun edit(id: Long, edit: McpEnvironmentEdit): McpOpResult<Unit>

    suspend fun delete(id: Long): McpOpResult<Unit>
    suspend fun deleteAll(ids: Set<Long>): McpOpResult<Unit>

    /**
     * Duplicates the environment's files and record under a new id. Backed by the
     * clone feature (`r4-env-clone`); until it lands the app implementation may
     * answer [McpOpResult.Failed] with `McpFailReason.Unsupported`.
     */
    suspend fun clone(id: Long, name: String?): McpOpResult<Long>

    /**
     * Packs the environment into a backup file under the app's export staging
     * directory and returns its wire name and size. The HTTP layer serves the
     * file; this interface deliberately does not return a path. [progress]
     * reports packed bytes while the pack runs.
     */
    suspend fun export(id: Long, progress: McpProgressSink?): McpOpResult<McpEnvironmentExport>

    /**
     * Imports a staged backup archive ([McpImportSource.path]); returns the new
     * environment's id. The implementation probes the archive like the SAF
     * import flow and routes distro vs Termux restores accordingly. [progress]
     * reports while the probe scans the archive; the restore itself runs as the
     * environment's install job afterwards.
     */
    suspend fun import(source: McpImportSource, progress: McpProgressSink?): McpOpResult<Long>
}
