package dev.zerotermux.fullbackup.data

import dev.zerotermux.common.MountPoints
import java.io.IOException
import java.nio.file.Path

/**
 * Decides which swap scratch directories may be deleted. A mount on or under a
 * directory means traversal would cross into another filesystem — `rm -rf` through
 * a live bind mount has destroyed internal storage before — so the directory stays
 * until a later cleanup finds it mount-free. When the mount table cannot be read or
 * trusted, or a path cannot be resolved, nothing under that root is deleted.
 */
internal object SwapScratch {

    /**
     * The roots whose staging, old and control files may be removed, given the
     * `/proc/mounts` text ([mountsText] null when it could not be read). A root is
     * skipped entirely when any mount sits on or under its control directory.
     */
    fun clearable(roots: List<SwapRoot>, mountsText: String?): List<SwapRoot> {
        val mounts = trustedMounts(mountsText) ?: return emptyList()
        return roots.filter { clear(it, mounts) }
    }

    /**
     * The mount points of a table that proves it is `/proc/mounts`: every line parses
     * to an absolute mount point. Null for an unreadable, empty or untrustworthy table —
     * "no mounts found" must never read as permission to delete, because a dropped or
     * malformed line could be hiding the mount that makes deletion unsafe.
     */
    private fun trustedMounts(mountsText: String?): List<String>? {
        val text = mountsText ?: return null
        if (text.isBlank()) return null
        val mounts = MountPoints.parseMountPoints(text)
        val lines = text.lineSequence().count { it.isNotBlank() }
        if (mounts.size != lines || mounts.any { !it.startsWith("/") }) return null
        return mounts
    }

    /**
     * Whether nothing is mounted on or under the root's control directory. The canonical
     * path covers the spelling /proc/mounts resolved to; the `/<package>/full-backup`
     * boundary covers every alias of the data directory, since only the components below
     * the package name are common to all spellings — and it holds at any depth, so no
     * directory is ever listed to find the mounts inside it. A staged symbolic link
     * cannot redirect the check because mount points are only ever compared as strings.
     * False when the control path cannot be canonicalized: an unverifiable tree is kept,
     * never deleted.
     */
    private fun clear(root: SwapRoot, mounts: List<String>): Boolean {
        val control = canonical(root.control) ?: return false
        val pkg = root.live.fileName?.toString() ?: return false
        val alias = "/$pkg/${SwapRoot.CONTROL_NAME}"
        return mounts.none { m ->
            m == control || m.startsWith("$control/") || m.endsWith(alias) || m.contains("$alias/")
        }
    }

    private fun canonical(path: Path): String? = try {
        path.toFile().canonicalPath
    } catch (e: IOException) {
        null
    }
}
