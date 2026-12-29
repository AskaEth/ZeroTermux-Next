package dev.zerotermux.environment.data

import dev.zerotermux.runtime.ZtRootHost
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `ztroot recover` run for real on the host. The mount table and the process table are
 * fixtures (the program reads them from `ZTROOT_MOUNTINFO_FILE` and `ZTROOT_PROC_DIR`
 * in host builds), and `ZTROOT_UMOUNT2_LOG` turns umount2 into a fixture that records
 * the flags and drops the mount from the table; killing is real, on `sleep` children.
 */
class ZtRootRecoverTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val children = mutableListOf<Process>()

    @After
    fun reap() {
        children.forEach { it.destroyForcibly() }
    }

    /** A child that sleeps; the pid comes from the child itself, as Process.pid() is not on Android's classpath. */
    private class Sleeper(val process: Process, val pid: Long)

    private fun sleeper(): Sleeper {
        assumeTrue("sh and sleep are required", File("/bin/sh").canExecute() && File("/bin/sleep").canExecute())
        val process = ProcessBuilder("/bin/sh", "-c", "echo \$\$; exec sleep 60").start().also { children += it }
        return Sleeper(process, process.inputStream.bufferedReader().readLine().trim().toLong())
    }

    private fun mountinfo(vararg lines: String): File =
        temporaryFolder.newFile().apply { writeText(lines.joinToString("") { it + "\n" }) }

    private fun line(id: Int, mountPoint: String, fstype: String = "ext4") =
        "$id 1 8:1 / $mountPoint rw,relatime shared:1 - $fstype /dev/block rw"

    /** A process table in which pid [pid] has [root] as its root, and no other does. */
    private fun proc(vararg rootsByPid: Pair<Long, String>): File {
        val dir = temporaryFolder.newFolder()
        for ((pid, root) in rootsByPid) {
            File(dir, "$pid").mkdirs()
            ZtRootFixtures.symlink(File(dir, "$pid/root"), root)
        }
        File(dir, "self").mkdirs()
        File(dir, "not-a-pid").mkdirs()
        return dir
    }

    private fun recover(
        rootfs: File,
        info: File,
        procDir: File,
        extra: Map<String, String> = emptyMap(),
    ) = ZtRootHost.run(
        listOf("recover", rootfs.path),
        environment = mapOf("ZTROOT_MOUNTINFO_FILE" to info.path, "ZTROOT_PROC_DIR" to procDir.path) + extra,
    )

    private fun rootfs(): File = temporaryFolder.newFolder("rootfs").also {
        File(it, ".rurienv").writeText("tracking")
        File(it, ".ruri_umounted").writeText("")
        File(it, "etc").mkdirs()
    }

    /** The first of [paths] that is an executable file, or null. */
    private fun executable(vararg paths: String): String? = paths.firstOrNull { File(it).canExecute() }

    /**
     * `unshare` arguments that run [script] in a private user+mount namespace as the
     * mapped root; [params] become the positional parameters ($1, $2, ...; "sh" is $0).
     */
    private fun unshareArgs(unshare: String, script: String, vararg params: String) =
        listOf(
            unshare, "--user", "--map-root-user", "--mount", "--propagation", "private",
            "--kill-child", "/bin/sh", "-c", script, "sh",
        ) + params

    /**
     * [ZtRootHost.run] always prepends the `ztroot` binary, so it cannot launch probes
     * like `unshare`; this runs [args] directly with the same cleared environment.
     */
    private fun runProcess(args: List<String>, environment: Map<String, String> = emptyMap()): ZtRootHost.Result {
        val process = ProcessBuilder(args).apply {
            environment().clear()
            environment().putAll(environment)
        }.start()
        process.outputStream.close()
        val errors = StringBuilder()
        val errorReader = Thread { errors.append(process.errorStream.bufferedReader().readText()) }.also { it.start() }
        val stdout = process.inputStream.readBytes()
        errorReader.join()
        return ZtRootHost.Result(process.waitFor(), stdout, errors.toString())
    }

    @Test
    fun killsOnlyTheProcessesRootedAtTheDirectory() {
        val rootfs = rootfs()
        val inside = sleeper()
        val outside = sleeper()
        val result = recover(
            rootfs,
            mountinfo(line(1, "/")),
            proc(inside.pid to rootfs.canonicalPath, outside.pid to "/"),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.text.startsWith("KILLED 1\n"))
        assertTrue(inside.process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(137, inside.process.exitValue())
        assertEquals("the other process lives", false, outside.process.waitFor(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun killsAProcessRootedThroughAnAliasOfTheDirectory() {
        val rootfs = rootfs()
        val inside = sleeper()
        // The link text is not the canonical path — /proc/<pid>/root reads as "/"
        // for a pivot_root'ed process — so only the directory identity can match.
        val alias = File(temporaryFolder.root, "rootfs-alias")
        ZtRootFixtures.symlink(alias, rootfs.canonicalPath)
        val result = recover(rootfs, mountinfo(line(1, "/")), proc(inside.pid to alias.path))
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.text.startsWith("KILLED 1\n"))
        assertTrue(inside.process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(137, inside.process.exitValue())
    }

    @Test
    fun leavesProcessesRootedElsewhereAlone() {
        val rootfs = rootfs()
        val host = sleeper()
        val viaHostAlias = sleeper()
        val nested = sleeper()
        val other = sleeper()
        // An alias that resolves to the host's "/" is not the directory either.
        val hostAlias = File(temporaryFolder.root, "host-root-alias")
        ZtRootFixtures.symlink(hostAlias, "/")
        val result = recover(
            rootfs,
            mountinfo(line(1, "/")),
            proc(
                host.pid to "/",
                viaHostAlias.pid to hostAlias.path,
                nested.pid to "${rootfs.canonicalPath}/etc",
                other.pid to temporaryFolder.newFolder("elsewhere").canonicalPath,
            ),
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertTrue(result.text.startsWith("KILLED 0\n"))
        listOf(host, viaHostAlias, nested, other).forEach {
            assertEquals("still alive", false, it.process.waitFor(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun leavesVanishedProcessesAlone() {
        val rootfs = rootfs()
        val procDir = proc()
        // Both died between the directory listing and the stat: a dangling root
        // link and a pid directory with no root entry at all.
        File(procDir, "400000").mkdirs()
        ZtRootFixtures.symlink(File(procDir, "400000/root"), File(procDir, "gone").path)
        File(procDir, "400001").mkdirs()
        val result = recover(rootfs, mountinfo(line(1, "/")), procDir)
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("KILLED 0\nUNMOUNTED 0\nCLEARED\n", result.text)
    }

    @Test
    fun removesTheTrackingFilesAndNothingElse() {
        val rootfs = rootfs()
        val result = recover(rootfs, mountinfo(line(1, "/")), proc())
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("KILLED 0\nUNMOUNTED 0\nCLEARED\n", result.text)
        assertFalse(File(rootfs, ".rurienv").exists())
        assertFalse(File(rootfs, ".ruri_umounted").exists())
        assertTrue(File(rootfs, "etc").isDirectory)
    }

    @Test
    fun missingTrackingFilesAreFine() {
        val rootfs = temporaryFolder.newFolder("bare")
        assertEquals(0, recover(rootfs, mountinfo(), proc()).exitCode)
    }

    @Test
    fun aMissingDirectoryStillChangesNothing() {
        val missing = File(temporaryFolder.root, "missing")
        val result = recover(missing, mountinfo(line(1, "/")), proc())
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("KILLED 0\nUNMOUNTED 0\nCLEARED\n", result.text)
    }

    @Test
    fun mountsElsewhereAndOnSiblingNamesDoNotCount() {
        val rootfs = rootfs()
        val info = mountinfo(
            line(1, "/"),
            line(2, "${rootfs.canonicalPath}-old/proc"),
            line(3, "${rootfs.canonicalPath}2"),
            line(4, "/data/data/other.pkg/files/environments/40/rootfs/proc"),
        )
        assertEquals(0, recover(rootfs, info, proc()).exitCode)
    }

    @Test
    fun aMountItCannotDetachIsReportedAfterTheCleanup() {
        val rootfs = rootfs()
        // The fixture keeps listing the mount, as a stuck one would stay in the table.
        val mountPoint = "${rootfs.canonicalPath}/sdcard"
        val result = recover(rootfs, mountinfo(line(1, "/"), line(2, mountPoint, "fuse")), proc())
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("umount", error.step)
        assertEquals(mountPoint, error.subject)
        assertFalse("the cleanup still ran", File(rootfs, ".rurienv").exists())
        assertTrue(result.text.contains("CLEARED"))
    }

    @Test
    fun detachesEveryMountWithDetachOnly() {
        val rootfs = rootfs()
        val base = rootfs.canonicalPath
        // sdcardfs and esdfs are not "fuse"-prefixed but forward MNT_FORCE to their
        // FUSE lower superblock, and a bind keeps the source fstype: none may see it.
        val fstypes = listOf("proc", "tmpfs", "sdcardfs", "fuse", "fuse.sshfs", "esdfs", "ext4")
        val points = listOf(
            "$base/proc", "$base/proc/dev", "$base/sdcard", "$base/media",
            "$base/ssh", "$base/esp", "$base/data",
        )
        val entries = points.zip(fstypes).mapIndexed { index, (point, fstype) -> line(index + 2, point, fstype) }
        val info = mountinfo(*(listOf(line(1, "/")) + entries).toTypedArray())
        val log = temporaryFolder.newFile("umount.log")
        val result = recover(rootfs, info, proc(), mapOf("ZTROOT_UMOUNT2_LOG" to log.path))
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("KILLED 0\nUNMOUNTED ${points.size}\nCLEARED\n", result.text)
        // Deepest mounts go first: the table order reversed, flags MNT_DETACH (2) only.
        val calls = log.readLines().map { it.split('\t') }
        assertEquals(points.reversed(), calls.map { it[0] })
        assertTrue(calls.all { it.size == 2 && it[1] == "2" })
        assertEquals(listOf(line(1, "/")), info.readText().lines().filter { it.isNotBlank() })
    }

    @Test
    fun aMountThatStaysIsReportedWhileTheOthersDetach() {
        val rootfs = rootfs()
        val base = rootfs.canonicalPath
        val stuck = "$base/proc"
        val gone = "$base/data"
        val info = mountinfo(line(1, "/"), line(2, stuck, "proc"), line(3, gone, "ext4"))
        val log = temporaryFolder.newFile("umount.log")
        val result = recover(
            rootfs,
            info,
            proc(),
            mapOf("ZTROOT_UMOUNT2_LOG" to log.path, "ZTROOT_UMOUNT2_FAIL" to stuck),
        )
        assertEquals(1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("umount", error.step)
        assertEquals("EBUSY", error.errno)
        assertEquals(stuck, error.subject)
        assertFalse("the cleanup still ran", File(rootfs, ".rurienv").exists())
        assertTrue(result.text.contains("CLEARED"))
        // The good mount left the table on the first sweep; the stuck one is retried.
        val remaining = info.readText()
        assertFalse(remaining.contains(gone))
        assertTrue(remaining.contains(stuck))
        val calls = log.readLines().map { it.split('\t') }
        assertEquals(1, calls.count { it[0] == gone })
        assertTrue(calls.count { it[0] == stuck } > 1)
        assertTrue(calls.all { it.size == 2 && it[1] == "2" })
    }

    @Test
    fun aMountRecordedUnderAnAliasSpellingIsSeenToo() {
        val base = temporaryFolder.newFolder("files/environments/4")
        val rootfs = File(base, "rootfs").apply { mkdirs() }
        val alias = "/data_mirror/data_ce/null/0/other/files/environments/4/rootfs"
        val result = recover(rootfs, mountinfo(line(1, "/"), line(2, "$alias/proc", "proc")), proc())
        assertEquals(1, result.exitCode)
        assertEquals("umount", ZtRootFixtures.error(result.stderr).step)
    }

    @Test
    fun decodesTheOctalEscapesOfMountPoints() {
        val rootfs = temporaryFolder.newFolder("my rootfs")
        val escaped = rootfs.canonicalPath.replace(" ", "\\040")
        val result = recover(rootfs, mountinfo(line(1, "/"), line(2, "$escaped/proc", "proc")), proc())
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("umount", error.step)
        assertEquals("${rootfs.canonicalPath}/proc", error.subject)
    }

    @Test
    fun anUnreadableTableOrProcDirectoryFailsWithItsPath() {
        val rootfs = rootfs()
        val none = File(temporaryFolder.root, "none")
        val noTable = recover(rootfs, none, proc())
        assertEquals("read-mounts", ZtRootFixtures.error(noTable.stderr).step)
        val noProc = recover(rootfs, mountinfo(), none)
        assertEquals("read-proc", ZtRootFixtures.error(noProc.stderr).step)
        assertEquals(none.path, ZtRootFixtures.error(noProc.stderr).subject)
    }

    @Test
    fun refusesRootAndRelativePaths() {
        assertEquals(1, ZtRootHost.run(listOf("recover", "/")).exitCode)
        assertEquals(1, ZtRootHost.run(listOf("recover", "relative")).exitCode)
        assertEquals(2, ZtRootHost.run(listOf("recover")).exitCode)
    }

    @Test
    fun refusesAnAliasOfTheHostRoot() {
        // realpath() sees through the alias to "/", which the mount-root check refuses.
        val alias = File(temporaryFolder.root, "host-root")
        ZtRootFixtures.symlink(alias, "/")
        val result = recover(alias, mountinfo(line(1, "/")), proc())
        assertEquals(1, result.exitCode)
        assertEquals("check-path", ZtRootFixtures.error(result.stderr).step)
        assertEquals("", result.text)
    }

    @Test
    fun refusesABindMountOfTheHostRoot() {
        val unshare = executable("/usr/bin/unshare", "/bin/unshare")
        val mount = executable("/usr/bin/mount", "/bin/mount")
        assumeTrue(
            "unshare, mount and sh are required",
            unshare != null && mount != null && File("/bin/sh").canExecute(),
        )
        val unshareBin = unshare!!
        val mountBin = mount!!
        val bind = temporaryFolder.newFolder("host-root")
        // A throwaway namespace probes whether this host allows unprivileged bind mounts.
        // The bind must be recursive: with locked submounts under "/", a plain
        // `mount --bind` fails inside a user namespace while --rbind succeeds.
        val probe = runProcess(unshareArgs(unshareBin, "\"$mountBin\" --rbind / \"\$1\"", bind.path))
        val probeError = probe.stderr.lowercase()
        val denied = probe.exitCode != 0 &&
            ("operation not permitted" in probeError || "permission denied" in probeError)
        // Only missing namespace permission may skip; any other probe failure is a
        // defect in the test itself and fails on the exit-code check below.
        assumeFalse("unprivileged bind mounts are unavailable: ${probe.stderr.trim()}", denied)
        assertEquals("unshare probe failed: ${probe.stderr.trim()}", 0, probe.exitCode)
        val inside = sleeper()
        val info = mountinfo(line(1, "/"), line(2, "${bind.canonicalPath}/proc", "proc"))
        val log = temporaryFolder.newFile("umount.log")
        // The bind has the same (st_dev, st_ino) as "/", so the fake pid "rooted" at "/"
        // would match the kill sweep and the fixture mount would be detached if the
        // check failed; killing stays on this sleeper, never on a real host process.
        val result = runProcess(
            unshareArgs(
                unshareBin,
                "\"$mountBin\" --rbind / \"\$1\" && exec \"\$2\" recover \"\$1\"",
                bind.path, ZtRootHost.program().path,
            ),
            environment = mapOf(
                "ZTROOT_MOUNTINFO_FILE" to info.path,
                "ZTROOT_PROC_DIR" to proc(inside.pid to "/").path,
                "ZTROOT_UMOUNT2_LOG" to log.path,
            ),
        )
        assertEquals(result.stderr, 1, result.exitCode)
        val error = ZtRootFixtures.error(result.stderr)
        assertEquals("check-root", error.step)
        assertEquals("EINVAL", error.errno)
        assertEquals(bind.canonicalPath, error.subject)
        assertEquals("", result.text)
        assertEquals("no mount was touched", "", log.readText())
        assertEquals("still alive", false, inside.process.waitFor(300, TimeUnit.MILLISECONDS))
    }
}
