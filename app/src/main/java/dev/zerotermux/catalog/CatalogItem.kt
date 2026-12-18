package dev.zerotermux.catalog

import androidx.compose.ui.graphics.vector.ImageVector
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginManifest

/**
 * Where a catalog item comes from (doc/runtime.md, Download site and catalog): the maintainers'
 * own releases, or a package a community member uploaded and the maintainers reviewed.
 */
internal enum class CatalogOrigin { Official, Community }

/** The archive layout a rootfs item downloads as; decides how the app unpacks it. */
internal enum class RootfsFormat {
    /** An original ZeroTermux backup tar; imported through the backup flow. */
    ZerotermuxBackup,

    /** A rootfs tar carrying zerotermux-next.json; imported as a distribution environment. */
    ZerotermuxRootfs,

    /** A plain compressed rootfs tar; the distribution is read from etc/os-release. */
    RootfsTar,
}

/**
 * Per-block checksums of a large download: [chunkSize] bytes per block and one lowercase hex
 * SHA-256 per block, in order. The downloader verifies each block as it completes and the whole
 * file against [CatalogItem.sha256] at the end.
 */
internal data class CatalogChunks(val chunkSize: Long, val sha256: List<String>)

/**
 * One downloadable entry of catalog.json. Plugins and rootfs share the download fields; what
 * differs sits in the subclasses. Produced by catalog/data/CatalogStore.kt; pages receive items
 * as parameters.
 */
internal sealed interface CatalogItem {
    val id: String
    val origin: CatalogOrigin
    val version: String

    /** Path relative to the download site root (no leading slash), or a full https URL. */
    val url: String

    /** SHA-256 of the whole file, lowercase hex. */
    val sha256: String
    val size: Long

    /** Block checksums; present when the file is large enough to need them, else null. */
    val chunks: CatalogChunks?

    /** Community sharer; required for [CatalogOrigin.Community], null for official items. */
    val sharedBy: String?

    /** Community publication time in epoch seconds; null for official items. */
    val publishedAt: Long?

    /** Runtimes the item declares it supports; null when it declares none, meaning all of them. */
    val runtimes: Set<RuntimeKind>?
}

/** A plugin package (.ztplugin) listed in the catalog. */
internal data class PluginItem(
    override val id: String,
    override val origin: CatalogOrigin,
    override val version: String,
    override val url: String,
    override val sha256: String,
    override val size: Long,
    override val chunks: CatalogChunks?,
    override val sharedBy: String?,
    override val publishedAt: Long?,
    override val runtimes: Set<RuntimeKind>?,
    /** The plugin.json the package declares, already validated by the plugin manifest parser. */
    val manifest: PluginManifest,
    /** The maintainers verified the developer's identity; says nothing about safety. */
    val developerVerified: Boolean,
    /** Reported install count, informational only. */
    val installs: Long,
    /** Parsed monochrome SVG icon provided in the catalog entry; null shows the initial. */
    val icon: ImageVector? = null,
) : CatalogItem

/**
 * The Termux bootstrap archive listed in the catalog: a native Termux environment downloads
 * it through the shared downloader instead of reading a bundled copy. It carries only the
 * download fields every item shares — no display text, because no page lists it.
 */
internal data class BootstrapItem(
    override val id: String,
    override val origin: CatalogOrigin,
    override val version: String,
    override val url: String,
    override val sha256: String,
    override val size: Long,
    override val chunks: CatalogChunks?,
    override val sharedBy: String?,
    override val publishedAt: Long?,
    override val runtimes: Set<RuntimeKind>?,
) : CatalogItem

/** A rootfs or backup archive listed in the catalog. */
internal data class RootfsItem(
    override val id: String,
    override val origin: CatalogOrigin,
    override val version: String,
    override val url: String,
    override val sha256: String,
    override val size: Long,
    override val chunks: CatalogChunks?,
    override val sharedBy: String?,
    override val publishedAt: Long?,
    override val runtimes: Set<RuntimeKind>?,
    val name: LocalizedText,
    val summary: LocalizedText,
    /** The Linux distribution the rootfs belongs to, e.g. debian. */
    val distribution: String,
    /** The distribution release, e.g. trixie. */
    val release: String,
    /** Architecture ids the archive supports, e.g. arm64. */
    val arch: List<String>,
    val format: RootfsFormat,
    /** Archive compression, zst, xz, gz, bz2 or none. */
    val compression: String,
    /** Size of the unpacked rootfs in bytes. */
    val installedSize: Long,
    /** The entry the first-run card recommends; at most one item should carry it. */
    val recommended: Boolean,
) : CatalogItem

/**
 * An app release advertised in the top-level `app` field of catalog.json. Missing or malformed
 * fields make [dev.zerotermux.catalog.data.CatalogStore.parse] treat it as absent rather than
 * rejecting the rest of the catalog.
 */
internal data class AppRelease(
    val versionName: String,
    val versionCode: Long,
    /** Path relative to the download site root (no leading slash), or a full https URL. */
    val url: String,
    val sizeBytes: Long,
    /** SHA-256 of the APK file, lowercase hex. */
    val sha256: String,
    /** Publication time in Unix epoch seconds. */
    val publishedAt: Long,
    /** Optional release notes keyed by language tag (`zh`, `en`). */
    val notes: LocalizedText? = null,
)

/**
 * The parsed catalog.json: when it was generated, the items that passed validation, and the
 * entries that did not with the reason each was rejected. A broken signature, broken JSON, a
 * schema other than 1, or a missing or invalid generatedAt fails the whole catalog before
 * this exists.
 */
internal data class Catalog(
    val schema: Int,
    /** Epoch seconds when the catalog was generated; a catalog without it is rejected. */
    val generatedAt: Long,
    val items: List<CatalogItem>,
    val skipped: List<SkippedItem>,
    val app: AppRelease? = null,
)

/** A catalog entry that failed validation; [position] is its slot in the items array. */
internal data class SkippedItem(
    val position: Int,
    /** The id field when it was readable, for correlating with the catalog source. */
    val id: String?,
    val reason: String,
)

/** A catalog read back from the on-device cache, with when it was written. */
internal data class CachedCatalog(
    val catalog: Catalog,
    /** Epoch milliseconds of the cache file's last write, for the "cached at" display. */
    val writtenAt: Long,
)
