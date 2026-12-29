package dev.zerotermux.environment.data

import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.toSource
import dev.zerotermux.runtime.ElfArchitecture
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyTransferTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun transferredArchiveInstallsBothDistrosOutsideTermux() = runBlocking {
        val root = temporaryFolder.newFolder("source")
        val home = File(root, "home").apply { mkdirs() }
        val prefix = File(root, "usr").apply { mkdirs() }
        File(prefix, "bin").mkdirs()
        File(prefix, "bin/bash").writeText("termux")
        File(home, ".profile").writeText("user profile")
        for ((id, tree) in listOf(
            "alpine" to File(home, "alpine-fs"),
            "debian" to File(prefix, "var/lib/proot-distro/installed-rootfs/debian"),
        )) {
            File(tree, "etc").mkdirs()
            File(tree, "etc/os-release").writeText("ID=$id\n")
            File(tree, "bin").mkdirs()
            File(tree, "bin/sh").apply { writeText(id); setExecutable(true) }
        }

        val incoming = temporaryFolder.newFile("incoming.tar")
        val ready = CompletableDeferred<String>()
        val receiving = async(Dispatchers.IO) {
            LegacyTransfer.receive(incoming, { ready.complete(it) }, {})
        }
        val command = withTimeout(5_000) { ready.await() }
        val result = runCommandInSyntheticHome(home, command)
        assertEquals(result.stderr, 0, result.exitCode)
        withTimeout(10_000) { receiving.await() }
        val items = LegacyMigration.split(incoming, temporaryFolder.newFolder("candidates"), ElfArchitecture.Arm64)
        val termux = items.single { it.inspection is BackupInspection.TermuxEnv }
        val names = readTarEntries(termux.file).keys
        assertTrue("home/.profile" in names)
        assertTrue("usr/bin/bash" in names)
        assertFalse(names.any { it.contains("alpine-fs") || it.contains("installed-rootfs/debian") })
        val installed = items.filter { it.inspection is BackupInspection.Distro }.map { item ->
            val info = item.inspection as BackupInspection.Distro
            val folder = temporaryFolder.newFolder(info.distributionId)
            val unpacked = RootfsUnpack.unpack(item.file, folder, folder, info.toSource(item.file))
            assertTrue(unpacked.toString(), unpacked is RootfsUnpack.Result.Success)
            val shell = File(folder, "bin/sh")
            assertTrue(shell.canExecute())
            shell.readText()
        }
        assertEquals(listOf("alpine", "debian"), installed.sorted())
        assertEquals("user profile", File(home, ".profile").readText())
    }

    @Test
    fun receiveStreamsRealBashTarWithSymlinksHardlinksAndExcludesStorage() = runBlocking {
        val root = temporaryFolder.newFolder("synthetic-env")
        val filesDir = File(root, "files").apply { mkdirs() }
        val usrBin = File(filesDir, "usr/bin").apply { mkdirs() }
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val storageDir = File(homeDir, "storage").apply { mkdirs() }
        val unrelatedDir = File(filesDir, "unrelated").apply { mkdirs() }
        val externalDir = File(root, "external").apply { mkdirs() }

        val helloFile = File(usrBin, "hello").apply {
            writeText("echo hi\n")
            setExecutable(true, false)
        }
        Files.createLink(File(usrBin, "hello-hard").toPath(), helloFile.toPath())
        Files.createSymbolicLink(File(usrBin, "hello-sym").toPath(), File("hello").toPath())

        File(homeDir, ".bashrc").writeText("export PATH=\$PATH\n")
        File(externalDir, "sdcard-secret.txt").writeText("must-be-excluded")
        Files.createSymbolicLink(File(storageDir, "shared").toPath(), externalDir.toPath())
        val externalSecret = File(externalDir, "outside.txt").apply { writeText("outside-secret") }
        Files.createSymbolicLink(File(homeDir, "escape-sym").toPath(), externalSecret.toPath())
        File(filesDir, "xinhao_system.infoJson").writeText("""{"name":"LegacyTermux"}""")
        File(unrelatedDir, "other.txt").writeText("must-not-pack")

        val target = File(temporaryFolder.newFolder("dest"), "legacy.tar")
        val progress = CopyOnWriteArrayList<Long>()
        val readyCommand = CompletableDeferred<String>()

        val receiver = async(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { cmd -> readyCommand.complete(cmd) },
                onProgress = { bytes -> progress += bytes },
            )
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        assertFalse("命令应为单行", command.contains('\n') || command.contains('\r'))
        assertTrue("命令应只连接 127.0.0.1", command.contains("/dev/tcp/127.0.0.1/"))

        val result = runCommandInSyntheticHome(homeDir, command)
        assertEquals("bash 命令应成功退出: ${result.stderr}", 0, result.exitCode)
        withTimeout(10_000) { receiver.await() }

        assertTrue("目标文件应存在", target.exists())
        assertTrue("目标文件应非空", target.length() >= 1024L)
        assertTrue("应有进度回调", progress.isNotEmpty())
        assertEquals("启动即应回调 0 字节", 0L, progress.first())
        assertEquals(target.length(), progress.last())
        for (i in 1 until progress.size) {
            assertTrue("进度应单调递增", progress[i] >= progress[i - 1])
        }

        val entries = readTarEntries(target)
        val names = entries.keys
        assertTrue("应包含 usr/bin/hello", names.contains("usr/bin/hello"))
        assertTrue("应包含 usr/bin/hello-hard", names.contains("usr/bin/hello-hard"))
        assertTrue("应包含 usr/bin/hello-sym", names.contains("usr/bin/hello-sym"))
        assertTrue("应包含 home/.bashrc", names.contains("home/.bashrc"))
        assertTrue("应包含 home/escape-sym", names.contains("home/escape-sym"))
        assertTrue("应包含 xinhao_system.infoJson", names.contains("xinhao_system.infoJson"))

        assertFalse("不应包含 home/storage", names.any { it == "home/storage" || it.startsWith("home/storage/") })
        assertFalse("不应包含同级无关目录", names.any { it == "unrelated" || it.startsWith("unrelated/") })

        val symEntry = entries.getValue("usr/bin/hello-sym")
        assertTrue("软链接应保留为符号链接", symEntry.entry.isSymbolicLink)
        assertEquals("hello", symEntry.entry.linkName)

        val escapeEntry = entries.getValue("home/escape-sym")
        assertTrue("指向外部的符号链接不得被跟随", escapeEntry.entry.isSymbolicLink)
        assertFalse("不应包含外部文件内容", escapeEntry.content.decodeToString().contains("outside-secret"))
    }

    @Test
    fun receivePreservesRegularFilesInsideHomeStorage() = runBlocking {
        val root = temporaryFolder.newFolder("synthetic-storage-files")
        val filesDir = File(root, "files").apply { mkdirs() }
        File(filesDir, "usr/bin").mkdirs()
        File(filesDir, "usr/bin/sh").writeText("#!/bin/sh\n")
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val storageDir = File(homeDir, "storage").apply { mkdirs() }
        val externalDir = File(root, "external").apply { mkdirs() }
        File(externalDir, "sdcard-secret.txt").writeText("must-not-follow")

        File(storageDir, "notes.txt").writeText("keep-user-file")
        Files.createSymbolicLink(File(storageDir, "shared").toPath(), externalDir.toPath())

        val target = File(temporaryFolder.newFolder("dest-storage-files"), "legacy.tar")
        val readyCommand = CompletableDeferred<String>()

        val receiver = async(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { readyCommand.complete(it) },
                onProgress = {},
            )
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        val result = runCommandInSyntheticHome(homeDir, command)
        assertEquals("home/storage 含普通文件时应成功: ${result.stderr}", 0, result.exitCode)
        withTimeout(10_000) { receiver.await() }

        val entries = readTarEntries(target)
        assertTrue("不得丢弃 home/storage 下的普通文件", entries.containsKey("home/storage/notes.txt"))
        assertEquals("keep-user-file", entries.getValue("home/storage/notes.txt").content.decodeToString())
        val shared = entries.getValue("home/storage/shared")
        assertTrue("home/storage 下的符号链接不得被跟随", shared.entry.isSymbolicLink)
    }

    @Test
    fun rejectsCommandWhenHomeEmptyOrMissingUsrOrHome() = runBlocking {
        val target = File(temporaryFolder.newFolder("dest-home-check"), "never.tar")
        val readyCommand = CompletableDeferred<String>()
        val job = launch(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { readyCommand.complete(it) },
                onProgress = {},
            )
        }
        val command = withTimeout(5_000) { readyCommand.await() }
        try {
            val emptyHomeProc = ProcessBuilder("bash", "-c", command)
                .apply { environment()["HOME"] = "" }
                .start()
            assertTrue("HOME 为空时应失败", emptyHomeProc.waitFor(5, TimeUnit.SECONDS))
            assertTrue("HOME 为空时退出码应非 0", emptyHomeProc.exitValue() != 0)

            val noUsrParent = temporaryFolder.newFolder("no-usr")
            val homeOnly = File(noUsrParent, "home").apply { mkdirs() }
            val noUsrResult = runCommandInSyntheticHome(homeOnly, command)
            assertTrue("父目录缺少 usr 时应失败", noUsrResult.exitCode != 0)
        } finally {
            job.cancel()
            withTimeout(2_000) { job.join() }
        }
    }

    @Test
    fun receiveSucceedsWithoutOptionalInfoJson() = runBlocking {
        val filesDir = temporaryFolder.newFolder("synthetic-no-info")
        File(filesDir, "usr/bin").mkdirs()
        File(filesDir, "usr/bin/sh").writeText("#!/bin/sh\n")
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        File(homeDir, "readme.txt").writeText("hello")

        val target = File(temporaryFolder.newFolder("dest2"), "legacy.tar")
        val readyCommand = CompletableDeferred<String>()

        val receiver = async(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { readyCommand.complete(it) },
                onProgress = {},
            )
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        val result = runCommandInSyntheticHome(homeDir, command)
        assertEquals("无 xinhao_system.infoJson 时也应成功: ${result.stderr}", 0, result.exitCode)
        withTimeout(10_000) { receiver.await() }

        val entries = readTarEntries(target)
        assertTrue(entries.containsKey("usr/bin/sh"))
        assertTrue(entries.containsKey("home/readme.txt"))
        assertFalse(entries.containsKey("xinhao_system.infoJson"))
    }

    @Test
    fun rejectsInvalidConnectionsQuicklyAndStillAcceptsValidSender() = runBlocking {
        val filesDir = temporaryFolder.newFolder("synthetic-reject")
        File(filesDir, "usr/bin").mkdirs()
        File(filesDir, "usr/bin/tool").writeText("ok")
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        File(homeDir, "file.txt").writeText("data")

        val target = File(temporaryFolder.newFolder("dest3"), "legacy.tar")
        val readyCommand = CompletableDeferred<String>()

        val receiver = async(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { readyCommand.complete(it) },
                onProgress = {},
                acceptTimeoutMs = 15_000,
                handshakeTimeoutMs = 500,
            )
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        val port = extractPort(command)

        // 1. 发送错误口令，应被快速断开。
        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { bad ->
            bad.soTimeout = 2_000
            bad.getOutputStream().write("wrong-token\n".toByteArray(Charsets.US_ASCII))
            bad.getOutputStream().flush()
            assertEquals(-1, bad.getInputStream().read())
        }

        // 2. 连上不发数据，应在 handshakeTimeoutMs 后快速断开。
        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { silent ->
            silent.soTimeout = 2_000
            assertEquals(-1, silent.getInputStream().read())
        }

        // 3. 随后合法发送端仍然可以成功完成迁移。
        val result = runCommandInSyntheticHome(homeDir, command)
        assertEquals(0, result.exitCode)
        withTimeout(10_000) { receiver.await() }
        assertTrue(target.exists() && target.length() >= 1024L)
    }

    @Test
    fun staleCommandNeverSendsArchiveToUnrelatedListenerOnSamePort() = runBlocking {
        val filesDir = temporaryFolder.newFolder("synthetic-stale")
        File(filesDir, "usr").mkdirs()
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        File(homeDir, "secret.txt").writeText("must-never-leak")

        val receivedByFake = ByteArrayOutputStream()
        val fakeConnected = CountDownLatch(1)
        val fakeServer = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val fakePort = fakeServer.localPort

        val fakeThread = Thread {
            fakeServer.use { ss ->
                ss.accept().use { client ->
                    fakeConnected.countDown()
                    val out = client.getOutputStream()
                    // 回复错误口令，模拟占用原端口的无关进程。
                    out.write("not-the-expected-server-token\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val buf = ByteArray(4096)
                    val inp = client.getInputStream()
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        receivedByFake.write(buf, 0, n)
                    }
                }
            }
        }
        fakeThread.start()

        val staleCommand = "bash -c '[ -n \"\$HOME\" ] && cd -- \"\$HOME/..\" && " +
            "exec 3<>/dev/tcp/127.0.0.1/$fakePort && " +
            "printf \"%s\\n\" \"deadbeef00000000deadbeef00000000\" >&3 && " +
            "IFS= read -r -t 10 -u 3 s && " +
            "[ \"\$s\" = \"expected00000000expected00000000\" ] && " +
            "tar --exclude=home/storage -cpf - usr home >&3'"

        val result = runCommandInSyntheticHome(homeDir, staleCommand)
        assertTrue("过期命令遇到错误服务端应失败退出", result.exitCode != 0)
        assertTrue(fakeConnected.await(5, TimeUnit.SECONDS))
        fakeThread.join(5_000)

        val payload = receivedByFake.toString(Charsets.US_ASCII.name())
        assertEquals("deadbeef00000000deadbeef00000000\n", payload)
        assertFalse("绝不能向无关进程发送用户文件", payload.contains("must-never-leak"))
    }

    @Test
    fun rejectsTruncatedStreamWithoutTrailerAndDeletesPartialFile() = runBlocking {
        val target = File(temporaryFolder.newFolder("dest4"), "partial.tar")
        val readyCommand = CompletableDeferred<String>()

        val receiver = async(Dispatchers.IO) {
            try {
                LegacyTransfer.receive(
                    target = target,
                    onReady = { readyCommand.complete(it) },
                    onProgress = {},
                    acceptTimeoutMs = 10_000,
                    handshakeTimeoutMs = 2_000,
                    streamTimeoutMs = 2_000,
                )
                fail("A partial stream must not be imported")
            } catch (_: IOException) {
                // Consume the expected failure here, before it cancels the parent scope.
            }
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        val port = extractPort(command)
        val clientToken = extractClientToken(command)

        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { sock ->
            val out = sock.getOutputStream()
            out.write((clientToken + "\n").toByteArray(Charsets.US_ASCII))
            out.flush()
            // 读取服务端确认行后仅发送非完整 tar 数据便断开（模拟 tar 失败或断流）。
            val line = sock.getInputStream().bufferedReader().readLine()
            assertFalse(line.isNullOrEmpty())
            out.write(ByteArray(1024))
            out.flush()
        }

        withTimeout(5_000) { receiver.await() }
        assertFalse("失败后不应保留半包文件", target.exists())
    }

    @Test
    fun timesOutWhenNoSenderConnects() = runBlocking {
        val target = File(temporaryFolder.newFolder("dest5"), "timeout.tar")
        try {
            LegacyTransfer.receive(
                target = target,
                onReady = {},
                onProgress = {},
                acceptTimeoutMs = 150,
            )
            fail("超时应抛出 SocketTimeoutException")
        } catch (_: SocketTimeoutException) {
            // expected
        }
        assertFalse(target.exists())
    }

    @Test
    fun cancellationUnblocksAcceptImmediately() = runBlocking {
        val target = File(temporaryFolder.newFolder("dest6"), "cancelled.tar")
        val readyCommand = CompletableDeferred<String>()

        val job = launch(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { readyCommand.complete(it) },
                onProgress = {},
            )
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        val port = extractPort(command)
        // Ensure accept() is actively blocked before cancelling.
        delay(50)
        job.cancel()
        withTimeout(2_000) { job.join() }

        // 取消后端口应已关闭，连接应被拒绝。
        try {
            Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).close()
            fail("取消后监听端口应已关闭")
        } catch (_: IOException) {
            // expected
        }
        assertFalse(target.exists())
    }

    @Test
    fun cancellationUnblocksReadImmediatelyAndDeletesPartialFile() = runBlocking {
        val target = File(temporaryFolder.newFolder("dest7"), "cancelled-read.tar")
        val readyCommand = CompletableDeferred<String>()

        val job = launch(Dispatchers.IO) {
            LegacyTransfer.receive(
                target = target,
                onReady = { readyCommand.complete(it) },
                onProgress = {},
            )
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        val port = extractPort(command)
        val clientToken = extractClientToken(command)

        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { sock ->
            val out = sock.getOutputStream()
            out.write((clientToken + "\n").toByteArray(Charsets.US_ASCII))
            out.flush()
            val line = sock.getInputStream().bufferedReader().readLine()
            assertFalse(line.isNullOrEmpty())

            // Write partial payload then hold the socket open so receiver blocks in read().
            out.write(ByteArray(1024))
            out.flush()
            delay(100)

            job.cancel()
            withTimeout(2_000) { job.join() }
        }
        assertFalse("取消阻塞 read 后应删除半包文件", target.exists())
    }

    @Test
    fun reportsReceivingOnlyAfterVerifiedSenderConnects() = runBlocking {
        val target = File(temporaryFolder.newFolder("dest8"), "recv.tar")
        val progress = CopyOnWriteArrayList<Long>()
        val readyCommand = CompletableDeferred<String>()

        val receiver = async(Dispatchers.IO) {
            try {
                LegacyTransfer.receive(
                    target = target,
                    onReady = { readyCommand.complete(it) },
                    onProgress = { bytes -> progress += bytes },
                    acceptTimeoutMs = 10_000,
                    handshakeTimeoutMs = 2_000,
                )
            } catch (_: IOException) {
                // 已验证的发送端在传输前断开，半包文件必须被删除。
            }
        }

        val command = withTimeout(5_000) { readyCommand.await() }
        // 没有已验证客户端时不得回报接收进度。
        delay(150)
        assertTrue("未验证连接前不应有进度回调", progress.isEmpty())

        val port = extractPort(command)
        val clientToken = extractClientToken(command)
        Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port).use { sock ->
            sock.soTimeout = 5_000
            sock.getOutputStream().write((clientToken + "\n").toByteArray(Charsets.US_ASCII))
            sock.getOutputStream().flush()
            // 读到服务端确认行即表示客户端已通过校验。
            val line = sock.getInputStream().bufferedReader().readLine()
            assertFalse(line.isNullOrEmpty())
        }

        withTimeout(5_000) { receiver.await() }
        assertEquals(listOf(0L), progress.toList())
        assertFalse("未完成传输不应保留目标文件", target.exists())
    }

    @Test
    fun mapsEnospcToLegacySpaceException() {
        val enospc = LegacyTransfer.mapWriteException(IOException("write failed: ENOSPC (No space left on device)"))
        assertTrue(enospc is LegacySpaceException)
        val noSpace = LegacyTransfer.mapWriteException(IOException("No space left on device"))
        assertTrue(noSpace is LegacySpaceException)
        val other = LegacyTransfer.mapWriteException(IOException("Broken pipe"))
        assertFalse(other is LegacySpaceException)
    }

    private data class CommandResult(val exitCode: Int, val stderr: String)

    private fun runCommandInSyntheticHome(homeDir: File, command: String): CommandResult {
        val homePath = homeDir.absolutePath.replace('\\', '/')
        val stderr = temporaryFolder.newFile()
        val process = ProcessBuilder("bash", "-c", command)
            .apply { environment()["HOME"] = homePath }
            .redirectError(stderr)
            .start()
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("Timed out waiting for the source archive")
        }
        return CommandResult(process.exitValue(), stderr.readText())
    }

    private data class TarEntryData(val entry: TarArchiveEntry, val content: ByteArray)

    private fun readTarEntries(tarFile: File): Map<String, TarEntryData> {
        val map = linkedMapOf<String, TarEntryData>()
        TarArchiveInputStream(FileInputStream(tarFile)).use { tis ->
            while (true) {
                val entry = tis.nextEntry ?: break
                val bytes = if (!entry.isDirectory && !entry.isSymbolicLink && !entry.isLink) {
                    tis.readBytes()
                } else {
                    ByteArray(0)
                }
                map[entry.name.trimEnd('/')] = TarEntryData(entry, bytes)
            }
        }
        return map
    }

    private fun extractPort(command: String): Int {
        val match = Regex("""/dev/tcp/127\.0\.0\.1/(\d+)""").find(command)
            ?: error("命令中未找到端口")
        return match.groupValues[1].toInt()
    }

    private fun extractClientToken(command: String): String {
        val match = Regex("""printf "%s\\n" "([0-9a-f]+)"""").find(command)
            ?: error("命令中未找到 clientToken")
        return match.groupValues[1]
    }
}
