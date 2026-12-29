package dev.zerotermux.environment.data

import com.github.luben.zstd.ZstdOutputStream
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.TERMUX_FILES_ENTRY_PREFIX
import dev.zerotermux.environment.toSource
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.TERMUX_FILES
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyMigrationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var work: File
    private lateinit var outputDir: File

    @Before
    fun setUp() {
        work = temporaryFolder.newFolder("work")
        outputDir = temporaryFolder.newFolder("output")
    }

    private sealed class EntrySpec {
        abstract val name: String
        abstract val mode: Int

        data class Dir(
            override val name: String,
            override val mode: Int = 0b111_101_101,
        ) : EntrySpec()

        data class Regular(
            override val name: String,
            val content: ByteArray,
            override val mode: Int = 0b110_100_100,
        ) : EntrySpec()

        data class Symlink(
            override val name: String,
            val target: String,
            override val mode: Int = 0b111_111_111,
        ) : EntrySpec()

        data class Hardlink(
            override val name: String,
            val target: String,
            override val mode: Int = 0b110_100_100,
        ) : EntrySpec()
    }

    private fun elf(machine: Int): ByteArray = ByteArray(64).also {
        it[0] = 0x7F.toByte()
        it[1] = 'E'.code.toByte()
        it[2] = 'L'.code.toByte()
        it[3] = 'F'.code.toByte()
        it[4] = 2
        it[5] = 1
        it[18] = (machine and 0xFF).toByte()
        it[19] = (machine shr 8).toByte()
    }

    private val arm64 = elf(183)
    private val x86_64 = elf(62)

    private fun osRelease(id: String, version: String, pretty: String): ByteArray =
        "ID=$id\nVERSION_ID=$version\nPRETTY_NAME=\"$pretty\"\n".toByteArray()

    private fun buildTar(entries: List<EntrySpec>, compression: String = "none"): File {
        val file = File(work, "archive-${System.nanoTime()}.tar")
        val raw = FileOutputStream(file)
        val out = when (compression) {
            "gz" -> TarArchiveOutputStream(GZIPOutputStream(raw))
            "zst" -> TarArchiveOutputStream(ZstdOutputStream(raw))
            else -> TarArchiveOutputStream(raw)
        }.apply {
            setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        }
        out.use { tar ->
            for (spec in entries) {
                val entry = when (spec) {
                    is EntrySpec.Dir -> TarArchiveEntry(spec.name, TarConstants.LF_DIR).apply {
                        mode = spec.mode
                    }
                    is EntrySpec.Regular -> TarArchiveEntry(spec.name, TarConstants.LF_NORMAL).apply {
                        mode = spec.mode
                        size = spec.content.size.toLong()
                    }
                    is EntrySpec.Symlink -> TarArchiveEntry(spec.name, TarConstants.LF_SYMLINK).apply {
                        mode = spec.mode
                        linkName = spec.target
                    }
                    is EntrySpec.Hardlink -> TarArchiveEntry(spec.name, TarConstants.LF_LINK).apply {
                        mode = spec.mode
                        linkName = spec.target
                    }
                }
                tar.putArchiveEntry(entry)
                if (spec is EntrySpec.Regular) {
                    tar.write(spec.content)
                }
                tar.closeArchiveEntry()
            }
            tar.finish()
        }
        return file
    }

    private fun readTarEntries(file: File): List<Pair<String, TarArchiveEntry>> {
        val list = mutableListOf<Pair<String, TarArchiveEntry>>()
        TarArchiveInputStream(FileInputStream(file).buffered()).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                list += entry.name to entry
                entry = tar.nextEntry
            }
        }
        return list
    }

    @Test
    fun splitsMultipleDistrosAndTermuxExclusively() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val launcherScript = """
            #!/data/data/com.termux/files/usr/bin/sh
            export RFS=/data/data/com.termux/files/home/custom/alpine-fs
            exec proot -r ${'$'}RFS -0 /bin/sh
        """.trimIndent().toByteArray()

        val archive = buildTar(
            listOf(
                EntrySpec.Regular(
                    "${p}xinhao_system.infoJson",
                    """{"systemName":"MyPhone","time":1700000000000}""".toByteArray(),
                ),
                EntrySpec.Regular("${p}usr/bin/bash", arm64, mode = 0b111_101_101),
                EntrySpec.Hardlink("${p}usr/bin/sh", "${p}usr/bin/bash"),
                EntrySpec.Regular("${p}home/.bashrc", "echo hi\n".toByteArray()),
                EntrySpec.Regular("${p}home/custom/start-alpine.sh", launcherScript, mode = 0b111_101_101),
                // Distro 1: home/Debian
                EntrySpec.Regular(
                    "${p}home/Debian/etc/os-release",
                    osRelease("debian", "12", "Debian GNU/Linux 12 (bookworm)"),
                ),
                EntrySpec.Regular("${p}home/Debian/bin/busybox", arm64, mode = 0b111_101_101),
                EntrySpec.Symlink("${p}home/Debian/bin/sh", "busybox"),
                EntrySpec.Hardlink("${p}home/Debian/bin/ash", "${p}home/Debian/bin/busybox"),
                // Distro 2: custom launcher path
                EntrySpec.Regular(
                    "${p}home/custom/alpine-fs/etc/os-release",
                    osRelease("alpine", "3.19", "Alpine Linux v3.19"),
                ),
                EntrySpec.Regular("${p}home/custom/alpine-fs/bin/sh", arm64, mode = 0b111_101_101),
                // Distro 3: proot-distro with etc/os-release symlinked to ../usr/lib/os-release
                EntrySpec.Symlink(
                    "${p}usr/var/lib/proot-distro/installed-rootfs/ubuntu/etc/os-release",
                    "../usr/lib/os-release",
                ),
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/installed-rootfs/ubuntu/usr/lib/os-release",
                    osRelease("ubuntu", "24.04", "Ubuntu 24.04 LTS"),
                ),
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/installed-rootfs/ubuntu/usr/bin/env",
                    arm64,
                    mode = 0b111_101_101,
                ),
            ),
            compression = "zst",
        )

        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        assertEquals(4, results.size)

        val distros = results.filter { it.inspection is BackupInspection.Distro }
        val termuxList = results.filter { it.inspection is BackupInspection.TermuxEnv }
        assertEquals(3, distros.size)
        assertEquals(1, termuxList.size)

        val ids = distros.map { (it.inspection as BackupInspection.Distro).distributionId }.toSet()
        assertEquals(setOf("debian", "alpine", "ubuntu"), ids)

        // Verify each distro tar is self-contained, preserves permissions/links, and unpacks via toSource.
        for (probed in distros) {
            val d = probed.inspection as BackupInspection.Distro
            val entries = readTarEntries(probed.file)
            assertTrue(entries.isNotEmpty())
            assertTrue(entries.all { (name, _) -> name.startsWith("${d.entryPrefix}/") })
            val staging = File(work, "unpack-${d.distributionId}")
            val finalRoot = File(work, "final-${d.distributionId}")
            val res = RootfsUnpack.unpack(probed.file, staging, finalRoot, d.toSource(probed.file))
            assertTrue("Unpack failed for ${d.distributionId}: $res", res is RootfsUnpack.Result.Success)
        }

        // Verify Debian permissions, symlink, and hardlink preserved in split tar.
        val debianProbed = distros.first { (it.inspection as BackupInspection.Distro).distributionId == "debian" }
        val debianEntries = readTarEntries(debianProbed.file).associate { it.first to it.second }
        assertEquals(0b111_101_101, debianEntries["${p}home/Debian/bin/busybox"]?.mode)
        assertTrue(debianEntries["${p}home/Debian/bin/sh"]?.isSymbolicLink == true)
        assertTrue(debianEntries["${p}home/Debian/bin/ash"]?.isLink == true)

        // Verify Termux tar excludes all split distros and unpacks cleanly.
        val termuxProbed = termuxList.single()
        val termuxInspection = termuxProbed.inspection as BackupInspection.TermuxEnv
        assertEquals("MyPhone", termuxInspection.name)
        assertEquals(1700000000000L, termuxInspection.createdAt)
        assertEquals(TERMUX_FILES_ENTRY_PREFIX, termuxInspection.entryPrefix)

        val termuxNames = readTarEntries(termuxProbed.file).map { it.first }
        assertTrue("${p}usr/bin/bash" in termuxNames)
        assertTrue("${p}home/.bashrc" in termuxNames)
        assertTrue("${p}home/custom/start-alpine.sh" in termuxNames)
        assertFalse(termuxNames.any { it.startsWith("${p}home/Debian/") })
        assertFalse(termuxNames.any { it.startsWith("${p}home/custom/alpine-fs/") })
        assertFalse(termuxNames.any { it.startsWith("${p}usr/var/lib/proot-distro/installed-rootfs/ubuntu/") })

        val termuxStaging = File(work, "unpack-termux")
        val termuxFinal = File(work, "final-termux")
        val termuxSource = dev.zerotermux.environment.RootfsSource(
            itemId = "backup-import",
            url = "file://${termuxProbed.file.absolutePath}",
            sha256 = "",
            size = termuxProbed.file.length(),
            chunkSize = null,
            chunkSha256 = emptyList(),
            format = "zerotermux-backup",
            compression = BackupProbe.detectCompression(termuxProbed.file),
            distribution = "termux",
            release = "",
            installedSize = termuxProbed.file.length() * 4,
            entryPrefix = termuxInspection.entryPrefix,
        )
        val termuxRes = RootfsUnpack.unpack(
            termuxProbed.file, termuxStaging, termuxFinal, termuxSource, guestRoot = TERMUX_FILES,
        )
        assertTrue("Termux unpack failed: $termuxRes", termuxRes is RootfsUnpack.Result.Success)
        // PRoot hard links point to their final location, as they do after the install swap.
        Files.move(termuxStaging.toPath(), termuxFinal.toPath())
        assertTrue(arm64.contentEquals(File(termuxFinal, "usr/bin/bash").readBytes()))
        assertTrue(File(termuxFinal, "home/.bashrc").isFile)
    }

    @Test
    fun supportsFilesAndBareLayouts() = runBlocking {
        val bareArchive = buildTar(
            listOf(
                EntrySpec.Regular("usr/bin/sh", arm64),
                EntrySpec.Regular("home/.profile", "export A=1\n".toByteArray()),
                EntrySpec.Regular("home/Arch/etc/os-release", osRelease("arch", "rolling", "Arch Linux")),
                EntrySpec.Regular("home/Arch/usr/bin/pacman", arm64),
            ),
            compression = "gz",
        )
        val outBare = File(outputDir, "bare").apply { mkdirs() }
        val resBare = LegacyMigration.split(bareArchive, outBare, ElfArchitecture.Arm64)
        assertEquals(2, resBare.size)
        val bareDistro = resBare.first { it.inspection is BackupInspection.Distro }.inspection as BackupInspection.Distro
        assertEquals("home/Arch", bareDistro.entryPrefix)
        val bareTermux = resBare.first { it.inspection is BackupInspection.TermuxEnv }.inspection as BackupInspection.TermuxEnv
        assertEquals("", bareTermux.entryPrefix)

        val filesArchive = buildTar(
            listOf(
                EntrySpec.Regular("files/usr/bin/sh", arm64),
                EntrySpec.Regular("files/home/.profile", "export A=1\n".toByteArray()),
            ),
        )
        val outFiles = File(outputDir, "files").apply { mkdirs() }
        val resFiles = LegacyMigration.split(filesArchive, outFiles, ElfArchitecture.Arm64)
        assertEquals(1, resFiles.size)
        val filesTermux = resFiles.single().inspection as BackupInspection.TermuxEnv
        assertEquals("files/", filesTermux.entryPrefix)
    }

    @Test
    fun preventsNestedDistros() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val launcher = """
            #!/data/data/com.termux/files/usr/bin/sh
            exec proot -r /data/data/com.termux/files/home/Debian/nested-root /bin/sh
        """.trimIndent().toByteArray()
        val archive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/start-nested.sh", launcher),
                EntrySpec.Regular("${p}home/Debian/etc/os-release", osRelease("debian", "12", "Debian")),
                EntrySpec.Regular("${p}home/Debian/bin/sh", arm64),
                EntrySpec.Regular(
                    "${p}home/Debian/nested-root/etc/os-release",
                    osRelease("alpine", "3.19", "Alpine"),
                ),
                EntrySpec.Regular("${p}home/Debian/nested-root/bin/sh", arm64),
            ),
        )
        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        val distros = results.filter { it.inspection is BackupInspection.Distro }
        assertEquals(1, distros.size)
        assertEquals("debian", (distros.single().inspection as BackupInspection.Distro).distributionId)
        assertEquals(2, results.size)
    }

    @Test
    fun handlesSingleTermuxWithoutDistros() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val archive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/bash", arm64),
                EntrySpec.Regular("${p}home/readme.txt", "hello".toByteArray()),
            ),
        )
        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        assertEquals(1, results.size)
        assertTrue(results.single().inspection is BackupInspection.TermuxEnv)
    }

    @Test
    fun detectsArchitectureMismatchPerPackage() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val archive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/bash", arm64),
                EntrySpec.Regular("${p}home/Debian/etc/os-release", osRelease("debian", "12", "Debian")),
                EntrySpec.Regular("${p}home/Debian/bin/sh", x86_64),
            ),
        )
        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        assertEquals(2, results.size)
        assertTrue(results.any { it.inspection is BackupInspection.ArchMismatch })
        assertTrue(results.any { it.inspection is BackupInspection.TermuxEnv })
    }

    @Test
    fun refusesUnsafePathsCrossTreeHardlinksAndTruncatedArchivesAndCleansUp() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX

        // 1. Unsafe traversal path
        val unsafeArchive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/../evil", "x".toByteArray()),
            ),
        )
        assertFailsAndCleans(unsafeArchive, File(outputDir, "unsafe"))

        // 2. Cross-tree hardlink from distro to Termux usr
        val crossHardlink = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/Debian/etc/os-release", osRelease("debian", "12", "Debian")),
                EntrySpec.Hardlink("${p}home/Debian/bin/sh", "${p}usr/bin/sh"),
            ),
        )
        assertFailsAndCleans(crossHardlink, File(outputDir, "cross"))

        // 3. Corrupted / truncated archive
        val good = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/file.bin", ByteArray(4096) { 1 }),
            ),
        )
        val truncated = File(work, "truncated.tar")
        val fullBytes = Files.readAllBytes(good.toPath())
        truncated.writeBytes(fullBytes.copyOf(fullBytes.size / 2))
        assertFailsAndCleans(truncated, File(outputDir, "truncated"))
    }

    @Test
    fun cleansTemporaryFilesOnCancellation() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val entries = mutableListOf<EntrySpec>(
            EntrySpec.Regular("${p}usr/bin/sh", arm64),
            EntrySpec.Regular("${p}home/Debian/etc/os-release", osRelease("debian", "12", "Debian")),
            EntrySpec.Regular("${p}home/Debian/bin/sh", arm64),
        )
        for (i in 0 until 200) {
            entries += EntrySpec.Regular("${p}home/Debian/data/f$i.bin", ByteArray(16 * 1024) { i.toByte() })
        }
        val archive = buildTar(entries)
        val cancelOut = File(outputDir, "cancel").apply { mkdirs() }
        var caughtCancel = false
        val job = launch(Dispatchers.IO) {
            try {
                LegacyMigration.split(archive, cancelOut, ElfArchitecture.Arm64)
            } catch (e: CancellationException) {
                caughtCancel = true
                throw e
            }
        }
        // Cancel promptly while scanning or streaming.
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(archive.isFile)
        assertTrue("Expected empty output dir after cancel, found: ${cancelOut.list()?.toList()}",
            cancelOut.list().isNullOrEmpty())
        assertTrue(caughtCancel || job.isCancelled)
    }

    @Test
    fun splitsBareUsrHomeWithTwoDistrosAndImportsBoth() = runBlocking {
        // Simulates `cd "$HOME/.." && tar ... usr home` with two embedded distros,
        // common relative symlinks, and many unrelated .sh scripts under usr/.
        val entries = mutableListOf<EntrySpec>(
            EntrySpec.Regular("usr/bin/bash", arm64, mode = 0b111_101_101),
            EntrySpec.Symlink("usr/bin/sh", "bash"),
            EntrySpec.Hardlink("usr/bin/env", "usr/bin/bash"),
            EntrySpec.Regular("home/.bashrc", "export PS1='$ '\n".toByteArray()),
            EntrySpec.Symlink("home/bin/sh", "../usr/bin/bash"),
            // Distro 1: home/Debian
            EntrySpec.Regular(
                "home/Debian/etc/os-release",
                osRelease("debian", "12", "Debian GNU/Linux 12"),
            ),
            EntrySpec.Regular("home/Debian/bin/busybox", arm64, mode = 0b111_101_101),
            EntrySpec.Symlink("home/Debian/bin/sh", "busybox"),
            EntrySpec.Hardlink("home/Debian/bin/ash", "home/Debian/bin/busybox"),
            // Distro 2: proot-distro under usr/var/lib/proot-distro/installed-rootfs/ubuntu
            EntrySpec.Symlink(
                "usr/var/lib/proot-distro/installed-rootfs/ubuntu/etc/os-release",
                "../usr/lib/os-release",
            ),
            EntrySpec.Regular(
                "usr/var/lib/proot-distro/installed-rootfs/ubuntu/usr/lib/os-release",
                osRelease("ubuntu", "24.04", "Ubuntu 24.04 LTS"),
            ),
            EntrySpec.Regular(
                "usr/var/lib/proot-distro/installed-rootfs/ubuntu/usr/bin/env",
                arm64,
                mode = 0b111_101_101,
            ),
        )
        for (i in 0 until 80) {
            entries += EntrySpec.Regular("usr/etc/profile.d/mod-$i.sh", "echo $i\n".toByteArray())
        }
        val bareArchive = buildTar(entries, compression = "gz")
        val outBare = File(outputDir, "bare-two-distros").apply { mkdirs() }
        val results = LegacyMigration.split(bareArchive, outBare, ElfArchitecture.Arm64)
        assertEquals(3, results.size)

        val distros = results.filter { it.inspection is BackupInspection.Distro }
        assertEquals(2, distros.size)
        assertEquals(
            setOf("debian", "ubuntu"),
            distros.map { (it.inspection as BackupInspection.Distro).distributionId }.toSet(),
        )
        for (probed in distros) {
            val d = probed.inspection as BackupInspection.Distro
            val staging = File(work, "bare-unpack-${d.distributionId}")
            val finalRoot = File(work, "bare-final-${d.distributionId}")
            val res = RootfsUnpack.unpack(probed.file, staging, finalRoot, d.toSource(probed.file))
            assertTrue("Unpack failed for ${d.distributionId}: $res", res is RootfsUnpack.Result.Success)
            assertTrue(
                File(staging, "etc/os-release").exists() ||
                    Files.isSymbolicLink(File(staging, "etc/os-release").toPath()),
            )
        }

        val termuxProbed = results.single { it.inspection is BackupInspection.TermuxEnv }
        val termuxInspection = termuxProbed.inspection as BackupInspection.TermuxEnv
        assertEquals("", termuxInspection.entryPrefix)
        val termuxStaging = File(work, "bare-unpack-termux")
        val termuxFinal = File(work, "bare-final-termux")
        val termuxSource = dev.zerotermux.environment.RootfsSource(
            itemId = "backup-import",
            url = "file://${termuxProbed.file.absolutePath}",
            sha256 = "",
            size = termuxProbed.file.length(),
            chunkSize = null,
            chunkSha256 = emptyList(),
            format = "zerotermux-backup",
            compression = BackupProbe.detectCompression(termuxProbed.file),
            distribution = "termux",
            release = "",
            installedSize = termuxProbed.file.length() * 4,
            entryPrefix = termuxInspection.entryPrefix,
        )
        val termuxRes = RootfsUnpack.unpack(
            termuxProbed.file, termuxStaging, termuxFinal, termuxSource, guestRoot = TERMUX_FILES,
        )
        assertTrue("Bare Termux unpack failed: $termuxRes", termuxRes is RootfsUnpack.Result.Success)
        // PRoot hard links point to their final location, as they do after the install swap.
        Files.move(termuxStaging.toPath(), termuxFinal.toPath())
        assertTrue(arm64.contentEquals(File(termuxFinal, "usr/bin/bash").readBytes()))
        assertTrue(Files.isSymbolicLink(File(termuxFinal, "usr/bin/sh").toPath()))
        assertTrue(File(termuxFinal, "home/.bashrc").isFile)
        assertFalse(File(termuxFinal, "home/Debian").exists())
        assertFalse(File(termuxFinal, "usr/var/lib/proot-distro/installed-rootfs/ubuntu").exists())
    }

    @Test
    fun doesNotTreatProotDistroElfAsTermuxElfOrCacheUsrScripts() = runBlocking {
        val entries = mutableListOf<EntrySpec>(
            EntrySpec.Regular("usr/bin/bash", arm64, mode = 0b111_101_101),
            EntrySpec.Symlink(
                "usr/var/lib/proot-distro/installed-rootfs/ubuntu/etc/os-release",
                "../usr/lib/os-release",
            ),
            EntrySpec.Regular(
                "usr/var/lib/proot-distro/installed-rootfs/ubuntu/usr/lib/os-release",
                osRelease("ubuntu", "24.04", "Ubuntu 24.04"),
            ),
            EntrySpec.Regular(
                "usr/var/lib/proot-distro/installed-rootfs/ubuntu/usr/bin/env",
                x86_64,
                mode = 0b111_101_101,
            ),
        )
        // More .sh files under usr/ than maxScripts; must not be cached or trip script limit.
        for (i in 0 until 20) {
            entries += EntrySpec.Regular("usr/share/pkg/helper-$i.sh", "echo $i\n".toByteArray())
        }
        val archive = buildTar(entries)
        val out = File(outputDir, "isolated-elf").apply { mkdirs() }
        val results = LegacyMigration.split(
            archive,
            out,
            ElfArchitecture.Arm64,
            limits = BackupProbe.ProbeLimits(maxScripts = 2),
        )
        assertEquals(2, results.size)
        assertTrue(results.any { it.inspection is BackupInspection.TermuxEnv })
        assertTrue(results.any { it.inspection is BackupInspection.ArchMismatch })
    }

    @Test
    fun splitsHomeSubdirFsAndProotDistroContainersWithoutLauncherScripts() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val archive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/bash", arm64, mode = 0b111_101_101),
                EntrySpec.Regular("${p}home/.bashrc", "echo ok\n".toByteArray()),
                // Home <subdir>/<distro>-fs without any launcher script
                EntrySpec.Regular(
                    "${p}home/ubuntu-in-termux/ubuntu-fs/etc/os-release",
                    osRelease("ubuntu", "24.04", "../unsafe-pretty-name"),
                ),
                EntrySpec.Regular(
                    "${p}home/ubuntu-in-termux/ubuntu-fs/bin/sh",
                    arm64,
                    mode = 0b111_101_101,
                ),
                // proot-distro containers/<alias>/rootfs with symlinked os-release and usr/bin/sh
                EntrySpec.Symlink(
                    "${p}usr/var/lib/proot-distro/containers/fedora/rootfs/etc/os-release",
                    "../usr/lib/os-release",
                ),
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/containers/fedora/rootfs/usr/lib/os-release",
                    osRelease("fedora", "40", "Fedora Linux 40"),
                ),
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/containers/fedora/rootfs/usr/bin/sh",
                    arm64,
                    mode = 0b111_101_101,
                ),
            ),
        )

        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        assertEquals(3, results.size)

        val distros = results.filter { it.inspection is BackupInspection.Distro }
        assertEquals(2, distros.size)
        assertEquals(
            setOf("ubuntu", "fedora"),
            distros.map { (it.inspection as BackupInspection.Distro).distributionId }.toSet(),
        )
        assertEquals(
            setOf(
                "${p}home/ubuntu-in-termux/ubuntu-fs",
                "${p}usr/var/lib/proot-distro/containers/fedora/rootfs",
            ),
            distros.map { (it.inspection as BackupInspection.Distro).entryPrefix }.toSet(),
        )
        assertEquals(setOf("distro-1.tar", "distro-2.tar"), distros.map { it.file.name }.toSet())
        assertTrue(distros.all { it.file.parentFile == outputDir })

        val termuxProbed = results.single { it.inspection is BackupInspection.TermuxEnv }
        val termuxNames = readTarEntries(termuxProbed.file).map { it.first }
        assertTrue("${p}usr/bin/bash" in termuxNames)
        assertTrue("${p}home/.bashrc" in termuxNames)
        assertFalse(termuxNames.any { it.startsWith("${p}home/ubuntu-in-termux/ubuntu-fs/") })
        assertFalse(termuxNames.any { it.startsWith("${p}usr/var/lib/proot-distro/containers/fedora/rootfs/") })
    }

    @Test
    fun doesNotDuplicateScriptMatchedHomeFsOrNestSupplementalDistros() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val launcher = """
            #!/data/data/com.termux/files/usr/bin/sh
            exec proot -r /data/data/com.termux/files/home/ubuntu-in-termux/ubuntu-fs /bin/sh
        """.trimIndent().toByteArray()
        val archive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/ubuntu-in-termux/startubuntu.sh", launcher),
                EntrySpec.Regular(
                    "${p}home/ubuntu-in-termux/ubuntu-fs/etc/os-release",
                    osRelease("ubuntu", "24.04", "Ubuntu 24.04"),
                ),
                EntrySpec.Regular("${p}home/ubuntu-in-termux/ubuntu-fs/bin/sh", arm64),
                EntrySpec.Regular("${p}home/Debian/etc/os-release", osRelease("debian", "12", "Debian")),
                EntrySpec.Regular("${p}home/Debian/bin/sh", arm64),
                EntrySpec.Regular(
                    "${p}home/Debian/nested-fs/etc/os-release",
                    osRelease("alpine", "3.19", "Alpine"),
                ),
                EntrySpec.Regular("${p}home/Debian/nested-fs/bin/sh", arm64),
            ),
        )

        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        val distros = results.filter { it.inspection is BackupInspection.Distro }
        assertEquals(2, distros.size)
        assertEquals(
            setOf("ubuntu", "debian"),
            distros.map { (it.inspection as BackupInspection.Distro).distributionId }.toSet(),
        )
    }

    @Test
    fun ignoresUserSourceDirsAndIncompleteSupplementalRoots() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX
        val archive = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                // 1. -fs dir with os-release only (e.g. source/fixture repo), no shell/entry marker
                EntrySpec.Regular(
                    "${p}home/projects/my-app-fs/etc/os-release",
                    osRelease("ubuntu", "24.04", "Fixture"),
                ),
                // 2. -fs dir with bin/sh only, no os-release
                EntrySpec.Regular("${p}home/projects/my-scripts-fs/bin/sh", arm64),
                // 3. Regular subdirectory without -fs suffix
                EntrySpec.Regular(
                    "${p}home/projects/plain-dir/etc/os-release",
                    osRelease("debian", "12", "Plain"),
                ),
                EntrySpec.Regular("${p}home/projects/plain-dir/bin/sh", arm64),
                // 4. Empty distro prefix "-fs"
                EntrySpec.Regular(
                    "${p}home/projects/-fs/etc/os-release",
                    osRelease("alpine", "3.19", "EmptyPrefix"),
                ),
                EntrySpec.Regular("${p}home/projects/-fs/bin/sh", arm64),
                // 5. Too deep under home (3rd level)
                EntrySpec.Regular(
                    "${p}home/projects/nested/deep/ubuntu-fs/etc/os-release",
                    osRelease("ubuntu", "24.04", "Deep"),
                ),
                EntrySpec.Regular("${p}home/projects/nested/deep/ubuntu-fs/bin/sh", arm64),
                // 6. containers/<alias>/rootfs missing entry marker
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/containers/broken/rootfs/etc/os-release",
                    osRelease("ubuntu", "24.04", "Broken"),
                ),
                // 7. containers/<alias>/rootfs missing os-release
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/containers/partial/rootfs/usr/bin/sh",
                    arm64,
                ),
                // 8. containers/<alias>/other (not rootfs)
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/containers/custom/other/etc/os-release",
                    osRelease("fedora", "40", "Other"),
                ),
                EntrySpec.Regular(
                    "${p}usr/var/lib/proot-distro/containers/custom/other/bin/sh",
                    arm64,
                ),
            ),
        )

        val results = LegacyMigration.split(archive, outputDir, ElfArchitecture.Arm64)
        assertEquals(1, results.size)
        val termux = results.single()
        assertTrue(termux.inspection is BackupInspection.TermuxEnv)
        val termuxNames = readTarEntries(termux.file).map { it.first }
        assertTrue("${p}home/projects/my-app-fs/etc/os-release" in termuxNames)
        assertTrue("${p}home/projects/plain-dir/bin/sh" in termuxNames)
        assertTrue("${p}usr/var/lib/proot-distro/containers/broken/rootfs/etc/os-release" in termuxNames)
    }

    @Test
    fun enforcesProbeLimitsAndCleansUp() = runBlocking {
        val p = TERMUX_FILES_ENTRY_PREFIX

        val manyEntries = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/a", "1".toByteArray()),
                EntrySpec.Regular("${p}home/b", "2".toByteArray()),
                EntrySpec.Regular("${p}home/c", "3".toByteArray()),
            ),
        )
        assertFailsWithLimits(
            manyEntries,
            File(outputDir, "limit-entries"),
            BackupProbe.ProbeLimits(maxEntries = 3),
        )

        val manyScripts = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/a.sh", "echo 1".toByteArray()),
                EntrySpec.Regular("${p}home/b.sh", "echo 2".toByteArray()),
                EntrySpec.Regular("${p}home/c.sh", "echo 3".toByteArray()),
            ),
        )
        assertFailsWithLimits(
            manyScripts,
            File(outputDir, "limit-scripts"),
            BackupProbe.ProbeLimits(maxScripts = 2),
        )

        val manyDistros = buildTar(
            listOf(
                EntrySpec.Regular("${p}usr/bin/sh", arm64),
                EntrySpec.Regular("${p}home/d1/etc/os-release", osRelease("debian", "12", "D1")),
                EntrySpec.Regular("${p}home/d2/etc/os-release", osRelease("ubuntu", "24.04", "D2")),
                EntrySpec.Regular("${p}home/d3/etc/os-release", osRelease("alpine", "3.19", "D3")),
            ),
        )
        assertFailsWithLimits(
            manyDistros,
            File(outputDir, "limit-distros"),
            BackupProbe.ProbeLimits(maxOsReleases = 2),
        )
    }

    private suspend fun assertFailsWithLimits(
        archive: File,
        dir: File,
        limits: BackupProbe.ProbeLimits,
    ) {
        dir.mkdirs()
        try {
            LegacyMigration.split(archive, dir, ElfArchitecture.Arm64, limits = limits)
            fail("Expected split to fail under limits for ${archive.name}")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertTrue(
            "Output dir ${dir.name} should be clean after limit failure, found: ${dir.list()?.toList()}",
            dir.list().isNullOrEmpty(),
        )
    }

    private suspend fun assertFailsAndCleans(archive: File, dir: File) {
        dir.mkdirs()
        val originalLength = archive.length()
        try {
            LegacyMigration.split(archive, dir, ElfArchitecture.Arm64)
            fail("Expected split to fail for ${archive.name}")
        } catch (_: Exception) {
            // Expected
        }
        assertEquals(originalLength, archive.length())
        assertTrue(
            "Output dir ${dir.name} should be clean after failure, found: ${dir.list()?.toList()}",
            dir.list().isNullOrEmpty(),
        )
    }
}
