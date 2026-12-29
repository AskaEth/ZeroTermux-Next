package dev.zerotermux.environment.data

import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.TERMUX_FILES_ENTRY_PREFIX
import dev.zerotermux.environment.distributionOfId
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.EmbeddedRootfs
import dev.zerotermux.runtime.data.TERMUX_HOME_ENTRY
import dev.zerotermux.runtime.data.TERMUX_INFO_JSON_ENTRY
import dev.zerotermux.runtime.data.TERMUX_USR_ENTRY
import dev.zerotermux.runtime.data.agreedElfArchitecture
import dev.zerotermux.runtime.data.elfArchitecture
import dev.zerotermux.runtime.data.inspectBackup
import dev.zerotermux.runtime.data.parseOsRelease
import dev.zerotermux.runtime.data.parseSystemInfo
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants

/**
 * Splits an original ZeroTermux backup tar into independent candidate archives (one per embedded
 * Linux distribution plus one for the remaining Termux usr/home tree) without modifying the
 * source file or buffering full payloads in memory.
 */
internal object LegacyMigration {

    private const val MAX_INFO_BYTES = 64 * 1024
    private const val MAX_OS_RELEASE_BYTES = 64 * 1024
    private const val MAX_SCRIPT_BYTES = 256 * 1024
    private const val MAX_ELF_SAMPLES = 8000
    private const val MAX_TERMUX_ELF_SAMPLES = 256
    private const val ELF_SAMPLE_BYTES = 64
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val PROOT_DISTRO_ROOTFS_PREFIX =
        "$TERMUX_USR_ENTRY/var/lib/proot-distro/installed-rootfs/"
    private const val PROOT_DISTRO_CONTAINERS_PREFIX =
        "$TERMUX_USR_ENTRY/var/lib/proot-distro/containers/"
    private const val HOME_DIR_PREFIX = "$TERMUX_HOME_ENTRY/"
    private val ROOTFS_ENTRY_MARKERS = listOf(
        "bin/sh",
        "bin/bash",
        "bin/busybox",
        "bin/dash",
        "bin/ash",
        "usr/bin/sh",
        "usr/bin/bash",
        "usr/bin/busybox",
        "usr/bin/dash",
        "usr/bin/env",
    )

    private class HardlinkRecord(
        val actualPath: String,
        val actualTarget: String,
    )

    private class DistroCandidate(
        val virtualPath: String,
        val actualPath: String,
        val name: String?,
        val distribution: Distribution,
        val distributionId: String,
        val release: String,
        var installedSize: Long = 0L,
    )

    private enum class LayoutPrefix(val actualPrefix: String) {
        CANONICAL(TERMUX_FILES_ENTRY_PREFIX),
        FILES("files/"),
        BARE(""),
    }

