package dev.zerotermux.files.data

import dev.zerotermux.files.FileEntry

/**
 * One tree a file pane browses and a transfer reads or writes: the phone's storage, an
 * environment's files, an SFTP host. Paths are absolute in the tree's own terms ("/"-separated,
 * no "." or ".." segments); [top] is the highest directory the pane may show.
 *
 * Every operation that walks a tree — [delete], and the copy in `FileTransfers` — treats a
 * symbolic link as the link itself and never follows it, and refuses a mount point or a
 * directory with one under it. Failures throw [dev.zerotermux.files.FileOperationException]
 * with the matching [dev.zerotermux.files.FileFailure]; nothing is retried or swallowed.
 * Calls run off the main thread; implementations switch to their own dispatcher.
 */
internal interface FileSystem {
    /** The highest directory the pane may show: "/sdcard" without root, "/" with it. */
    val top: String

    /** Where the pane opens: the guest home, the sign-in's home over SFTP, "/sdcard". */
    suspend fun start(): String

    /** The entries of [directory], links not followed, sorted by the caller. */
    suspend fun list(directory: String): List<FileEntry>

    /** The entry at [path] itself (a link is reported as a link), or null when nothing is there. */
    suspend fun stat(path: String): FileEntry?

    /**
     * Opaque identity token for the entry at [path] itself (links not followed), such as a
     * device/inode key when the tree exposes one, or null when unavailable.
     */
    suspend fun entryIdentity(path: String): Any? = null

    /** Creates one directory; its parent must exist and [path] must not. */
    suspend fun makeDirectory(path: String)

    /** Renames or moves within this tree; fails with AlreadyExists when [target] exists. */
    suspend fun rename(path: String, target: String)

    /**
     * Removes [path] and everything under it recursively without following links; a mount point at
     * or under [path] fails the whole call before anything is removed. [onRemoved] is called with
     * each removed entry's name for progress. Reserved for explicit user deletion and replacing a
     * destination entry; move source cleanup must use [removeFile] and [removeEmptyDirectory].
     */
    suspend fun delete(path: String, onRemoved: (String) -> Unit = {})

    /**
     * Removes the single non-directory entry (regular file or symbolic link) at [path] without
     * following symbolic links at [path], and without following any symbolic link from
     * [noFollowFrom] downward when [noFollowFrom] is supplied (ancestors above [noFollowFrom] such
     * as `/sdcard` may still be legitimate symlinks). Never deletes directories, special files, or
     * recurses; fails with [dev.zerotermux.files.FileFailure.NotFound] when [path] is missing.
     */
    suspend fun removeFile(path: String, noFollowFrom: String? = null)

    /**
     * Removes the single empty directory at [path] without following symbolic links at [path], and
     * without following any symbolic link from [noFollowFrom] downward when [noFollowFrom] is
     * supplied. Never recurses; fails with [dev.zerotermux.files.FileFailure.NotFound] when [path]
     * is missing, and fails without removing children when [path] is not empty.
     */
    suspend fun removeEmptyDirectory(path: String, noFollowFrom: String? = null)

    /** Creates a symbolic link at [path] whose text is [target], unchanged. */
    suspend fun makeLink(path: String, target: String)

    /** Streams the regular file at [path] to [sink] in chunks; returns the bytes read. */
    suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long

    /**
     * Creates or replaces the regular file at [path] with what [source] writes into the given
     * writer, keeping [executable] as the owner-execute bit where the tree has permission bits.
     * A failed or cancelled write leaves no partial file at [path].
     */
    suspend fun write(path: String, executable: Boolean, source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit)

    /**
     * Whether entries can be created in [directory]. False only where the tree itself fixes the
     * contents (Termux's top, which holds exactly home and usr), so the pane offers no new folder.
     */
    fun canCreateIn(directory: String): Boolean = true

    /** Whether [path] can be renamed, moved or deleted; false for the entries a tree fixes. */
    fun canChange(path: String): Boolean = true

    /** Releases connections and processes the tree holds; the pane calls it when it closes. */
    suspend fun close() {}
}

/** [name] joined under [directory] the way every [FileSystem] spells paths. */
internal fun childPath(directory: String, name: String): String =
    if (directory == "/") "/$name" else "$directory/$name"

/** The parent of an absolute [path]; "/" for top-level entries and for "/" itself. */
internal fun parentPath(path: String): String {
    val cut = path.lastIndexOf('/')
    return if (cut <= 0) "/" else path.substring(0, cut)
}

/** A name a file may carry: not empty, no "/", no NUL, and not "." or "..". */
internal fun isValidFileName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name
