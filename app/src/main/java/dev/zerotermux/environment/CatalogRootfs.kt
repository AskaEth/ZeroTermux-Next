package dev.zerotermux.environment

/**
 * One rootfs package the "Download a distribution" list offers, with its text already resolved for
 * the current language. [source] is what gets downloaded and unpacked.
 */
internal data class CatalogRootfs(
    val id: String,
    val origin: PackageOrigin,
    val name: String,
    val summary: String,
    /** The person who shared a community package; null for official ones. */
    val sharedBy: String? = null,
    /** Publication time in epoch seconds for community packages; null for official ones. */
    val publishedAt: Long? = null,
    /** Archive size in bytes, for the "download size" line. */
    val sizeBytes: Long,
    /** Unpacked rootfs size in bytes. */
    val installedSizeBytes: Long,
    /** Architecture ids the package declares (catalog names like arm64). */
    val arch: Set<String>,
    /** Runtimes the package declares it supports; null when it declares none, meaning all. */
    val runtimes: Set<RuntimeKind>? = null,
    /** The distribution bucket the icon and accent come from. */
    val distribution: Distribution,
    /** The entry the first-run card recommends; at most one item should carry it. */
    val recommended: Boolean = false,
    /** What the installer downloads. */
    val source: RootfsSource,
)
