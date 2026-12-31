package dev.zerotermux.files.data

import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.files.TransferProgress
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileTransfersTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class InMemoryFileSystem(
        override val top: String = "/",
        private val startPath: String = "/",
    ) : FileSystem {
        sealed class Node(val id: Long) {
            abstract val name: String
            class Dir(id: Long, override var name: String, val children: LinkedHashMap<String, Node> = linkedMapOf(), var mountPoint: Boolean = false) : Node(id)
            class RegularFile(id: Long, override var name: String, var content: ByteArray, var executable: Boolean, var mountPoint: Boolean = false) : Node(id)
            class Symlink(id: Long, override var name: String, var target: String, var linkToDirectory: Boolean = false, var mountPoint: Boolean = false) : Node(id)
            class Other(id: Long, override var name: String, var mountPoint: Boolean = false) : Node(id)
        }

        private var nextNodeId = 1L
        private fun allocateId(): Long = nextNodeId++

        val root = Node.Dir(allocateId(), "")
        var exposeIdentity: Boolean = true
        var dropExecutableOnWrite: Boolean = false
        var failWriteOn: ((String) -> FileFailure?)? = null
        var failRenameOn: ((String, String) -> FileFailure?)? = null
        var failDeleteOn: ((String) -> FileFailure?)? = null
        var failRemoveFileOn: ((String) -> FileFailure?)? = null
        var failRemoveDirOn: ((String) -> FileFailure?)? = null
        var onBeforeRemoveFile: ((String) -> Unit)? = null
        var onBeforeRemoveDir: ((String) -> Unit)? = null
        var onAfterRead: ((String) -> Unit)? = null
        var onAfterReadCount: ((String, Int) -> Unit)? = null
        var cancelWriteOn: ((String) -> Boolean)? = null
        val readCounts = mutableMapOf<String, Int>()
        val activeTempWrites = mutableSetOf<String>()
        val recursiveDeleteCalls = mutableListOf<String>()
        val removeFileCalls = mutableListOf<String>()
        val removeDirCalls = mutableListOf<String>()

        override suspend fun start(): String = startPath

        override suspend fun list(directory: String): List<FileEntry> {
            val node = resolveNode(directory) ?: throw FileOperationException(FileFailure.NotFound, "Missing: $directory")
            val dir = node as? Node.Dir ?: throw FileOperationException(FileFailure.Failed, "Not a dir: $directory")
            return dir.children.values.map { toEntry(childPath(directory, it.name), it) }
        }

        override suspend fun stat(path: String): FileEntry? {
            if (path == "/") return toEntry("/", root)
            val node = resolveNode(path) ?: return null
            return toEntry(path, node)
        }

        override suspend fun entryIdentity(path: String): Any? {
            if (!exposeIdentity) return null
            if (path == "/") return root.id
            return resolveNode(path)?.id
        }

        override suspend fun makeDirectory(path: String) {
            val parent = parentPath(path)
            val name = path.substringAfterLast('/')
            val parentNode = resolveNode(parent) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing parent: $parent")
            if (name in parentNode.children) {
                throw FileOperationException(FileFailure.AlreadyExists, "Exists: $path")
            }
            parentNode.children[name] = Node.Dir(allocateId(), name)
        }

        override suspend fun rename(path: String, target: String) {
            failRenameOn?.invoke(path, target)?.let { failure ->
                throw FileOperationException(failure, "Injected rename failure: $failure")
            }
            val srcParent = resolveNode(parentPath(path)) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing source parent")
            val srcName = path.substringAfterLast('/')
            val node = srcParent.children[srcName]
                ?: throw FileOperationException(FileFailure.NotFound, "Missing source: $path")
            val dstParent = resolveNode(parentPath(target)) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing target parent")
            val dstName = target.substringAfterLast('/')
            if (dstName in dstParent.children) {
                throw FileOperationException(FileFailure.AlreadyExists, "Exists: $target")
            }
            srcParent.children.remove(srcName)
            when (node) {
                is Node.Dir -> node.name = dstName
                is Node.RegularFile -> node.name = dstName
                is Node.Symlink -> node.name = dstName
                is Node.Other -> node.name = dstName
            }
            dstParent.children[dstName] = node
        }

        override suspend fun delete(path: String, onRemoved: (String) -> Unit) {
            recursiveDeleteCalls.add(path)
            failDeleteOn?.invoke(path)?.let { failure ->
                throw FileOperationException(failure, "Injected delete failure: $failure")
            }
            val parent = resolveNode(parentPath(path)) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing parent")
            val name = path.substringAfterLast('/')
            val removed = parent.children.remove(name)
                ?: throw FileOperationException(FileFailure.NotFound, "Missing: $path")
            onRemoved(removed.name)
        }

        override suspend fun removeFile(path: String, noFollowFrom: String?) {
            removeFileCalls.add(path)
            onBeforeRemoveFile?.invoke(path)
            failRemoveFileOn?.invoke(path)?.let { failure ->
                throw FileOperationException(failure, "Injected removeFile failure: $failure")
            }
            val (parent, name, node) = resolveForSingleRemove(path, noFollowFrom)
            if (node is Node.Dir || node is Node.Other) {
                throw FileOperationException(FileFailure.Failed, "Not a regular file or symlink: $path")
            }
            parent.children.remove(name)
        }

        override suspend fun removeEmptyDirectory(path: String, noFollowFrom: String?) {
            removeDirCalls.add(path)
            onBeforeRemoveDir?.invoke(path)
            failRemoveDirOn?.invoke(path)?.let { failure ->
                throw FileOperationException(failure, "Injected removeEmptyDirectory failure: $failure")
            }
            val (parent, name, node) = resolveForSingleRemove(path, noFollowFrom)
            if (node !is Node.Dir) {
                throw FileOperationException(FileFailure.Failed, "Not a directory: $path")
            }
            if (node.children.isNotEmpty()) {
                throw FileOperationException(FileFailure.Failed, "Directory not empty: $path")
            }
            parent.children.remove(name)
        }

        private fun resolveForSingleRemove(path: String, noFollowFrom: String?): Triple<Node.Dir, String, Node> {
            if (noFollowFrom != null) {
                val boundary = if (noFollowFrom == "/") "/" else "$noFollowFrom/"
                if (path != noFollowFrom && !path.startsWith(boundary)) {
                    throw FileOperationException(FileFailure.Failed, "Outside boundary: $path")
                }
                if (path != noFollowFrom) {
                    val base = resolveNode(noFollowFrom)
                        ?: throw FileOperationException(FileFailure.NotFound, "Missing boundary: $noFollowFrom")
                    var cur = base as? Node.Dir
                        ?: throw FileOperationException(FileFailure.Failed, "Boundary not a directory: $noFollowFrom")
                    val rel = if (noFollowFrom == "/") path.removePrefix("/") else path.removePrefix(boundary)
                    val segs = rel.split('/').filter { it.isNotEmpty() }
                    for (i in 0 until segs.lastIndex) {
                        val next = cur.children[segs[i]]
                            ?: throw FileOperationException(FileFailure.NotFound, "Missing intermediate: ${segs[i]}")
                        cur = next as? Node.Dir
                            ?: throw FileOperationException(FileFailure.Failed, "Intermediate not a real dir: ${segs[i]}")
                    }
                    val leafName = segs.last()
                    val leaf = cur.children[leafName]
                        ?: throw FileOperationException(FileFailure.NotFound, "Missing: $path")
                    return Triple(cur, leafName, leaf)
                }
            }
            val parent = resolveNode(parentPath(path)) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing parent")
            val name = path.substringAfterLast('/')
            val node = parent.children[name]
                ?: throw FileOperationException(FileFailure.NotFound, "Missing: $path")
            return Triple(parent, name, node)
        }

        override suspend fun makeLink(path: String, target: String) {
            val parent = resolveNode(parentPath(path)) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing parent")
            val name = path.substringAfterLast('/')
            if (name in parent.children) {
                throw FileOperationException(FileFailure.AlreadyExists, "Exists: $path")
            }
            parent.children[name] = Node.Symlink(allocateId(), name, target)
        }

        override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
            val node = resolveNode(path) as? Node.RegularFile
                ?: throw FileOperationException(FileFailure.NotFound, "Missing file: $path")
            val contentSnapshot = node.content
            var offset = 0
            while (offset < contentSnapshot.size) {
                currentCoroutineContext().ensureActive()
                val chunk = minOf(8, contentSnapshot.size - offset)
                sink(contentSnapshot.copyOfRange(offset, offset + chunk), chunk)
                offset += chunk
            }
            val count = (readCounts[path] ?: 0) + 1
            readCounts[path] = count
            onAfterRead?.invoke(path)
            onAfterReadCount?.invoke(path, count)
            return contentSnapshot.size.toLong()
        }

        override suspend fun write(
            path: String,
            executable: Boolean,
            source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
        ) {
            failWriteOn?.invoke(path)?.let { failure ->
                throw FileOperationException(failure, "Injected write failure: $failure")
            }
            val parent = resolveNode(parentPath(path)) as? Node.Dir
                ?: throw FileOperationException(FileFailure.NotFound, "Missing parent")
            val name = path.substringAfterLast('/')
            val out = ByteArrayOutputStream()
            activeTempWrites.add(path)
            var committed = false
            try {
                source { bytes, len ->
                    currentCoroutineContext().ensureActive()
                    if (cancelWriteOn?.invoke(path) == true) {
                        throw CancellationException("Cancelled during write of $path")
                    }
                    out.write(bytes, 0, len)
                }
                val storedExecutable = if (dropExecutableOnWrite) false else executable
                parent.children[name] = Node.RegularFile(allocateId(), name, out.toByteArray(), storedExecutable)
                committed = true
            } finally {
                if (!committed) {
                    activeTempWrites.remove(path)
                } else {
                    activeTempWrites.remove(path)
                }
            }
        }

        fun putDir(path: String, mountPoint: Boolean = false) {
            val segments = path.removePrefix("/").split('/').filter { it.isNotEmpty() }
            var cur = root
            for ((i, seg) in segments.withIndex()) {
                val existing = cur.children[seg]
                if (existing is Node.Dir) {
                    if (i == segments.lastIndex && mountPoint) existing.mountPoint = true
                    cur = existing
                } else {
                    val created = Node.Dir(allocateId(), seg, mountPoint = if (i == segments.lastIndex) mountPoint else false)
                    cur.children[seg] = created
                    cur = created
                }
            }
        }

        fun putFile(path: String, text: String, executable: Boolean = false, mountPoint: Boolean = false) {
            putDir(parentPath(path))
            val parent = resolveNode(parentPath(path)) as Node.Dir
            val name = path.substringAfterLast('/')
            parent.children[name] = Node.RegularFile(allocateId(), name, text.toByteArray(), executable, mountPoint)
        }

        fun putLink(path: String, target: String) {
            putDir(parentPath(path))
            val parent = resolveNode(parentPath(path)) as Node.Dir
            val name = path.substringAfterLast('/')
            parent.children[name] = Node.Symlink(allocateId(), name, target)
        }

        fun putOther(path: String) {
            putDir(parentPath(path))
            val parent = resolveNode(parentPath(path)) as Node.Dir
            val name = path.substringAfterLast('/')
            parent.children[name] = Node.Other(allocateId(), name)
        }

        fun setFileExecutable(path: String, executable: Boolean) {
            val node = resolveNode(path) as Node.RegularFile
            node.executable = executable
        }

        private fun resolveNode(path: String): Node? {
            if (path == "/") return root
            val segments = path.removePrefix("/").split('/').filter { it.isNotEmpty() }
            var cur: Node = root
            for (seg in segments) {
                val dir = cur as? Node.Dir ?: return null
                cur = dir.children[seg] ?: return null
            }
            return cur
        }

        private fun toEntry(path: String, node: Node): FileEntry = when (node) {
            is Node.Dir -> FileEntry(node.name.ifEmpty { "/" }, path, FileKind.Directory, null, 1L, mountPoint = node.mountPoint)
            is Node.RegularFile -> FileEntry(node.name, path, FileKind.File, node.content.size.toLong(), 1L, mountPoint = node.mountPoint, executable = node.executable)
            is Node.Symlink -> FileEntry(node.name, path, FileKind.Link, null, 1L, linkTarget = node.target, linkToDirectory = node.linkToDirectory, mountPoint = node.mountPoint)
            is Node.Other -> FileEntry(node.name, path, FileKind.Other, null, 1L, mountPoint = node.mountPoint)
        }
    }

    @Test
    fun `copy preserves symlink text executable bit and skips Other`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putDir("/src")
        src.putFile("/src/script.sh", "#!/bin/sh\necho ok\n", executable = true)
        src.putFile("/src/plain.txt", "hello", executable = false)
        src.putLink("/src/link", "../outside/target")
        src.putOther("/src/fifo")
        dst.putDir("/dst")

        val progressEvents = mutableListOf<TransferProgress>()
        val result = copyEntries(
            source = src,
            paths = listOf("/src/script.sh", "/src/plain.txt", "/src/link", "/src/fifo"),
            target = dst,
            directory = "/dst",
            conflict = { ConflictChoice.Replace },
            progress = { progressEvents.add(it) },
        )

        assertNull(result.failure)
        assertEquals(3, result.completed)
        assertEquals(1, result.skipped)

        val copiedScript = dst.stat("/dst/script.sh")!!
        assertTrue(copiedScript.executable)
        assertFalse(dst.stat("/dst/plain.txt")!!.executable)

        val copiedLink = dst.stat("/dst/link")!!
        assertEquals(FileKind.Link, copiedLink.kind)
        assertEquals("../outside/target", copiedLink.linkTarget)
        assertNull(dst.stat("/dst/fifo"))

        // Planning emits null totals, and final progress reports exact totals.
        assertTrue(progressEvents.any { it.totalItems == null && it.totalBytes == null })
        val finalProgress = progressEvents.last()
        assertEquals(4, finalProgress.totalItems)
        assertEquals(4, finalProgress.doneItems)
    }

    @Test
    fun `copy conflict Replace merges directories and overwrites files while Skip skips top-level`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putFile("/src/dir/a.txt", "new-a")
        src.putFile("/src/dir/b.txt", "new-b")
        src.putFile("/src/skip.txt", "new-skip")
        dst.putFile("/dst/dir/a.txt", "old-a")
        dst.putFile("/dst/dir/keep.txt", "keep")
        dst.putFile("/dst/skip.txt", "old-skip")

        val asked = mutableListOf<String>()
        val result = copyEntries(
            source = src,
            paths = listOf("/src/dir", "/src/skip.txt"),
            target = dst,
            directory = "/dst",
            conflict = { entry ->
                asked.add(entry.name)
                if (entry.name == "dir") ConflictChoice.Replace else ConflictChoice.Skip
            },
            progress = {},
        )

        assertNull(result.failure)
        assertEquals(1, result.completed)
        assertEquals(1, result.skipped)
        // Conflict is asked only on top-level entries, never for nested dir/a.txt.
        assertEquals(listOf("dir", "skip.txt"), asked)
        assertEquals("new-a", readMemoryFile(dst, "/dst/dir/a.txt"))
        assertEquals("new-b", readMemoryFile(dst, "/dst/dir/b.txt"))
        assertEquals("keep", readMemoryFile(dst, "/dst/dir/keep.txt"))
        assertEquals("old-skip", readMemoryFile(dst, "/dst/skip.txt"))
    }

    @Test
    fun `copy and move into itself is rejected before any write`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("/a/b/file.txt", "data")
        fs.putDir("/a/b/c")

        val copyResult = copyEntries(fs, listOf("/a/b"), fs, "/a/b/c", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.IntoItself, copyResult.failure)
        assertEquals("b", copyResult.failedName)

        val moveResult = moveEntries(fs, listOf("/a/b"), fs, "/a/b", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.IntoItself, moveResult.failure)
        assertEquals("b", moveResult.failedName)
    }

    @Test
    fun `mountPoint under copied or deleted tree fails before any write or delete`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putFile("/root/normal.txt", "ok")
        src.putDir("/root/proc", mountPoint = true)
        src.putFile("/root/proc/cpuinfo", "cpu")
        dst.putDir("/dst")

        val copyRes = copyEntries(src, listOf("/root"), dst, "/dst", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.MountPoint, copyRes.failure)
        assertEquals("proc", copyRes.failedName)
        assertNull(dst.stat("/dst/root"))

        val delRes = deleteEntries(src, listOf("/root/normal.txt", "/root")) {}
        assertEquals(FileFailure.MountPoint, delRes.failure)
        assertEquals("proc", delRes.failedName)
        // normal.txt must still exist because mount check ran before any delete.
        assertNotNull(src.stat("/root/normal.txt"))
    }

    @Test
    fun `move same tree uses rename and falls back to copy-then-delete when rename fails`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("/src/a.txt", "alpha")
        fs.putFile("/src/b.txt", "beta")
        fs.putDir("/dst")
        fs.failRenameOn = { path, _ -> if (path == "/src/b.txt") FileFailure.Failed else null }

        val res = moveEntries(fs, listOf("/src/a.txt", "/src/b.txt"), fs, "/dst", { ConflictChoice.Replace }, {})
        assertNull(res.failure)
        assertEquals(2, res.completed)
        assertNull(fs.stat("/src/a.txt"))
        assertNull(fs.stat("/src/b.txt"))
        assertEquals("alpha", readMemoryFile(fs, "/dst/a.txt"))
        assertEquals("beta", readMemoryFile(fs, "/dst/b.txt"))
    }

    @Test
    fun `cross-tree move keeps all source files if any copy fails`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putFile("/src/first.txt", "111")
        src.putFile("/src/second.txt", "222")
        dst.putDir("/dst")
        dst.failWriteOn = { path -> if (path == "/dst/second.txt") FileFailure.NoSpace else null }

        val res = moveEntries(src, listOf("/src/first.txt", "/src/second.txt"), dst, "/dst", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.NoSpace, res.failure)
        assertEquals("second.txt", res.failedName)
        assertEquals(0, res.completed)
        // Both source files must remain untouched when copy did not succeed completely.
        assertNotNull(src.stat("/src/first.txt"))
        assertNotNull(src.stat("/src/second.txt"))
    }

    @Test
    fun `cancellation keeps completed files and leaves no partial temp files`() = runBlocking {
        val memSrc = InMemoryFileSystem()
        memSrc.putFile("/src/done.txt", "complete")
        memSrc.putFile("/src/half.txt", "12345678901234567890")
        val memDst = InMemoryFileSystem()
        memDst.putDir("/dst")
        memDst.cancelWriteOn = { path -> path == "/dst/half.txt" }

        var cancelled = false
        try {
            copyEntries(memSrc, listOf("/src/done.txt", "/src/half.txt"), memDst, "/dst", { ConflictChoice.Replace }, {})
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals("complete", readMemoryFile(memDst, "/dst/done.txt"))
        assertNull(memDst.stat("/dst/half.txt"))
        assertTrue(memDst.activeTempWrites.isEmpty())

        // Also verify real LocalFileSystem leaves no temp file on disk when source read cancels.
        val dstDir = folder.newFolder("dst-local")
        val localDst = phoneStorageFileSystem(dstDir)
        var localCancelled = false
        try {
            copyEntries(memSrc, listOf("/src/done.txt", "/src/half.txt"), localDst, "/sdcard", { ConflictChoice.Replace }, {})
        } catch (_: CancellationException) {
            localCancelled = true
        }
        // memSrc doesn't cancel; trigger cancellation via a cancelling source wrapper.
        assertFalse(localCancelled)
        val cancellingSrc = object : FileSystem by memSrc {
            override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long {
                if (path == "/src/half.txt") throw CancellationException("cancelled")
                return memSrc.read(path, sink)
            }
        }
        val dstDir2 = folder.newFolder("dst-local-cancel")
        val localDst2 = phoneStorageFileSystem(dstDir2)
        try {
            copyEntries(cancellingSrc, listOf("/src/done.txt", "/src/half.txt"), localDst2, "/sdcard", { ConflictChoice.Replace }, {})
        } catch (_: CancellationException) {
            localCancelled = true
        }
        assertTrue(localCancelled)
        assertEquals(listOf("done.txt"), dstDir2.list()?.toList())
    }

    @Test
    fun `non-utf8 filenames can be copied between LocalFileSystems`() = runBlocking {
        val srcDir = folder.newFolder("src")
        val dstDir = folder.newFolder("dst")
        createNonUtf8File(srcDir, byteArrayOf('f'.code.toByte(), 'i'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(), 0xFE.toByte()), "payload")
        val src = phoneStorageFileSystem(srcDir)
        val dst = phoneStorageFileSystem(dstDir)

        val entries = src.list("/sdcard")
        assertEquals(1, entries.size)
        val res = copyEntries(src, entries.map { it.path }, dst, "/sdcard", { ConflictChoice.Replace }, {})
        assertNull(res.failure)
        assertEquals(1, res.completed)

        val copiedEntries = dst.list("/sdcard")
        assertEquals(1, copiedEntries.size)
        val out = ByteArrayOutputStream()
        dst.read(copiedEntries.single().path) { b, len -> out.write(b, 0, len) }
        assertEquals("payload", out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `cross-tree move skips a tree holding Other and keeps the whole source`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putFile("/src/dir/top.txt", "top")
        src.putFile("/src/dir/nested/deep.txt", "deep")
        src.putOther("/src/dir/nested/fifo")
        src.putFile("/src/plain.txt", "plain")
        dst.putDir("/dst")

        val res = moveEntries(
            source = src,
            paths = listOf("/src/dir", "/src/plain.txt"),
            target = dst,
            directory = "/dst",
            conflict = { ConflictChoice.Replace },
            progress = {},
        )

        assertNull(res.failure)
        assertEquals(1, res.completed)
        assertEquals(1, res.skipped)
        // The uncopyable tree is neither copied nor deleted.
        assertNotNull(src.stat("/src/dir"))
        assertNotNull(src.stat("/src/dir/nested/fifo"))
        assertNotNull(src.stat("/src/dir/nested/deep.txt"))
        assertNull(dst.stat("/dst/dir"))
        // Other top-level items still move.
        assertNull(src.stat("/src/plain.txt"))
        assertEquals("plain", readMemoryFile(dst, "/dst/plain.txt"))
    }

    @Test
    fun `cross-tree move skips a tree holding Other without asking conflict`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putFile("/src/dir/file.txt", "new")
        src.putOther("/src/dir/fifo")
        dst.putFile("/dst/dir/old.txt", "old")
        dst.putDir("/dst")

        var asked = false
        val res = moveEntries(
            source = src,
            paths = listOf("/src/dir"),
            target = dst,
            directory = "/dst",
            conflict = {
                asked = true
                ConflictChoice.Replace
            },
            progress = {},
        )

        assertNull(res.failure)
        assertEquals(0, res.completed)
        assertEquals(1, res.skipped)
        assertFalse(asked)
        assertNotNull(src.stat("/src/dir/fifo"))
        assertEquals("old", readMemoryFile(dst, "/dst/dir/old.txt"))
        assertNull(dst.stat("/dst/dir/file.txt"))
        assertNull(dst.stat("/dst/dir/fifo"))
    }

    @Test
    fun `same-tree move keeps Other entries when rename succeeds`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("/src/dir/file.txt", "data")
        fs.putOther("/src/dir/fifo")
        fs.putDir("/dst")

        val res = moveEntries(fs, listOf("/src/dir"), fs, "/dst", { ConflictChoice.Replace }, {})

        assertNull(res.failure)
        assertEquals(1, res.completed)
        assertNull(fs.stat("/src/dir"))
        assertEquals(FileKind.Other, fs.stat("/dst/dir/fifo")!!.kind)
        assertEquals("data", readMemoryFile(fs, "/dst/dir/file.txt"))
    }

    @Test
    fun `same-tree move skips tree holding Other when rename falls back to copy`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("/src/dir/file.txt", "data")
        fs.putOther("/src/dir/fifo")
        fs.putDir("/dst")
        fs.failRenameOn = { _, _ -> FileFailure.Failed }

        val res = moveEntries(fs, listOf("/src/dir"), fs, "/dst", { ConflictChoice.Replace }, {})

        assertNull(res.failure)
        assertEquals(0, res.completed)
        assertEquals(1, res.skipped)
        assertNotNull(fs.stat("/src/dir/fifo"))
        assertNotNull(fs.stat("/src/dir/file.txt"))
        assertNull(fs.stat("/dst/dir"))
    }

    @Test
    fun `same-tree move skips tree holding Other when destination exists`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("/src/dir/file.txt", "new")
        fs.putOther("/src/dir/fifo")
        fs.putFile("/dst/dir/old.txt", "old")

        var asked = false
        val res = moveEntries(
            fs,
            listOf("/src/dir"),
            fs,
            "/dst",
            {
                asked = true
                ConflictChoice.Replace
            },
            {},
        )

        assertNull(res.failure)
        assertEquals(0, res.completed)
        assertEquals(1, res.skipped)
        assertFalse(asked)
        assertNotNull(fs.stat("/src/dir/fifo"))
        assertEquals("old", readMemoryFile(fs, "/dst/dir/old.txt"))
    }

    @Test
    fun `move skips top-level Other entries and keeps them in place`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putOther("/src/fifo")
        src.putFile("/src/file.txt", "x")
        dst.putDir("/dst")

        val res = moveEntries(src, listOf("/src/fifo", "/src/file.txt"), dst, "/dst", { ConflictChoice.Replace }, {})

        assertNull(res.failure)
        assertEquals(1, res.completed)
        assertEquals(1, res.skipped)
        assertEquals(FileKind.Other, src.stat("/src/fifo")!!.kind)
        assertNull(dst.stat("/dst/fifo"))
        assertNotNull(dst.stat("/dst/file.txt"))
    }

    @Test
    fun `delete still removes trees holding Other`() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("/src/dir/file.txt", "data")
        fs.putOther("/src/dir/fifo")

        val res = deleteEntries(fs, listOf("/src/dir")) {}

        assertNull(res.failure)
        assertEquals(1, res.completed)
        assertNull(fs.stat("/src/dir"))
        assertNull(fs.stat("/src/dir/fifo"))
    }

    @Test
    fun `copy still copies the copyable part of a tree holding Other`() = runBlocking {
        val src = InMemoryFileSystem()
        val dst = InMemoryFileSystem()
        src.putFile("/src/dir/file.txt", "data")
        src.putOther("/src/dir/fifo")
        dst.putDir("/dst")

        val res = copyEntries(src, listOf("/src/dir"), dst, "/dst", { ConflictChoice.Replace }, {})

        assertNull(res.failure)
        assertEquals(1, res.completed)
        assertEquals("data", readMemoryFile(dst, "/dst/dir/file.txt"))
        assertNull(dst.stat("/dst/dir/fifo"))
        assertNotNull(src.stat("/src/dir/fifo"))
    }

    @Test
    fun `cross-tree move aborts without deleting new file created during conflict dialog`() = runBlocking {
        val source = InMemoryFileSystem()
        source.putFile("/photos/a.txt", "old")
        val target = InMemoryFileSystem()
        target.putDir("/photos")

        val res = moveEntries(
            source = source,
            paths = listOf("/photos"),
            target = target,
            directory = "/",
            conflict = {
                source.putFile("/photos/b.txt", "new file created while conflict dialog shown")
                ConflictChoice.Replace
            },
            progress = {},
        )

        assertNotNull(res.failure)
        assertEquals(0, res.completed)
        assertTrue(source.recursiveDeleteCalls.isEmpty())
        assertTrue(source.removeFileCalls.isEmpty())
        assertTrue(source.removeDirCalls.isEmpty())
        assertNotNull(source.stat("/photos/a.txt"))
        assertNotNull(source.stat("/photos/b.txt"))
        assertNull(target.stat("/photos/a.txt"))
        assertNull(target.stat("/photos/b.txt"))
    }

    @Test
    fun `cross-tree move preserves file added between copy and rmdir`() = runBlocking {
        val source = InMemoryFileSystem()
        source.putFile("/photos/a.txt", "old")
        val target = InMemoryFileSystem()
        target.putDir("/dst")

        source.onBeforeRemoveDir = { path ->
            if (path == "/photos") {
                source.putFile("/photos/late.txt", "arrived right before rmdir")
            }
        }

        val res = moveEntries(source, listOf("/photos"), target, "/dst", { ConflictChoice.Replace }, {})

        assertNotNull(res.failure)
        assertEquals(0, res.completed)
        assertTrue(source.recursiveDeleteCalls.isEmpty())
        assertNotNull(source.stat("/photos"))
        assertNotNull(source.stat("/photos/late.txt"))
        assertEquals("old", readMemoryFile(target, "/dst/photos/a.txt"))
    }

    @Test
    fun `cross-tree move keeps same-size same-mtime modified source file`() = runBlocking {
        val source = InMemoryFileSystem()
        source.putFile("/src/a.txt", "old")
        source.putFile("/src/b.txt", "two")
        val target = InMemoryFileSystem()
        target.putDir("/dst")

        // Mutate a.txt with identical size (3 bytes) and identical modifiedAt (1L) after copying b.txt.
        var mutated = false
        source.onAfterRead = { path ->
            if (path == "/src/b.txt" && !mutated) {
                mutated = true
                source.putFile("/src/a.txt", "NEW")
            }
        }

        val res = moveEntries(source, listOf("/src/a.txt", "/src/b.txt"), target, "/dst", { ConflictChoice.Replace }, {})

        assertNotNull(res.failure)
        assertEquals(0, res.completed)
        assertTrue(source.recursiveDeleteCalls.isEmpty())
        assertEquals("NEW", readMemoryFile(source, "/src/a.txt"))
        assertEquals("two", readMemoryFile(source, "/src/b.txt"))
        assertEquals("old", readMemoryFile(target, "/dst/a.txt"))
    }

    @Test
    fun `move aborts when source entry changes kind symlink target or disappears before cleanup`() = runBlocking {
        // 1) Regular file replaced with a directory after copy.
        val srcKind = InMemoryFileSystem()
        srcKind.putFile("/src/a.txt", "data")
        val dstKind = InMemoryFileSystem()
        dstKind.putDir("/dst")
        srcKind.onAfterRead = { path ->
            if (path == "/src/a.txt") {
                srcKind.root.children["src"]?.let { (it as InMemoryFileSystem.Node.Dir).children.remove("a.txt") }
                srcKind.putFile("/src/a.txt/nested.txt", "replaced")
            }
        }
        val kindRes = moveEntries(srcKind, listOf("/src/a.txt"), dstKind, "/dst", { ConflictChoice.Replace }, {})
        assertNotNull(kindRes.failure)
        assertTrue(srcKind.recursiveDeleteCalls.isEmpty())
        assertNotNull(srcKind.stat("/src/a.txt/nested.txt"))

        // 2) Directory swapped for symlink pointing outside after copy.
        val srcLink = InMemoryFileSystem()
        srcLink.putFile("/src/dir/a.txt", "data")
        srcLink.putFile("/outside/keep.txt", "keep")
        val dstLink = InMemoryFileSystem()
        dstLink.putDir("/dst")
        var swapped = false
        srcLink.onAfterRead = { path ->
            if (path == "/src/dir/a.txt" && !swapped) {
                swapped = true
                (srcLink.root.children["src"] as InMemoryFileSystem.Node.Dir).children.remove("dir")
                srcLink.putLink("/src/dir", "/outside")
            }
        }
        val linkRes = moveEntries(srcLink, listOf("/src/dir"), dstLink, "/dst", { ConflictChoice.Replace }, {})
        assertNotNull(linkRes.failure)
        assertTrue(srcLink.recursiveDeleteCalls.isEmpty())
        assertEquals(FileKind.Link, srcLink.stat("/src/dir")!!.kind)
        assertNotNull(srcLink.stat("/outside/keep.txt"))

        // 3) Symlink target changed while conflict dialog is open.
        val srcTarget = InMemoryFileSystem()
        srcTarget.putLink("/src/lnk", "old-target")
        val dstTarget = InMemoryFileSystem()
        dstTarget.putFile("/dst/lnk", "existing")
        val targetRes = moveEntries(
            srcTarget,
            listOf("/src/lnk"),
            dstTarget,
            "/dst",
            {
                srcTarget.putLink("/src/lnk", "new-target")
                ConflictChoice.Replace
            },
            {},
        )
        assertNotNull(targetRes.failure)
        assertEquals("new-target", srcTarget.stat("/src/lnk")!!.linkTarget)
        assertEquals("existing", readMemoryFile(dstTarget, "/dst/lnk"))

        // 4) Source disappears before cleanup.
        val srcGone = InMemoryFileSystem()
        srcGone.putFile("/src/a.txt", "data")
        val dstGone = InMemoryFileSystem()
        dstGone.putDir("/dst")
        var deleted = false
        srcGone.onAfterRead = { path ->
            if (path == "/src/a.txt" && !deleted) {
                deleted = true
                (srcGone.root.children["src"] as InMemoryFileSystem.Node.Dir).children.remove("a.txt")
            }
        }
        val goneRes = moveEntries(srcGone, listOf("/src/a.txt"), dstGone, "/dst", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.NotFound, goneRes.failure)
        assertEquals(0, goneRes.completed)
    }

    @Test
    fun `same-tree copy fallback aborts safely on concurrent add and modification`() = runBlocking {
        // Rename failure fallback with new file appearing after copy.
        val fs = InMemoryFileSystem()
        fs.putFile("/src/dir/a.txt", "old")
        fs.putDir("/dst")
        fs.failRenameOn = { _, _ -> FileFailure.Failed }
        var added = false
        fs.onAfterRead = { path ->
            if (path == "/src/dir/a.txt" && !added) {
                added = true
                fs.putFile("/src/dir/new.txt", "created mid-move")
            }
        }
        val fallbackRes = moveEntries(fs, listOf("/src/dir"), fs, "/dst", { ConflictChoice.Replace }, {})
        assertNotNull(fallbackRes.failure)
        assertEquals(0, fallbackRes.completed)
        assertTrue(fs.recursiveDeleteCalls.isEmpty())
        assertNotNull(fs.stat("/src/dir/new.txt"))
        assertNotNull(fs.stat("/src/dir/a.txt"))

        // Existing destination replacement with concurrent source edit during conflict dialog keeps destination intact.
        val fs2 = InMemoryFileSystem()
        fs2.putFile("/src/doc.txt", "old")
        fs2.putFile("/dst/doc.txt/keep.txt", "dest-keep")
        val replaceRes = moveEntries(
            fs2,
            listOf("/src/doc.txt"),
            fs2,
            "/dst",
            {
                fs2.putFile("/src/doc.txt", "NEWER-CONTENT")
                ConflictChoice.Replace
            },
            {},
        )
        assertNotNull(replaceRes.failure)
        assertEquals(0, replaceRes.completed)
        assertEquals("NEWER-CONTENT", readMemoryFile(fs2, "/src/doc.txt"))
        assertEquals("dest-keep", readMemoryFile(fs2, "/dst/doc.txt/keep.txt"))
        assertTrue(fs2.recursiveDeleteCalls.isEmpty())
    }

    @Test
    fun `move cleanup rejects new Other entry and propagates cancellation and remove failures`() = runBlocking {
        // 1) New FileKind.Other added after copy blocks cleanup.
        val srcOther = InMemoryFileSystem()
        srcOther.putFile("/src/dir/a.txt", "data")
        val dstOther = InMemoryFileSystem()
        dstOther.putDir("/dst")
        var addedOther = false
        srcOther.onAfterRead = { path ->
            if (path == "/src/dir/a.txt" && !addedOther) {
                addedOther = true
                srcOther.putOther("/src/dir/fifo")
            }
        }
        val otherRes = moveEntries(srcOther, listOf("/src/dir"), dstOther, "/dst", { ConflictChoice.Replace }, {})
        assertNotNull(otherRes.failure)
        assertNotNull(srcOther.stat("/src/dir/fifo"))
        assertTrue(srcOther.recursiveDeleteCalls.isEmpty())

        // 2) Cancellation during cleanup propagates and stops deleting remaining entries.
        val srcCancel = InMemoryFileSystem()
        srcCancel.putFile("/src/dir/a.txt", "aaa")
        srcCancel.putFile("/src/dir/b.txt", "bbb")
        val dstCancel = InMemoryFileSystem()
        dstCancel.putDir("/dst")
        srcCancel.onBeforeRemoveFile = { path ->
            if (path == "/src/dir/b.txt") throw CancellationException("cancelled in cleanup")
        }
        var cancelled = false
        try {
            moveEntries(srcCancel, listOf("/src/dir"), dstCancel, "/dst", { ConflictChoice.Replace }, {})
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertNotNull(srcCancel.stat("/src/dir/b.txt"))
        assertNotNull(srcCancel.stat("/src/dir"))
        assertEquals("aaa", readMemoryFile(dstCancel, "/dst/dir/a.txt"))
        assertEquals("bbb", readMemoryFile(dstCancel, "/dst/dir/b.txt"))

        // 3) Failure removing one entry stops before removing parent directory or next top-level.
        val srcFail = InMemoryFileSystem()
        srcFail.putFile("/src/dir/a.txt", "aaa")
        srcFail.putFile("/src/second.txt", "sss")
        val dstFail = InMemoryFileSystem()
        dstFail.putDir("/dst")
        srcFail.failRemoveFileOn = { path ->
            if (path == "/src/dir/a.txt") FileFailure.PermissionDenied else null
        }
        val failRes = moveEntries(srcFail, listOf("/src/dir", "/src/second.txt"), dstFail, "/dst", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.PermissionDenied, failRes.failure)
        assertEquals(0, failRes.completed)
        assertNotNull(srcFail.stat("/src/dir/a.txt"))
        assertNotNull(srcFail.stat("/src/dir"))
        assertNotNull(srcFail.stat("/src/second.txt"))
        assertTrue(srcFail.removeDirCalls.isEmpty())
    }

    @Test
    fun `normal cross-tree and fallback moves use only single-entry cleanup`() = runBlocking {
        val src = InMemoryFileSystem()
        src.putFile("/src/dir/file.txt", "payload")
        src.putDir("/src/dir/empty")
        src.putLink("/src/dir/lnk", "../target")
        val dst = InMemoryFileSystem()
        dst.putDir("/dst")

        val res = moveEntries(src, listOf("/src/dir"), dst, "/dst", { ConflictChoice.Replace }, {})
        assertNull(res.failure)
        assertEquals(1, res.completed)
        assertTrue(src.recursiveDeleteCalls.isEmpty())
        assertNull(src.stat("/src/dir"))
        assertEquals("payload", readMemoryFile(dst, "/dst/dir/file.txt"))
        assertNotNull(dst.stat("/dst/dir/empty"))
        assertEquals("../target", dst.stat("/dst/dir/lnk")!!.linkTarget)

        // Real LocalFileSystem cross-tree move regression + race check.
        val srcDir = folder.newFolder("move-src")
        val dstDir = folder.newFolder("move-dst")
        File(srcDir, "tree/sub").mkdirs()
        File(srcDir, "tree/sub/a.txt").writeText("hello")
        File(srcDir, "tree/empty").mkdirs()
        File(dstDir, "tree").mkdirs()
        val localSrc = phoneStorageFileSystem(srcDir)
        val localDst = phoneStorageFileSystem(dstDir)

        val localRace = moveEntries(
            localSrc,
            listOf("/sdcard/tree"),
            localDst,
            "/sdcard",
            {
                File(srcDir, "tree/new.txt").writeText("keep me")
                ConflictChoice.Replace
            },
            {},
        )
        assertNotNull(localRace.failure)
        assertTrue(File(srcDir, "tree/new.txt").exists())
        assertTrue(File(srcDir, "tree/sub/a.txt").exists())

        File(srcDir, "tree/new.txt").delete()
        val localOk = moveEntries(localSrc, listOf("/sdcard/tree"), localDst, "/sdcard", { ConflictChoice.Replace }, {})
        assertNull(localOk.failure)
        assertEquals(1, localOk.completed)
        assertFalse(File(srcDir, "tree").exists())
        assertEquals("hello", File(dstDir, "tree/sub/a.txt").readText())
        assertTrue(File(dstDir, "tree/empty").isDirectory)
    }

    @Test
    fun `move aborts when source is replaced before read 1 or read 2 returns`() = runBlocking {
        for (exposeId in listOf(false, true)) {
            for (readNumber in listOf(1, 2)) {
                val src = InMemoryFileSystem().apply { exposeIdentity = exposeId }
                src.putFile("/f", "OLD")
                val dst = InMemoryFileSystem().apply { exposeIdentity = exposeId }
                src.onAfterReadCount = { path, count ->
                    if (count == readNumber) {
                        src.putFile(path, "much longer replaced version")
                    }
                }
                val res = moveEntries(src, listOf("/f"), dst, "/", { ConflictChoice.Replace }, {})
                assertEquals("exposeId=$exposeId read=$readNumber", FileFailure.Failed, res.failure)
                assertEquals("f", res.failedName)
                assertEquals(0, res.completed)
                assertTrue(src.removeFileCalls.isEmpty())
                assertEquals(28L, src.stat("/f")?.sizeBytes)
                assertEquals("much longer replaced version", readMemoryFile(src, "/f"))
                if (readNumber == 1) {
                    assertNull(dst.stat("/f"))
                } else {
                    assertEquals(3L, dst.stat("/f")?.sizeBytes)
                }
            }
        }

        // Same size, same mtime, and same content replaced with a new inode/identity during read 2.
        val srcId = InMemoryFileSystem().apply { exposeIdentity = true }
        srcId.putFile("/f", "OLD")
        val dstId = InMemoryFileSystem().apply { exposeIdentity = true }
        srcId.onAfterReadCount = { path, count ->
            if (count == 2) {
                srcId.putFile(path, "OLD")
            }
        }
        val idRes = moveEntries(srcId, listOf("/f"), dstId, "/", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.Failed, idRes.failure)
        assertEquals(0, idRes.completed)
        assertTrue(srcId.removeFileCalls.isEmpty())
        assertNotNull(srcId.stat("/f"))
    }

    @Test
    fun `move keeps source when copied destination disappears while waiting on later conflict`() = runBlocking {
        val src = InMemoryFileSystem()
        src.putFile("/a", "OLD")
        src.putFile("/b", "TWO")
        val dst = InMemoryFileSystem()
        dst.putFile("/b", "EXISTING")

        val res = moveEntries(
            src,
            listOf("/a", "/b"),
            dst,
            "/",
            {
                dst.delete("/a")
                ConflictChoice.Skip
            },
            {},
        )

        assertEquals(FileFailure.NotFound, res.failure)
        assertEquals("a", res.failedName)
        assertEquals(0, res.completed)
        assertEquals(1, res.skipped)
        assertTrue(src.removeFileCalls.isEmpty())
        assertEquals("OLD", readMemoryFile(src, "/a"))
        assertNull(dst.stat("/a"))
        assertEquals("TWO", readMemoryFile(src, "/b"))
        assertEquals("EXISTING", readMemoryFile(dst, "/b"))
    }

    @Test
    fun `move keeps source when destination file directory or link changes before cleanup`() = runBlocking {
        // 1) Destination file rewritten with same size and mtime before cleanup.
        val srcFile = InMemoryFileSystem().apply { exposeIdentity = false }
        srcFile.putFile("/a", "OLD")
        srcFile.putFile("/b", "TWO")
        val dstFile = InMemoryFileSystem().apply { exposeIdentity = false }
        dstFile.putFile("/b", "EXISTING")
        val fileRes = moveEntries(
            srcFile,
            listOf("/a", "/b"),
            dstFile,
            "/",
            {
                dstFile.putFile("/a", "NEW")
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.Failed, fileRes.failure)
        assertEquals(0, fileRes.completed)
        assertTrue(srcFile.removeFileCalls.isEmpty())
        assertEquals("OLD", readMemoryFile(srcFile, "/a"))
        assertEquals("NEW", readMemoryFile(dstFile, "/a"))

        // 2) Destination file replaced while destination verification read is returning.
        val srcDstRead = InMemoryFileSystem()
        srcDstRead.putFile("/a", "OLD")
        val dstDstRead = InMemoryFileSystem()
        dstDstRead.onAfterReadCount = { path, count ->
            if (path == "/a" && count == 1) {
                dstDstRead.putFile("/a", "replaced destination payload")
            }
        }
        val dstReadRes = moveEntries(srcDstRead, listOf("/a"), dstDstRead, "/", { ConflictChoice.Replace }, {})
        assertEquals(FileFailure.Failed, dstReadRes.failure)
        assertEquals(0, dstReadRes.completed)
        assertTrue(srcDstRead.removeFileCalls.isEmpty())
        assertEquals("OLD", readMemoryFile(srcDstRead, "/a"))
        assertEquals("replaced destination payload", readMemoryFile(dstDstRead, "/a"))

        // 3) Destination file replaced with a directory.
        val srcKind = InMemoryFileSystem()
        srcKind.putFile("/a", "OLD")
        srcKind.putFile("/b", "TWO")
        val dstKind = InMemoryFileSystem()
        dstKind.putFile("/b", "EXISTING")
        val kindRes = moveEntries(
            srcKind,
            listOf("/a", "/b"),
            dstKind,
            "/",
            {
                dstKind.delete("/a")
                dstKind.putDir("/a")
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.Failed, kindRes.failure)
        assertTrue(srcKind.removeFileCalls.isEmpty())
        assertEquals("OLD", readMemoryFile(srcKind, "/a"))

        // 4) Destination symlink target changed before cleanup.
        val srcLink = InMemoryFileSystem()
        srcLink.putLink("/lnk", "old-target")
        srcLink.putFile("/b", "TWO")
        val dstLink = InMemoryFileSystem()
        dstLink.putFile("/b", "EXISTING")
        val linkRes = moveEntries(
            srcLink,
            listOf("/lnk", "/b"),
            dstLink,
            "/",
            {
                dstLink.putLink("/lnk", "new-target")
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.Failed, linkRes.failure)
        assertTrue(srcLink.removeFileCalls.isEmpty())
        assertEquals("old-target", srcLink.stat("/lnk")?.linkTarget)
        assertEquals("new-target", dstLink.stat("/lnk")?.linkTarget)

        // 5) Destination directory loses a copied child before cleanup.
        val srcDir = InMemoryFileSystem()
        srcDir.putFile("/dir/child.txt", "data")
        srcDir.putFile("/b", "TWO")
        val dstDir = InMemoryFileSystem()
        dstDir.putFile("/b", "EXISTING")
        val dirChildRes = moveEntries(
            srcDir,
            listOf("/dir", "/b"),
            dstDir,
            "/",
            {
                dstDir.delete("/dir/child.txt")
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.NotFound, dirChildRes.failure)
        assertTrue(srcDir.removeFileCalls.isEmpty())
        assertTrue(srcDir.removeDirCalls.isEmpty())
        assertEquals("data", readMemoryFile(srcDir, "/dir/child.txt"))

        // 6) Destination directory replaced by a new empty directory (identity changed).
        val srcDirId = InMemoryFileSystem()
        srcDirId.putDir("/empty")
        srcDirId.putFile("/b", "TWO")
        val dstDirId = InMemoryFileSystem()
        dstDirId.putFile("/b", "EXISTING")
        val dirIdRes = moveEntries(
            srcDirId,
            listOf("/empty", "/b"),
            dstDirId,
            "/",
            {
                dstDirId.delete("/empty")
                dstDirId.putDir("/empty")
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.Failed, dirIdRes.failure)
        assertTrue(srcDirId.removeDirCalls.isEmpty())
        assertNotNull(srcDirId.stat("/empty"))
    }

    @Test
    fun `move supports empty files directory merge and executable bit quirks`() = runBlocking {
        // Empty file moves cleanly.
        val srcEmpty = InMemoryFileSystem()
        srcEmpty.putFile("/empty.txt", "")
        val dstEmpty = InMemoryFileSystem()
        val okEmpty = moveEntries(srcEmpty, listOf("/empty.txt"), dstEmpty, "/", { ConflictChoice.Replace }, {})
        assertNull(okEmpty.failure)
        assertEquals(1, okEmpty.completed)
        assertNull(srcEmpty.stat("/empty.txt"))
        assertEquals(0L, dstEmpty.stat("/empty.txt")?.sizeBytes)

        // Empty file replaced with non-empty data at destination aborts cleanup.
        val srcEmptyChanged = InMemoryFileSystem()
        srcEmptyChanged.putFile("/empty.txt", "")
        srcEmptyChanged.putFile("/b", "TWO")
        val dstEmptyChanged = InMemoryFileSystem()
        dstEmptyChanged.putFile("/b", "EXISTING")
        val changedEmpty = moveEntries(
            srcEmptyChanged,
            listOf("/empty.txt", "/b"),
            dstEmptyChanged,
            "/",
            {
                dstEmptyChanged.putFile("/empty.txt", "x")
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.Failed, changedEmpty.failure)
        assertTrue(srcEmptyChanged.removeFileCalls.isEmpty())
        assertEquals(0L, srcEmptyChanged.stat("/empty.txt")?.sizeBytes)

        // Merging a directory into an existing destination keeps unrelated target entries.
        val srcMerge = InMemoryFileSystem()
        srcMerge.putFile("/dir/new.txt", "new")
        val dstMerge = InMemoryFileSystem()
        dstMerge.putFile("/dir/keep.txt", "keep")
        val mergeRes = moveEntries(srcMerge, listOf("/dir"), dstMerge, "/", { ConflictChoice.Replace }, {})
        assertNull(mergeRes.failure)
        assertEquals(1, mergeRes.completed)
        assertNull(srcMerge.stat("/dir"))
        assertEquals("new", readMemoryFile(dstMerge, "/dir/new.txt"))
        assertEquals("keep", readMemoryFile(dstMerge, "/dir/keep.txt"))

        // Target filesystem that preserves executable bit: chmod before cleanup aborts removal.
        val srcExec = InMemoryFileSystem()
        srcExec.putFile("/run.sh", "#!/bin/sh\n", executable = true)
        srcExec.putFile("/b", "TWO")
        val dstExec = InMemoryFileSystem()
        dstExec.putFile("/b", "EXISTING")
        val execChanged = moveEntries(
            srcExec,
            listOf("/run.sh", "/b"),
            dstExec,
            "/",
            {
                dstExec.setFileExecutable("/run.sh", false)
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.Failed, execChanged.failure)
        assertTrue(srcExec.removeFileCalls.isEmpty())
        assertTrue(srcExec.stat("/run.sh")!!.executable)

        // Target filesystem that does not keep executable bit still moves cleanly.
        val srcDrop = InMemoryFileSystem()
        srcDrop.putFile("/run.sh", "#!/bin/sh\n", executable = true)
        val dstDrop = InMemoryFileSystem().apply { dropExecutableOnWrite = true }
        val dropRes = moveEntries(srcDrop, listOf("/run.sh"), dstDrop, "/", { ConflictChoice.Replace }, {})
        assertNull(dropRes.failure)
        assertEquals(1, dropRes.completed)
        assertNull(srcDrop.stat("/run.sh"))
        assertFalse(dstDrop.stat("/run.sh")!!.executable)
    }

    @Test
    fun `move propagates cancellation during destination check and keeps local source when target vanishes`() = runBlocking {
        // Cancellation while verifying destination file propagates without deleting source.
        val srcCancel = InMemoryFileSystem()
        srcCancel.putFile("/a", "OLD")
        val dstCancel = InMemoryFileSystem()
        dstCancel.onAfterReadCount = { path, count ->
            if (path == "/a" && count == 1) {
                throw CancellationException("cancelled verifying destination")
            }
        }
        var cancelled = false
        try {
            moveEntries(srcCancel, listOf("/a"), dstCancel, "/", { ConflictChoice.Replace }, {})
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(srcCancel.removeFileCalls.isEmpty())
        assertEquals("OLD", readMemoryFile(srcCancel, "/a"))

        // Real LocalFileSystem batch move: destination /a removed while waiting on /b conflict.
        val srcDir = folder.newFolder("local-batch-src")
        val dstDir = folder.newFolder("local-batch-dst")
        File(srcDir, "a").writeText("OLD")
        File(srcDir, "b").writeText("TWO")
        File(dstDir, "b").writeText("EXISTING")
        val localSrc = phoneStorageFileSystem(srcDir)
        val localDst = phoneStorageFileSystem(dstDir)
        val localRes = moveEntries(
            localSrc,
            listOf("/sdcard/a", "/sdcard/b"),
            localDst,
            "/sdcard",
            {
                File(dstDir, "a").delete()
                ConflictChoice.Skip
            },
            {},
        )
        assertEquals(FileFailure.NotFound, localRes.failure)
        assertEquals("a", localRes.failedName)
        assertEquals(0, localRes.completed)
        assertEquals(1, localRes.skipped)
        assertEquals("OLD", File(srcDir, "a").readText())
        assertFalse(File(dstDir, "a").exists())
    }

    private suspend fun readMemoryFile(fs: FileSystem, path: String): String {
        val out = ByteArrayOutputStream()
        fs.read(path) { b, len -> out.write(b, 0, len) }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun createNonUtf8File(dir: File, rawName: ByteArray, content: String) {
        val hex = rawName.joinToString("") { "%02x".format(it) }
        val exit = try {
            ProcessBuilder(
                "python3",
                "-c",
                "import sys, os; open(os.path.join(sys.argv[1].encode(), bytes.fromhex(sys.argv[2])), 'wb').write(sys.argv[3].encode())",
                dir.absolutePath,
                hex,
                content,
            ).start().waitFor()
        } catch (e: Exception) {
            assumeNoException(e)
            return
        }
        assumeTrue("filesystem must support non-UTF-8 filenames", exit == 0)
    }
}
