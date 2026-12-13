package dev.zerotermux.plugins.entry

import dev.zerotermux.plugins.ScriptFailureKind

/** Where a boot run was when it failed; null on success. */
internal enum class PluginBootPhase {
    /** The target no longer resolved at run time (plugin, target or environment changed). */
    Check,

    /** The environment could not be brought to Running (start failed, export in flight, timeout). */
    StartEnvironment,

    /** The environment ran but the script call itself failed or answered not-ok. */
    RunScript,
}

internal enum class PluginBootOutcome { Succeeded, Failed }

/**
 * The record of one `onBoot` run: which target, where it stopped and why, and how long
 * it took. The data layer's `PluginBoot` mirrors each run on its `results` flow and
 * writes the durable copy into `PluginRunRecords` as a `task.run` record, so boot
 * results sit beside task and action runs in the same on-device history.
 */
internal data class PluginBootResult(
    val target: PluginEntryTarget,
    val outcome: PluginBootOutcome,
    /** Null when [outcome] is [PluginBootOutcome.Succeeded]. */
    val phase: PluginBootPhase? = null,
    /** Why the target stopped resolving, when [phase] is [PluginBootPhase.Check]. */
    val reason: PluginEntryInvalidReason? = null,
    /** The script protocol's failure kind, when the script call itself failed. */
    val failureKind: ScriptFailureKind? = null,
    /** The script's declared error text; never raw engine stderr. */
    val message: String? = null,
    val startedAt: Long,
    val durationMs: Long,
)
