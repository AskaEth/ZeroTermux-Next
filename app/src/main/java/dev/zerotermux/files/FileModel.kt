package dev.zerotermux.files

/**
 * Which tree a file pane shows. The left pane is always [Phone]; the right pane is the
 * environment or SSH host the page was opened from. A share is sent to an [Environment] or
 * an [SshHost].
 */
internal sealed interface FileLocation {
    /** The phone's shared storage; with root granted the pane may climb to the device's "/". */
    data object Phone : FileLocation

    /** An environment's own files: the rootfs, or a Termux environment's home and prefix. */
    data class Environment(val environmentId: Long) : FileLocation

    /** A host reached over SFTP on the app's own SSH connection and sign-in flow. */
    data class SshHost(val hostId: String) : FileLocation
}

internal enum class FileKind { Directory, File, Link, Other }

/**
 * One row of a listing. [path] is absolute in the location's own terms: a guest path inside an
 * environment ("/etc/hosts", "/data/data/com.termux/files/home"), a server path over SFTP, a
 * device path on the phone ("/sdcard/Download"). A [FileKind.Link] keeps its [linkTarget] text
 * and whether that target resolves to a directory inside the same tree ([linkToDirectory]), so a
 * tap can open it without the listing ever following it for any write.
 *
 * [mountPoint] marks an entry another filesystem is mounted on (a running chroot environment's
 * /proc, /dev, /sdcard binds). Such an entry can be opened but never copied, moved, renamed or
 * deleted: a walk into it would reach files outside the tree.
 */
internal data class FileEntry(
    val name: String,
    val path: String,
    val kind: FileKind,
    val sizeBytes: Long?,
    val modifiedAt: Long?,
    val linkTarget: String? = null,
    val linkToDirectory: Boolean = false,
    val mountPoint: Boolean = false,
    val executable: Boolean = false,
)

/** Why a file operation did not complete; each kind has its own message in the interface. */
internal enum class FileFailure {
    NotFound,
    AlreadyExists,
    PermissionDenied,
    /** The path is a mount point or a directory with one under it. */
    MountPoint,
    NoSpace,
    /** The name is empty, contains "/", or is "." or "..". */
    InvalidName,
    /** Moving or copying a directory into itself. */
    IntoItself,
    /** The SSH connection dropped or could not be made. */
    Connection,
    /** The environment's files are not on this device (not installed, or removed). */
    Unavailable,
    /** Exporting or cloning holds the environment's tree; writes would land in the archive. */
    Busy,
    Failed,
}

internal class FileOperationException(val failure: FileFailure, message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** What to do when an item being copied or moved already exists at the destination. */
internal enum class ConflictChoice { Replace, Skip }

/**
 * A running copy, move or delete. Byte counts cover regular files only; [totalBytes] and
 * [totalItems] are null until the source walk has finished counting.
 */
internal data class TransferProgress(
    val currentName: String?,
    val doneItems: Int,
    val totalItems: Int?,
    val doneBytes: Long,
    val totalBytes: Long?,
)

/** The end of a transfer: how many top-level items made it, and the first failure if any. */
internal data class TransferResult(
    val completed: Int,
    val skipped: Int,
    val failure: FileFailure?,
    val failedName: String? = null,
)
