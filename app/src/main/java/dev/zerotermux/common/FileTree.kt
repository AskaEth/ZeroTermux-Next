package dev.zerotermux.common

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

/**
 * Runs a best-effort filesystem step and returns [fallback] when the filesystem itself
 * refuses: I/O errors, denied access, a directory stream dying mid-iteration and
 * operations the filesystem does not support. Everything else — bugs and errors —
 * still propagates, because a step that cannot run must not fake success: callers
 * detect what survived through their own checks.
 */
private inline fun <T> fsOrFallback(fallback: T, block: () -> T): T = try {
    block()
} catch (e: IOException) {
    fallback
} catch (e: DirectoryIteratorException) {
    fallback
} catch (e: SecurityException) {
    fallback
} catch (e: UnsupportedOperationException) {
    fallback
}

/**
 * Immediate children of [dir] as [Path]s; empty when the directory cannot be listed.
 * java.io.File#list* hands each dirent name to JNI NewStringUTF, which aborts the whole
 * process on names that are not valid modified UTF-8 — names a Linux guest creates
 * freely. nio directory streams keep the raw bytes, so such trees stay listable; an
 * entry's name only becomes a String (with replacement characters) if a caller asks.
 */
internal fun listDirEntries(dir: Path): List<Path> =
    listChildren(dir) ?: emptyList()

/**
 * Immediate children of [dir], or null when the directory cannot be listed. The public
 * listing and the delete walk share it so both apply the same failure rule.
 */
private fun listChildren(dir: Path): List<Path>? = fsOrFallback(null) {
    Files.newDirectoryStream(dir).use { stream -> stream.toList() }
}

/**
 * Deletes [root] and everything under it without ever following a symbolic link: a link to a
 * directory is removed as a link, so a tree can never delete files outside itself. Every entry
 * is attempted even when some fail; the result reports whether [root] itself is gone, so a
 * caller can keep the record of whatever survived and offer a retry.
 *
 * The walk is iterative: directories wait on a list while files and links are removed as they
 * are found, so neither the call stack nor the open-directory count grows with the tree's
 * depth — a recursive version overflows the stack on trees deeper than a few thousand levels,
 * and holding every ancestor's stream open would hit the fd limit first.
 */
internal fun deleteTree(root: Path): Boolean {
    val dirs = ArrayList<Path>()
    val pending = ArrayDeque<Path>()
    pending.addLast(root)
    while (pending.isNotEmpty()) {
        val path = pending.removeLast()
        if (!isDirectoryNoFollow(path)) {
            deleteEntry(path)
            continue
        }
        makeOwnerWritable(path)
        dirs.add(path)
        // A failed listing leaves the directory's own delete attempt and the root
        // check to report whatever survived.
        val children = listChildren(path)
        if (children != null) {
            for (child in children) {
                if (isDirectoryNoFollow(child)) {
                    pending.addLast(child)
                } else {
                    deleteEntry(child)
                }
            }
        }
    }
    // A directory always enters the list before its descendants, so walking it
    // backwards removes every child before the directory that held it.
    for (dir in dirs.asReversed()) deleteEntry(dir)
    return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
}

private fun isDirectoryNoFollow(path: Path): Boolean =
    // An entry that cannot be inspected counts as a file: the delete still
    // attempts it and the root check reports what survived.
    fsOrFallback(false) { Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) }

private fun deleteEntry(path: Path) {
    // The root check reports what survived; every entry is still attempted.
    fsOrFallback(Unit) { Files.deleteIfExists(path) }
}

/**
 * Adds owner read, write and execute to [dir] when the permission bits lack them, so trees
 * stored without them (a distro's read-only root directory, sealed plugin packages, unpacked
 * rootfs) stay listable, traversable and removable. The change only succeeds for the owner,
 * so entries the process does not own keep their bits and the delete reports the failure
 * honestly instead of skipping it.
 */
private fun makeOwnerWritable(dir: Path) {
    fsOrFallback(Unit) {
        if (POSIX_SUPPORTED) {
            Files.setPosixFilePermissions(
                dir,
                Files.getPosixFilePermissions(dir) + OWNER_DIR_BITS,
            )
        } else {
            dir.toFile().setWritable(true)
            dir.toFile().setReadable(true)
            dir.toFile().setExecutable(true)
        }
    }
}

