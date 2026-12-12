package dev.zerotermux.runtime

/** Architecture of the binaries inside a backup, read from ELF headers; Unknown when unreadable. */
internal enum class ElfArchitecture { Arm64, Arm, X86_64, X86, Unknown }

/**
 * What the original app recorded about itself in xinhao_system.infoJson at the package root.
 * [systemName] is the name it suggested for the environment; [createdAt] is the optional time
 * field as epoch millis.
 */
internal data class LegacySystemInfo(
    val systemName: String,
    val createdAt: Long?,
)

/**
 * A Linux rootfs a backup package carries for its own PRoot launchers, typically unpacked under
 * home/. [pathInArchive] is the rootfs directory in archive
 * path form, e.g. data/data/com.termux/files/home/Debian; the os-release fields are null when
 * the rootfs has no readable os-release file.
 */
internal data class EmbeddedRootfs(
    val pathInArchive: String,
    val id: String?,
    val versionId: String?,
    val prettyName: String?,
    /** True when a PRoot launch script named the rootfs; false when found through os-release. */
    val fromScript: Boolean,
)

/**
 * What the import screen needs to know about a legacy backup package before offering choices:
 * the recorded system name, the embedded rootfs images and the architecture of the Termux
 * binaries (mismatched architectures are refused, doc/runtime.md).
 */
internal data class LegacyBackupInspection(
    /** Default name for the imported Termux environment; null when the info file is unusable. */
    val systemName: String?,
    val embeddedRootfs: List<EmbeddedRootfs>,
    /** The architecture the readable ELFs under usr/bin agree on; Unknown when none or they disagree. */
    val usrBinArchitecture: ElfArchitecture,
)
