package dev.zerotermux.environment

/**
 * Where one environment's clone stands; the multi-select bar renders it and offers cancel
 * while [Running]. The cloner's states are keyed by the SOURCE environment's id — the job
 * belongs to the environment being read, and its result names the new environment.
 */
internal sealed interface CloneJob {
    /**
     * [copiedBytes] counts the uncompressed bytes written into the new environment so far;
     * [totalBytes] is the source's size estimate — the same figure the up-front space check
     * used, so the bar reads as a fraction of the expected total rather than of the stream.
     * [environmentId] is the environment being written, so its row can say so instead of
     * offering actions on files that are not complete yet.
     */
    data class Running(val environmentId: Long, val copiedBytes: Long, val totalBytes: Long) : CloneJob

    data object Done : CloneJob

    /**
     * [reason] is the coarse verdict; [detail] carries the diagnostic text (the unpack
     * member and rule that refused, the packer's stderr head) for logs and reports.
     * [exitCode] is the packer process's status when it produced one.
     */
    data class Failed(
        val reason: Reason,
        val exitCode: Int? = null,
        val detail: String? = null,
    ) : CloneJob

    enum class Reason { Unsupported, Pack, Unpack, Space, Io, Cancelled }
}

/**
 * What one clone attempt produced; the batch result list shows one per selected
 * environment, in selection order. [environmentId] is the new record's id — null when the
 * clone was refused before a record existed. [outcome] is the coarse verdict; [CloneJob]
 * carries the running detail while the clone is in flight.
 */
internal data class EnvironmentClone(
    val sourceId: Long,
    val environmentId: Long?,
    val outcome: Outcome,
) {
    enum class Outcome {
        /** The new environment's files, record and plugin scope are in place. */
        Cloned,

        /** The source still runs; like a running export, it must be fully stopped first. */
        NeedsStop,

        /** The source cannot be packed — the same refusal export reports. */
        Unsupported,

        /** The files partition cannot hold the clone's estimated size. */
        NoSpace,

        /** The pack, unpack or bookkeeping failed; the partial environment was removed. */
        IoFailed,

        /** The person cancelled, or a clone for this environment was already running;
         *  the partial environment was removed. */
        Cancelled,
    }
}