    /**
     * Scans [archive] once to discover all embedded distributions and the Termux tree, validates
     * path and hardlink safety within [limits], and streams each independent tree into its own
     * `.tar` file inside [outputDir]. Returns one [ProbedBackup] per produced package, each with
     * per-package ELF architecture verification. Any failure or cancellation deletes all files
     * created in [outputDir] before rethrowing.
     */
    suspend fun split(
        archive: File,
        outputDir: File,
        deviceArch: ElfArchitecture,
        limits: BackupProbe.ProbeLimits = BackupProbe.ProbeLimits(),
    ): List<ProbedBackup> = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val createdFiles = mutableListOf<File>()
        var succeeded = false
        try {
            if (!archive.isFile) {
                throw IOException("Backup archive does not exist: ${archive.path}")
            }
            if (!outputDir.exists() && !outputDir.mkdirs()) {
                throw IOException("Cannot create output directory: ${outputDir.path}")
            }

            val compression = BackupProbe.detectCompression(archive)
            val scan = scanArchive(archive, compression, limits) { context.ensureActive() }
            val layout = detectLayout(scan.actualNames)

            val virtualNames = if (layout == LayoutPrefix.CANONICAL) {
                scan.actualNames.toList()
            } else {
                scan.actualNames.map { toVirtualPath(it, layout) }
            }
            val virtualNameSet = if (layout == LayoutPrefix.CANONICAL) {
                scan.actualNames
            } else {
                virtualNames.toHashSet()
            }
            val virtualTexts = if (layout == LayoutPrefix.CANONICAL) {
                scan.actualTexts
            } else {
                scan.actualTexts.mapKeys { (actual, _) -> toVirtualPath(actual, layout) }
            }
            val virtualElfHeaders = if (layout == LayoutPrefix.CANONICAL) {
                scan.actualElfHeaders
            } else {
                scan.actualElfHeaders.mapKeys { (actual, _) -> toVirtualPath(actual, layout) }
            }

            val legacy = inspectBackup(
                virtualNames,
                { virtualTexts[it] },
                { virtualElfHeaders[it] },
            ) ?: throw IllegalArgumentException("Archive does not contain a ZeroTermux backup")

            val systemInfo = virtualTexts[TERMUX_INFO_JSON_ENTRY]?.let(::parseSystemInfo)
            val distros = collectDistros(
                legacy.embeddedRootfs,
                virtualNames,
                virtualNameSet,
                virtualTexts,
                layout,
            )
            if (distros.size > limits.maxOsReleases) {
                throw IllegalArgumentException(
                    "Too many embedded distributions (${distros.size} > ${limits.maxOsReleases})",
                )
            }

            validateHardlinks(scan.hardlinks, scan.actualNames, layout, distros)

            val hasRemainingTermuxUsr = virtualNames.any { name ->
                (name == TERMUX_USR_ENTRY || name.startsWith("$TERMUX_USR_ENTRY/")) &&
                    !belongsToAnyDistro(name, distros)
            }
            if (distros.isEmpty() && !hasRemainingTermuxUsr) {
                throw IllegalArgumentException("Archive contains no importable Termux or Linux tree")
            }

            val distroFiles = distros.mapIndexed { index, _ ->
                File(outputDir, "distro-${index + 1}.tar").also { createdFiles += it }
            }
            val termuxFile = if (hasRemainingTermuxUsr) {
                File(outputDir, "termux.tar").also { createdFiles += it }
            } else {
                null
            }

            streamSplit(
                archive = archive,
                compression = compression,
                layout = layout,
                distros = distros,
                distroFiles = distroFiles,
                termuxFile = termuxFile,
                checkActive = { context.ensureActive() },
            )

            val results = mutableListOf<ProbedBackup>()
            distros.forEachIndexed { index, distro ->
                val outFile = distroFiles[index]
                val pkgArch = distroElfArchitecture(virtualElfHeaders, distro.virtualPath)
                val inspection = archOrRefuse(pkgArch, deviceArch) {
                    BackupInspection.Distro(
                        name = distro.name,
                        distribution = distro.distribution,
                        distributionId = distro.distributionId,
                        release = distro.release,
                        runtime = null,
                        format = "zerotermux-backup",
                        compression = "none",
                        entryPrefix = distro.actualPath,
                        installedSize = distro.installedSize,
                        termuxOffered = false,
                        createdAt = systemInfo?.createdAt,
                    )
                }
                results += ProbedBackup(
                    inspection = inspection,
                    file = outFile,
                    displayName = distro.name ?: outFile.name,
                )
            }

            if (termuxFile != null) {
                val termuxArch = termuxElfArchitecture(virtualElfHeaders, distros)
                val termuxInspection = archOrRefuse(termuxArch, deviceArch) {
                    BackupInspection.TermuxEnv(
                        name = legacy.systemName,
                        createdAt = systemInfo?.createdAt,
                        entryPrefix = layout.actualPrefix,
                    )
                }
                results += ProbedBackup(
                    inspection = termuxInspection,
                    file = termuxFile,
                    displayName = legacy.systemName?.takeIf { it.isNotBlank() } ?: termuxFile.name,
                )
            }

            succeeded = true
            results
        } catch (e: CancellationException) {
            throw e
        } finally {
            if (!succeeded) {
                createdFiles.forEach { it.delete() }
            }
        }
    }

    private class ScanResult {
        val actualNames = LinkedHashSet<String>()
        val actualTexts = HashMap<String, String>()
        val actualElfHeaders = HashMap<String, ByteArray>()
        val hardlinks = mutableListOf<HardlinkRecord>()
    }

    private fun scanArchive(
        archive: File,
        compression: String,
        limits: BackupProbe.ProbeLimits,
        checkActive: () -> Unit,
    ): ScanResult {
        val tar = openTar(archive, compression)
        val result = ScanResult()
        val scratch = ByteArray(8192)
        var entries = 0
        var osReleases = 0
        var scripts = 0
        var termuxElfCount = 0
        var otherElfCount = 0

        fun putText(key: String, text: String?) {
            text ?: return
            if (key !in result.actualTexts && result.actualTexts.size >= limits.maxTexts) {
                throw IllegalArgumentException("Archive exceeds maximum cached text limit (${limits.maxTexts})")
            }
            result.actualTexts[key] = text
        }

        try {
            var entry = tar.nextEntry
            while (entry != null) {
                checkActive()
                if (++entries > limits.maxEntries) {
                    throw IllegalArgumentException("Archive exceeds maximum entry limit (${limits.maxEntries})")
                }
                val rawName = entry.name ?: throw IOException("Tar entry is missing a name")
                val normalized = normalizeSafePath(rawName)
                if (normalized.isEmpty()) {
                    if (entry.size > 0) skipExact(tar, entry.size, rawName, scratch, checkActive)
                    entry = tar.nextEntry
                    continue
                }
                if (entry.size < 0) {
                    throw IOException("Invalid negative entry size for $rawName")
                }
                result.actualNames += normalized
                when {
                    entry.isDirectory -> Unit
                    entry.isSymbolicLink -> {
                        val linkTarget = entry.linkName
                        if (linkTarget.isNullOrBlank() || '\u0000' in linkTarget) {
                            throw IllegalArgumentException("Invalid symlink target for $rawName")
                        }
                        if (entry.size > 0) skipExact(tar, entry.size, rawName, scratch, checkActive)
                    }
                    entry.isLink -> {
                        val linkTarget = entry.linkName
                            ?: throw IllegalArgumentException("Hardlink missing target: $rawName")
                        val normalizedTarget = normalizeSafePath(linkTarget)
                        if (normalizedTarget.isEmpty()) {
                            throw IllegalArgumentException("Invalid hardlink target for $rawName")
                        }
                        result.hardlinks += HardlinkRecord(normalized, normalizedTarget)
                        if (entry.size > 0) skipExact(tar, entry.size, rawName, scratch, checkActive)
                    }
                    entry.isCharacterDevice() || entry.isBlockDevice() || entry.isFIFO() -> {
                        if (entry.size > 0) skipExact(tar, entry.size, rawName, scratch, checkActive)
                    }
                    isInfoJsonCandidate(normalized) ->
                        putText(
                            normalized,
                            readBoundedText(tar, entry.size, MAX_INFO_BYTES, rawName, scratch, checkActive),
                        )
                    isOsReleaseCandidate(normalized) -> {
                        if (++osReleases > limits.maxOsReleases) {
                            throw IllegalArgumentException(
                                "Archive exceeds maximum os-release limit (${limits.maxOsReleases})",
                            )
                        }
                        putText(
                            normalized,
                            readBoundedText(tar, entry.size, MAX_OS_RELEASE_BYTES, rawName, scratch, checkActive),
                        )
                    }
                    isLauncherScriptCandidate(normalized) -> {
                        if (++scripts > limits.maxScripts) {
                            throw IllegalArgumentException(
                                "Archive exceeds maximum launcher script limit (${limits.maxScripts})",
                            )
                        }
                        putText(
                            normalized,
                            readBoundedText(tar, entry.size, MAX_SCRIPT_BYTES, rawName, scratch, checkActive),
                        )
                    }
                    isTermuxUsrBinCandidate(normalized) && termuxElfCount < MAX_TERMUX_ELF_SAMPLES -> {
                        termuxElfCount++
                        result.actualElfHeaders[normalized] =
                            readLeadingBytes(tar, entry.size, ELF_SAMPLE_BYTES, rawName, scratch, checkActive)
                    }
                    isElfCandidate(normalized) && otherElfCount < MAX_ELF_SAMPLES -> {
                        otherElfCount++
                        result.actualElfHeaders[normalized] =
                            readLeadingBytes(tar, entry.size, ELF_SAMPLE_BYTES, rawName, scratch, checkActive)
                    }
                    else -> if (entry.size > 0) skipExact(tar, entry.size, rawName, scratch, checkActive)
                }
                entry = tar.nextEntry
            }
            return result
        } finally {
            try {
                tar.close()
            } catch (_: IOException) {
                // Closing input after scan should not mask an earlier scan failure.
            }
        }
    }

    private fun detectLayout(names: Set<String>): LayoutPrefix {
        val hasCanonical = names.any {
            it == TERMUX_USR_ENTRY || it.startsWith("$TERMUX_USR_ENTRY/") ||
                it == TERMUX_HOME_ENTRY || it.startsWith("$TERMUX_HOME_ENTRY/")
        }
        if (hasCanonical) return LayoutPrefix.CANONICAL

        val hasFiles = names.any {
            it == "files/usr" || it.startsWith("files/usr/") ||
                it == "files/home" || it.startsWith("files/home/")
        }
        if (hasFiles) return LayoutPrefix.FILES

        val hasBareUsr = names.any { it == "usr" || it.startsWith("usr/") }
        val hasBareHome = names.any { it == "home" || it.startsWith("home/") }
        val hasRootfsMarkers = names.any {
            it == "rootfs" || it.startsWith("rootfs/") ||
                it == "etc" || it.startsWith("etc/") ||
                it == "bin" || it.startsWith("bin/")
        }
        if ((hasBareUsr || hasBareHome) && !hasRootfsMarkers) {
            return LayoutPrefix.BARE
        }
        throw IllegalArgumentException("Archive is not a recognized ZeroTermux backup layout")
    }

    private fun toVirtualPath(actualPath: String, layout: LayoutPrefix): String = when (layout) {
        LayoutPrefix.CANONICAL -> actualPath
        LayoutPrefix.FILES -> {
            if (actualPath.startsWith("files/")) {
                TERMUX_FILES_ENTRY_PREFIX + actualPath.removePrefix("files/")
            } else {
                actualPath
            }
        }
        LayoutPrefix.BARE -> {
            if (actualPath == "usr" || actualPath.startsWith("usr/") ||
                actualPath == "home" || actualPath.startsWith("home/") ||
                actualPath == "xinhao_system.infoJson"
            ) {
                TERMUX_FILES_ENTRY_PREFIX + actualPath
            } else {
                actualPath
            }
        }
    }

    private fun toActualPath(virtualPath: String, layout: LayoutPrefix): String = when (layout) {
        LayoutPrefix.CANONICAL -> virtualPath
        LayoutPrefix.FILES -> "files/" + virtualPath.removePrefix(TERMUX_FILES_ENTRY_PREFIX)
        LayoutPrefix.BARE -> virtualPath.removePrefix(TERMUX_FILES_ENTRY_PREFIX)
    }

    private fun collectDistros(
        embeddedFromLegacy: List<EmbeddedRootfs>,
        virtualNames: List<String>,
        virtualNameSet: Set<String>,
        virtualTexts: Map<String, String>,
        layout: LayoutPrefix,
    ): List<DistroCandidate> {
        val byVirtualPath = LinkedHashMap<String, DistroCandidate>()

        for (embedded in embeddedFromLegacy) {
            val id = embedded.id.orEmpty()
            val name = embedded.prettyName ?: embedded.id
                ?: embedded.pathInArchive.substringAfterLast('/')
            byVirtualPath.putIfAbsent(
                embedded.pathInArchive,
                DistroCandidate(
                    virtualPath = embedded.pathInArchive,
                    actualPath = toActualPath(embedded.pathInArchive, layout),
                    name = name,
                    distribution = distributionOfId(embedded.id) ?: Distribution.Other,
                    distributionId = id,
                    release = embedded.versionId.orEmpty(),
                ),
            )
        }

        val seenSupplementalRoots = HashSet<String>()

        fun addSupplementalDistro(
            root: String,
            defaultName: String,
            requireEntryMarker: Boolean,
        ) {
            if (!seenSupplementalRoots.add(root) || root in byVirtualPath) return
            if ("$root/etc/os-release" !in virtualNameSet &&
                "$root/usr/lib/os-release" !in virtualNameSet
            ) {
                return
            }
            if (requireEntryMarker && ROOTFS_ENTRY_MARKERS.none { "$root/$it" in virtualNameSet }) {
                return
            }
            val fields = readOsReleaseForRoot(root, virtualTexts)
            val id = fields?.id.orEmpty()
            val pretty = fields?.prettyName ?: fields?.id ?: defaultName
            byVirtualPath[root] = DistroCandidate(
                virtualPath = root,
                actualPath = toActualPath(root, layout),
                name = pretty,
                distribution = distributionOfId(fields?.id) ?: Distribution.Other,
                distributionId = id,
                release = fields?.versionId.orEmpty(),
            )
        }

        // Single pass over virtualNames to detect proot-distro (installed-rootfs & containers/*/rootfs)
        // and legacy home/<subdir>/<distro>-fs rootfs trees without rescanning the full entry list.
        for (name in virtualNames) {
            when {
                name.startsWith(PROOT_DISTRO_ROOTFS_PREFIX) -> {
                    val rest = name.removePrefix(PROOT_DISTRO_ROOTFS_PREFIX)
                    val alias = rest.substringBefore('/')
                    if (alias.isEmpty() || alias == rest) continue
                    addSupplementalDistro(
                        root = "$PROOT_DISTRO_ROOTFS_PREFIX$alias",
                        defaultName = alias,
                        requireEntryMarker = false,
                    )
                }
                name.startsWith(PROOT_DISTRO_CONTAINERS_PREFIX) -> {
                    val rest = name.removePrefix(PROOT_DISTRO_CONTAINERS_PREFIX)
                    val slash = rest.indexOf('/')
                    if (slash <= 0 || !rest.startsWith("rootfs/", startIndex = slash + 1)) continue
                    val alias = rest.substring(0, slash)
                    addSupplementalDistro(
                        root = "$PROOT_DISTRO_CONTAINERS_PREFIX$alias/rootfs",
                        defaultName = alias,
                        requireEntryMarker = true,
                    )
                }
                name.startsWith(HOME_DIR_PREFIX) -> {
                    val rest = name.removePrefix(HOME_DIR_PREFIX)
                    val firstSlash = rest.indexOf('/')
                    if (firstSlash <= 0) continue
                    val secondSlash = rest.indexOf('/', firstSlash + 1)
                    if (secondSlash <= firstSlash + 1) continue
                    val fsDir = rest.substring(firstSlash + 1, secondSlash)
                    if (!fsDir.endsWith("-fs") || fsDir.length <= 3) continue
                    addSupplementalDistro(
                        root = "$HOME_DIR_PREFIX${rest.substring(0, secondSlash)}",
                        defaultName = fsDir,
                        requireEntryMarker = true,
                    )
                }
            }
        }

        // Enforce non-nesting: sort shallowest-first and drop any path inside an already kept root.
        val nonNested = mutableListOf<DistroCandidate>()
        for (candidate in byVirtualPath.values.sortedBy { it.virtualPath.length }) {
            val nested = nonNested.any { existing ->
                candidate.virtualPath == existing.virtualPath ||
                    candidate.virtualPath.startsWith("${existing.virtualPath}/")
            }
            if (!nested) {
                nonNested += candidate
            }
        }
        return nonNested
    }

    private fun readOsReleaseForRoot(
        virtualRoot: String,
        virtualTexts: Map<String, String>,
    ) = listOf("etc/os-release", "usr/lib/os-release").firstNotNullOfOrNull { rel ->
        val text = virtualTexts["$virtualRoot/$rel"] ?: return@firstNotNullOfOrNull null
        parseOsRelease(text).takeIf {
            it.id != null || it.versionId != null || it.prettyName != null
        }
    }

    private fun belongsToAnyDistro(virtualPath: String, distros: List<DistroCandidate>): Boolean =
        distros.any { d ->
            virtualPath == d.virtualPath || virtualPath.startsWith("${d.virtualPath}/")
        }

    /**
     * Assigns each virtual path to its exclusive output bucket: >= 0 for a distro index,
     * -1 for the Termux remaining tree, or null if outside all importable trees.
     */
    private fun assignBucket(virtualPath: String, distros: List<DistroCandidate>): Int? {
        distros.forEachIndexed { index, distro ->
            if (virtualPath == distro.virtualPath || virtualPath.startsWith("${distro.virtualPath}/")) {
                return index
            }
        }
        val inTermux = virtualPath == TERMUX_USR_ENTRY ||
            virtualPath.startsWith("$TERMUX_USR_ENTRY/") ||
            virtualPath == TERMUX_HOME_ENTRY ||
            virtualPath.startsWith("$TERMUX_HOME_ENTRY/") ||
            virtualPath == TERMUX_INFO_JSON_ENTRY
        return if (inTermux) -1 else null
    }

    private fun validateHardlinks(
        hardlinks: List<HardlinkRecord>,
        actualNameSet: Set<String>,
        layout: LayoutPrefix,
        distros: List<DistroCandidate>,
    ) {
        for (link in hardlinks) {
            if (link.actualTarget !in actualNameSet) {
                throw IllegalArgumentException(
                    "Hardlink target missing in archive: ${link.actualPath} -> ${link.actualTarget}",
                )
            }
            val srcBucket = assignBucket(toVirtualPath(link.actualPath, layout), distros)
            val dstBucket = assignBucket(toVirtualPath(link.actualTarget, layout), distros)
            if (srcBucket != null && srcBucket != dstBucket) {
                throw IllegalArgumentException(
                    "Cross-tree hardlink refused: ${link.actualPath} -> ${link.actualTarget}",
                )
            }
        }
    }

    private fun streamSplit(
        archive: File,
        compression: String,
        layout: LayoutPrefix,
        distros: List<DistroCandidate>,
        distroFiles: List<File>,
        termuxFile: File?,
        checkActive: () -> Unit,
    ) {
        val tarIn = openTar(archive, compression)
        val distroStreams = mutableListOf<TarArchiveOutputStream>()
        var termuxStream: TarArchiveOutputStream? = null
        var closedCleanly = false
        try {
            distroFiles.forEach { file -> distroStreams += openTarOutput(file) }
            if (termuxFile != null) {
                termuxStream = openTarOutput(termuxFile)
            }

            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var entry = tarIn.nextEntry
            while (entry != null) {
                checkActive()
                val rawName = entry.name ?: throw IOException("Tar entry is missing a name")
                val normalized = normalizeSafePath(rawName)
                if (normalized.isEmpty()) {
                    if (entry.size > 0) skipExact(tarIn, entry.size, rawName, buffer, checkActive)
                    entry = tarIn.nextEntry
                    continue
                }

                val bucket = assignBucket(toVirtualPath(normalized, layout), distros)
                val targetOut = when {
                    bucket == null -> null
                    bucket >= 0 -> distroStreams[bucket]
                    else -> termuxStream
                }

                if (targetOut == null) {
                    if (entry.size > 0) skipExact(tarIn, entry.size, rawName, buffer, checkActive)
                } else {
                    targetOut.putArchiveEntry(copyTarEntry(entry, normalized))
                    if (!entry.isDirectory && !entry.isSymbolicLink && !entry.isLink &&
                        !entry.isCharacterDevice() && !entry.isBlockDevice() && !entry.isFIFO()
                    ) {
                        transferExact(tarIn, entry.size, rawName, buffer, checkActive) { buf, len ->
                            targetOut.write(buf, 0, len)
                        }
                        if (bucket != null && bucket >= 0) {
                            distros[bucket].installedSize += entry.size
                        }
                    }
                    targetOut.closeArchiveEntry()
                }
                entry = tarIn.nextEntry
            }

            // Finish and close outputs explicitly so flush/close I/O errors are reported.
            distroStreams.forEach { it.finish() }
            termuxStream?.finish()
            val iterator = distroStreams.iterator()
            while (iterator.hasNext()) {
                val stream = iterator.next()
                iterator.remove()
                stream.close()
            }
            val closingTermux = termuxStream
            termuxStream = null
            closingTermux?.close()
            closedCleanly = true
        } finally {
            if (!closedCleanly) {
                distroStreams.forEach { stream ->
                    try {
                        stream.close()
                    } catch (_: IOException) {
                    }
                }
                try {
                    termuxStream?.close()
                } catch (_: IOException) {
                }
            }
            try {
                tarIn.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun openTar(archive: File, compression: String): TarArchiveInputStream =
        BackupProbe.tarStream(archive, compression)
            ?: throw IllegalArgumentException("Unsupported archive compression: $compression")

    private fun openTarOutput(file: File): TarArchiveOutputStream =
        TarArchiveOutputStream(FileOutputStream(file).buffered()).apply {
            setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        }

    private fun copyTarEntry(src: TarArchiveEntry, normalizedName: String): TarArchiveEntry {
        val outName = if (src.isDirectory) "$normalizedName/" else normalizedName
        val flag = when {
            src.isDirectory -> TarConstants.LF_DIR
            src.isSymbolicLink -> TarConstants.LF_SYMLINK
            src.isLink -> TarConstants.LF_LINK
            src.isCharacterDevice() -> TarConstants.LF_CHR
            src.isBlockDevice() -> TarConstants.LF_BLK
            src.isFIFO() -> TarConstants.LF_FIFO
            else -> TarConstants.LF_NORMAL
        }
        return TarArchiveEntry(outName, flag).apply {
            mode = src.mode
            setUserId(src.longUserId)
            setGroupId(src.longGroupId)
            userName = src.userName ?: ""
            groupName = src.groupName ?: ""
            setModTime(src.modTime)
            if (src.isSymbolicLink) {
                linkName = src.linkName
            } else if (src.isLink) {
                linkName = normalizeSafePath(src.linkName)
            }
            if (src.isCharacterDevice() || src.isBlockDevice()) {
                devMajor = src.devMajor
                devMinor = src.devMinor
            }
            if (flag == TarConstants.LF_NORMAL) {
                size = src.size
            }
        }
    }

    private inline fun transferExact(
        input: TarArchiveInputStream,
        size: Long,
        rawName: String,
        buffer: ByteArray,
        checkActive: () -> Unit,
        onChunk: (ByteArray, Int) -> Unit,
    ) {
        var remaining = size
        while (remaining > 0) {
            checkActive()
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read < 0) {
                throw IOException("Truncated tar entry: $rawName")
            }
            onChunk(buffer, read)
            remaining -= read
        }
    }

    private fun skipExact(
        input: TarArchiveInputStream,
        size: Long,
        rawName: String,
        scratch: ByteArray,
        checkActive: () -> Unit,
    ) {
        transferExact(input, size, rawName, scratch, checkActive) { _, _ -> }
    }

    private fun readLeadingBytes(
        input: TarArchiveInputStream,
        size: Long,
        maxLead: Int,
        rawName: String,
        scratch: ByteArray,
        checkActive: () -> Unit,
    ): ByteArray {
        val want = minOf(maxLead.toLong(), size).toInt()
        val sample = ByteArray(want)
        var off = 0
        transferExact(input, want.toLong(), rawName, scratch, checkActive) { buf, len ->
            System.arraycopy(buf, 0, sample, off, len)
            off += len
        }
        if (size > want) {
            skipExact(input, size - want, rawName, scratch, checkActive)
        }
        return sample
    }

    private fun readBoundedText(
        input: TarArchiveInputStream,
        size: Long,
        limit: Int,
        rawName: String,
        scratch: ByteArray,
        checkActive: () -> Unit,
    ): String? {
        if (size <= 0) return null
        if (size > limit) {
            skipExact(input, size, rawName, scratch, checkActive)
            return null
        }
        return String(readLeadingBytes(input, size, limit, rawName, scratch, checkActive), Charsets.UTF_8)
    }

    /**
     * Strips leading `./` and trailing `/`, refusing absolute paths, NUL bytes, and any `.` or
     * `..` or empty segment inside the path.
     */
    private fun normalizeSafePath(raw: String): String {
        if ('\u0000' in raw) {
            throw IllegalArgumentException("Tar entry contains NUL byte")
        }
        var name = raw
        while (name.startsWith("./")) name = name.substring(2)
        if (name.isEmpty() || name == ".") return ""
        if (name.startsWith("/")) {
            throw IllegalArgumentException("Unsafe absolute path in tar: $raw")
        }
        val trimmed = name.trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw IllegalArgumentException("Unsafe path segment in tar: $raw")
        }
        return trimmed
    }

    private fun stripLayoutPrefix(path: String): String = when {
        path.startsWith(TERMUX_FILES_ENTRY_PREFIX) -> path.removePrefix(TERMUX_FILES_ENTRY_PREFIX)
        path.startsWith("files/") -> path.removePrefix("files/")
        else -> path
    }

    private fun isInfoJsonCandidate(path: String): Boolean =
        stripLayoutPrefix(path) == "xinhao_system.infoJson"

    private fun isOsReleaseCandidate(path: String): Boolean {
        if (!path.endsWith("/etc/os-release") && !path.endsWith("/usr/lib/os-release")) {
            return false
        }
        val rel = stripLayoutPrefix(path)
        return rel.startsWith("home/") ||
            rel.startsWith("usr/var/lib/proot-distro/installed-rootfs/") ||
            rel.startsWith("usr/var/lib/proot-distro/containers/")
    }

    private fun isLauncherScriptCandidate(path: String): Boolean {
        val rel = stripLayoutPrefix(path)
        if (!rel.startsWith("home/") || !rel.endsWith(".sh")) return false
        val homeRel = rel.removePrefix("home/")
        val slash = homeRel.lastIndexOf('/')
        return slash < 0 || homeRel.substring(slash + 1).startsWith("start")
    }

    private fun isTermuxUsrBinCandidate(path: String): Boolean {
        val rel = stripLayoutPrefix(path)
        return rel.startsWith("usr/bin/") && '/' !in rel.removePrefix("usr/bin/")
    }

    private fun isElfCandidate(path: String): Boolean {
        val slash = path.lastIndexOf('/')
        if (slash < 0) return false
        val parent = path.substring(0, slash)
        return parent.endsWith("/bin") || parent.endsWith("/sbin") ||
            parent.endsWith("/usr/bin") || parent.endsWith("/usr/sbin") ||
            parent == "bin" || parent == "sbin" || parent == "usr/bin" || parent == "usr/sbin"
    }

    private fun distroElfArchitecture(
        virtualElfHeaders: Map<String, ByteArray>,
        virtualRoot: String,
    ): ElfArchitecture {
        val base = "$virtualRoot/"
        return agreedElfArchitecture(
            virtualElfHeaders.asSequence()
                .filter { (path, _) -> path.startsWith(base) }
                .mapNotNull { (path, header) ->
                    val rest = path.removePrefix(base)
                    val slash = rest.lastIndexOf('/')
                    if (slash < 0) return@mapNotNull null
                    val parent = rest.substring(0, slash)
                    if (parent != "bin" && parent != "sbin" &&
                        parent != "usr/bin" && parent != "usr/sbin"
                    ) {
                        return@mapNotNull null
                    }
                    elfArchitecture(header)
                },
        )
    }

    private fun termuxElfArchitecture(
        virtualElfHeaders: Map<String, ByteArray>,
        distros: List<DistroCandidate>,
    ): ElfArchitecture {
        val usrBinPrefix = "$TERMUX_USR_ENTRY/bin/"
        return agreedElfArchitecture(
            virtualElfHeaders.asSequence()
                .filter { (path, _) ->
                    path.startsWith(usrBinPrefix) &&
                        '/' !in path.removePrefix(usrBinPrefix) &&
                        !path.startsWith(PROOT_DISTRO_ROOTFS_PREFIX) &&
                        !belongsToAnyDistro(path, distros)
                }
                .map { (_, header) -> elfArchitecture(header) },
        )
    }

    private inline fun archOrRefuse(
        packageArch: ElfArchitecture,
        deviceArch: ElfArchitecture,
        build: () -> BackupInspection,
    ): BackupInspection {
        if (packageArch != ElfArchitecture.Unknown &&
            deviceArch != ElfArchitecture.Unknown &&
            packageArch != deviceArch
        ) {
            return BackupInspection.ArchMismatch(packageArch, deviceArch)
        }
        return build()
    }
}
