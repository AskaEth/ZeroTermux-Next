package dev.zerotermux.plugins.runs

import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.ScriptFailureKind

/**
 * How one recorded plugin script call ended: the script answered successfully, the call
 * failed, the person cancelled it, or it was interrupted by teardown (the app or the
 * environment going away while the script still ran). A script's own `ok: false` answer
 * is [Failed] with a null [PluginRunRecord.failureKind] — the call itself worked, the
 * plugin refused.
 */
internal enum class PluginRunOutcome(val wireName: String) {
    Succeeded("succeeded"),
    Failed("failed"),
    Cancelled("cancelled"),
    Interrupted("interrupted"),
    ;

    companion object {
        /** The outcome a stored [wireName] names, or null for a word this version does not know. */
        fun parse(wireName: String): PluginRunOutcome? =
            entries.firstOrNull { it.wireName == wireName }
    }
}

/**
 * One finished plugin script call kept for on-device debugging (doc/plugins.md, run
 * records): which plugin and contribution was called, in which environment, when it ran
 * and how it ended, plus the tail of the script's standard error. Records live in
 * [dev.zerotermux.plugins.data.PluginRunRecords], capped per plugin; the interface reads
 * them through that store's list and export.
 *
 * [request] and [response] carry the protocol bodies only when the store was built with
 * body recording on — debug builds — and are truncated. Release builds never keep them,
 * so user data cannot leak into a record the user might share.
 */
internal data class PluginRunRecord(
    /** The plugin the script belongs to; also the name of its record file. */
    val pluginId: String,
    /** What the script was asked to do; stored as the [PluginKind] wire name. */
    val kind: PluginKind,
    /**
     * The contributing entry's id — an action, panel, info row, task or runtime
     * contribution; null when the call has none the caller could name.
     */
    val contributionId: String?,
    /** The environment the script ran in, by id. */
    val environmentId: Long,
    /** Epoch milliseconds when the call started. */
    val startedAt: Long,
    /** Wall-clock milliseconds the call took, measured with a monotonic clock. */
    val durationMs: Long,
    val outcome: PluginRunOutcome,
    /**
     * Why a [PluginRunOutcome.Failed] call failed; null for the script's own `ok: false`
     * refusal and for launch failures where no process ever ran.
     */
    val failureKind: ScriptFailureKind? = null,
    /** Process exit status when the call reached one; null when the process was killed or never started. */
    val exitCode: Int? = null,
    /** The script's declared error text or the failure detail, truncated; for people, not logs. */
    val error: String? = null,
    /** The tail of the script's standard error, truncated; empty when it wrote none. */
    val stderrTail: String = "",
    /** The encoded request body, debug builds only, truncated. */
    val request: String? = null,
    /** The response body as text, debug builds only, truncated. */
    val response: String? = null,
)
