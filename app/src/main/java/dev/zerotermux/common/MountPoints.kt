package dev.zerotermux.common

/**
 * `/proc/mounts` parsing and mount-point matching, shared by the launch-side checks
 * (ruri teardown, export planning) and scratch cleanup. Mount points are compared
 * against a canonical absolute [root] both by prefix and by the trailing components
 * every spelling of the app directory shares — `/data/data`, `/data/user/0` and
 * `/data_mirror` all appear in the table for the same tree — so a canonical-prefix
 * compare alone would miss most of it. Octal escapes the kernel writes for space,
 * tab, newline and backslash are resolved before comparing.
 */
internal object MountPoints {

    /**
     * Mount points from /proc/mounts text that are [root] itself or inside it.
     * [root] must be the canonical absolute path: /proc/mounts shows resolved paths,
     * so the caller canonicalizes the path it stored before comparing.
     */
    fun mountsUnder(root: String, mountsText: String): List<String> {
        val matcher = MountMatcher(checkRoot(root), mountAnchor(checkRoot(root))?.let { "/$it" })
        return parseMountPoints(mountsText).filter { matcher.relativePath(it) != null }
    }

    /**
     * Guest-relative display paths ("/" or "/proc", etc.) for every mount in
     * [mountsText] that sits at or under [root], using the same matching as
     * [mountsUnder].
     */
    fun mountRelativePaths(root: String, mountsText: String): Set<String> {
        val matcher = MountMatcher(checkRoot(root), mountAnchor(checkRoot(root))?.let { "/$it" })
        return parseMountPoints(mountsText).mapNotNullTo(LinkedHashSet()) { matcher.relativePath(it) }
    }

    /** Parses `/proc/mounts` lines and returns every unescaped mount point field in file order. */
    fun parseMountPoints(mountsText: String): List<String> =
        mountsText.lineSequence()
            .mapNotNull { line ->
                val fields = line.trim().split(WHITESPACE)
                if (fields.size < 2) null else unescapeMountPoint(fields[1])
            }
            .toList()

    /**
     * The trailing components that identify a path under every spelling
     * /proc/mounts may record it with: mount propagation duplicates entries
     * through the aliases above the package directory, and only the tail below
     * them is common to all spellings. Null when the path has no usable tail.
     */
    fun mountAnchor(path: String): String? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return if (parts.size < 2) null else parts.takeLast(MOUNT_ANCHOR_PARTS).joinToString("/")
    }

    private fun checkRoot(root: String): String {
        require(root.startsWith("/")) { "mount root must be an absolute path: $root" }
        val trimmed = root.trimEnd('/')
        require(trimmed.isNotEmpty()) { "mount root must not be /: $root" }
        return trimmed
    }

    private class MountMatcher(
        private val root: String,
        private val anchor: String?,
    ) {
        private val prefix = "$root/"

        fun relativePath(mountPoint: String): String? = when {
            mountPoint == root -> "/"
            mountPoint.startsWith(prefix) -> mountPoint.substring(root.length)
            anchor == null -> null
            mountPoint.endsWith(anchor) -> "/"
            else -> {
                val idx = mountPoint.indexOf("$anchor/")
                if (idx >= 0) mountPoint.substring(idx + anchor.length) else null
            }
        }
    }

    private val WHITESPACE = Regex("\\s+")
    private val OCTAL_ESCAPE = Regex("\\\\([0-7]{3})")
    private const val MOUNT_ANCHOR_PARTS = 4

    /** Resolves the \NNN octal escapes /proc/mounts uses for space, tab, newline and backslash. */
    private fun unescapeMountPoint(field: String): String =
        OCTAL_ESCAPE.replace(field) { match ->
            match.groupValues[1].toInt(8).toChar().toString()
        }
}
