package dev.zerotermux.common

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The shared tree delete's contract: links are removed as links — a link to a directory, a
 * self-referential loop and a link out of the tree all end with the target untouched — and the
 * result tells the caller whether anything survived.
 */
class FileTreeTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File

    @Before
    fun setUp() {
        root = temporaryFolder.newFolder("tree")
    }

    private fun assumePosix() {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    private companion object {
        /** Small enough that a recursive deleteTree overflows it well under PATH_MAX depth. */
        const val SMALL_STACK_BYTES = 64L * 1024L
    }

    @Test
    fun deletesNestedFilesAndDirectories() {
        File(root, "a/b/c").mkdirs()
        File(root, "a/b/file.txt").writeText("x")
        File(root, "top.txt").writeText("y")
        assertTrue(deleteTree(root.toPath()))
        assertFalse(root.exists())
    }

    @Test
    fun deepTreeIsDeletedWithoutGrowingTheCallStack() {
        // deleteTree walks iteratively: run it on a thread with a small stack so a
        // recursive walk would overflow long before the filesystem's own depth cap.
        var dir = root.toPath()
        var depth = 0
        var midDir: java.nio.file.Path? = null
        while (true) {
            val next = dir.resolve("d")
            try {
                Files.createDirectory(next)
            } catch (e: Exception) {
                break
            }
            dir = next
            depth++
            if (depth == 50) midDir = dir
        }
        assertTrue("the filesystem should allow a meaningfully deep tree", depth >= 200)
        // The leaf sits mid-chain: at the cap the deepest path has no room left for
        // one more component on filesystems with a PATH_MAX limit.
        Files.writeString(midDir!!.resolve("leaf.txt"), "x")

        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val deleted = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = java.util.concurrent.CountDownLatch(1)
        Thread(
            null,
            {
                try {
                    deleted.set(deleteTree(root.toPath()))
                } catch (e: Throwable) {
                    failure.set(e)
                } finally {
                    done.countDown()
                }
            },
            "deleteTree",
            SMALL_STACK_BYTES,
        ).start()
        assertTrue(done.await(60, java.util.concurrent.TimeUnit.SECONDS))
        assertNull(failure.get())
        assertTrue(deleted.get())
        assertFalse(root.exists())
    }

    @Test
    fun missingRootCountsAsDeleted() {
        assertTrue(deleteTree(File(root, "absent").toPath()))
    }

    @Test
    fun symlinkedDirectoryIsRemovedNotFollowed() {
        assumePosix()
        val outside = temporaryFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("not ours") }
        File(root, "sub").mkdirs()
        Files.createSymbolicLink(File(root, "sub/escape").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())

        assertTrue(deleteTree(root.toPath()))
        assertFalse(root.exists())
        assertTrue("the link's target must survive", sentinel.isFile)
    }

    @Test
    fun selfReferentialLinkTerminates() {
        assumePosix()
        File(root, "a/b").mkdirs()
        File(root, "a/b/file.txt").writeText("x")
        Files.createSymbolicLink(File(root, "a/loop").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "self").toPath(), root.toPath())

        assertTrue(deleteTree(root.toPath()))
        assertFalse(root.exists())
    }

    @Test
    fun permissionlessTreeIsDeleted() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        // Mode 000 still deletes: the owner bits are restored before the walk, which is
        // what lets a distro's read-only directories go.
        val sealed = File(root, "sealed").apply { mkdirs() }
        File(sealed, "inner.txt").writeText("stuck")
        File(root, "top.txt").writeText("y")
        Files.setPosixFilePermissions(sealed.toPath(), emptySet())
        try {
            assertTrue(deleteTree(root.toPath()))
            assertFalse(root.exists())
        } finally {
            // The delete may already have taken the sealed directory with it.
            if (sealed.isDirectory) {
                Files.setPosixFilePermissions(
                    sealed.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
                )
            }
        }
    }

    @Test
    fun sealedTreeIsDeleted() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        File(root, "a/b").mkdirs()
        File(root, "a/b/file.txt").writeText("x")
        File(root, "top.txt").writeText("y")
        // The bits an installed plugin's seal leaves: read and execute, never write.
        sealTree(root)
        try {
            assertTrue(deleteTree(root.toPath()))
            assertFalse(root.exists())
        } finally {
            restorePermissions(root)
        }
    }

    @Test
    fun sealedTreeStillDoesNotFollowSymlinks() {
        assumeTrue(
            "POSIX file attributes are required",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val outside = temporaryFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("not ours") }
        File(root, "sub").mkdirs()
        File(root, "sub/inner.txt").writeText("x")
        // Sealed before the link exists, so chmod never reaches the link's target; sub is
        // reopened only for the link's creation and sealed again right after.
        sealTree(root)
        val sub = File(root, "sub").toPath()
        Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.createSymbolicLink(File(root, "sub/escape").toPath(), outside.toPath())
        Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertTrue(deleteTree(root.toPath()))
            assertFalse(root.exists())
            assertTrue("the link's target must survive", sentinel.isFile)
        } finally {
            restorePermissions(root)
        }
    }

    // ---- swapTreesInPlace: the atomic set replace behind the Termux restore ---------

    @Test
    fun swapMovesEverySourceIntoPlace() {
        val aside = File(root, "aside")
        File(root, "old-a/x").mkdirs()
        File(root, "old-a/x/file").writeText("old-a")
        File(root, "new-a/y").mkdirs()
        File(root, "new-a/y/file").writeText("new-a")
        File(root, "new-b/z").mkdirs()
        File(root, "new-b/z/file").writeText("new-b")
        swapTreesInPlace(
            listOf(
                TreeSwap(
                    File(root, "new-a").toPath(),
                    File(root, "old-a").toPath(),
                    File(aside, "a").toPath(),
                ),
                TreeSwap(
                    File(root, "new-b").toPath(),
                    File(root, "dst-b").toPath(),
                    File(aside, "b").toPath(),
                ),
            ),
        )
        assertEquals("new-a", File(root, "old-a/y/file").readText())
        assertEquals("new-b", File(root, "dst-b/z/file").readText())
        assertEquals("old-a", File(aside, "a/x/file").readText())
        assertFalse(File(aside, "b").exists())
        assertFalse(File(root, "new-a").exists())
        assertFalse(File(root, "new-b").exists())
    }

    @Test
    fun swapMarksTheReplaceEvenWithoutOldTrees() {
        // The aside parent is created before any move so its presence alone tells
        // startup recovery a swap started — with no old tree displaced there is no
        // aside child, only the marker directory.
        val aside = File(root, "aside")
        File(root, "new-a/x").mkdirs()
        File(root, "new-a/x/file").writeText("new-a")
        swapTreesInPlace(
            listOf(
                TreeSwap(
                    File(root, "new-a").toPath(),
                    File(root, "dst-a").toPath(),
                    File(aside, "a").toPath(),
                ),
            ),
        )
        assertTrue(aside.isDirectory)
        assertFalse(File(aside, "a").exists())
        assertEquals("new-a", File(root, "dst-a/x/file").readText())
    }

    @Test
    fun failedSwapPutsEveryOldTreeBack() {
        val aside = File(root, "aside")
        File(root, "old-a/x").mkdirs()
        File(root, "old-a/x/file").writeText("old-a")
        File(root, "old-b/y").mkdirs()
        File(root, "old-b/y/file").writeText("old-b")
        File(root, "new-b/z").mkdirs()
        File(root, "new-b/z/file").writeText("new-b")
        // The first placement's source is missing, so the second tree's move throws
        // after both old trees already stepped aside; both must come back.
        try {
            swapTreesInPlace(
                listOf(
                    TreeSwap(
                        File(root, "missing-a").toPath(),
                        File(root, "old-a").toPath(),
                        File(aside, "a").toPath(),
                    ),
                    TreeSwap(
                        File(root, "new-b").toPath(),
                        File(root, "old-b").toPath(),
                        File(aside, "b").toPath(),
                    ),
                ),
            )
            throw AssertionError("the swap must propagate the placement failure")
        } catch (e: java.nio.file.NoSuchFileException) {
            // expected
        }
        assertEquals("old-a", File(root, "old-a/x/file").readText())
        assertEquals("old-b", File(root, "old-b/y/file").readText())
        assertFalse(File(aside, "a").exists())
        assertFalse(File(aside, "b").exists())
        // The never-placed source stays where it was for the caller's cleanup.
        assertEquals("new-b", File(root, "new-b/z/file").readText())
    }

    @Test
    fun failedSwapReturnsPlacedSourcesToStaging() {
        val aside = File(root, "aside")
        File(root, "old-a/x").mkdirs()
        File(root, "old-a/x/file").writeText("old-a")
        File(root, "old-b/y").mkdirs()
        File(root, "old-b/y/file").writeText("old-b")
        File(root, "new-a/p").mkdirs()
        File(root, "new-a/p/file").writeText("new-a")
        // new-a places successfully; the second source is missing, so the swap fails
        // after one new tree already landed. Rollback must hand it back to its staging
        // slot — deleting it would leave the source's absence indistinguishable from
        // "never swapped" for startup recovery.
        try {
            swapTreesInPlace(
                listOf(
                    TreeSwap(
                        File(root, "new-a").toPath(),
                        File(root, "old-a").toPath(),
                        File(aside, "a").toPath(),
                    ),
                    TreeSwap(
                        File(root, "missing-b").toPath(),
                        File(root, "old-b").toPath(),
                        File(aside, "b").toPath(),
                    ),
                ),
            )
            throw AssertionError("the swap must propagate the placement failure")
        } catch (e: java.nio.file.NoSuchFileException) {
            // expected
        }
        assertEquals("old-a", File(root, "old-a/x/file").readText())
        assertEquals("old-b", File(root, "old-b/y/file").readText())
        assertFalse(File(root, "old-a/p").exists())
        assertEquals("new-a", File(root, "new-a/p/file").readText())
        assertFalse(File(aside, "a").exists())
        assertFalse(File(aside, "b").exists())
    }

    @Test
    fun failedAsideMoveLeavesTargetsUntouched() {
        val aside = File(root, "aside")
        File(root, "old-a/x").mkdirs()
        File(root, "old-a/x/file").writeText("old-a")
        File(root, "new-a/y").mkdirs()
        File(root, "new-a/y/file").writeText("new-a")
        // An aside path that already exists as a file makes the first target's move
        // fail before anything was displaced.
        aside.mkdirs()
        File(aside, "a").writeText("occupied")
        try {
            swapTreesInPlace(
                listOf(
                    TreeSwap(
                        File(root, "new-a").toPath(),
                        File(root, "old-a").toPath(),
                        File(aside, "a").toPath(),
                    ),
                ),
            )
            throw AssertionError("the swap must propagate the aside failure")
        } catch (e: Exception) {
            // expected: FileAlreadyExistsException or a platform equivalent
        }
        assertEquals("old-a", File(root, "old-a/x/file").readText())
        assertEquals("new-a", File(root, "new-a/y/file").readText())
    }

    // ---- copyTree: the file picker's copy keeps what a bare Files.copy drops ---------

    @Test
    fun copyKeepsPermissionBits() {
        assumePosix()
        val source = File(root, "source")
        File(source, "sub").mkdirs()
        File(source, "sub/tool").writeText("#!/bin/sh\n")
        File(source, "readme.txt").writeText("x")
        Files.setPosixFilePermissions(
            File(source, "sub").toPath(), PosixFilePermissions.fromString("rwxr-x---"),
        )
        Files.setPosixFilePermissions(
            File(source, "sub/tool").toPath(), PosixFilePermissions.fromString("rwx------"),
        )
        Files.setPosixFilePermissions(
            File(source, "readme.txt").toPath(), PosixFilePermissions.fromString("rw-------"),
        )
        val target = File(root, "target")
        copyTree(source.toPath(), target.toPath())
        assertEquals("rwxr-x---", mode(File(target, "sub")))
        assertEquals("rwx------", mode(File(target, "sub/tool")))
        assertEquals("rw-------", mode(File(target, "readme.txt")))
    }

    @Test
    fun copyAppliesDirectoryBitsAfterChildren() {
        assumePosix()
        val source = File(root, "source")
        File(source, "sealed").mkdirs()
        File(source, "sealed/inner.txt").writeText("x")
        // A read-only source directory must not block its own copy: the children land
        // while the target is still writable, and the bits apply afterwards.
        Files.setPosixFilePermissions(
            File(source, "sealed").toPath(), PosixFilePermissions.fromString("r-xr-xr-x"),
        )
        val target = File(root, "target")
        try {
            copyTree(source.toPath(), target.toPath())
            assertEquals("x", File(target, "sealed/inner.txt").readText())
            assertEquals("r-xr-xr-x", mode(File(target, "sealed")))
        } finally {
            restorePermissions(source)
            restorePermissions(target)
        }
    }

    @Test
    fun copyKeepsLinksAsLinksWithoutTouchingTargets() {
        assumePosix()
        val outside = temporaryFolder.newFolder("outside")
        val sentinel = File(outside, "secret.txt").apply {
            writeText("not ours")
            Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        File(root, "source/sub").mkdirs()
        File(root, "source/sub/data.txt").writeText("x")
        Files.createSymbolicLink(File(root, "source/link").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "source/sub/escape").toPath(), sentinel.toPath())
        val target = File(root, "target")
        copyTree(File(root, "source").toPath(), target.toPath())
        assertTrue(Files.isSymbolicLink(File(target, "link").toPath()))
        assertTrue(Files.isSymbolicLink(File(target, "sub/escape").toPath()))
        assertFalse("the link's target must not be duplicated", File(target, "secret.txt").exists())
        // chmod has no no-dereference form: the copied link must leave its target's
        // permission bits alone even when they differ from the copy's defaults.
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(sentinel.toPath())))
    }

    private fun mode(file: File): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

    /** Strips every write bit under [dir], the way installed plugin files are sealed. */
    private fun sealTree(dir: File) {
        dir.walkTopDown().forEach { entry ->
            Files.setPosixFilePermissions(
                entry.toPath(),
                PosixFilePermissions.fromString(if (entry.isDirectory) "r-xr-xr-x" else "r--r--r--"),
            )
        }
    }

    /** Reopens [dir] for the temporary folder's cleanup when a delete under test fails. */
    private fun restorePermissions(dir: File) {
        dir.walkBottomUp().forEach { entry ->
            runCatching {
                Files.setPosixFilePermissions(
                    entry.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"),
                )
            }
        }
    }
}