/**
 * Copies the tree at [source] to [target], which must not exist yet. Symbolic links are
 * copied as links and never followed; files and directories keep their permission bits
 * where the filesystem has them, so a copy through the file picker does not silently
 * lose the executable bit. Directory bits land after the children so a read-only source
 * directory cannot block writing into its copy.
 */
internal fun copyTree(source: Path, target: Path) {
    if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectory(target)
        // Paths keep dirent bytes end to end, so names java.io cannot represent
        // still copy under their real names.
        listDirEntries(source).forEach { copyTree(it, target.resolve(it.fileName)) }
        copyPermissions(source, target)
    } else {
        Files.copy(source, target, LinkOption.NOFOLLOW_LINKS)
        // chmod on a link would hit its target, possibly outside the copied tree.
        if (!Files.isSymbolicLink(source)) copyPermissions(source, target)
    }
}

/** POSIX permission bits only; filesystems without them keep the copy's defaults. */
private fun copyPermissions(source: Path, target: Path) {
    if (!POSIX_SUPPORTED) return
    fsOrFallback(Unit) {
        Files.setPosixFilePermissions(
            target,
            Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS),
        )
    }
}

private val OWNER_DIR_BITS = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
)

private val POSIX_SUPPORTED =
    FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

/**
 * One directory replace inside a set swap: [source] takes [target]'s place while the old
 * tree first steps aside to [aside] — the marker an interrupted replace leaves behind for
 * startup recovery. All three paths must share one filesystem; nothing is copied.
 */
internal class TreeSwap(
    val source: Path,
    val target: Path,
    val aside: Path,
)

/**
 * Replaces every [TreeSwap.target] with its [TreeSwap.source] through renames alone:
 * each existing target first moves to its aside, then every source takes its place, so
 * a failure can still put every old tree back. A failed step rolls the set back and the
 * error propagates — the caller deletes the asides only once it knows the whole set
 * landed, so until then they mark the replace as unfinished for startup recovery.
 * Rollback is best-effort per tree: a tree it cannot restore keeps its aside, and a
 * placed new tree returns to its staging slot so the source's presence still tells
 * recovery the target was never swapped.
 *
 * The aside directories are created before the first move even when no target exists:
 * their presence is what tells recovery a swap started, since a placed new tree and an
 * untouched old one leave the same residue otherwise.
 */
internal fun swapTreesInPlace(swaps: List<TreeSwap>) {
    if (swaps.isEmpty()) return
    val placed = BooleanArray(swaps.size)
    fun rollback() {
        for (i in swaps.indices.reversed()) {
            val swap = swaps[i]
            fsOrFallback(Unit) {
                if (placed[i] && Files.exists(swap.target, LinkOption.NOFOLLOW_LINKS)) {
                    // Hand the placed tree back to its staging slot: the source's
                    // presence is what recovery reads as "never swapped", so a
                    // rolled-back tree must look untouched, not half-placed.
                    if (Files.exists(swap.source, LinkOption.NOFOLLOW_LINKS)) {
                        deleteTree(swap.target)
                    } else {
                        Files.move(swap.target, swap.source, StandardCopyOption.ATOMIC_MOVE)
                    }
                }
                if (Files.exists(swap.aside, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.exists(swap.target, LinkOption.NOFOLLOW_LINKS)
                ) {
                    Files.move(swap.aside, swap.target)
                }
            }
        }
    }
    try {
        swaps.forEach { Files.createDirectories(it.aside.parent) }
        // Every old tree steps aside before any new one lands, so a mid-set failure
        // still has each old tree available to put back.
        swaps.forEach { swap ->
            if (!Files.exists(swap.target, LinkOption.NOFOLLOW_LINKS)) return@forEach
            Files.move(swap.target, swap.aside, StandardCopyOption.ATOMIC_MOVE)
        }
        swaps.forEachIndexed { i, swap ->
            Files.move(swap.source, swap.target, StandardCopyOption.ATOMIC_MOVE)
            placed[i] = true
        }
    } catch (e: Exception) {
        rollback()
        throw e
    }
}
