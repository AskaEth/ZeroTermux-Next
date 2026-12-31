package dev.zerotermux.files.data

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.files.ConflictChoice
import dev.zerotermux.files.FileEntry
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.data.ChrootLaunch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class SuFileSystemTest {

    private fun testPaths(suPath: String? = "/system/bin/su") = RuntimePaths(
        nativeLibraryDir = "/data/app/lib/arm64",
        filesDir = "/data/user/0/dev.zerotermux/files",
        prootTempDir = "/data/user/0/dev.zerotermux/files/proot-tmp",
        chrootNgTempDir = "/data/user/0/dev.zerotermux/files/cng-tmp",
        suPath = suPath,
        environment = mapOf("PATH" to "/system/bin"),
        termuxApp = TEST_TERMUX_APP,
    )

    @Test
    fun normalizeDisplayPathClampsDotDotAtRoot() {
        assertEquals("/", SuFileSystem.normalizeDisplayPath("/"))
        assertEquals("/", SuFileSystem.normalizeDisplayPath("/../.."))
        assertEquals("/etc/hosts", SuFileSystem.normalizeDisplayPath("/a/../etc/./hosts"))
        assertEquals("/sdcard", SuFileSystem.normalizeDisplayPath("/../../sdcard/"))
    }

    @Test
    fun normalizeDisplayPathRejectsRelativeOrNul() {
        expectFailure(FileFailure.NotFound) { SuFileSystem.normalizeDisplayPath("relative/path") }
        expectFailure(FileFailure.NotFound) { SuFileSystem.normalizeDisplayPath("/bad\u0000name") }
    }

    @Test
    fun chrootMountRelativePathsHandlesAliasesAndEscapes() {
        val rootfs = "/data/data/dev.zerotermux/files/environments/1/rootfs"
        val mounts = """
            tmpfs /data/data/dev.zerotermux/files/environments/1/rootfs/proc tmpfs rw 0 0
            /dev/fuse /data/user/0/dev.zerotermux/files/environments/1/rootfs/sdcard fuse rw 0 0
            /dev/block/dm-0 /data_mirror/data_ce/null/0/dev.zerotermux/files/environments/1/rootfs/mnt/with\040space ext4 rw 0 0
            tmpfs /data/data/dev.zerotermux/files/environments/2/rootfs/proc tmpfs rw 0 0
        """.trimIndent()
        val rels = ChrootLaunch.mountRelativePaths(rootfs, mounts)
        assertEquals(setOf("/proc", "/sdcard", "/mnt/with space"), rels)
    }

    @Test
    fun parseListOutputHandlesNewlinesNonUtf8LinksAndMountPoints() = runBlocking {
        val mounts = "tmpfs /sdcard/mounted tmpfs rw 0 0\n"
        val baos = ByteArrayOutputStream()
        fun writeToken(bytes: ByteArray) {
            baos.write(bytes)
            baos.write(0)
        }
        fun writeStr(s: String) = writeToken(s.toByteArray(Charsets.UTF_8))

        writeStr(mounts)
        // 1) Regular file with newline in name
        writeStr("81b6|123|1700000000")
        writeStr("line1\nline2.txt")
        // 2) Directory that is a mount point
        writeStr("41ff|4096|1700000001")
        writeStr("mounted")
        // 3) File with non-UTF-8 bytes in name
        writeStr("81b6|5|1700000002")
        writeToken(byteArrayOf('b'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(), 0xFF.toByte()))
        // 4) Symlink to directory with newline in target
        writeStr("a1ff|10|1700000003")
        writeStr("link_dir")
        writeStr("dir\ntarget")
        writeStr("1")

        val fakeRunner = RecordingRunner(onRun = {
            SuCommandResult(true, false, 0, baos.toByteArray(), "")
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = fakeRunner)
        val entries = fs.list("/sdcard")

        assertEquals(4, entries.size)
        assertEquals("--mount-master", fakeRunner.specs.single().arguments.single())

        val f1 = entries[0]
        assertEquals("line1\nline2.txt", f1.name)
        assertEquals("/sdcard/line1\nline2.txt", f1.path)
        assertEquals(FileKind.File, f1.kind)
        assertEquals(123L, f1.sizeBytes)
        assertEquals(1700000000_000L, f1.modifiedAt)
        assertFalse(f1.mountPoint)

        val d2 = entries[1]
        assertEquals("mounted", d2.name)
        assertEquals(FileKind.Directory, d2.kind)
        assertNull(d2.sizeBytes)
        assertTrue(d2.mountPoint)

        val f3 = entries[2]
        assertEquals(FileKind.File, f3.kind)
        assertTrue(f3.name.contains('\uFFFD'))

        val l4 = entries[3]
        assertEquals(FileKind.Link, l4.kind)
        assertEquals("dir\ntarget", l4.linkTarget)
        assertTrue(l4.linkToDirectory)
    }

    @Test
    fun chrootListMarksAliasedMountPoint() = runBlocking {
        val rootfs = "/data/data/dev.zerotermux/files/environments/7/rootfs"
        val mounts = "/dev/fuse /data/user/0/dev.zerotermux/files/environments/7/rootfs/sdcard fuse rw 0 0\n"
        val baos = ByteArrayOutputStream()
        fun writeStr(s: String) {
            baos.write(s.toByteArray(Charsets.UTF_8))
            baos.write(0)
        }
        writeStr(mounts)
        writeStr("41ff|4096|1700000010")
        writeStr("sdcard")

        val fakeRunner = RecordingRunner(onRun = {
            SuCommandResult(true, false, 0, baos.toByteArray(), "")
        })
        val fs = SuFileSystem.chroot(rootfs, busy = { false }, pathsProvider = { testPaths() }, runner = fakeRunner)
        val entries = fs.list("/")
        assertEquals(1, entries.size)
        assertEquals("/sdcard", entries[0].path)
        assertTrue(entries[0].mountPoint)
    }

    @Test
    fun statAndListDecodeOwnerExecuteBitOnlyForRegularFiles() = runBlocking {
        val fixtures = linkedMapOf(
            "exec.sh" to ("81ed|12|14" to true),        // 0100755: regular file, owner+group+other exec
            "owner-exec.sh" to ("81c0|12|14" to true),  // 0100700: regular file, owner exec only
            "plain.txt" to ("81a4|12|14" to false),     // 0100644: regular file, not exec
            "group-exec.sh" to ("8188|12|14" to false), // 0100610: regular file, group exec only
            "no-owner.sh" to ("81ad|12|14" to false),   // 0100655: regular file, group+other exec only
            "dir" to ("41ed|4096|14" to false),         // 0040755: directory
            "link" to ("a1ff|4|14" to false),           // 0120777: symlink
            "fifo" to ("11ed|0|14" to false),           // 0010755: special file
        )
        val listReply = ByteArrayOutputStream().apply {
            fun writeStr(s: String) {
                write(s.toByteArray(Charsets.UTF_8))
                write(0)
            }
            writeStr("")
            for ((name, metaAndExpected) in fixtures) {
                writeStr(metaAndExpected.first)
                writeStr(name)
                if (name == "link") {
                    writeStr("dest")
                    writeStr("0")
                }
            }
        }.toByteArray()

        val payload = "test-content".toByteArray(Charsets.UTF_8)
        val runner = RecordingRunner(
            onRun = { spec ->
                val cmd = commandLine(spec)
                if (" ls " in cmd) {
                    SuCommandResult(true, false, 0, listReply, "")
                } else {
                    val name = cmd.trim().substringAfterLast('/')
                    val meta = fixtures.getValue(name).first
                    val reply = if (name == "link") "\u0000$meta\u0000dest\u00000\u0000" else "\u0000$meta\u0000"
                    SuCommandResult(true, false, 0, reply.toByteArray(Charsets.UTF_8), "")
                }
            },
            onStreamRead = { _, sink ->
                sink(payload, payload.size)
                SuReadResult(true, false, 0, payload.size.toLong(), "", complete = true)
            },
        )
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)

        val listed = fs.list("/").associateBy { it.name }
        for ((name, metaAndExpected) in fixtures) {
            val expected = metaAndExpected.second
            assertEquals("list executable mismatch for $name", expected, listed.getValue(name).executable)
            assertEquals("stat executable mismatch for $name", expected, fs.stat("/$name")!!.executable)
        }

        val writtenExec = mutableMapOf<String, Boolean>()
        val target = object : FileSystem {
            override val top: String = "/"
            override suspend fun start(): String = "/"
            override suspend fun list(directory: String): List<FileEntry> = emptyList()
            override suspend fun stat(path: String): FileEntry? = null
            override suspend fun makeDirectory(path: String) = Unit
            override suspend fun rename(path: String, target: String) = Unit
            override suspend fun delete(path: String, onRemoved: (String) -> Unit) = Unit
            override suspend fun removeFile(path: String, noFollowFrom: String?) = Unit
            override suspend fun removeEmptyDirectory(path: String, noFollowFrom: String?) = Unit
            override suspend fun makeLink(path: String, target: String) = Unit
            override suspend fun read(path: String, sink: suspend (ByteArray, Int) -> Unit): Long = 0L
            override suspend fun write(
                path: String,
                executable: Boolean,
                source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
            ) {
                source { _, _ -> }
                writtenExec[path] = executable
            }
        }
        val filesToCopy = listOf("/exec.sh", "/owner-exec.sh", "/plain.txt", "/group-exec.sh", "/no-owner.sh")
        val result = copyEntries(fs, filesToCopy, target, "/dst", { ConflictChoice.Replace }, {})
        assertNull(result.failure)
        assertEquals(filesToCopy.size, result.completed)
        assertEquals(
            mapOf(
                "/dst/exec.sh" to true,
                "/dst/owner-exec.sh" to true,
                "/dst/plain.txt" to false,
                "/dst/group-exec.sh" to false,
                "/dst/no-owner.sh" to false,
            ),
            writtenExec,
        )
    }

    private fun withReply(reply: String) = SuFileSystem.phone(
        pathsProvider = { testPaths() },
        runner = RecordingRunner(onRun = { SuCommandResult(true, false, 0, reply.toByteArray(), "") }),
    )

    @Test
    fun noReplyIsNotAnEmptyDirectory() = runBlocking {
        expectSuspendFailure(FileFailure.Failed) { withReply("").list("/sdcard") }
    }

    @Test
    fun noReplyIsNotAMissingPath() = runBlocking {
        expectSuspendFailure(FileFailure.Failed) { withReply("").stat("/root") }
    }

    @Test
    fun theMountTableAloneMeansAnEmptyDirectoryOrAMissingPath() = runBlocking {
        for (reply in listOf("\u0000", "tmpfs / tmpfs rw 0 0\n\u0000")) {
            val fs = withReply(reply)
            assertTrue(fs.list("/sdcard").isEmpty())
            assertNull(fs.stat("/missing"))
        }
    }

    @Test
    fun truncatedRecordsDoNotProducePartialResults() = runBlocking {
        val complete = "\u000081a4|4|20\u0000file\u0000"
        for (tail in listOf("81a4|0|20\u0000", "81a4|0|20\u0000cut", "a1ff|1|20\u0000link\u0000x\u0000")) {
            expectSuspendFailure(FileFailure.Failed) { withReply(complete + tail).list("/") }
        }
        expectSuspendFailure(FileFailure.Failed) { withReply("\u0000a1ff|1|20\u0000x\u0000").stat("/link") }
    }

    @Test
    fun deleteStopsBeforeRemovalWhenResolveGivesNoPath() = runBlocking {
        for (reply in listOf("", "\u0000", "/truncated", "/first\u0000/second\u0000", "/\u0000", "/a/..\u0000")) {
            val runner = RecordingRunner(onRun = { SuCommandResult(true, false, 0, reply.toByteArray(), "") })
            val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
            expectSuspendFailure(FileFailure.Failed) { fs.delete("/file") }
            assertEquals(1, runner.specs.size)
        }
    }

    @Test
    fun malformedFieldsFailEvenWithAnIntactTerminator() = runBlocking {
        for (meta in listOf("81a4||20", "81a4|4|x", "81a4|4|20|extra")) {
            expectSuspendFailure(FileFailure.Failed) { withReply("\u0000$meta\u0000").stat("/file") }
        }
        expectSuspendFailure(FileFailure.Failed) { withReply("\u000081a4|4|20\u0000..\u0000").list("/") }
        expectSuspendFailure(FileFailure.Failed) { withReply("\u0000a1ff|1|20\u0000x\u00002\u0000").stat("/link") }
    }

    @Test
    fun resolvedDeletionMustStayBelowTheChrootRoot() = runBlocking {
        for (path in listOf("/rootfs", "/rootfs-other/file", "/rootfs/../etc")) {
            val runner = RecordingRunner(onRun = { SuCommandResult(true, false, 0, "$path\u0000".toByteArray(), "") })
            val fs = SuFileSystem.chroot("/rootfs", busy = { false }, pathsProvider = { testPaths() }, runner = runner)
            expectSuspendFailure(FileFailure.Failed) { fs.delete("/file") }
            assertEquals(1, runner.specs.size)
        }
    }

    private fun error(errno: String, step: String = "open") =
        "ztroot-error cmd=x step=$step errno=$errno subject=/x message=text\n"

    @Test
    fun failureMappingFollowsTheProgramsErrnoName() {
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, error("ENOENT")).failure)
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, error("ENOTDIR")).failure)
        assertEquals(FileFailure.AlreadyExists, SuFileSystem.mapFailure(1, error("EEXIST", "create")).failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, error("EACCES")).failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, error("EROFS")).failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, error("EPERM")).failure)
        assertEquals(FileFailure.NoSpace, SuFileSystem.mapFailure(1, error("ENOSPC", "write")).failure)
        assertEquals(FileFailure.NoSpace, SuFileSystem.mapFailure(1, error("EDQUOT", "write")).failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("EXDEV", "rename")).failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("ELOOP", "resolve")).failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("EISDIR")).failure)
    }

    @Test
    fun theWordsOfTheSystemMessageDoNotDecideTheFailure() {
        // toybox's mv once blamed a missing source on a read-only file system; the program's
        // errno name is the only thing read.
        val line = "ztroot-error cmd=rename step=stat errno=ENOENT subject=/x message=Read-only file system\n"
        assertEquals(FileFailure.NotFound, SuFileSystem.mapFailure(1, line).failure)
    }

    @Test
    fun theMountGuardMapsToMountPoint() {
        val line = "ztroot-error cmd=rm-tree step=mounts errno=EBUSY subject=/r message=Mounts remain under /r\n"
        assertEquals(FileFailure.MountPoint, SuFileSystem.mapFailure(1, line).failure)
        // The same errno at another step is an ordinary failure.
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(1, error("EBUSY", "unlink")).failure)
    }

    @Test
    fun withoutAnErrorLineSuRefusedTheProgram() {
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(1, "su: uid 10214 not allowed to su").failure)
        assertEquals(FileFailure.PermissionDenied, SuFileSystem.mapFailure(127, "inaccessible or not found").failure)
        assertEquals(FileFailure.Failed, SuFileSystem.mapFailure(2, "usage: ztroot ls").failure)
    }

    @Test
    fun missingOrTimedOutSuMapsToPermissionDenied() = runBlocking {
        val noSu = SuFileSystem.phone(pathsProvider = { testPaths(suPath = null) })
        expectSuspendFailure(FileFailure.PermissionDenied) { noSu.list("/") }

        val timeoutRunner = RecordingRunner(onRun = {
            SuCommandResult(spawned = true, timedOut = true, exitCode = null, stdout = ByteArray(0), stderr = "")
        })
        val timedOutFs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = timeoutRunner)
        expectSuspendFailure(FileFailure.PermissionDenied) { timedOutFs.list("/") }
    }

    @Test
    fun chrootWritesFailWithBusyWhenBusy() = runBlocking {
        val runner = RecordingRunner(onRun = {
            throw AssertionError("su should not run when busy")
        })
        val fs = SuFileSystem.chroot(
            rootfs = "/data/user/0/dev.zerotermux/files/environments/1/rootfs",
            busy = { true },
            pathsProvider = { testPaths() },
            runner = runner,
        )
        expectSuspendFailure(FileFailure.Busy) { fs.makeDirectory("/test") }
        expectSuspendFailure(FileFailure.Busy) { fs.rename("/a", "/b") }
        expectSuspendFailure(FileFailure.Busy) { fs.delete("/a") }
        expectSuspendFailure(FileFailure.Busy) { fs.makeLink("/a", "/b") }
        expectSuspendFailure(FileFailure.Busy) { fs.write("/a", false) {} }
    }

    private fun commandLine(spec: LaunchSpec): String = spec.stdinScript.orEmpty()

    @Test
    fun phoneCallsPassPathsAsProgramArguments() = runBlocking {
        val runner = RecordingRunner()
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        fs.makeDirectory("/data/local/tmp/it's here")
        fs.makeLink("/data/local/tmp/l", "../target dir")
        fs.rename("/data/local/tmp/a", "/data/local/tmp/b")
        val lines = runner.specs.map(::commandLine)
        val program = "/data/app/lib/arm64/libztroot.so"
        assertEquals("exec $program mkdir '/data/local/tmp/it'\\''s here'\n", lines[0])
        assertEquals("exec $program symlink '../target dir' /data/local/tmp/l\n", lines[1])
        assertEquals("exec $program rename --guard-source /data/local/tmp/a /data/local/tmp/b\n", lines[2])
        assertTrue(runner.specs.all { it.arguments == listOf("--mount-master") })
    }

    @Test
    fun chrootCallsCarryTheRootfs() = runBlocking {
        val runner = RecordingRunner(onRun = { SuCommandResult(true, false, 0, byteArrayOf(0), "") })
        val rootfs = "/data/user/0/dev.zerotermux/files/environments/1/rootfs"
        val fs = SuFileSystem.chroot(rootfs, busy = { false }, pathsProvider = { testPaths() }, runner = runner)
        fs.stat("/etc")
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so stat --root ${rootfs.let { File(it).canonicalPath }} /etc\n",
            commandLine(runner.specs.single()),
        )
    }

    @Test
    fun deleteResolvesThenRemovesUnderTheMountGuard() = runBlocking {
        val runner = RecordingRunner(onRun = { spec ->
            if (" resolve " in commandLine(spec)) {
                SuCommandResult(true, false, 0, "/data/local/tmp/t\u0000".toByteArray(), "")
            } else {
                SuCommandResult(true, false, 0, ByteArray(0), "")
            }
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        var removed: String? = null
        fs.delete("/data/local/tmp/t") { removed = it }
        val program = "/data/app/lib/arm64/libztroot.so"
        assertEquals("exec $program resolve --exist /data/local/tmp/t\n", commandLine(runner.specs[0]))
        assertEquals(
            "exec $program rm-tree --guard /data/local/tmp/t /data/local/tmp/t\n",
            commandLine(runner.specs[1]),
        )
        assertEquals("t", removed)
    }

    @Test
    fun deleteReportsTheMountsThatBlockIt() = runBlocking {
        val runner = RecordingRunner(onRun = { spec ->
            if (" resolve " in commandLine(spec)) {
                SuCommandResult(true, false, 0, "/data/local/tmp/t\u0000".toByteArray(), "")
            } else {
                SuCommandResult(
                    true, false, 1, ByteArray(0),
                    "ztroot-error cmd=rm-tree step=mounts errno=EBUSY subject=/data/local/tmp/t message=Mounts remain\n",
                )
            }
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        expectSuspendFailure(FileFailure.MountPoint) { fs.delete("/data/local/tmp/t") }
    }

    @Test
    fun deleteOfAMissingPathIsNotFound() = runBlocking {
        val runner = RecordingRunner(onRun = {
            SuCommandResult(
                true, false, 1, ByteArray(0),
                "ztroot-error cmd=resolve step=stat errno=ENOENT subject=/x message=No such file or directory\n",
            )
        })
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        expectSuspendFailure(FileFailure.NotFound) { fs.delete("/x") }
        assertEquals(1, runner.specs.size)
    }

    @Test
    fun singleEntryRemovalUsesRemoveSubcommandAndNeverRmTree() = runBlocking {
        val runner = RecordingRunner()
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        val program = "/data/app/lib/arm64/libztroot.so"

        fs.removeFile("/data/local/tmp/dir/a.txt", noFollowFrom = "/data/local/tmp/dir")
        fs.removeEmptyDirectory("/data/local/tmp/dir", noFollowFrom = "/data/local/tmp/dir")

        assertEquals(
            "exec $program remove --file --no-follow-from /data/local/tmp/dir /data/local/tmp/dir/a.txt\n",
            commandLine(runner.specs[0]),
        )
        assertEquals(
            "exec $program remove --rmdir --no-follow-from /data/local/tmp/dir /data/local/tmp/dir\n",
            commandLine(runner.specs[1]),
        )
        assertTrue(runner.specs.none { "rm-tree" in commandLine(it) })
    }

    @Test
    fun singleEntryRemovalInChrootIncludesRootAndChecksBoundaries() = runBlocking {
        val runner = RecordingRunner()
        val rootfs = "/data/user/0/dev.zerotermux/files/environments/1/rootfs"
        val fs = SuFileSystem.chroot(rootfs, busy = { false }, pathsProvider = { testPaths() }, runner = runner)

        fs.removeFile("/tmp/work/file", noFollowFrom = "/tmp/work")
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so remove --root ${File(rootfs).canonicalPath} --file --no-follow-from /tmp/work /tmp/work/file\n",
            commandLine(runner.specs.single()),
        )

        expectSuspendFailure(FileFailure.MountPoint) { fs.removeEmptyDirectory("/") }
        expectSuspendFailure(FileFailure.Failed) {
            fs.removeFile("/other/file", noFollowFrom = "/tmp/work")
        }
        assertEquals(1, runner.specs.size)

        val busyFs = SuFileSystem.chroot(rootfs, busy = { true }, pathsProvider = { testPaths() }, runner = runner)
        expectSuspendFailure(FileFailure.Busy) { busyFs.removeFile("/tmp/a") }
        expectSuspendFailure(FileFailure.Busy) { busyFs.removeEmptyDirectory("/tmp/d") }
    }

    @Test
    fun singleEntryRemovalMapsErrorsCleanly() = runBlocking {
        val mountFs = SuFileSystem.phone(
            pathsProvider = { testPaths() },
            runner = RecordingRunner(onRun = {
                SuCommandResult(
                    true, false, 1, ByteArray(0),
                    "ztroot-error cmd=remove step=mounts errno=EBUSY subject=/d message=Directory is a mount point\n",
                )
            }),
        )
        expectSuspendFailure(FileFailure.MountPoint) { mountFs.removeEmptyDirectory("/d") }

        val nonEmptyFs = SuFileSystem.phone(
            pathsProvider = { testPaths() },
            runner = RecordingRunner(onRun = {
                SuCommandResult(
                    true, false, 1, ByteArray(0),
                    "ztroot-error cmd=remove step=rmdir errno=ENOTEMPTY subject=/d message=Directory not empty\n",
                )
            }),
        )
        expectSuspendFailure(FileFailure.Failed) { nonEmptyFs.removeEmptyDirectory("/d") }

        val missingFs = SuFileSystem.phone(
            pathsProvider = { testPaths() },
            runner = RecordingRunner(onRun = {
                SuCommandResult(
                    true, false, 1, ByteArray(0),
                    "ztroot-error cmd=remove step=stat errno=ENOENT subject=/f message=No such file or directory\n",
                )
            }),
        )
        expectSuspendFailure(FileFailure.NotFound) { missingFs.removeFile("/f") }
    }

    @Test
    fun aWriteSendsLengthPrefixedChunksWithoutCleanupCalls() = runBlocking {
        val runner = RecordingRunner(
            onStreamWrite = { _, source ->
                source { _, _ -> }
                SuCommandResult(true, false, 0, "DONE 0\n".toByteArray(Charsets.US_ASCII), "")
            },
        )
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        fs.write("/data/local/tmp/test.bin", executable = true) {}
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so write --exec /data/local/tmp/test.bin\n",
            commandLine(runner.specs.single()),
        )
    }

    @Test
    fun readUsesFramedOptionAndValidatesCompletion() = runBlocking {
        val incomplete = RecordingRunner(
            onStreamRead = { _, _ -> SuReadResult(true, false, 0, 0L, "", complete = false) },
        )
        val incompleteFs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = incomplete)
        expectSuspendFailure(FileFailure.Failed) { incompleteFs.read("/data/local/tmp/a") { _, _ -> } }
        assertEquals(
            "exec /data/app/lib/arm64/libztroot.so read --framed /data/local/tmp/a\n",
            commandLine(incomplete.specs.single()),
        )

        val denied = RecordingRunner(
            onStreamRead = { _, _ -> SuReadResult(true, false, 1, 0L, "", complete = false) },
        )
        expectSuspendFailure(FileFailure.PermissionDenied) {
            SuFileSystem.phone(pathsProvider = { testPaths() }, runner = denied)
                .read("/data/local/tmp/a") { _, _ -> }
        }

        val notFound = RecordingRunner(
            onStreamRead = { _, _ -> SuReadResult(true, false, 1, 0L, error("ENOENT", "open"), complete = false) },
        )
        expectSuspendFailure(FileFailure.NotFound) {
            SuFileSystem.phone(pathsProvider = { testPaths() }, runner = notFound)
                .read("/data/local/tmp/a") { _, _ -> }
        }

        val okEmpty = RecordingRunner(
            onStreamRead = { _, _ -> SuReadResult(true, false, 0, 0L, "", complete = true) },
        )
        assertEquals(
            0L,
            SuFileSystem.phone(pathsProvider = { testPaths() }, runner = okEmpty)
                .read("/data/local/tmp/empty") { _, _ -> },
        )
    }

    @Test
    fun writeRejectsUninvokedSourceAndInvalidAck() = runBlocking {
        val payload = "test-content".toByteArray(Charsets.UTF_8)
        for (badAck in listOf("", "INVALID\n", "DONE\n", "DONE 0\n", "DONE 12\r\n", "DONE 12\nEXTRA")) {
            val runner = RecordingRunner(
                onStreamWrite = { _, source ->
                    source { _, _ -> }
                    SuCommandResult(true, false, 0, badAck.toByteArray(Charsets.US_ASCII), "")
                },
            )
            val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
            expectSuspendFailure(FileFailure.Failed) {
                fs.write("/data/local/tmp/file", false) { emit -> emit(payload, payload.size) }
            }
        }
        val uninvoked = RecordingRunner(
            onStreamWrite = { _, _ ->
                SuCommandResult(true, false, 0, "DONE 0\n".toByteArray(Charsets.US_ASCII), "")
            },
        )
        expectSuspendFailure(FileFailure.Failed) {
            SuFileSystem.phone(pathsProvider = { testPaths() }, runner = uninvoked)
                .write("/data/local/tmp/empty", false) {}
        }
    }

    @Test(timeout = 20_000)
    fun realRunnerWriteRejectsMissingOrMalformedReadyAndAck() = runBlocking {
        val payload = "test-content".toByteArray(Charsets.UTF_8)
        val cases = listOf(
            "write-empty" to FileFailure.Failed,
            "write-bad" to FileFailure.Failed,
            "write-ready-no-newline" to FileFailure.Failed,
            "write-ready-crlf" to FileFailure.Failed,
            "write-ready-extra" to FileFailure.Failed,
            "write-spam-hang" to FileFailure.Failed,
            "write-denied" to FileFailure.PermissionDenied,
        )
        for ((mode, expected) in cases) {
            var sourceCalls = 0
            val fs = realHelperFs(mode)
            expectSuspendFailure(expected) {
                fs.write("/data/local/tmp/file", false) { emit ->
                    sourceCalls++
                    emit(payload, payload.size)
                }
            }
            assertEquals("source must not run for mode=$mode", 0, sourceCalls)
        }

        for (mode in listOf("write-ready-no-ack", "write-ready-wrong-ack", "write-ready-crlf-ack", "write-ready-trailing-ack")) {
            var sourceCalls = 0
            val fs = realHelperFs(mode)
            expectSuspendFailure(FileFailure.Failed) {
                fs.write("/data/local/tmp/file", false) { emit ->
                    sourceCalls++
                    emit(payload, payload.size)
                }
            }
            assertEquals("expected source to run once for mode=$mode", 1, sourceCalls)
        }

        expectSuspendFailure(FileFailure.NoSpace) {
            realHelperFs("write-denied-after-ready").write("/data/local/tmp/file", false) { emit ->
                emit(payload, payload.size)
            }
        }
        val large = ByteArray(256 * 1024) { (it % 251).toByte() }
        expectSuspendFailure(FileFailure.NoSpace) {
            realHelperFs("write-pipe-broken-with-error").write("/data/local/tmp/file", false) { emit ->
                emit(large, large.size)
            }
        }
        expectSuspendFailure(FileFailure.Failed) {
            realHelperFs("write-ok-binary").write("/data/local/tmp/file", false) { _ ->
                throw IOException("local source read failed")
            }
        }
    }

    @Test(timeout = 20_000)
    fun realRunnerWriteHandlesEmptyBinaryAndLargePayloads() = runBlocking {
        var emptyCalls = 0
        realHelperFs("write-ok-empty").write("/data/local/tmp/empty", false) {
            emptyCalls++
        }
        assertEquals(1, emptyCalls)

        val binary = ByteArray(256) { it.toByte() }
        realHelperFs("write-ok-binary").write("/data/local/tmp/bin", false) { emit ->
            emit(binary, binary.size)
        }

        val large = ByteArray(300_000) { (it * 31).toByte() }
        realHelperFs("write-ok-large").write("/data/local/tmp/large", false) { emit ->
            var offset = 0
            while (offset < large.size) {
                val part = minOf(19_000, large.size - offset)
                emit(large.copyOfRange(offset, offset + part), part)
                offset += part
            }
        }
    }

    @Test(timeout = 20_000)
    fun realRunnerReadRejectsTruncatedMalformedAndPreservesErrors() = runBlocking {
        for (mode in listOf(
            "read-empty-no-frame",
            "read-truncated-header",
            "read-truncated-body",
            "read-missing-terminator",
            "read-trailing-garbage",
            "read-oversized-frame",
        )) {
            expectSuspendFailure(FileFailure.Failed) {
                realHelperFs(mode).read("/data/local/tmp/file") { _, _ -> }
            }
        }
        expectSuspendFailure(FileFailure.PermissionDenied) {
            realHelperFs("read-denied").read("/data/local/tmp/file") { _, _ -> }
        }
        expectSuspendFailure(FileFailure.NotFound) {
            realHelperFs("read-not-found").read("/data/local/tmp/file") { _, _ -> }
        }
        expectSuspendFailure(FileFailure.Failed) {
            realHelperFs("read-error-mid-stream").read("/data/local/tmp/file") { _, _ -> }
        }
    }

    @Test(timeout = 20_000)
    fun realRunnerReadHandlesEmptyBinaryAndLargePayloads() = runBlocking {
        val emptyOut = ByteArrayOutputStream()
        assertEquals(
            0L,
            realHelperFs("read-ok-empty").read("/data/local/tmp/empty") { buf, len ->
                emptyOut.write(buf, 0, len)
            },
        )
        assertEquals(0, emptyOut.size())

        val binary = ByteArray(256) { it.toByte() }
        val binaryOut = ByteArrayOutputStream()
        assertEquals(
            binary.size.toLong(),
            realHelperFs("read-ok-binary").read("/data/local/tmp/bin") { buf, len ->
                binaryOut.write(buf, 0, len)
            },
        )
        assertArrayEquals(binary, binaryOut.toByteArray())

        val expectedDigest = MessageDigest.getInstance("SHA-256")
        val actualDigest = MessageDigest.getInstance("SHA-256")
        val expectedLarge = ByteArray(300_000) { (it * 31).toByte() }
        expectedDigest.update(expectedLarge)
        var count = 0L
        var maxChunk = 0
        val bytesRead = realHelperFs("read-ok-large").read("/data/local/tmp/large") { buf, len ->
            actualDigest.update(buf, 0, len)
            count += len
            maxChunk = maxOf(maxChunk, len)
        }
        assertEquals(expectedLarge.size.toLong(), bytesRead)
        assertEquals(expectedLarge.size.toLong(), count)
        assertTrue("expected streaming chunks, got maxChunk=$maxChunk", maxChunk <= 16 * 1024)
        assertArrayEquals(expectedDigest.digest(), actualDigest.digest())
    }

    @Test(timeout = 20_000)
    fun realRunnerEnforcesTimeoutAndCancellation() = runBlocking {
        val readTimeout = ProcessSuCommandRunner.streamRead(helperSpec("hang"), idleTimeoutMs = 300L) { _, _ -> }
        assertTrue(readTimeout.timedOut)
        assertFalse(readTimeout.complete)

        val writeTimeout = ProcessSuCommandRunner.streamWrite(helperSpec("hang"), timeoutMs = 300L) {}
        assertTrue(writeTimeout.timedOut)
        assertEquals(0, writeTimeout.stdout.size)

        val readJob = launch {
            ProcessSuCommandRunner.streamRead(helperSpec("hang"), idleTimeoutMs = 15_000L) { _, _ -> }
        }
        delay(200L)
        readJob.cancel()
        readJob.join()
        assertTrue(readJob.isCancelled)

        val writeJob = launch {
            ProcessSuCommandRunner.streamWrite(helperSpec("write-hang-after-ready"), timeoutMs = 15_000L) { emit ->
                val data = "hello".toByteArray(Charsets.UTF_8)
                emit(data, data.size)
            }
        }
        delay(200L)
        writeJob.cancel()
        writeJob.join()
        assertTrue(writeJob.isCancelled)
    }

    private fun helperSpec(mode: String): LaunchSpec {
        val javaHome = System.getProperty("java.home")
        val javaExe = File(javaHome, "bin/java.exe").takeIf { it.isFile }
            ?: File(javaHome, "bin/java")
        return LaunchSpec(
            executable = javaExe.path,
            arguments = listOf("-cp", System.getProperty("java.class.path"), SuStreamTestHelper::class.java.name, mode),
            environment = emptyMap(),
            workingDirectory = File(".").canonicalPath,
            stdinScript = "",
        )
    }

    private fun realHelperFs(mode: String): SuFileSystem {
        val runner = object : SuCommandRunner {
            override suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult =
                ProcessSuCommandRunner.run(helperSpec(mode), timeoutMs)

            override suspend fun streamRead(
                spec: LaunchSpec,
                idleTimeoutMs: Long,
                sink: suspend (ByteArray, Int) -> Unit,
            ): SuReadResult = ProcessSuCommandRunner.streamRead(helperSpec(mode), idleTimeoutMs, sink)

            override suspend fun streamWrite(
                spec: LaunchSpec,
                timeoutMs: Long,
                source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
            ): SuCommandResult = ProcessSuCommandRunner.streamWrite(helperSpec(mode), timeoutMs, source)
        }
        return SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
    }

    @Test
    fun aCancelledWriteIsLeftToTheProgram() = runBlocking {
        val runner = RecordingRunner(
            onStreamWrite = { _, _ -> throw CancellationException("cancelled") },
        )
        val fs = SuFileSystem.phone(pathsProvider = { testPaths() }, runner = runner)
        var cancelled = false
        try {
            fs.write("/data/local/tmp/test.bin", false) {}
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        // No second su call: the program drops its temporary file when the framed input ends early.
        assertEquals(1, runner.specs.size)
    }

    private class RecordingRunner(
        private val onRun: (LaunchSpec) -> SuCommandResult = {
            SuCommandResult(true, false, 0, ByteArray(0), "")
        },
        private val onStreamRead: suspend (LaunchSpec, suspend (ByteArray, Int) -> Unit) -> SuReadResult = { _, _ ->
            SuReadResult(true, false, 0, 0L, "", complete = true)
        },
        private val onStreamWrite: suspend (LaunchSpec, suspend (suspend (ByteArray, Int) -> Unit) -> Unit) -> SuCommandResult = { _, source ->
            source { _, _ -> }
            SuCommandResult(true, false, 0, "DONE 0\n".toByteArray(Charsets.US_ASCII), "")
        },
    ) : SuCommandRunner {
        val specs = mutableListOf<LaunchSpec>()

        override suspend fun run(spec: LaunchSpec, timeoutMs: Long): SuCommandResult {
            specs += spec
            return onRun(spec)
        }

        override suspend fun streamRead(
            spec: LaunchSpec,
            idleTimeoutMs: Long,
            sink: suspend (ByteArray, Int) -> Unit,
        ): SuReadResult {
            specs += spec
            return onStreamRead(spec, sink)
        }

        override suspend fun streamWrite(
            spec: LaunchSpec,
            timeoutMs: Long,
            source: suspend (suspend (ByteArray, Int) -> Unit) -> Unit,
        ): SuCommandResult {
            specs += spec
            return onStreamWrite(spec, source)
        }
    }

    private inline fun expectFailure(expected: FileFailure, block: () -> Unit) {
        try {
            block()
            fail("Expected $expected")
        } catch (e: FileOperationException) {
            assertEquals(expected, e.failure)
        }
    }

    private suspend inline fun expectSuspendFailure(expected: FileFailure, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $expected")
        } catch (e: FileOperationException) {
            assertEquals(expected, e.failure)
        }
    }
}

