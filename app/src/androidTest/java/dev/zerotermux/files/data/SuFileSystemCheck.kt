package dev.zerotermux.files.data

import android.content.Context
import dev.zerotermux.files.FileFailure
import dev.zerotermux.files.FileKind
import dev.zerotermux.files.FileOperationException
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream

/**
 * On-device verification of [SuFileSystem] against real `su --mount-master` (KernelSU).
 *
 * Run with:
 *   adb shell am instrument -w -e check sufiles dev.zerotermux.test/dev.zerotermux.terminal.NativeChecksInstrumentation
 */
internal object SuFileSystemCheck {

    private inline fun check(condition: Boolean, message: () -> String) {
        if (!condition) throw AssertionError(message())
    }

    private fun runSu(context: Context, script: String): String {
        val paths = runtimePaths(context).copy(suPath = findSuPath())
        val spec = ChrootLaunch.suScriptSpec(paths, script + "\n", mountMaster = true)
        val result = runBlocking { ProcessSuCommandRunner.run(spec, 15_000L) }
        check(result.spawned && !result.timedOut && result.exitCode == 0) {
            "su helper failed: spawned=${result.spawned} timedOut=${result.timedOut} exit=${result.exitCode} err=${result.stderr}"
        }
        return result.stdout.toString(Charsets.UTF_8)
    }

