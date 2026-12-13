package dev.zerotermux.environment

/**
 * The catalog entry a Termux environment's bootstrap downloads through, resolved from the
 * verified catalog cache when an install needs it. It is never persisted with the
 * environment: every install re-reads the catalog, so a rotated or dropped entry cannot
 * strand an environment the way a stale record could.
 */
internal data class BootstrapSource(
    /** Path relative to the download site root (no leading slash), or a full https URL. */
    val url: String,
    /** SHA-256 of the whole archive, lowercase hex. */
    val sha256: String,
    /** Archive size in bytes. */
    val size: Long,
    /** Per-block checksums for large files; null when the catalog lists none. */
    val chunkSize: Long?,
    val chunkSha256: List<String>,
)