/**
 * Helper process launched by [SuFileSystemTest] to exercise [ProcessSuCommandRunner] over real
 * OS pipes without depending on a device `su` binary or shell tools.
 */
object SuStreamTestHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.firstOrNull().orEmpty()
        val out = System.out
        val err = System.err
        when (mode) {
            "write-empty" -> Unit
            "write-bad" -> writeAscii(out, "INVALID\n")
            "write-ready-no-newline" -> writeAscii(out, "READY")
            "write-ready-crlf" -> writeAscii(out, "READY\r\n")
            "write-ready-extra" -> writeAscii(out, "READY \n")
            "write-spam-hang" -> {
                writeAscii(out, "INVALID\n")
                val spam = ByteArray(16 * 1024) { 'X'.code.toByte() }
                while (true) {
                    out.write(spam)
                    out.flush()
                }
            }
            "write-denied" -> kotlin.system.exitProcess(1)
            "write-ready-no-ack" -> {
                writeAscii(out, "READY\n")
                drainFrames(System.`in`)
            }
            "write-ready-wrong-ack" -> {
                writeAscii(out, "READY\n")
                drainFrames(System.`in`)
                writeAscii(out, "DONE 0\n")
            }
            "write-ready-crlf-ack" -> {
                writeAscii(out, "READY\n")
                val total = drainFrames(System.`in`)
                writeAscii(out, "DONE $total\r\n")
            }
            "write-ready-trailing-ack" -> {
                writeAscii(out, "READY\n")
                val total = drainFrames(System.`in`)
                writeAscii(out, "DONE $total\nEXTRA")
            }
            "write-denied-after-ready" -> {
                writeAscii(out, "READY\n")
                drainFrames(System.`in`)
                err.print("ztroot-error cmd=write step=write errno=ENOSPC subject=/x message=No space left on device\n")
                err.flush()
                kotlin.system.exitProcess(1)
            }
            "write-pipe-broken-with-error" -> {
                writeAscii(out, "READY\n")
                err.print("ztroot-error cmd=write step=write errno=ENOSPC subject=/x message=No space left on device\n")
                err.flush()
                kotlin.system.exitProcess(1)
            }
            "write-hang-after-ready" -> {
                writeAscii(out, "READY\n")
                drainFrames(System.`in`)
                Thread.sleep(60_000L)
            }
            "write-ok-empty" -> {
                writeAscii(out, "READY\n")
                val total = drainFrames(System.`in`)
                if (total != 0L) kotlin.system.exitProcess(3)
                writeAscii(out, "DONE 0\n")
            }
            "write-ok-binary" -> {
                writeAscii(out, "READY\n")
                val expected = ByteArray(256) { it.toByte() }
                val actual = readFramesBytes(System.`in`)
                if (!actual.contentEquals(expected)) kotlin.system.exitProcess(3)
                writeAscii(out, "DONE ${actual.size}\n")
            }
            "write-ok-large" -> {
                writeAscii(out, "READY\n")
                val expected = ByteArray(300_000) { (it * 31).toByte() }
                val digest = MessageDigest.getInstance("SHA-256")
                val total = drainFrames(System.`in`, digest)
                val expectedDigest = MessageDigest.getInstance("SHA-256").digest(expected)
                if (total != expected.size.toLong() || !digest.digest().contentEquals(expectedDigest)) {
                    kotlin.system.exitProcess(3)
                }
                writeAscii(out, "DONE $total\n")
            }
            "read-empty-no-frame" -> Unit
            "read-truncated-header" -> {
                out.write(byteArrayOf(0, 1))
                out.flush()
            }
            "read-truncated-body" -> {
                writeFrameHeader(out, 12)
                out.write("12345".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
            }
            "read-missing-terminator" -> {
                writeFrame(out, "test-content".toByteArray(StandardCharsets.US_ASCII))
            }
            "read-trailing-garbage" -> {
                writeFrameHeader(out, 0)
                out.write('!'.code)
                out.flush()
            }
            "read-oversized-frame" -> {
                writeFrameHeader(out, 0x7fffffff)
                out.flush()
            }
            "read-denied" -> kotlin.system.exitProcess(1)
            "read-not-found" -> {
                err.print("ztroot-error cmd=read step=open errno=ENOENT subject=/x message=No such file or directory\n")
                err.flush()
                kotlin.system.exitProcess(1)
            }
            "read-error-mid-stream" -> {
                writeFrame(out, "partial".toByteArray(StandardCharsets.US_ASCII))
                err.print("ztroot-error cmd=read step=read errno=EIO subject=/x message=Input/output error\n")
                err.flush()
                kotlin.system.exitProcess(1)
            }
            "read-ok-empty" -> {
                writeFrameHeader(out, 0)
                out.flush()
            }
            "read-ok-binary" -> {
                val binary = ByteArray(256) { it.toByte() }
                writeFrame(out, binary.copyOfRange(0, 100))
                writeFrame(out, binary.copyOfRange(100, 256))
                writeFrameHeader(out, 0)
                out.flush()
            }
            "read-ok-large" -> {
                val large = ByteArray(300_000) { (it * 31).toByte() }
                var offset = 0
                while (offset < large.size) {
                    val part = minOf(65_536, large.size - offset)
                    writeFrame(out, large.copyOfRange(offset, offset + part))
                    offset += part
                }
                writeFrameHeader(out, 0)
                out.flush()
            }
            "hang" -> Thread.sleep(60_000L)
            else -> kotlin.system.exitProcess(2)
        }
    }

    private fun writeAscii(out: java.io.PrintStream, text: String) {
        out.write(text.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun writeFrameHeader(out: java.io.PrintStream, length: Int) {
        out.write(
            byteArrayOf(
                (length ushr 24).toByte(),
                (length ushr 16).toByte(),
                (length ushr 8).toByte(),
                length.toByte(),
            ),
        )
    }

    private fun writeFrame(out: java.io.PrintStream, bytes: ByteArray) {
        writeFrameHeader(out, bytes.size)
        out.write(bytes)
        out.flush()
    }

    private fun readExact(stream: InputStream, buf: ByteArray, size: Int): Boolean {
        var have = 0
        while (have < size) {
            val n = stream.read(buf, have, size - have)
            if (n < 0) return false
            have += n
        }
        return true
    }

    private fun drainFrames(stream: InputStream, digest: MessageDigest? = null): Long {
        val header = ByteArray(4)
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            if (!readExact(stream, header, 4)) kotlin.system.exitProcess(4)
            var length = ((header[0].toLong() and 0xffL) shl 24) or
                ((header[1].toLong() and 0xffL) shl 16) or
                ((header[2].toLong() and 0xffL) shl 8) or
                (header[3].toLong() and 0xffL)
            if (length == 0L) return total
            while (length > 0L) {
                val want = minOf(length, buf.size.toLong()).toInt()
                val n = stream.read(buf, 0, want)
                if (n < 0) kotlin.system.exitProcess(4)
                digest?.update(buf, 0, n)
                total += n
                length -= n
            }
        }
    }

    private fun readFramesBytes(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteArray(4)
        val buf = ByteArray(16 * 1024)
        while (true) {
            if (!readExact(stream, header, 4)) kotlin.system.exitProcess(4)
            var length = ((header[0].toLong() and 0xffL) shl 24) or
                ((header[1].toLong() and 0xffL) shl 16) or
                ((header[2].toLong() and 0xffL) shl 8) or
                (header[3].toLong() and 0xffL)
            if (length == 0L) return out.toByteArray()
            while (length > 0L) {
                val want = minOf(length, buf.size.toLong()).toInt()
                val n = stream.read(buf, 0, want)
                if (n < 0) kotlin.system.exitProcess(4)
                out.write(buf, 0, n)
                length -= n
            }
        }
    }
}