    fun run(context: Context) = runBlocking {
        val base = "/data/local/tmp/zt_su_live_test"
        val sdcardTarget = "/sdcard/zt_su_keep_target"
        val sdcardWrite = "/sdcard/zt_su_write_test.txt"
        val mntDir = "$base/tree/mnt_dir"
        val mntSrc = "$base/mount_src"

        runSu(
            context,
            """
            umount -l '$mntDir' 2>/dev/null || true
            rm -rf '$base' '$sdcardTarget' '$sdcardWrite'
            mkdir -p '$base/tree/sub' '$mntDir' '$mntSrc'
            printf 'keep' > '$sdcardTarget'
            printf 'mount_secret' > '$mntSrc/secret.txt'
            printf 'hello' > '$base/tree/plain.txt'
            printf 'nl' > '$base/tree/with
newline.txt'
            ln -s '/sdcard' '$base/tree/sub/link_sdcard'
            mount -o bind '$mntSrc' '$mntDir'
            """.trimIndent(),
        )

        try {
            val phoneFs = SuFileSystem.phone(context)
            check(phoneFs.top == "/") { "top=${phoneFs.top}" }
            check(phoneFs.start() == "/sdcard") { "start=${phoneFs.start()}" }

            val treeEntries = phoneFs.list("$base/tree")
            val byName = treeEntries.associateBy { it.name }
            check(byName["plain.txt"]?.kind == FileKind.File) { "plain.txt kind" }
            check(byName["plain.txt"]?.sizeBytes == 5L) { "plain.txt size" }
            check(byName["with\nnewline.txt"]?.kind == FileKind.File) { "newline file missing" }
            check(byName["mnt_dir"]?.mountPoint == true) { "mnt_dir mountPoint should be true" }

            val subEntries = phoneFs.list("$base/tree/sub")
            val linkEntry = subEntries.single { it.name == "link_sdcard" }
            check(linkEntry.kind == FileKind.Link) { "link_sdcard kind" }
            check(linkEntry.linkTarget == "/sdcard") { "link_sdcard target=${linkEntry.linkTarget}" }
            check(linkEntry.linkToDirectory) { "link_sdcard linkToDirectory" }

            phoneFs.delete("$base/tree/sub")
            check(phoneFs.stat("$base/tree/sub") == null) { "deleted dir still exists" }
            check(phoneFs.stat(sdcardTarget) != null) { "symlink target on /sdcard was deleted!" }

            var mountRejected = false
            try {
                phoneFs.delete("$base/tree")
            } catch (e: FileOperationException) {
                mountRejected = e.failure == FileFailure.MountPoint
            }
            check(mountRejected) { "delete with bind mount should fail with MountPoint" }
            check(phoneFs.stat("$mntDir/secret.txt") != null) { "mounted file missing after refused delete" }
            check(phoneFs.stat("$mntSrc/secret.txt") != null) { "mount source missing after refused delete" }

            runSu(context, "umount '$mntDir'")
            phoneFs.delete("$base/tree")
            check(phoneFs.stat("$base/tree") == null) { "tree still exists after unmount+delete" }

            phoneFs.makeDirectory("$base/ops")
            val payload = ByteArray(4096) { (it and 0xff).toByte() }
            phoneFs.write("$base/ops/data.bin", executable = true) { emit ->
                emit(payload, payload.size)
            }
            val readOut = ByteArrayOutputStream()
            val readBytes = phoneFs.read("$base/ops/data.bin") { buf, len ->
                readOut.write(buf, 0, len)
            }
            check(readBytes == payload.size.toLong()) { "readBytes=$readBytes" }
            check(readOut.toByteArray().contentEquals(payload)) { "read payload mismatch" }

            phoneFs.write(sdcardWrite, executable = false) { emit ->
                val msg = "sdcard-ok".toByteArray()
                emit(msg, msg.size)
            }
            check(phoneFs.stat(sdcardWrite) != null) { "sdcard write failed" }

            phoneFs.rename("$base/ops/data.bin", "$base/ops/data2.bin")
            check(phoneFs.stat("$base/ops/data.bin") == null) { "old name still exists" }
            check(phoneFs.stat("$base/ops/data2.bin") != null) { "renamed file missing" }

            phoneFs.makeLink("$base/ops/link", "data2.bin")
            check(phoneFs.stat("$base/ops/link")?.kind == FileKind.Link) { "link not created" }

            var cancelled = false
            try {
                phoneFs.write("$base/ops/cancelled.bin", executable = false) { emit ->
                    emit(byteArrayOf(1, 2, 3), 3)
                    throw CancellationException("abort")
                }
            } catch (_: CancellationException) {
                cancelled = true
            }
            check(cancelled) { "cancellation did not propagate" }
            val opsNames = phoneFs.list("$base/ops").map { it.name }
            check(opsNames.none { it.startsWith(".zt-tmp-") }) { "temp file left behind: $opsNames" }
            check(phoneFs.stat("$base/ops/cancelled.bin") == null) { "cancelled target exists" }

            val rootfs = "$base/rootfs"
            runSu(
                context,
                """
                mkdir -p '$rootfs/root' '$rootfs/usr/bin'
                printf 'in_container' > '$rootfs/usr/bin/zt_marker'
                ln -s '/usr/bin' '$rootfs/bin'
                """.trimIndent(),
            )
            val chrootFs = SuFileSystem.chroot(context, rootfs, busy = { false })
            check(chrootFs.start() == "/root") { "chroot start" }
            val rootEntries = chrootFs.list("/").associateBy { it.name }
            val binLink = rootEntries["bin"]
            check(binLink?.kind == FileKind.Link && binLink.linkTarget == "/usr/bin" && binLink.linkToDirectory) {
                "chroot bin link: $binLink"
            }
            val binEntries = chrootFs.list("/bin")
            check(binEntries.map { it.name } == listOf("zt_marker")) { "chroot /bin entries: $binEntries" }

            chrootFs.write("/root/owned.txt", executable = true) { emit ->
                val data = "root".toByteArray()
                emit(data, data.size)
            }
            val owner = runSu(context, "stat -c '%u:%g' '$rootfs/root/owned.txt'").trim()
            check(owner == "0:0") { "chroot file owner=$owner" }
        } finally {
            runSu(
                context,
                """
                umount -l '$mntDir' 2>/dev/null || true
                rm -rf '$base' '$sdcardTarget' '$sdcardWrite'
                """.trimIndent(),
            )
        }
    }
}
